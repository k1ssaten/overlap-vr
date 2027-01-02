package vr

import (
	"math"
	"testing"
	"unsafe"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

func TestNeverApplyAnInvalidSavedCommand(t *testing.T) {
	c := &cShared{Magic: magic, Version: version, Size: uint32(sharedSize), Session: 3, Beat: 10, MoveSeq: 2, MoveOn: 1, MoveQ: geo.One}
	s := shared{m: c, session: 3, now: func() float64 { return 10 }}
	if _, ok := s.Moved(); !ok {
		t.Fatal("valid control rejected")
	}
	for _, bad := range []geo.Move{
		{Q: geo.Q{.5}}, {Q: geo.Q{math.NaN()}}, {Q: geo.One, P: geo.V3{math.Inf(1)}},
	} {
		c.MoveQ, c.MoveP = bad.Q, bad.P
		if _, ok := s.Moved(); ok {
			t.Fatalf("adopted invalid placement: %v", bad)
		}
	}
}

func TestPollDiscardsTheWholeFrameAcrossRestart(t *testing.T) {
	for _, atEnd := range []bool{false, true} {
		c := &cShared{Magic: magic, Version: version, Size: uint32(sharedSize), Session: 3, Beat: 10, Heads: 1}
		now := 10.0
		s, err := openShared(unsafe.Pointer(c), func() float64 { return now }, func() {}, nil)
		if err != nil {
			t.Fatal(err)
		}
		c.Device[0] = cDevice{Kind: int32(Head), Valid: 1, Pose: cPose{T: 10, Q: geo.One}}
		if atEnd {
			// Let the heartbeat expire between the first and last reads.
			c.Heads++
			s.now = func() float64 { t := now; now += 5; return t }
		} else {
			// The producer has reset the ring before publishing the new session.
			c.Heads = 0
		}
		f, err := s.Poll()
		if err != ErrEnded || len(f.Devices)+len(f.Heads) != 0 || f.Session != 0 {
			t.Fatalf("atEnd=%v: exposed a partial frame: %+v, %v", atEnd, f, err)
		}
	}
}
