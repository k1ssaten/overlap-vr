package sim

import (
	"path/filepath"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// Place the raw origin at a station and keep gravity upright.
func (r *Room) originAt(i int) {
	s := r.stations[i].Pose
	q := geo.Yaw(-s.Q.YawOf())
	r.light = geo.Move{Q: q, P: q.Rot(s.P).Mul(-1)}
}

func TestStationOrderAfterTheRawOriginChanges(t *testing.T) {
	for _, count := range []int{2, 3, 4} {
		checkOrigin(t, count, "switch")
	}
}

func TestAnUnmeasuredStationCannotTurnAWalk(t *testing.T) {
	checkOrigin(t, 2, "stray")
}

func TestALateStationDoesNotCostAnotherStep(t *testing.T) {
	checkOrigin(t, 2, "late")
}

func checkOrigin(t *testing.T, count int, change string) {
	t.Helper()
	now := 100.
	r := New(73, func() float64 { return now })
	r.Alike(count, 1, 1)
	r.Only(3)
	r.originAt(0)
	a := align.New()
	a.Open, a.Store = r.SteamVR, store.Open(filepath.Join(t.TempDir(), "state.json"))
	var measured link.Layout
	for _, s := range r.stations {
		measured.Stations = append(measured.Stations, link.Placed{ID: s.Serial})
	}
	answer := r.Answer(measured)
	switch change {
	case "stray":
		other := vr.Device{Index: 1, Kind: vr.Station, Serial: "extra", Valid: true, Pose: geo.Move{P: geo.V3{4, 2, -2}, Q: geo.One}}
		r.stations = append([]vr.Device{other}, r.stations...)
	case "late":
		r.stations[1].Valid = false
	}
	a.Hear(link.Connected{Hello: link.Hello{ID: "test", Model: "sim"}})
	for i := 0; i < 750; i++ {
		switch i {
		case 250:
			r.Walk(geo.V3{.6, 0, .2}, 1.6)
		case 350:
			// A hand goes out of sight just as the lighthouse changes
			// reference. Only the old walk is available to pick the order.
			r.devices[0].Valid = false
			switch change {
			case "stray":
				// Only the unrelated station changes its reported pose.
				r.stations[0].Pose = (geo.Move{Q: geo.Yaw(geo.Rad(180))}).Of(r.stations[0].Pose)
			case "late":
				r.stations[1].Valid = true
			case "switch":
				r.originAt(1)
			}
			a.Hear(answer)
		case 425:
			r.devices[0].Valid = true
			if change == "stray" {
				r.Walk(geo.V3{-.6, 0, -.2}, 1.6)
			}
		}
		from := now
		now += .02
		name, poses := r.HeadsInHeadset(from, now)
		a.Hear(link.Heads{Room: name, Poses: poses})
		a.Step(now)
		if i >= 425 && a.Say() == align.Aligned && r.Off() > .05 {
			t.Fatalf("%d stations: confirmed a hand %.0f mm off at %.2f s", count, 1e3*r.Off(), now)
		}
	}
	if a.Say() != align.Aligned || r.Off() > .005 {
		t.Errorf("%d stations: %s, hand %.1f mm off after tracking resumed", count, a.Say(), 1e3*r.Off())
	}
}

// A correction from the headset should glide. Moving the raw frame under
// the devices during that glide must not move a hand in the room.
func TestRawOriginDuringAGlide(t *testing.T) {
	now := 100.
	r := New(319, func() float64 { return now })
	r.Only(3)
	a := align.New()
	a.Open, a.Store = r.SteamVR, store.Open(filepath.Join(t.TempDir(), "state.json"))
	var layout link.Layout
	a.Send = func(m any) {
		if l, ok := m.(link.Layout); ok {
			layout = l
		}
	}
	a.Hear(link.Connected{Hello: link.Hello{ID: "test", Model: "sim"}})
	for i := 0; i < 850; i++ {
		before := r.moved.Of(r.light)
		switch i {
		case 50:
			a.Hear(r.Answer(layout))
		case 600:
			if a.Say() != align.Aligned || r.Off() > .005 {
				t.Fatal("missing initial alignment")
			}
			r.answer.P[0] = .024
			a.Hear(r.Answer(layout))
		case 635:
			r.light = r.light.Of(geo.Move{P: geo.V3{.037, 0, .004}, Q: geo.Yaw(geo.Rad(.85))})
		case 670:
			r.light = r.light.Of(geo.Move{Q: geo.FromVec(geo.V3{.012, 0, -.008})})
		}
		from := now
		now += .02
		name, poses := r.HeadsInHeadset(from, now)
		a.Hear(link.Heads{Room: name, Poses: poses})
		a.Step(now)
		if i >= 600 {
			hand := r.move(now).P.Add(r.devices[0].Pose.P)
			after := r.moved.Of(r.light)
			if step := before.At(hand).Dist(after.At(hand)); step > .002 {
				t.Fatalf("hand jumped %.1f mm on frame %d", 1e3*step, i)
			}
		}
	}
	if r.Off() < .022 || r.Off() > .026 {
		t.Error("lost the headset correction")
	}
}
