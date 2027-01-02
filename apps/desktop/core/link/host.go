package link

import (
	"context"
	"crypto/ecdh"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net"
	"strconv"
)

// Host is the headset's side of the link. The real one is in the headset app; this one is for tests and for the
// simulation.
type Host struct {
	Hello Hello // ID, Name, Model, App
	// Keys by the id of the PC.
	Keys map[string]string
	// Allow asks the user for permission: "" for yes, or the reason.
	Allow func(pc string) string
	// Clock is the time of the headset.
	Clock func() float64
	// Serve runs with an open link; in has the lines from the PC, without the clock.
	Serve func(ctx context.Context, send func(any) error, in <-chan Line)

	tcp net.Listener
	udp *net.UDPConn
}

// Line from the other side.
type Line struct {
	T    string
	Data []byte
}

// Listen opens both ports; 0 takes any free port.
func (h *Host) Listen(address string) error {
	t, err := net.Listen("tcp4", address)
	if err != nil {
		return err
	}
	at := t.Addr().(*net.TCPAddr)
	u, err := net.ListenUDP("udp4", &net.UDPAddr{IP: at.IP, Port: at.Port})
	if err != nil {
		t.Close()
		return err
	}
	h.tcp, h.udp = t, u
	return nil
}

// Address of the TCP port.
func (h *Host) Address() string { return h.tcp.Addr().String() }

// Run answers searches and serves one PC at a time, until the context ends.
func (h *Host) Run(ctx context.Context) {
	stop := context.AfterFunc(ctx, func() { h.tcp.Close(); h.udp.Close() })
	defer stop()
	go h.answer()
	for {
		c, err := h.tcp.Accept()
		if err != nil {
			return
		}
		h.serve(ctx, newLines(c))
		c.Close()
	}
}

func (h *Host) answer() {
	_, p, _ := net.SplitHostPort(h.Address())
	port, _ := strconv.Atoi(p)
	b, _ := json.Marshal(Who{Proto: discovery, ID: h.Hello.ID, Name: h.Hello.Name, Port: port})
	buf := make([]byte, 2048)
	for {
		n, from, err := h.udp.ReadFromUDP(buf)
		if err != nil {
			return
		}
		var w Who
		if json.Unmarshal(buf[:n], &w) == nil && w.Proto == discovery && w.Ask == "who" {
			h.udp.WriteToUDP(b, from)
		}
	}
}

func (h *Host) serve(ctx context.Context, l *lines) {
	stop := context.AfterFunc(ctx, func() { l.c.Close() })
	defer stop()
	var pc Hello
	raw, err := l.greeting(&pc)
	if err != nil {
		return
	}
	private, err := ecdh.P256().GenerateKey(rand.Reader)
	if err != nil {
		return
	}
	key := savedKey(h.Keys[pc.ID])
	own := h.Hello
	own.T, own.V, own.Known = "hello", Version, key != nil
	own.Public = hex.EncodeToString(private.PublicKey().Bytes())
	hs, err := l.greet(own)
	if err != nil || pc.V != Version {
		return
	}
	s, err := exchange(private, pc.Public, raw, hs)
	if err != nil {
		return
	}
	l.tx, l.rx = &s.headset, &s.pc
	m, err := l.want(handshake, "pair", "proof")
	if err != nil {
		return
	}
	if m.T == "pair" {
		challenge := make([]byte, 32)
		rand.Read(challenge)
		if len(m.Value) != 32 || l.send(step{T: "challenge", Value: challenge}) != nil {
			return
		}
		open, err := l.want(handshake, "open")
		digest := sha256.Sum256(open.Value)
		if err != nil || len(open.Value) != 32 || !hmac.Equal(digest[:], m.Value) {
			return
		}
		if l.send(step{T: "show"}) != nil {
			return
		}
		if why := h.Allow(pc.Name); why != "" {
			l.send(step{T: "no", Why: why})
			return
		}
		if l.send(step{T: "yes"}) != nil {
			return
		}
		key = s.pair
		m, err = l.want(handshake, "proof")
		if err != nil {
			return
		}
	}
	if key == nil || !hmac.Equal([]byte(m.Mac), []byte(s.proof(key, "pc"))) {
		return
	}
	h.Keys[pc.ID] = savedPrefix + hex.EncodeToString(key)
	if l.send(step{T: "ready", Mac: s.proof(key, "headset")}) != nil {
		return
	}
	ctx, end := context.WithCancel(ctx)
	defer end()
	stop = context.AfterFunc(ctx, func() { l.c.Close() })
	defer stop()
	in := make(chan Line, 64)
	go func() { h.Serve(ctx, l.send, in); end() }()
	defer close(in)
	for {
		t, b, err := l.next(quiet)
		if err != nil {
			return
		}
		if t == "clock" {
			var m Clock
			if json.Unmarshal(b, &m) == nil {
				m.T, m.HS = "c", h.Clock()
				if l.send(m) != nil {
					return
				}
			}
			continue
		}
		select {
		case in <- Line{t, b}:
		default: // nobody listens
		}
	}
}
