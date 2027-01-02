package vr

import (
	"testing"
	"unsafe"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

func TestStalledMapping(t *testing.T) {
	now := 100.
	c := &cShared{Magic: magic, Version: version, Size: uint32(sharedSize), PID: 42, Session: 7, Beat: now, State: tapped}
	checks, releases := 0, 0
	running := true
	watch := func(pid uint32) (func() bool, func()) {
		if pid != uint32(c.PID) {
			t.Fatalf("watching PID %d", pid)
		}
		return func() bool { checks++; return running }, func() { releases++ }
	}
	open := func() *shared {
		s, err := openShared(unsafe.Pointer(c), func() float64 { return now }, func() {}, watch)
		if err != nil {
			t.Fatal(err)
		}
		return s
	}
	s := open()
	defer s.Close()
	want := geo.Move{Q: geo.One, P: geo.V3{.3}}
	if err := s.Move(want, true); err != nil {
		t.Fatal(err)
	}
	now += silent - .01
	if f, err := s.Poll(); err != nil || f.Stalled || checks != 0 {
		t.Fatal("queried the process during ordinary polling")
	}
	c.Head[0], c.Heads = cPose{T: now, Q: geo.One}, 1
	now = c.Beat + silent
	before := *c
	for _, reader := range []*shared{s, open()} {
		f, err := reader.Poll()
		if err != nil || !f.Stalled || f.Session != c.Session || f.Beat != c.Beat || len(f.Heads)+len(f.Devices) != 0 {
			t.Fatalf("expected only the stalled session: %+v %v", f, err)
		}
		if err := reader.Move(geo.Still, false); err != ErrStalled || *c != before {
			t.Fatalf("write during a stall: %v", err)
		}
		if got, on := reader.Moved(); !on || got != want {
			t.Fatal("lost the applied command")
		}
		if reader != s {
			reader.Close()
		}
	}
	if releases != 1 {
		t.Fatal("reader leaked its process handle")
	}
	now += 57
	c.Beat = now
	c.Head[1], c.Heads = cPose{T: now, Q: geo.One}, 2
	if f, err := s.Poll(); err != nil || f.Stalled || len(f.Heads) != 1 || f.Heads[0].T != now {
		t.Fatal("missed a fresh pose or replayed a queued pose")
	}
	now += silent
	if f, err := s.Poll(); err != nil || !f.Stalled {
		t.Fatal("missed the second stall")
	}
	running = false
	if _, err := s.Poll(); err != ErrEnded {
		t.Fatal("did not detect a killed server during a stall")
	}
}

func TestEndDuringStall(t *testing.T) {
	for _, tc := range []struct {
		name string
		end  func(*cShared)
		want error
	}{
		{"unload", func(c *cShared) { c.Beat = 0 }, ErrEnded},
		{"new session", func(c *cShared) { c.Session++; c.Beat = 104 }, ErrEnded},
		{"new server", func(c *cShared) { c.PID++ }, ErrEnded},
		{"new version", func(c *cShared) { c.Version++ }, ErrVersion},
		{"reset ring", func(c *cShared) { c.Heads = 0 }, ErrEnded},
	} {
		t.Run(tc.name, func(t *testing.T) {
			c := &cShared{Magic: magic, Version: version, Size: uint32(sharedSize), PID: 42, Session: 7, Beat: 100, Heads: 2}
			s := shared{m: c, session: c.Session, pid: c.PID, now: func() float64 { return 104 }, running: func() bool { return true }}
			if f, err := s.Poll(); !f.Stalled || err != nil {
				t.Fatal("expected a stall first")
			}
			tc.end(c)
			if _, err := s.Poll(); err != tc.want {
				t.Fatalf("got %v, want %v", err, tc.want)
			}
		})
	}
}
