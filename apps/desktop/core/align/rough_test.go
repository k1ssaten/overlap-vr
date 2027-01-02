package align

import (
	"math"
	"path/filepath"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	storage "github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
)

// slip turns an answer about the head, as one station seen for a moment does.
func slip(m link.Answer, degrees, sd float64, revision uint64) link.Answer {
	q := geo.Yaw(geo.Rad(degrees))
	m.Stations = append([]link.Placed(nil), m.Stations...)
	for i := range m.Stations {
		p := &m.Stations[i]
		p.P, p.Q = q.Rot(p.P), q.Mul(p.Q)
	}
	m.Revision, m.TrackingSD = revision, sd
	return m
}

// After a rest the headset has another world. One station gives the devices back at once, a second one makes it exact.
func TestARoughAnswerBringsTheDevicesBackIntoANewWorld(t *testing.T) {
	b := aligned(t, 3)
	b.room.Sleep()
	b.a.Hear(link.State{Awake: false})
	b.run(5, nil)
	b.room.Wake()
	b.a.Hear(link.State{Awake: true, Step: link.StepDone})
	b.run(5, nil)
	b.want(Slept, 1e9)
	away := b.room.Off()
	if away < .3 {
		t.Fatalf("the new world is only %.0f mm away", away*1000)
	}

	b.a.Hear(slip(b.room.Answer(*b.layout), 1.5, .08, 1))
	b.run(1, nil)
	b.want(Glance, 80)
	if v := b.a.View(); !v.Rough || v.Hold.On || b.pc.Say != string(Glance) {
		t.Fatalf("rough places are said to be exact: %+v", v)
	}
	near := b.room.Off()

	// In the same world a worse answer must not take a better one away.
	b.a.Hear(slip(b.room.Answer(*b.layout), 6, .11, 2))
	b.run(1, nil)
	if off := b.room.Off(); off > near+.01 {
		t.Fatalf("a worse answer moved the devices from %.0f to %.0f mm", near*1000, off*1000)
	}
	b.a.Hear(slip(b.room.Answer(*b.layout), .8, .06, 3))
	b.run(6, nil)
	b.want(Glance, near*1000)

	b.a.Hear(slip(b.room.Answer(*b.layout), 0, .01, 4))
	b.run(8, nil)
	b.want(Aligned, 6)
}

func TestCorrectionAfterADisputedReturn(t *testing.T) {
	for _, dispute := range []bool{false, true} {
		b := newBench(t, 3)
		b.connect()
		b.run(4, nil)
		m := b.room.Answer(*b.layout)
		first := split(m, 7.82, .005, .062, 1)
		b.a.Hear(first)
		b.run(1, nil)
		before := b.room.Off()
		if before < roughSD {
			t.Fatalf("expected a wrong initial placement, got %.0f mm", before*1000)
		}
		if dispute {
			// The headset changes its estimate of the command that is still in the driver.
			b.a.Hear(told(split(m, 7.82, .005, .410, 1)))
		}
		// The next state can precede its answer, even within one driver frame.
		next := split(m, 0, .005, .087, 2)
		b.a.Hear(told(next))
		b.a.Hear(next)
		b.run(1, nil)
		if off := b.room.Off(); dispute && off > .01 || !dispute && off < roughSD {
			t.Fatalf("disputed=%t: %.0f -> %.0f mm", dispute, before*1000, off*1000)
		}
	}
}

func TestARoughAnswerIsRefused(t *testing.T) {
	for name, c := range map[string]struct {
		wake bool
		sd   float64
	}{
		"in the world of the last good one": {false, .08},
		"when it says nothing":              {true, .2},
	} {
		t.Run(name, func(t *testing.T) {
			b := aligned(t, 3)
			if c.wake {
				b.room.Sleep()
				b.a.Hear(link.State{Awake: false})
				b.run(2, nil)
				b.room.Wake()
				b.a.Hear(link.State{Awake: true, Step: link.StepDone})
				b.run(5, nil)
			}
			before := b.room.Off()
			b.a.Hear(slip(b.room.Answer(*b.layout), 3, c.sd, 1))
			b.run(2, nil)
			if off := b.room.Off(); math.Abs(off-before) > .02+before/10 { // the hands move on
				t.Fatalf("the devices went from %.0f to %.0f mm", before*1000, off*1000)
			}
			b.want(Relook, 1e9)
		})
	}
}

// The app on the PC starts again while the headset rests. The driver still has the places of the old world.
func TestARoughAnswerReplacesTheMoveOfAnEarlierRun(t *testing.T) {
	b := aligned(t, 6)
	b.room.Sleep()
	b.run(1, nil)
	b.start()
	b.run(2, nil)
	b.room.Wake()
	b.connect()
	b.run(5, nil)
	b.a.Hear(slip(b.room.Answer(*b.layout), 1.5, .08, 1))
	b.run(2, nil)
	b.want(Glance, 80)
}

// The remembered room can give a rough placement with two entries in the
// driver list. Restarting the PC app cannot promote it to a confirmed one.
func TestRoughPlacementAcrossRestart(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	b := newBench(t, 3)
	b.a.Store = storage.Open(path)
	b.connect()
	b.run(6, nil)
	b.a.Hear(slip(b.room.Answer(*b.layout), 4, .10, 1))
	b.run(1, nil)
	b.want(Glance, 100)
	before, _ := b.a.runtime.Moved()
	restart := func() {
		b.start()
		b.a.Store = storage.Open(path)
		b.frozen(2, nil)
	}
	restart()
	if v := b.a.View(); v.Say == Holding || v.Hold.On || !v.Rough {
		t.Errorf("unconfirmed placement inherited at %.1f mm: %s, hold %t", b.room.Off()*1000, v.Say, v.Hold.On)
	}
	if after, on := b.a.runtime.Moved(); !on || before != after {
		t.Fatal("lost the rough placement during takeover")
	}
	b.connect()
	b.run(1, nil)
	b.look()
	b.run(7, nil)
	b.want(Aligned, 6)
	restart()
	b.want(Holding, 6)
}

func TestSharedSurveyCannotHideAnUncertainPlacement(t *testing.T) {
	b := newBench(t, 41)
	b.connect()
	b.run(4, nil)
	// A two-station fit and the survey share the baseline. Their combined
	// error is their maximum, so subtraction would understate this placement.
	m := b.room.Answer(*b.layout)
	m.Revision, m.SurveySD, m.TrackingSD, m.PlacementSD = 1, .0495, .054, new(.054)
	b.a.Hear(m)
	b.run(.2, nil)
	b.want(Glance, 6)
	b.a.Hear(link.State{Revision: 1, Awake: true, SD: .0495, PlacementSD: new(.012)})
	b.run(.2, nil)
	b.want(Aligned, 6)

	// The total still bounds a command in a new world.
	b.room.Sleep()
	b.a.Hear(link.State{Revision: 1})
	b.run(1.2, nil)
	b.room.Wake()
	b.a.Hear(link.State{Awake: true, Revision: 1})
	b.run(4, nil)
	before, _ := b.a.runtime.Moved()
	m = b.room.Answer(*b.layout)
	m.Revision, m.SurveySD, m.TrackingSD, m.PlacementSD = 2, .11, math.Hypot(.11, .055), new(.055)
	b.a.Hear(m)
	b.run(.2, nil)
	if after, _ := b.a.runtime.Moved(); after != before || b.a.View().Hold.On || b.a.Say() == Aligned {
		t.Fatal("used a placement with excessive total error")
	}
}

func TestAnotherStationAfterAClearLook(t *testing.T) {
	b := aligned(t, 3)
	m := split(b.room.Answer(*b.layout), 0, .017, 0, 1)
	b.a.Hear(m)
	b.a.Hear(told(m))
	b.run(2, nil)
	b.want(Aligned, 6)
	check := func(age, placement float64, want Say) {
		state := told(m)
		state.SD, state.PlacementSD, state.Checked = math.Hypot(m.SurveySD, placement), &placement, &age
		b.a.Hear(state)
		b.run(1.1, nil)
		b.want(want, 6)
	}
	check(300, .058, Relook)
	check(0, .058, Glance)
	check(15, .057, Glance)
	// The headset tells which one the looks have missed.
	state := told(m)
	state.Unseen = []string{m.Stations[1].ID, "gone"}
	b.a.Hear(state)
	for _, x := range b.a.View().Things {
		if x.Wanted != (x.ID == m.Stations[1].ID) {
			t.Errorf("%s %s is wanted: %t", x.Kind, x.ID, x.Wanted)
		}
	}
	check(0, .012, Aligned)
}
