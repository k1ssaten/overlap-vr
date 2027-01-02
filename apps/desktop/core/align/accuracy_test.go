package align

import (
	"encoding/json"
	"math"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

func TestDisplayAccuracy(t *testing.T) {
	b := aligned(t, 4)
	t.Cleanup(func() { accuracyShown = false })
	checkWire := func(msg any, station, hand float64) {
		t.Helper()
		data, err := json.Marshal(msg)
		if err != nil {
			t.Fatal(err)
		}
		var m map[string]any
		if err := json.Unmarshal(data, &m); err != nil {
			t.Fatal(err)
		}
		for key, want := range map[string]float64{"stationError": station, "handError": hand} {
			got, ok := m[key]
			if want == 0 && ok || want > 0 && got != want {
				t.Fatalf("%s: got %v, want %v", key, got, want)
			}
		}
	}
	// A previous headset only sends sd.
	checkWire(b.a.View(), 0, 0)
	checkWire(b.pc, 0, 0)
	answer := b.room.Answer(*b.layout)
	answer.Revision, answer.TrackingSD = 1, .016
	answer.StationError, answer.HandError = .00531, .00877
	checkWire(answer, answer.StationError, answer.HandError)
	b.a.Hear(answer)
	b.run(1, nil)
	b.want(Aligned, 5)
	// The switch is off: the numbers of the headset arrive, and nobody sees them.
	checkWire(b.a.View(), 0, 0)
	checkWire(b.pc, 0, 0)
	accuracyShown = true
	b.run(1, nil)
	v := b.a.View()
	if v.StationError == nil || v.HandError == nil || *v.StationError <= answer.StationError ||
		*v.HandError <= answer.HandError || *v.HandError == *v.StationError {
		t.Fatalf("missing PC terms: %+v", v)
	}
	checkWire(v, *v.StationError, *v.HandError)
	checkWire(b.pc, *v.StationError, *v.HandError)

	// A display radius cannot change the recovery or confirmation thresholds.
	before := b.a.quality()
	m := link.State{Awake: true, Revision: 1, SD: .016, StationError: .09, HandError: .12}
	checkWire(m, m.StationError, m.HandError)
	b.a.Hear(m)
	if v := b.a.View(); b.a.quality() != before || v.Say != Aligned || v.HandError == nil || *v.HandError < .12 {
		t.Fatal("display changed the alignment")
	}
	m.SD = .08
	m.HandError = .001
	b.a.Hear(m)
	if v := b.a.View(); v.Say == Aligned || v.HandError != nil || v.StationError != nil {
		t.Fatal("a small display radius confirmed a lost measurement")
	}
}

func TestAccuracyInputs(t *testing.T) {
	a := New()
	a.sure = true
	a.layout = room.Layout{From: room.OpenHouse, Stations: []room.Station{{Sigma: .002}, {Sigma: .003}}}
	// A fresher state can precede its answer.
	a.state = link.State{Revision: 2, StationError: .0043, HandError: .0081}
	a.measure(link.Answer{Revision: 2, TrackingSD: .016, StationError: .1, HandError: .2}, 1)
	station, hand := a.accuracy(Aligned)
	if !(station > .0043 && station < .008 && hand > .0081 && hand < .016) {
		t.Fatalf("state was lost or a distance was rounded: %g %g", station, hand)
	}
	a.near, a.miss = .007, .01
	s, h := a.accuracy(Aligned)
	if s != station || h <= hand {
		t.Fatal("head match or residual affected the wrong radius")
	}
	a.layout = room.Layout{From: room.SteamVR, Stations: []room.Station{{}, {}}}
	s2, h2 := a.accuracy(Aligned)
	if s2 <= s || h2 <= h {
		t.Fatal("an unknown list was treated as exact")
	}
	a.state.HandError = 0
	if s3, h3 := a.accuracy(Aligned); s3 != s2 || h3 != 0 {
		t.Fatal("a missing estimate became a number")
	}
	a.changeRoom("next")
	if s, h := a.accuracy(Aligned); math.Hypot(s, h) != 0 {
		t.Fatal("old radii survived a new room")
	}
}
