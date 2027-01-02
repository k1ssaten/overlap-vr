package link

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdh"
	"encoding/hex"
	"fmt"
	"io"
	"math"
	"net"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/clock"
)

type book struct {
	mu sync.Mutex
	v  []Known
}

func (b *book) Headsets() []Known {
	b.mu.Lock()
	defer b.mu.Unlock()
	return append([]Known(nil), b.v...)
}
func (b *book) Keep(k Known) { b.mu.Lock(); defer b.mu.Unlock(); b.v = []Known{k} }

// ahead is how far the headset's clock runs ahead in the tests, s.
const ahead = 5000.25

func headset(t *testing.T, ctx context.Context, keys map[string]string, allow func(string) string, configure ...func(*Host)) *Host {
	h := &Host{
		Hello: Hello{ID: "hs1", Name: "Test headset", Model: "Test", App: "1.0.0"},
		Keys:  keys, Allow: allow, Clock: func() float64 { return clock.Now() + ahead },
		Serve: func(ctx context.Context, send func(any) error, in <-chan Line) {
			for ctx.Err() == nil {
				if send(Poses{T: "p", Room: "r1", S: [][8]float64{{clock.Now() + ahead, 1, 2, 3, 1, 0, 0, 0}}}) != nil {
					return
				}
				time.Sleep(20 * time.Millisecond)
			}
		},
	}
	for _, setup := range configure {
		setup(h)
	}
	if err := h.Listen("127.0.0.1:0"); err != nil {
		t.Fatal(err)
	}
	go h.Run(ctx)
	return h
}

func client(h *Host, b Book) (*Client, chan any) {
	out := make(chan any, 1000)
	c := &Client{ID: "pc1", Name: "Test PC", Book: b, Address: h.Address()}
	c.Tell = func(v any) { out <- v }
	return c, out
}

// wait returns the first message of the type.
func wait[T any](t *testing.T, out chan any) T {
	t.Helper()
	end := time.After(5 * time.Second)
	for {
		select {
		case v := <-out:
			if m, ok := v.(T); ok {
				return m
			}
		case <-end:
			t.Fatalf("no %T", *new(T))
		}
	}
}

func TestAPermissionIsAskedOnceAndPosesArriveOnTheClockOfThePC(t *testing.T) {
	ctx, end := context.WithCancel(t.Context())
	defer end()
	var asked atomic.Int32
	keys, b := map[string]string{}, &book{}
	h := headset(t, ctx, keys, func(string) string { asked.Add(1); return "" })

	c, out := client(h, b)
	one, stop := context.WithCancel(ctx)
	go c.Run(one)
	if a := wait[Asking](t, out); a.Name != "Test headset" {
		t.Errorf("asking: %+v", a)
	}
	if m := wait[Connected](t, out); m.ID != "hs1" || m.Model != "Test" {
		t.Errorf("connected: %+v", m)
	}
	p := wait[Heads](t, out)
	if late := clock.Now() - p.Poses[0].T; math.Abs(late) > 0.1 || p.Poses[0].P != [3]float64{1, 2, 3} || p.Room != "r1" {
		t.Errorf("a pose of %.3f s ago: %+v", late, p)
	}
	stop()
	wait[Closed](t, out)

	// the second time nobody is asked
	c, out = client(h, b)
	go c.Run(ctx)
	wait[Connected](t, out)
	if asked := asked.Load(); asked != 1 {
		t.Errorf("asked %d times", asked)
	}
}

func TestANoteOfTheHeadsetArrives(t *testing.T) {
	h := headset(t, t.Context(), map[string]string{}, func(string) string { return "" }, func(h *Host) {
		serve := h.Serve
		h.Serve = func(ctx context.Context, send func(any) error, in <-chan Line) {
			send(Note{T: "n", Text: "station 1: 14 pictures"})
			serve(ctx, send, in)
		}
	})
	c, out := client(h, &book{})
	go c.Run(t.Context())
	if n := wait[Note](t, out); n.Text != "station 1: 14 pictures" {
		t.Errorf("%+v", n)
	}
}

func TestNoMeansNo(t *testing.T) {
	asked := make(chan bool, 10)
	h := headset(t, t.Context(), map[string]string{}, func(string) string { asked <- true; return ByUser })
	c, out := client(h, &book{})
	go c.Run(t.Context())
	wait[Closed](t, out)
	time.Sleep(1500 * time.Millisecond)
	if len(asked) != 1 {
		t.Errorf("asked %d times", len(asked))
	}
	c.Again()
	wait[Closed](t, out)
	if len(asked) != 2 {
		t.Errorf("asked %d times", len(asked))
	}
}

func TestAnotherHeadsetWithTheSameIDIsNotTrusted(t *testing.T) {
	h := headset(t, t.Context(), map[string]string{"pc1": savedPrefix + NewSecret(32)}, func(string) string { return "" })
	c, out := client(h, &book{v: []Known{{ID: "hs1", Key: savedPrefix + NewSecret(32)}}})
	go c.Run(t.Context())
	select {
	case v := <-out:
		if _, ok := v.(Connected); ok {
			t.Fatal("connected with a wrong key")
		}
	case <-time.After(1500 * time.Millisecond):
	}
}

// Discovery tests stay on loopback, even when a real headset is nearby.
func searchOnly(t *testing.T, hosts ...*Host) {
	old := targets
	t.Cleanup(func() { targets = old })
	targets = func([]Known) (out []*net.UDPAddr) {
		for _, h := range hosts {
			out = append(out, h.udp.LocalAddr().(*net.UDPAddr))
		}
		return
	}
}

func TestTheSearchFindsAHeadset(t *testing.T) {
	h := headset(t, t.Context(), map[string]string{}, func(string) string { return "" })
	searchOnly(t, h)
	c := &Client{Book: &book{v: []Known{{ID: "hs1", Address: "127.0.0.1"}}}}
	if got := c.search(t.Context()); len(got) != 1 || got[0] != h.Address() {
		t.Errorf("found %v, not %s", got, h.Address())
	}
}

// A router can give the headset another address. The one that the user has typed must not end the search for ever.
func TestAnOldAddressDoesNotEndTheSearch(t *testing.T) {
	h := headset(t, t.Context(), map[string]string{}, func(string) string { return "" }, func(h *Host) {
		h.Serve = func(context.Context, func(any) error, <-chan Line) {}
	})
	searchOnly(t, h)
	c, out := client(h, &book{})
	c.Address = "127.0.0.1:0"
	for range 2 {
		for i := 1; i < trusts; i++ {
			c.connect(t.Context())
			if len(out) != 0 {
				t.Fatalf("contacted another address after only %d misses", i)
			}
		}
		c.connect(t.Context())
		if got := wait[Connected](t, out); got.ID != h.Hello.ID {
			t.Fatalf("wrong headset: %v", got.ID)
		}
		wait[Closed](t, out)
	}
}

func TestManualRefusalDoesNotAskAnotherHeadset(t *testing.T) {
	h := headset(t, t.Context(), map[string]string{}, func(string) string { return ByUser })
	other := headset(t, t.Context(), map[string]string{}, func(string) string { return ByUser },
		func(h *Host) { h.Hello.ID = "hs2" })
	searchOnly(t, h, other)
	c, out := client(h, &book{})
	c.silent = trusts - 1
	c.connect(t.Context())
	wait[Asking](t, out)
	wait[Closed](t, out)
	for range trusts {
		c.connect(t.Context())
	}
	if len(out) != 0 {
		t.Fatalf("another request after refusal: %v", <-out)
	}
}

func TestAHeadsetIsFoundWhereBroadcastsAreLost(t *testing.T) {
	h := headset(t, t.Context(), map[string]string{}, func(string) string { return "" })
	_, port, _ := net.SplitHostPort(h.Address())
	n, _ := net.LookupPort("udp", port)
	searchOnly(t)
	oldNear := neighbours
	// Another device refuses the question. Windows reports that to the socket that has asked.
	shut, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	closed := shut.LocalAddr().(*net.UDPAddr)
	shut.Close()
	neighbours = func() []*net.UDPAddr {
		return []*net.UDPAddr{closed, closed, {IP: net.IPv4(127, 0, 0, 1), Port: n}, closed}
	}
	defer func() { neighbours = oldNear }()
	c := &Client{Book: &book{}}
	for i := range 3 {
		if got := c.search(t.Context()); len(got) != 0 {
			t.Fatalf("search %d found %v: the test is of no use here", i, got)
		}
	}
	if got := c.search(t.Context()); len(got) != 1 || got[0] != h.Address() {
		t.Errorf("found %v, not %s", got, h.Address())
	}
}

func TestTheWideSearchSlowsDownUntilSomeoneWaits(t *testing.T) {
	wanted := false
	c := &Client{quietly: 3, Wanted: func() bool { return wanted }}
	now, count := time.Now(), 0
	run := func(d time.Duration) int {
		count = 0
		for end := now.Add(d); now.Before(end); now = now.Add(2 * time.Second) {
			if c.wide(now) {
				count++
			}
		}
		return count
	}
	if n := run(time.Hour); n < 6 || n > 12 {
		t.Errorf("%d wide searches in an hour when nobody waits", n)
	}
	wanted = true
	if n := run(time.Minute); n < 4 || n > 5 {
		t.Errorf("%d wide searches in a minute when someone waits", n)
	}
}

func TestTheNeighboursOfAnAddress(t *testing.T) {
	for _, v := range []struct {
		own         string
		count       int
		first, last string
	}{
		{"192.168.1.23/24", 253, "192.168.1.1", "192.168.1.254"},
		{"10.0.5.9/8", 253, "10.0.5.1", "10.0.5.254"},
		{"172.16.0.129/25", 125, "172.16.0.130", "172.16.0.254"},
		{"192.168.1.5/32", 0, "", ""},
		{"8.8.8.8/24", 0, "", ""},
		{"169.254.3.4/16", 0, "", ""},
	} {
		ip, n, _ := net.ParseCIDR(v.own)
		n.IP = ip
		got := around(n)
		if len(got) != v.count || v.count > 0 && (got[0].IP.String() != v.first || got[len(got)-1].IP.String() != v.last) {
			t.Errorf("%s: %d addresses, %v", v.own, len(got), got)
		}
	}
}

func TestDiscoveryKeepsAnotherHeadsetIfThePreferredOneCannotConnect(t *testing.T) {
	h := headset(t, t.Context(), map[string]string{}, func(string) string { return "" })
	other := headset(t, t.Context(), map[string]string{}, func(string) string { return "" }, func(h *Host) { h.Hello.ID = "hs2" })
	searchOnly(t, h, other)
	c := &Client{Book: &book{v: []Known{{ID: "hs1"}}}}
	if got := c.search(t.Context()); len(got) != 2 || got[0] != h.Address() || got[1] != other.Address() {
		t.Fatalf("search order: %v", got)
	}
}

func TestRefusalFollowsTheHeadsetAndNotItsOldAddress(t *testing.T) {
	h := headset(t, t.Context(), map[string]string{}, func(string) string { return ByUser })
	c, out := client(h, &book{})
	c.serve(t.Context(), h.Address())
	wait[Closed](t, out)
	other := headset(t, t.Context(), map[string]string{}, func(string) string { return ByUser })
	if _, err := c.serve(t.Context(), other.Address()); err != alreadyDenied {
		t.Fatalf("asked again after an address change: %v", err)
	}
}

func TestClockRestartsAfterSleep(t *testing.T) {
	var w clockwork
	for i := range 5 {
		at := float64(i)
		w.add(at, at+30, at+0.001)
	}
	w.add(5, 35, 100)
	if _, ok := w.offset(); ok {
		t.Fatal("kept the old offset after a long pause")
	}
	for i := range 5 {
		at := 101 + float64(i)
		w.add(at, at+10, at+0.01)
	}
	if off, ok := w.offset(); !ok || math.Abs(off+10) > 0.01 {
		t.Fatalf("offset %v, ready %v", off, ok)
	}
}

func TestDisconnectDuringPermissionEndsAsking(t *testing.T) {
	ctx, stop := context.WithCancel(t.Context())
	defer stop()
	h := headset(t, ctx, map[string]string{}, func(string) string {
		<-ctx.Done()
		return Hidden
	})
	var events []any
	c := Client{Book: &book{}, Tell: func(v any) {
		events = append(events, v)
		if _, ok := v.(Asking); ok {
			stop()
		}
	}}
	c.serve(t.Context(), h.Address())
	if len(events) != 2 {
		t.Fatalf("events %v", events)
	}
	if _, ok := events[1].(Closed); !ok {
		t.Fatal("still asking")
	}
	if p, _ := c.Prompt(); p != nil {
		t.Fatal("the page kept a disconnected prompt")
	}
}

func TestFirstMessageIdentifiesThePCBeforePairing(t *testing.T) {
	pc, headset := net.Pipe()
	defer pc.Close()
	defer headset.Close()
	c := Client{Book: &book{}, App: "0.12.1"}
	done := make(chan struct{})
	go func() {
		defer close(done)
		c.shake(newLines(pc), "")
	}()
	var h Hello
	if _, err := newLines(headset).greeting(&h); err != nil {
		t.Fatal(err)
	}
	headset.Close()
	<-done
	if h.V != Version || h.App != c.App {
		t.Fatalf("version %d, app %q", h.V, h.App)
	}
}

// Record only the synthetic handshake and first message in each direction.
type capture struct {
	net.Conn
	wire bytes.Buffer
}

func (c *capture) Write(b []byte) (int, error) {
	if c.wire.Len()+len(b) > 16<<10 {
		return 0, io.ErrShortBuffer
	}
	c.wire.Write(b)
	return c.Conn.Write(b)
}

func TestWireDoesNotCarryThePairingKeyOrPositions(t *testing.T) {
	pc, hs := net.Pipe()
	a, b := &capture{Conn: pc}, &capture{Conn: hs}
	defer pc.Close()
	defer hs.Close()
	// A key for an earlier protocol on both sides is still insufficient.
	old := "v2:" + NewSecret(32)
	known := &book{v: []Known{{ID: "head", Key: old}}}
	c := &Client{ID: "pc", Name: "pc", Book: known, Tell: func(any) {}}
	asked := 0
	c.Tell = func(v any) {
		if p, _ := c.Prompt(); p != nil && len(p.Code) == 6 {
			asked++
		}
	}
	h := Host{Hello: Hello{ID: "head"}, Keys: map[string]string{"pc": old}, Allow: func(string) string { return "" }}
	received := make(chan bool, 1)
	h.Serve = func(ctx context.Context, send func(any) error, in <-chan Line) {
		if send(Poses{T: "p", Room: "test-space", S: [][8]float64{{12.875, 0.12345678, 1, 2, 1, 0, 0, 0}}}) != nil {
			return
		}
		msg := <-in
		received <- msg.T == "layout" && bytes.Contains(msg.Data, []byte("9.87654321"))
	}
	done := make(chan struct{})
	go func() { defer close(done); h.serve(t.Context(), newLines(b)) }()
	l := newLines(a)
	if _, err := c.shake(l, ""); err != nil {
		t.Fatal(err)
	}
	typ, raw, err := l.next(quiet)
	if err != nil || typ != "p" || !bytes.Contains(raw, []byte("0.12345678")) {
		t.Fatal("no pose", err)
	}
	if err := l.send(Layout{T: "layout", Stations: []Placed{{ID: "station-test", P: [3]float64{9.87654321, 0, 0}}}}); err != nil {
		t.Fatal(err)
	}
	select {
	case ok := <-received:
		if !ok {
			t.Fatal("no layout")
		}
	case <-time.After(quiet):
		t.Fatal("missing layout")
	}
	<-done
	key := known.Headsets()[0].Key
	if asked != 1 || savedKey(key) == nil || key != h.Keys["pc"] {
		t.Fatal("pairing was not renewed on both sides")
	}
	for _, wire := range [][]byte{a.wire.Bytes(), b.wire.Bytes()} {
		for _, secret := range [][]byte{savedKey(key), []byte(key[len(savedPrefix):]), []byte(old), []byte("test-space"), []byte("station-test"), []byte("0.12345678"), []byte("9.87654321"), []byte(`"proof"`)} {
			if bytes.Contains(wire, secret) {
				t.Fatal("private data in the recording")
			}
		}
	}
}

func TestSeparateExchangesDoNotShareAComparison(t *testing.T) {
	// The two halves of a split connection have different transcripts.
	makeSide := func(x, y byte) *session {
		priv := func(n byte) *ecdh.PrivateKey {
			b := make([]byte, 32)
			b[31] = n
			k, err := ecdh.P256().NewPrivateKey(b)
			if err != nil {
				t.Fatal(err)
			}
			return k
		}
		pc, hs := priv(x), priv(y)
		a, b := hex.EncodeToString(pc.PublicKey().Bytes()), hex.EncodeToString(hs.PublicKey().Bytes())
		s, err := exchange(pc, b, []byte(a), []byte(b))
		if err != nil {
			t.Fatal(err)
		}
		return s
	}
	one, two := makeSide(1, 2), makeSide(3, 4)
	a, b := bytes.Repeat([]byte{1}, 32), bytes.Repeat([]byte{2}, 32)
	if one.code(a, b) == two.code(a, b) || one.proof(one.pair, "pc") == two.proof(one.pair, "pc") {
		t.Fatal("independent test sessions shared a comparison or a proof")
	}
}

func TestNothingIsSavedOrSentBeforeTheUserAllowsIt(t *testing.T) {
	for _, why := range []string{ByUser, Hidden} {
		b := &book{}
		c := &Client{ID: "pc", Book: b, Tell: func(any) {}}
		h := Host{Hello: Hello{ID: "head"}, Keys: map[string]string{}, Allow: func(string) string { return why }}
		pc, hs := net.Pipe()
		done := make(chan struct{})
		go func() { defer close(done); defer hs.Close(); h.serve(t.Context(), newLines(hs)) }()
		_, err := c.shake(newLines(pc), "")
		pc.Close()
		<-done
		if err != (Refused{why}) || len(h.Keys) != 0 || len(b.Headsets()) != 0 {
			t.Fatal("kept a pairing that nobody allowed", err)
		}
		if p, _ := c.Prompt(); p != nil {
			t.Fatal("the code stays on the page")
		}
	}
}

// Each end names the app that is older, and both name the same one. TestChainHost asks the real headset.
func TestTheOlderAppIsNamed(t *testing.T) {
	for v, x := range map[int]struct {
		old Old
		why string
	}{2: {OldHeadset, "please update the headset app"}, 4: {OldPC, "please update the PC app"}} {
		pc, hs := net.Pipe()
		defer pc.Close()
		defer hs.Close()
		c := Client{ID: "pc", Book: &book{}}
		done := make(chan error, 1)
		go func() { _, err := c.shake(newLines(pc), ""); pc.Close(); done <- err }()
		l := newLines(hs)
		var hello Hello
		if _, err := l.greeting(&hello); err != nil || hello.V != 3 {
			t.Fatal("unreadable update greeting", err)
		}
		if _, err := l.greet(Hello{T: "hello", V: v, ID: "other"}); err != nil {
			t.Fatal(err)
		}
		if _, err := l.r.ReadByte(); err != io.EOF {
			t.Fatal("sent data to a headset with another version", err)
		}
		if _, old := c.Prompt(); old != x.old {
			t.Errorf("version %d: the page names %q", v, old)
		}
		if err := <-done; err != versionError(v) || !strings.Contains(err.Error(), x.why) {
			t.Errorf("version %d: %v", v, err)
		}
	}
}

// Set CHAIN_CLASSPATH to the absolute tools/chain/build/headset/* after the headset task.
// This test owns port 47290. It never starts discovery on the PC.
func TestChainHost(t *testing.T) {
	cp := os.Getenv("CHAIN_CLASSPATH")
	if cp == "" {
		t.Skip("requires the JVM fixture")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	jvm := exec.CommandContext(ctx, "java", "-Xmx512m", "-XX:ActiveProcessorCount=3", "-cp", cp, "io.github.haor.overlap.HeadsetKt", "normal")
	jvm.Env = append(os.Environ(), "COMPUTERNAME=chain-test", "CHAIN_ZERO="+strconv.FormatInt(time.Now().Unix(), 10))
	jvm.Stderr = os.Stderr
	input, err := jvm.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	output, err := jvm.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err = jvm.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		io.WriteString(input, "stop\n")
		input.Close()
		if err := jvm.Wait(); err != nil {
			t.Error(err)
		}
	}()
	scan := bufio.NewScanner(output)
	if !scan.Scan() || scan.Text() != "ready" {
		t.Fatal("JVM not ready")
	}
	address := "127.0.0.1:47290"
	// The JVM prints ready just after starting its listener thread, before bind can finish.
	dial := func() net.Conn {
		for until := time.Now().Add(2 * time.Second); ; time.Sleep(20 * time.Millisecond) {
			c, err := net.DialTimeout("tcp4", address, time.Second)
			if err == nil {
				return c
			}
			if time.Now().After(until) {
				t.Fatal(err)
			}
		}
	}
	// A PC with another version can read which app is too old, and gets no key or prompt. The headset tells its user the same.
	for v, app := range map[int]Old{Version - 1: OldPC, Version + 1: OldHeadset} {
		other := dial()
		defer other.Close()
		other.SetDeadline(time.Now().Add(handshake))
		if _, err = fmt.Fprintf(other, `{"t":"hello","v":%d,"id":"other","name":"chain-test"}`+"\n", v); err != nil {
			t.Fatal(err)
		}
		reply, err := io.ReadAll(io.LimitReader(other, maxHello))
		if err != nil || !bytes.Contains(reply, []byte("Please update the "+string(app)+" app")) || bytes.Count(reply, []byte{'\n'}) != 1 {
			t.Fatalf("version %d: the headset answers %q, %v", v, reply, err)
		}
		if !scan.Scan() || scan.Text() != "old "+string(app) {
			t.Fatalf("version %d: the headset tells its user %q", v, scan.Text())
		}
	}
	known := &book{}
	asks := 0
	for range 2 {
		out := make(chan any, 128)
		c := &Client{ID: "test", App: "0.12.0", Name: "chain-test", Address: address, Book: known}
		c.Tell = func(v any) {
			out <- v
			if p, _ := c.Prompt(); p != nil {
				asks++
			}
			if a, ok := v.(Asking); ok {
				for scan.Scan() && !strings.HasPrefix(scan.Text(), "code ") {
				}
				if scan.Text() != "code "+a.Code {
					t.Error("the headset asks with another code")
				}
				io.WriteString(input, "allow\n")
			}
		}
		one, stop := context.WithCancel(ctx)
		done := make(chan struct{})
		go func() { defer close(done); c.Run(one) }()
		if h := wait[Connected](t, out); h.Model != "JVM" {
			t.Fatal("wrong peer")
		}
		other := &Client{ID: "second", Book: &book{}, Tell: func(v any) { t.Errorf("unexpected event %T on second PC", v) }}
		if result, _ := other.serve(ctx, address); result != replied || !other.HeadsetBusy() {
			t.Fatal("the second PC missed the active link")
		}
		c.Send(Layout{T: "layout", From: "steamvr", Stations: []Placed{}})
		if p := wait[Heads](t, out); p.Room == "" || len(p.Poses) == 0 || p.Local == nil {
			t.Fatal("no dated poses")
		}
		stop()
		<-done
		sawLayout := false
		for scan.Scan() && scan.Text() != "closed" {
			if scan.Text() == "layout 0" {
				sawLayout = true
			}
		}
		if !sawLayout || scan.Text() != "closed" {
			t.Fatal("missing JVM layout or disconnect")
		}
	}
	if asks != 1 || len(known.Headsets()) != 1 {
		t.Fatal("pairing did not persist")
	}
}
