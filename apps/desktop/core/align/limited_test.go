package align

import (
	"math"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

func split(m link.Answer, degrees, survey, placement float64, revision uint64) link.Answer {
	m = slip(m, degrees, math.Hypot(survey, placement), revision)
	m.SurveySD, m.PlacementSD = survey, &placement
	return m
}

func told(m link.Answer) link.State {
	return link.State{Awake: true, Known: true, Room: m.Room, Revision: m.Revision, SD: m.TrackingSD, PlacementSD: m.PlacementSD, Locked: 2}
}

func TestLateLimitedSurveyCanBeImproved(t *testing.T) {
	b := newBench(t, 3)
	b.connect()
	b.run(4, nil)
	limited := split(b.room.Answer(*b.layout), 0, .055, 0, 1)
	b.a.Hear(limited)
	b.a.Hear(told(limited))
	b.run(8, nil)
	if v := b.a.View(); v.Say != Remeasure || !v.Rough || !b.a.mover.on {
		t.Fatal("a limited survey must place the devices and show low accuracy")
	}
	better := split(b.room.Answer(*b.layout), 0, .015, 0, 2)
	b.a.Hear(better)
	b.a.Hear(told(better))
	b.run(8, nil)
	b.want(Aligned, 6)
}

// The headset keeps an exact survey itself. An older one can still send the worse survey of the same world.
func TestAWorseMeasurementKeepsTheGoodOne(t *testing.T) {
	b := newBench(t, 3)
	b.connect()
	b.run(4, nil)
	good := split(b.room.Answer(*b.layout), 0, .012, 0, 1)
	b.a.Hear(good)
	b.a.Hear(told(good))
	b.run(8, nil)
	b.want(Aligned, 6)
	before := b.room.Off()
	bad := split(b.room.Answer(*b.layout), 8, .11, 0, 2)
	b.a.Hear(bad)
	b.a.Hear(told(bad))
	b.run(8, nil)
	if off := b.room.Off(); off > before+.02 {
		t.Errorf("%s: a measurement of 110 mm moved the devices from %.0f to %.0f mm", b.a.Say(), before*1000, off*1000)
	}
}

// Survey and one station together can exceed what the PC accepts. The devices then still stand in the old world.
func TestNoDevicesOfTheOldWorldAreCalledUsable(t *testing.T) {
	for _, survey := range []float64{.10, .106, .108, .115} {
		b := newBench(t, 41)
		b.connect()
		b.run(4, nil)
		first := split(b.room.Answer(*b.layout), 0, survey, 0, 1)
		b.a.Hear(first)
		b.a.Hear(told(first))
		b.run(6, nil)
		b.room.Sleep()
		b.a.Hear(link.State{Revision: 1})
		b.run(1.2, nil)
		b.room.Wake()
		b.a.Hear(link.State{Awake: true, Known: true, Revision: 1})
		b.run(4, nil)
		m := split(b.room.Answer(*b.layout), 0, survey, .055, 2)
		b.a.Hear(m)
		b.a.Hear(told(m))
		b.run(6, nil)
		t.Logf("survey %.0f: %s, %.0f mm off", survey*1000, b.a.Say(), b.room.Off()*1000)
		if b.a.Say() == Remeasure && b.room.Off() > .2 {
			t.Errorf("survey %.0f mm: \"you can keep using the current positions\", but they are %.0f mm off", survey*1000, b.room.Off()*1000)
		}
	}
}

// The loss of the place comes before the limit of the survey.
func TestALossBehindTheLimitedSurvey(t *testing.T) {
	for _, survey := range []float64{.045, .055} {
		b := newBench(t, 41)
		b.connect()
		b.run(4, nil)
		first := split(b.room.Answer(*b.layout), 0, survey, 0, 1)
		b.a.Hear(first)
		b.a.Hear(told(first))
		b.run(6, nil)
		at := b.a.Say()
		gone := told(first)
		gone.SD, gone.PlacementSD = survey+.1, new(.1) // Keep adds FAR when a station was pushed or the place is lost
		b.a.Hear(gone)
		b.run(3, nil)
		t.Logf("survey %.0f: %s, after the loss %s", survey*1000, at, b.a.Say())
		if b.a.Say() == Remeasure {
			t.Errorf("survey %.0f mm: the loss of the place is not told", survey*1000)
		}
	}
}

// A station was pushed. Now the exact places are wrong, and a limited survey is better than none.
func TestALimitedSurveyReplacesALostPlace(t *testing.T) {
	b := newBench(t, 3)
	b.connect()
	b.run(4, nil)
	good := split(b.room.Answer(*b.layout), 0, .012, 0, 1)
	b.a.Hear(good)
	b.a.Hear(told(good))
	b.run(6, nil)
	gone := told(good)
	gone.SD, gone.PlacementSD = .112, new(.1)
	b.a.Hear(gone)
	b.run(1, nil)
	before, _ := b.a.runtime.Moved()
	limited := split(b.room.Answer(*b.layout), 3, .08, 0, 2)
	b.a.Hear(limited)
	b.a.Hear(told(limited))
	b.run(6, nil)
	if after, _ := b.a.runtime.Moved(); after == before || b.a.Say() != Remeasure {
		t.Fatalf("%s: the limited survey did not replace a lost place", b.a.Say())
	}
}

// The list changes so much that the headset withdraws its exact answer (Hub.reconcile). The user measures again as told,
// but in this room only a limited result is possible. The old command belongs to stations that do not stand there any more.
func TestALimitedSurveyAfterAChangedList(t *testing.T) {
	for _, survey := range []float64{.012, .08} {
		b := newBench(t, 3)
		b.connect()
		b.run(4, nil)
		good := split(b.room.Answer(*b.layout), 0, .012, 0, 1)
		b.a.Hear(good)
		b.a.Hear(told(good))
		b.run(8, nil)
		b.want(Aligned, 6)
		b.room.PushStation(0, geo.V3{.3, 0, .2})
		b.room.ShiftLighthouse() // the room setup of SteamVR begins anew
		b.run(3, nil)
		t.Logf("list changed: %s, %.0f mm off", b.a.Say(), b.room.Off()*1000)
		none := good
		none.Stations, none.Revision, none.SD, none.TrackingSD, none.SurveySD, none.PlacementSD = nil, 2, 0, 0, 0, nil
		b.a.Hear(none)
		empty := told(good)
		empty.Revision, empty.SD, empty.PlacementSD, empty.Locked = 2, 0, nil, 0
		b.a.Hear(empty)
		b.run(2, nil)
		t.Logf("withdrawn: %s, %.0f mm off", b.a.Say(), b.room.Off()*1000)
		again := split(b.room.Answer(*b.layout), 0, survey, 0, 3)
		b.a.Hear(again)
		b.a.Hear(told(again))
		b.run(8, nil)
		t.Logf("survey %.0f mm: %s, %.0f mm off", survey*1000, b.a.Say(), b.room.Off()*1000)
		if b.room.Off() > .1 {
			t.Errorf("survey %.0f mm: the new measurement is ignored, %s with %.0f mm", survey*1000, b.a.Say(), b.room.Off()*1000)
		}
	}
}

// A recovery from one station is rough. The first list after a start of SteamVR is wrong for some seconds, so the headset
// withdraws (Hub.reconcile). The right list comes back and the next look, also at one station, is better than the first one.
func TestABetterRoughLookAfterAWithdrawal(t *testing.T) {
	for _, withdraw := range []bool{false, true} {
		b := newBench(t, 41)
		b.connect()
		b.run(4, nil)
		first := split(b.room.Answer(*b.layout), 0, .012, 0, 1)
		b.a.Hear(first)
		b.a.Hear(told(first))
		b.run(6, nil)
		b.room.Sleep()
		b.a.Hear(link.State{Revision: 1})
		b.run(1.2, nil)
		b.room.Wake()
		b.a.Hear(link.State{Awake: true, Known: true, Revision: 1})
		b.run(4, nil)
		rough := split(b.room.Answer(*b.layout), 4, .012, .09, 2)
		b.a.Hear(rough)
		b.a.Hear(told(rough))
		b.run(4, nil)
		t.Logf("one look: %s, %.0f mm off, mover %+v", b.a.Say(), b.room.Off()*1000, b.a.mover.sd)
		n := uint64(3)
		if withdraw {
			none := rough
			none.Stations, none.Revision, none.SD, none.TrackingSD, none.SurveySD, none.PlacementSD = nil, n, 0, 0, 0, nil
			b.a.Hear(none)
			empty := told(rough)
			empty.Revision, empty.SD, empty.PlacementSD, empty.Locked = n, 0, nil, 0
			b.a.Hear(empty)
			b.run(2, nil)
			t.Logf("withdrawn: %s, %.0f mm off", b.a.Say(), b.room.Off()*1000)
			n++
		}
		again := split(b.room.Answer(*b.layout), 0, .012, .06, n)
		b.a.Hear(again)
		b.a.Hear(told(again))
		b.run(6, nil)
		t.Logf("withdrawal %t, a better look: %s, %.0f mm off", withdraw, b.a.Say(), b.room.Off()*1000)
		if off := b.room.Off(); off > .05 {
			t.Errorf("withdrawal %t: the better look is ignored, %.0f mm", withdraw, off*1000)
		}
	}
}

// The headset stands by its earlier measurement and sends that very answer again, with a new number.
func TestTheSameAnswerAgainMovesNothing(t *testing.T) {
	b := newBench(t, 3)
	b.connect()
	b.run(4, nil)
	good := split(b.room.Answer(*b.layout), .2, .012, 0, 1)
	b.a.Hear(good)
	b.a.Hear(told(good))
	b.run(8, nil)
	b.want(Aligned, 12)
	before, _ := b.a.runtime.Moved()
	again, state := good, told(good)
	again.Revision, state.Revision = 2, 2
	again.Age = 90
	b.a.Hear(again)
	b.a.Hear(state)
	worst, words := .0, map[Say]int{}
	b.run(8, func() {
		m, _ := b.a.runtime.Moved()
		worst = max(worst, m.P.Dist(before.P)+m.Q.Angle(before.Q))
		words[b.a.Say()]++
	})
	t.Logf("moved by %.6f m, %v", worst, words)
	if worst > 1e-9 || len(words) != 1 || words[Aligned] == 0 {
		t.Errorf("the same answer again moved the devices by %.3f mm, %v", worst*1000, words)
	}
}
