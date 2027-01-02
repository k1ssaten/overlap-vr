package link

import (
	"context"
	"crypto/ecdh"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"math"
	"net"
	"slices"
	"strconv"
	"sync"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/clock"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
)

// permission is how long the user has to say yes on the headset.
const permission = 90 * time.Second

var alreadyDenied = errors.New("the user already declined this headset")

// Known is a headset of an earlier session.
type Known struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	Model   string `json:"model"`
	Key     string `json:"key"`
	Address string `json:"address"`
}

// Paired reports whether this record has a usable pairing key.
func (k Known) Paired() bool { return savedKey(k.Key) != nil }

// Book keeps the known headsets.
type Book interface {
	Headsets() []Known
	Keep(Known)
}

// What the client tells.
type (
	// Asking: the headset waits for the user's permission.
	Asking struct{ Name, Code string }
	// Connected: a headset has proved who it is.
	Connected struct{ Hello }
	// Closed: the link ended.
	Closed struct{ Err error }
	// Forgotten invalidates measurements even if the link already ended.
	Forgotten struct{ ID string }
	// Heads are poses on the clock of this PC.
	Heads struct {
		Room    string
		Poses   []match.Pose
		Local   *geo.Move // local from world for this entire batch, nil if unknown
		Recheck bool      // no station observation yet after tracking loss
	}
)

// Client keeps a link to a headset.
type Client struct {
	ID, Name, App string
	Book          Book
	// Address of the headset, if the user has given one. It comes first, but it can be old: a router gives new ones.
	Address string
	// Tell gets Asking, Connected, Closed, Heads, State, Answer and Note, one after the other.
	Tell func(any)
	// Wanted tells if the user needs the headset now. The wide search is slower without it.
	Wanted func() bool

	silent  int // tries of Address without an answer, one after the other
	quietly int // searches without an answer, one after the other
	asked   time.Time
	rest    time.Duration
	next    int // first neighbour on the next wide search

	mu          sync.Mutex
	tried       bool // the first connection attempt has ended
	pairing     *Pairing
	old         Old // the last headset that answered had another version of the link
	updateUntil time.Time
	busyUntil   time.Time
	now         *lines
	last        *contact
	reportIn    chan []byte
	denied      map[string]bool // headset IDs, even after an address change
	at          clockwork
	local       *geo.Move
	room        string
	since       float64 // on the headset clock

	// Serialize revocation with delivery, never with a socket read.
	delivery sync.Mutex
	peer     string
	conn     net.Conn
}

// Run searches and connects until the context ends.
func (c *Client) Run(ctx context.Context) {
	c.mu.Lock()
	c.busyUntil = time.Time{}
	c.mu.Unlock()
	c.silent = 0
	for ctx.Err() == nil {
		c.connect(ctx)
		c.mu.Lock()
		c.tried = true
		c.mu.Unlock()
		select {
		case <-ctx.Done():
		case <-time.After(time.Second):
		}
	}
}

// FirstSearch ends on the first connection or the first unsuccessful search.
func (c *Client) FirstSearch() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return !c.tried && c.last == nil
}

// A refusal or an incompatible version is an answer. Do not ask another
// headset while the one at the address the user chose is responding.
func (c *Client) connect(ctx context.Context) {
	try := func(address string) attempt {
		result, err := c.serve(ctx, address)
		if result == linked {
			c.Tell(Closed{err})
		}
		return result
	}
	var given string
	if c.Address != "" {
		given = withPort(c.Address, Port)
		if try(given) != noReply {
			c.silent = 0
			return
		}
		if c.silent++; c.silent < trusts || ctx.Err() != nil {
			return
		}
	}
	for _, address := range c.search(ctx) {
		if ctx.Err() != nil {
			return
		}
		if address != given && try(address) == linked {
			c.silent = 0
			return
		}
	}
}

// Again asks also the headsets where the user has said no.
func (c *Client) Again() {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.denied = nil
}

func (c *Client) deny(id string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.denied == nil {
		c.denied = map[string]bool{}
	}
	c.denied[id] = true
}

// Forget stops this headset, including a handshake or already buffered data.
func (c *Client) Forget(id string) {
	c.delivery.Lock()
	defer c.delivery.Unlock()
	c.deny(id)
	c.mu.Lock()
	if c.last != nil && c.last.id == id {
		c.last = nil
	}
	c.mu.Unlock()
	if c.peer == id && c.conn != nil {
		c.conn.Close()
		c.conn = nil
		c.at.reset()
	}
	c.Tell(Forgotten{id})
}

func (c *Client) isDenied(id string) bool { c.mu.Lock(); defer c.mu.Unlock(); return c.denied[id] }

// Send passes a message to the headset. It does nothing without a link.
func (c *Client) Send(v any) {
	c.mu.Lock()
	l := c.now
	c.mu.Unlock()
	if l != nil {
		// Never wait for a socket while the aligner holds the frame lock.
		select {
		case l.out <- v:
		default:
			l.c.Close() // reconnect with a fresh layout instead of dropping it
		}
	}
}

// Offset is the PC clock minus the headset's clock; false before it is known.
func (c *Client) Offset() (float64, bool) { return c.at.offset() }

// search returns addresses that answer, known headsets first.
func (c *Client) search(ctx context.Context) []string {
	u, err := net.ListenUDP("udp4", nil)
	if err != nil {
		return nil
	}
	defer u.Close()
	stop := context.AfterFunc(ctx, func() { u.Close() })
	defer stop()
	ask, _ := json.Marshal(Who{Proto: discovery, Ask: "who"})
	known := c.Book.Headsets()
	for _, to := range targets(known) {
		u.WriteToUDP(ask, to)
	}
	if c.wide(time.Now()) {
		for i, to := range c.batch(neighbours()) {
			if ctx.Err() != nil {
				return nil
			}
			u.WriteToUDP(ask, to)
			if i%32 == 31 {
				time.Sleep(5 * time.Millisecond) // the queue of the network card is short
			}
		}
	}
	type found struct {
		address string
		rank    int
	}
	var out []found
	u.SetReadDeadline(time.Now().Add(800 * time.Millisecond))
	buf := make([]byte, 2048)
	for {
		n, from, err := u.ReadFromUDP(buf)
		if err != nil {
			break
		}
		var w Who
		if json.Unmarshal(buf[:n], &w) != nil || w.Proto != discovery || w.ID == "" || c.isDenied(w.ID) || w.Port <= 0 || w.Port > 65535 {
			continue
		}
		f := found{net.JoinHostPort(from.IP.String(), strconv.Itoa(w.Port)), len(known)}
		if i := slices.IndexFunc(known, func(k Known) bool { return k.ID == w.ID }); i >= 0 {
			f.rank = i
		}
		if !slices.ContainsFunc(out, func(o found) bool { return o.address == f.address }) {
			out = append(out, f)
		}
	}
	if c.quietly++; len(out) > 0 {
		c.quietly = 0
	}
	slices.SortStableFunc(out, func(a, b found) int { return a.rank - b.rank })
	list := make([]string, len(out))
	for i, f := range out {
		list[i] = f.address
	}
	return list
}

// targets are the broadcast addresses of all networks, and the last addresses of known headsets.
var targets = func(known []Known) []*net.UDPAddr {
	out := []*net.UDPAddr{{IP: net.IPv4bcast, Port: Port}}
	for _, k := range known {
		if ip := net.ParseIP(hostOf(k.Address)); ip != nil {
			out = append(out, &net.UDPAddr{IP: ip, Port: Port})
		}
	}
	list, _ := net.Interfaces()
	for _, i := range list {
		if i.Flags&net.FlagUp == 0 || i.Flags&net.FlagBroadcast == 0 {
			continue
		}
		addresses, _ := i.Addrs()
		for _, a := range addresses {
			n, ok := a.(*net.IPNet)
			if !ok || n.IP.To4() == nil {
				continue
			}
			ip, mask := n.IP.To4(), net.IP(n.Mask).To4()
			if mask == nil {
				continue
			}
			b := make(net.IP, 4)
			for k := range b {
				b[k] = ip[k] | ^mask[k]
			}
			out = append(out, &net.UDPAddr{IP: b, Port: Port})
		}
	}
	return out
}

const (
	trusts    = 3 // tries of the given address before the search
	wideFirst = 15 * time.Second
	wideLast  = 10 * time.Minute
)

// wide tells if it is time to ask each address. Some routers do not pass a broadcast from the cable
// to the radio, and some firewalls drop the answers to it. An answer from the address that was asked
// comes through.
func (c *Client) wide(now time.Time) bool {
	if c.quietly < 3 {
		c.rest = 0
		return false
	}
	wanted := c.Wanted != nil && c.Wanted()
	if wanted {
		c.rest = min(c.rest, wideFirst)
	}
	if now.Sub(c.asked) < c.rest {
		return false
	}
	c.asked = now
	c.rest = max(wideFirst, min(2*c.rest, wideLast))
	return true
}

// neighbours are the other addresses in the networks of this PC. A test takes other ones.
var neighbours = func() []*net.UDPAddr {
	var out []*net.UDPAddr
	list, _ := net.Interfaces()
	for _, i := range list {
		if i.Flags&net.FlagUp == 0 || i.Flags&net.FlagBroadcast == 0 {
			continue
		}
		addresses, _ := i.Addrs()
		for _, a := range addresses {
			if n, ok := a.(*net.IPNet); ok {
				out = append(out, around(n)...)
			}
		}
	}
	return out
}

// Keep the packet budget without permanently skipping later adapters.
func (c *Client) batch(all []*net.UDPAddr) []*net.UDPAddr {
	const budget = 1000
	if len(all) <= budget {
		c.next = 0
		return all
	}
	first := c.next % len(all)
	c.next = (first + budget) % len(all)
	if first+budget <= len(all) {
		return all[first : first+budget]
	}
	return slices.Concat(all[first:], all[:c.next])
}

// around lists the other addresses of a private network, but at most the 254 that are nearest.
func around(n *net.IPNet) []*net.UDPAddr {
	own := n.IP.To4()
	ones, bits := n.Mask.Size()
	if own == nil || bits != 32 || !own.IsPrivate() || ones > 30 {
		return nil
	}
	size := 1 << (32 - max(ones, 24))
	first := int(own[3]) &^ (size - 1)
	var out []*net.UDPAddr
	for k := first + 1; k < first+size-1; k++ {
		if k != int(own[3]) {
			out = append(out, &net.UDPAddr{IP: net.IPv4(own[0], own[1], own[2], byte(k)), Port: Port})
		}
	}
	return out
}

func hostOf(address string) string {
	if h, _, err := net.SplitHostPort(address); err == nil {
		return h
	}
	return address
}

func withPort(address string, port int) string {
	if _, _, err := net.SplitHostPort(address); err == nil {
		return address
	}
	return net.JoinHostPort(address, strconv.Itoa(port))
}

type attempt int

const (
	noReply attempt = iota
	replied         // the headset sent a greeting but no session started
	linked
)

// serve runs one link to its end.
func (c *Client) serve(ctx context.Context, address string) (attempt, error) {
	d := net.Dialer{Timeout: 2 * time.Second}
	conn, err := d.DialContext(ctx, "tcp4", address)
	if err != nil {
		return noReply, err
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	l := newLines(conn)
	defer func() {
		c.delivery.Lock()
		c.peer, c.conn = "", nil
		c.delivery.Unlock()
	}()
	hello, err := c.shake(l, address)
	if err != nil {
		if err == errHeadsetBusy {
			c.mu.Lock()
			c.updateUntil = time.Time{}
			c.busyUntil = time.Now().Add(quiet)
			c.mu.Unlock()
			return replied, err
		}
		if err == alreadyDenied {
			return replied, err
		}
		if no := (Refused{}); errors.As(err, &no) && no.Why == ByUser {
			c.deny(hello.ID)
		}
		// A disconnect during the permission prompt must also end Asking.
		c.Tell(Closed{err})
		if hello.ID != "" {
			return replied, err
		}
		return noReply, err
	}
	c.delivery.Lock()
	if c.conn != conn {
		c.delivery.Unlock()
		return replied, alreadyDenied
	}
	c.at.reset()
	c.local = nil
	l.out = make(chan any, 32)
	c.mu.Lock()
	c.now = l
	c.last = newContact(hello, c.last)
	c.mu.Unlock()
	defer func() {
		c.mu.Lock()
		c.now = nil
		if c.reportIn != nil {
			close(c.reportIn)
			c.reportIn = nil
		}
		c.mu.Unlock()
	}()
	c.Tell(Connected{hello})
	c.delivery.Unlock()

	done := make(chan struct{})
	defer close(done)
	go l.write(done)
	for {
		t, b, err := l.next(quiet)
		if err != nil {
			return linked, err
		}
		c.delivery.Lock()
		if c.conn != conn {
			c.delivery.Unlock()
			return linked, net.ErrClosed
		}
		c.mu.Lock()
		c.last.heard = time.Now()
		c.mu.Unlock()
		c.take(t, b)
		c.delivery.Unlock()
	}
}

func (l *lines) write(done <-chan struct{}) {
	timer := time.NewTimer(0)
	defer timer.Stop()
	n := 0
	for {
		var v any
		select {
		case <-done:
			return
		case v = <-l.out:
		case <-timer.C:
			n++
			v = Clock{T: "clock", N: n, PC: clock.Now()}
			wait := 500 * time.Millisecond
			if n < 12 {
				wait = 80 * time.Millisecond
			}
			timer.Reset(wait)
		}
		if l.send(v) != nil {
			l.c.Close()
			return
		}
	}
}

func (c *Client) take(t string, b []byte) {
	switch t {
	case "report":
		c.reportChunk(b)
	case "c":
		var m Clock
		if json.Unmarshal(b, &m) == nil {
			c.at.add(m.PC, m.HS, clock.Now())
		}
	case "p":
		var m struct {
			Room    string
			S       [][]float64
			Since   float64
			Local   []float64
			Recheck bool
		}
		off, ok := c.at.offset()
		if json.Unmarshal(b, &m) != nil || m.Room == "" || len(m.S) == 0 {
			return
		}
		h := Heads{Room: m.Room, Poses: make([]match.Pose, len(m.S)), Recheck: m.Recheck}
		for i, s := range m.S {
			if len(s) != 8 || i > 0 && s[0] <= m.S[i-1][0] {
				return
			}
			q := geo.Q(s[4:])
			if !validRotation(q) || geo.V3(s[1:4]).Len() >= 10000 {
				return
			}
			h.Poses[i] = match.Pose{T: s[0] + off, P: geo.V3{s[1], s[2], s[3]}, Q: q.Unit()}
		}
		// The first batch commonly arrives before the fifth clock reply.
		// Remember its frame even when we cannot yet date the poses.
		if m.Since <= 0 || m.Since > m.S[0][0] || m.Room != c.room || m.Since != c.since || m.Local != nil {
			c.local = nil
		}
		if l := m.Local; len(l) == 7 && m.Since > 0 && m.Since == m.S[0][0] {
			p, q := geo.V3(l), geo.Q(l[3:])
			if validRotation(q) && p.Len() < 10000 {
				c.local = &geo.Move{P: p, Q: q.Unit()}
				c.room, c.since = m.Room, m.Since
			}
		}
		if ok {
			h.Local = c.local
			c.Tell(h)
		}
	case "s":
		var m State
		if json.Unmarshal(b, &m) == nil && m.SD >= 0 && (m.Checked == nil || *m.Checked >= 0) && m.Look.valid() {
			c.mu.Lock()
			if c.last != nil {
				c.last.state = "asleep"
				if m.Awake {
					c.last.state = "awake"
				}
			}
			c.mu.Unlock()
			c.Tell(m)
		}
	case "a":
		var m Answer
		if json.Unmarshal(b, &m) != nil || !validAnswer(m) {
			c.Tell(Answer{}) // withdraw the old confirmation
			return
		}
		c.Tell(m)
	case "n":
		var m Note
		if json.Unmarshal(b, &m) == nil {
			c.mu.Lock()
			if c.last != nil {
				c.last.note(m.Text)
			}
			c.mu.Unlock()
			c.Tell(m)
		}
	}
}

func validRotation(q geo.Q) bool {
	n := q[0]*q[0] + q[1]*q[1] + q[2]*q[2] + q[3]*q[3]
	return n > 0.98 && n < 1.02
}

func validAnswer(m Answer) bool {
	if len(m.Stations) == 0 {
		return true
	}
	if m.Room == "" || len(m.Others) > 3 || !(m.Age >= 0) {
		return false
	}
	for _, list := range append([][]Placed{m.Stations}, m.Others...) {
		seen := make(map[string]bool, len(list))
		for _, p := range list {
			if p.ID == "" || p.ID == m.Misplaced || seen[p.ID] || !validRotation(p.Q) || math.IsInf(p.P.Len(), 0) {
				return false
			}
			seen[p.ID] = true
		}
	}
	return true
}

// shake keeps unauthenticated peers out of the book and the tracking callbacks.
func (c *Client) shake(l *lines, address string) (Hello, error) {
	var h Hello
	private, err := ecdh.P256().GenerateKey(rand.Reader)
	if err != nil {
		return h, err
	}
	pc, err := l.greet(Hello{T: "hello", V: Version, ID: c.ID, Name: c.Name, App: c.App, Busy: true, Public: hex.EncodeToString(private.PublicKey().Bytes())})
	if err != nil {
		return h, err
	}
	raw, err := l.greeting(&h)
	if err != nil {
		return h, err
	}
	c.mu.Lock()
	c.busyUntil = time.Time{}
	c.updateUntil = time.Time{}
	if h.V != Version {
		c.old, c.updateUntil = oldOf(h.V), time.Now().Add(10*time.Second)
	}
	c.mu.Unlock()
	if h.V != Version {
		return h, versionError(h.V)
	}
	c.delivery.Lock()
	if h.ID == "" || c.isDenied(h.ID) {
		c.delivery.Unlock()
		return h, alreadyDenied
	}
	c.peer, c.conn = h.ID, l.c
	c.delivery.Unlock()
	s, err := exchange(private, h.Public, pc, raw)
	if err != nil {
		return h, err
	}
	l.tx, l.rx = &s.pc, &s.headset

	var key []byte
	for _, k := range c.Book.Headsets() {
		if k.ID == h.ID {
			key = savedKey(k.Key)
			break
		}
	}
	var ready step
	if !h.Known || key == nil {
		key = s.pair
		ready, err = c.pair(l, s, h.Name)
	} else if err = l.send(step{T: "proof", Mac: s.proof(key, "pc")}); err == nil {
		ready, err = l.want(handshake, "ready")
	}
	if err != nil {
		return h, err
	}
	if !hmac.Equal([]byte(ready.Mac), []byte(s.proof(key, "headset"))) {
		return h, Refused{"the headset has another key"}
	}
	c.delivery.Lock()
	defer c.delivery.Unlock()
	if c.conn != l.c {
		return h, alreadyDenied
	}
	c.Book.Keep(Known{ID: h.ID, Name: h.Name, Model: h.Model, Address: hostOf(address), Key: savedPrefix + hex.EncodeToString(key)})
	return h, nil
}

// Pairing is what the page shows while the user is asked in the headset.
type Pairing struct {
	Code    string `json:"code"`
	Headset string `json:"headset"`
}

// HeadsetBusy is a short-lived hint, never a pairing or a saved identity.
func (c *Client) HeadsetBusy() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return time.Now().Before(c.busyUntil)
}

// Prompt returns the current comparison, and which app needs an update before the two can talk.
func (c *Client) Prompt() (*Pairing, Old) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if time.Now().Before(c.updateUntil) {
		return c.pairing, c.old
	}
	return c.pairing, ""
}

// pair asks the user in the headset only. Both screens show the same code for those who want to compare.
func (c *Client) pair(l *lines, s *session, name string) (step, error) {
	var nonce [32]byte
	rand.Read(nonce[:])
	commitment := sha256.Sum256(nonce[:])
	if err := l.send(step{T: "pair", Value: commitment[:]}); err != nil {
		return step{}, err
	}
	challenge, err := l.want(handshake, "challenge")
	if err != nil {
		return step{}, err
	}
	if len(challenge.Value) != 32 {
		return step{}, errRecord
	}
	if err := l.send(step{T: "open", Value: nonce[:]}); err != nil {
		return step{}, err
	}
	if _, err := l.want(handshake, "show"); err != nil {
		return step{}, err
	}
	code := s.code(nonce[:], challenge.Value)
	c.mu.Lock()
	c.pairing = &Pairing{Code: code, Headset: name}
	c.mu.Unlock()
	defer func() {
		c.mu.Lock()
		c.pairing = nil
		c.mu.Unlock()
	}()
	c.Tell(Asking{Name: name, Code: code})
	if _, err := l.want(permission, "yes"); err != nil {
		return step{}, err
	}
	if err := l.send(step{T: "proof", Mac: s.proof(s.pair, "pc")}); err != nil {
		return step{}, err
	}
	return l.want(handshake, "ready")
}

// clockwork finds the difference between the two clocks from the quickest answers.
type clockwork struct {
	mu   sync.Mutex
	last float64
	v    []struct{ trip, off float64 }
}

func (w *clockwork) reset() { w.mu.Lock(); w.v = nil; w.mu.Unlock() }

func (w *clockwork) add(sent, theirs, now float64) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if now < w.last || now-w.last > quiet.Seconds() {
		w.v = nil // the PC and headset clocks can advance differently in sleep
	}
	w.last = now
	if now < sent || now-sent > quiet.Seconds() {
		return
	}
	trip, off := now-sent, (now+sent)/2-theirs
	if n := len(w.v); n > 0 {
		// Network asymmetry can account for at most half of each trip.
		prev := w.v[n-1]
		if math.Abs(off-prev.off) > (trip+prev.trip)/2+0.05 {
			w.v = nil
		}
	}
	w.v = append(w.v, struct{ trip, off float64 }{trip, off})
	if len(w.v) > 60 {
		w.v = w.v[1:]
	}
}

func (w *clockwork) offset() (float64, bool) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if len(w.v) < 5 {
		return 0, false
	}
	v := slices.Clone(w.v)
	slices.SortFunc(v, func(a, b struct{ trip, off float64 }) int {
		if a.trip < b.trip {
			return -1
		}
		return 1
	})
	best := make([]float64, 5)
	for i := range best {
		best[i] = v[i].off
	}
	return geo.Median(best), true
}
