package link

import (
	"bytes"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"io"
	"net"
	"strings"
	"testing"
	"time"
)

func TestOnlyCompleteLinesReachTheClient(t *testing.T) {
	for _, s := range []string{`{"t":"s"}`, `{"t":"s"`, strings.Repeat("x", longest+1) + "\n"} {
		read, write := net.Pipe()
		go func() { io.WriteString(write, s); write.Close() }()
		_, err := newLines(read).greeting(&Hello{})
		read.Close()
		if err == nil {
			t.Fatalf("accepted incomplete or oversized line of %d bytes", len(s))
		}
	}
}

func TestBrokenPosesCannotChangeWorldOrConfirmStations(t *testing.T) {
	var got []any
	c := Client{Tell: func(v any) { got = append(got, v) }}
	for range 5 {
		c.at.add(1, 1, 1)
	}
	for _, p := range []string{
		`{"s":[[1,1,1,1,1,0,0,0]]}`,
		`{"room":"other","s":[[1,1,1,1,1]]}`,
		`{"room":"other","s":[[1,1,1,1,0,0,0,0]]}`,
		`{"room":"other","s":[[1,1e200,0,0,1,0,0,0]]}`,
		`{"room":"other","s":[[1,1,1,1,1,0,0,0],[2,6000,8000,0,1,0,0,0]]}`,
	} {
		c.take("p", []byte(p))
	}
	if len(got) != 0 {
		t.Fatal("bad pose changed the world")
	}
	for _, a := range []string{
		`{"stations":[{"id":"one","q":[1,0,0,0]}]}`,
		`{"room":"other","stations":[{"id":"one","q":[1e280,0,0,0]}]}`,
	} {
		c.take("a", []byte(a))
		if len(got[len(got)-1].(Answer).Stations) != 0 {
			t.Fatal("bad answer was accepted")
		}
	}
}

func TestExcludedStationCannotVoteInAnotherOrder(t *testing.T) {
	var got Answer
	c := Client{Tell: func(v any) { got = v.(Answer) }}
	const primary = `{"room":"here","misplaced":"other","stations":[{"id":"one","q":[1,0,0,0]},{"id":"two","q":[1,0,0,0]}]`
	c.take("a", []byte(primary+`}`))
	if got.Misplaced != "other" || len(got.Stations) != 2 {
		t.Fatal("lost the surveyed subset")
	}
	c.take("a", []byte(primary+`,"others":[[{"id":"other","q":[1,0,0,0]}]]}`))
	if len(got.Stations) != 0 {
		t.Fatal("accepted an order that used the excluded station")
	}
}

func TestSlowReaderCannotBlockTrackingOrLoseALayout(t *testing.T) {
	r, w := net.Pipe()
	defer r.Close()
	defer w.Close()
	l := newLines(w)
	l.out = make(chan any, 1)
	c := Client{now: l}
	done := make(chan struct{})
	go func() {
		c.Send(PCState{T: "s"})
		c.Send(Layout{T: "layout"})
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(500 * time.Millisecond):
		t.Fatal("tracking waited for a slow reader")
	}
	if _, err := r.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("expected reconnect, got %v", err)
	}
}

func TestHeadsetClockJumpsOnAnOpenSocket(t *testing.T) {
	var w clockwork
	for i := range 20 {
		n := float64(i)
		w.add(n, n+20, n+0.001)
	}
	for i := range 5 {
		n := float64(20 + i)
		w.add(n, n+400, n+0.003)
		if off, ok := w.offset(); ok != (i == 4) || ok && (off < -400 || off > -399.99) {
			t.Fatalf("sample %d: offset %v ready %v", i, off, ok)
		}
	}
}

func TestLaterAdaptersGetATurn(t *testing.T) {
	var c Client
	var all []*net.UDPAddr
	for i := range 5 {
		all = append(all, around(&net.IPNet{IP: net.IPv4(10, 0, byte(i), 30), Mask: net.CIDRMask(24, 32)})...)
	}
	seen := map[string]bool{}
	for range 2 {
		batch := c.batch(all)
		if len(batch) > 1000 {
			t.Fatal("wide search exceeds its budget")
		}
		for _, a := range batch {
			seen[a.String()] = true
		}
	}
	if len(seen) != 5*253 || len(c.batch(nil)) != 0 {
		t.Fatalf("reached %d addresses", len(seen))
	}
}

func TestFrameIsBoundToItsBatchEvenBeforeClockSync(t *testing.T) {
	var got []Heads
	c := Client{Tell: func(v any) { got = append(got, v.(Heads)) }}
	c.take("p", []byte(`{"room":"a","since":1,"local":[1,0,0,1,0,0,0],"s":[[1,2,0,0,1,0,0,0]]}`))
	for range 5 {
		c.at.add(11, 1, 11)
	}
	for _, p := range []string{
		`{"room":"a","since":1,"s":[[2,2,0,0,1,0,0,0]]}`,
		`{"room":"a","since":3,"recheck":true,"local":[2,0,0,1,0,0,0],"s":[[3,2,0,0,1,0,0,0]]}`,
		`{"room":"a","since":4,"s":[[4,2,0,0,1,0,0,0]]}`,
		`{"room":"a","since":5,"local":[0,0,0,0,0,0,0],"s":[[5,2,0,0,1,0,0,0]]}`,
		`{"room":"a","since":7,"local":[0,0,0,1,0,0,0],"s":[[6,2,0,0,1,0,0,0]]}`,
		`{"room":"a","s":[[7,2,0,0,1,0,0,0]]}`,
	} {
		c.take("p", []byte(p))
	}
	if len(got) != 6 {
		t.Fatal("lost a world pose or accepted an undated pose")
	}
	for i, h := range got {
		if h.Poses[0].T != float64(i+12) || h.Poses[0].P[0] != 2 || h.Recheck != (i == 1) ||
			(i < 2) != (h.Local != nil) || h.Local != nil && h.Local.P[0] != float64(i+1) {
			t.Fatalf("batch %d: %+v", i, h)
		}
	}
}

// Four samples per batch at about 90 Hz. Include JSON, framing and the receiving type check.
func BenchmarkPoseBatch(b *testing.B) {
	p := Poses{T: "p", Room: "0123456789abcdef-2"}
	for i := range 4 {
		p.S = append(p.S, [8]float64{42.125 + float64(i)/90, 0.123456, 1.725, -0.379021, 0.9659258, 0, 0.258819, 0})
	}
	raw, err := json.Marshal(p)
	if err != nil {
		b.Fatal(err)
	}
	r, w := net.Pipe()
	defer r.Close()
	defer w.Close()
	tx, rx := newLines(w), newLines(r)
	a, hs := sessions(b)
	tx.tx, rx.rx = &hs.headset, &a.headset
	b.ResetTimer()
	done := make(chan error, 1)
	go func() {
		for range b.N {
			if err := tx.send(p); err != nil {
				done <- err
				w.Close()
				return
			}
		}
		done <- nil
	}()
	for range b.N {
		t, msg, err := rx.next(quiet)
		if err != nil || t != "p" || !bytes.Equal(msg, raw) {
			b.Fatal(t, err)
		}
	}
	if err := <-done; err != nil {
		b.Fatal(err)
	}
	b.ReportMetric(float64(len(raw)+headerSize+tagSize), "wire-B/op")
}

func sessions(t testing.TB) (*session, *session) {
	t.Helper()
	pc, err := ecdh.P256().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	hs, err := ecdh.P256().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	a, b := hex.EncodeToString(pc.PublicKey().Bytes()), hex.EncodeToString(hs.PublicKey().Bytes())
	first, err := exchange(pc, b, []byte(a), []byte(b))
	if err != nil {
		t.Fatal(err)
	}
	second, err := exchange(hs, a, []byte(a), []byte(b))
	if err != nil {
		t.Fatal(err)
	}
	return first, second
}

func TestRecordIntegrity(t *testing.T) {
	a, b := sessions(t)
	pose := []byte(`{"t":"p","room":"room-test","s":[[1.25,0.123456,1.725,-0.379021,1,0,0,0]]}`)
	frame, err := a.headset.seal(pose)
	if err != nil {
		t.Fatal(err)
	}
	next, err := a.headset.seal(pose)
	if err != nil {
		t.Fatal(err)
	}
	reject := func(d traffic, p []byte) {
		t.Helper()
		if _, err := d.read(bytes.NewReader(p)); err == nil {
			t.Fatal("accepted a damaged or out-of-order record")
		}
	}
	reject(b.pc, frame)
	reject(b.headset, next)
	for i := range frame {
		changed := bytes.Clone(frame)
		changed[i] ^= 1
		reject(b.headset, changed)
		reject(b.headset, append(bytes.Clone(frame[:i]), frame[i+1:]...))
		// A duplicate at the end leaves the first record intact but breaks the next one.
		dup := append(bytes.Clone(frame[:i+1]), frame[i:]...)
		r := bytes.NewReader(append(dup, next...))
		d := b.headset
		if _, err := d.read(r); err == nil {
			if _, err := d.read(r); err == nil {
				t.Fatalf("accepted duplicate at %d", i)
			}
		}
		if i+1 < len(frame) && frame[i] != frame[i+1] {
			swapped := bytes.Clone(frame)
			swapped[i], swapped[i+1] = swapped[i+1], swapped[i]
			reject(b.headset, swapped)
		}
	}
	got, err := b.headset.read(bytes.NewReader(frame))
	if err != nil || !bytes.Equal(got, pose) {
		t.Fatal("lost valid frame", err)
	}
	reject(b.headset, frame)
	if _, err := b.headset.read(bytes.NewReader(next)); err != nil {
		t.Fatal(err)
	}
	a.headset.seq = 1 << 32
	if _, err := a.headset.seal(pose); err == nil {
		t.Fatal("sequence wrapped")
	}
}

func TestSessionBindsExactGreetings(t *testing.T) {
	pc, _ := ecdh.P256().GenerateKey(rand.Reader)
	hs, _ := ecdh.P256().GenerateKey(rand.Reader)
	a, b := hex.EncodeToString(pc.PublicKey().Bytes()), hex.EncodeToString(hs.PublicKey().Bytes())
	x, _ := json.Marshal(Hello{T: "hello", V: Version, ID: "pc", Name: "workstation", Public: a})
	y, _ := json.Marshal(Hello{T: "hello", V: Version, ID: "head", Known: true, Public: b})
	first, err := exchange(pc, b, x, y)
	if err != nil {
		t.Fatal(err)
	}
	raw, err := first.pc.seal([]byte(`{"t":"proof"}`))
	if err != nil {
		t.Fatal(err)
	}
	both := append(bytes.Clone(x), y...)
	for i := range both {
		v := bytes.Clone(both)
		v[i] ^= 1
		second, err := exchange(hs, a, v[:len(x)], v[len(x):])
		if err != nil {
			t.Fatal(err)
		}
		if _, err = second.pc.read(bytes.NewReader(raw)); err == nil {
			t.Fatalf("accepted changed greeting at %d", i)
		}
	}
	if _, err := exchange(pc, strings.Repeat("0", 130), nil, nil); err == nil {
		t.Fatal("accepted invalid peer key")
	}
}
