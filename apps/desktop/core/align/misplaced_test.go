package align

import (
	"slices"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

func TestOneExcludedStationDoesNotHoldUpTheOthers(t *testing.T) {
	b := newBench(t, 41)
	b.room.Stage("four")
	b.connect()
	b.run(7, nil)
	full := b.room.Answer(*b.layout)
	three := full
	three.Stations = slices.Clone(full.Stations[:3])
	three.Misplaced = full.Stations[3].ID
	three.Revision = 1
	full.Revision = 2
	b.room.PushStation(3, geo.V3{.6})
	l := room.OfDevices(b.a.frame.Devices)
	l.From, l.Ready = room.OpenHouse, false
	b.a.House = otherOrigin{l}
	b.run(1, nil)
	r := &driftingSurvey{Runtime: b.a.runtime, height: 1.2}
	b.a.runtime = r
	b.a.Hear(three)
	b.run(1, nil)
	if b.a.Say() == Aligned {
		t.Fatal("confirmed devices above the head")
	}
	r.height = 0
	b.run(.2, nil)
	if b.a.Say() == Aligned {
		t.Fatal("skipped the controller check")
	}
	check := func() {
		t.Helper()
		b.want(Aligned, 6)
		v := b.a.View()
		if !v.Hold.On || v.Found != 3 || v.Stations != 4 || len(b.layout.Stations) != 4 {
			t.Fatalf("tracked %d of %d, held %t", v.Found, v.Stations, v.Hold.On)
		}
		bad := 0
		for _, item := range v.Things {
			if item.Misplaced {
				bad++
				if item.ID != three.Misplaced || item.Seen || item.Wanted || item.Headset != nil || item.SteamVR == nil {
					t.Fatal("the disputed position appeared as a headset observation")
				}
			}
		}
		if bad != 1 {
			t.Fatalf("marked %d stations", bad)
		}
	}
	b.run(.5, nil)
	check()
	// The fourth station keeps changing. Its updates must still reach the headset.
	for range 5 {
		last := b.layout
		b.room.PushStation(3, geo.V3{.02})
		b.run(.1, nil)
		if b.layout == last {
			t.Fatal("suppressed an updated layout")
		}
		check()
	}
	b.room.PushStation(3, geo.V3{-.7})
	b.run(.1, nil)
	l = room.OfDevices(b.a.frame.Devices)
	l.From = room.OpenHouse
	l.Stations[3].Sigma = .15
	b.a.House = otherOrigin{l}
	b.run(.6, nil)
	check()
	l.Stations[3].Sigma = 0
	b.a.House = otherOrigin{l}
	b.a.Hear(full)
	b.a.Hear(three) // duplicate old revision cannot restore the warning
	b.run(.1, nil)
	b.want(Aligned, 6)
	v := b.a.View()
	if v.From != room.OpenHouse || v.Found != 4 || slices.ContainsFunc(v.Things, func(d Thing) bool { return d.Misplaced }) {
		t.Fatal("a complete new answer did not clear the warning")
	}
}

func TestAnExclusionStillNeedsTwoMatchingStations(t *testing.T) {
	b := newBench(t, 29)
	b.connect()
	b.run(6, nil)
	m := b.room.Answer(*b.layout)
	m.Misplaced, m.Stations = m.Stations[1].ID, m.Stations[:1]
	b.a.Hear(m)
	b.run(1, nil)
	if _, on := b.a.runtime.Moved(); on || b.a.View().Hold.On {
		t.Fatal("a lone station moved the devices")
	}
}
