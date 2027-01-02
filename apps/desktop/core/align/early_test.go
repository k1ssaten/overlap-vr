package align

import (
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// While the second station starts, the first has a small error in its direction.
type starting struct {
	vr.Runtime
	one bool
	yaw float64
}

func (s *starting) Poll() (vr.Frame, error) {
	f, err := s.Runtime.Poll()
	if err == nil && s.one {
		f.Devices[1].Valid = false
		p := &f.Devices[0].Pose
		p.Q = geo.Yaw(geo.Rad(s.yaw)).Mul(p.Q).Mul(geo.FromVec(geo.V3{geo.Rad(-1.4)}))
	}
	return f, err
}

func startingWithOne(t *testing.T, yaw float64) (*bench, *starting, link.Answer) {
	b := newBench(t, 29)
	b.room.Ceiling()
	b.connect()
	b.run(8, nil)
	answer := b.room.Answer(*b.layout)
	r := &starting{Runtime: b.a.runtime, one: true, yaw: yaw}
	b.a.runtime = r
	b.run(.02, nil)
	return b, r, answer
}

func TestFirstStationGivesOnlyApproximatePositions(t *testing.T) {
	for _, yaw := range []float64{.8, 6} {
		b, r, answer := startingWithOne(t, yaw)
		if b.room.Off() < 2 {
			t.Fatal("expected an uncorrected ceiling origin")
		}
		b.a.Hear(answer)
		b.run(.02, nil)
		b.want(Second, 410)
		v := b.a.View()
		if !v.Rough || v.Hold.On || v.NearMM != 0 || v.Devices != 5 || b.pc.Say != string(Second) || b.pc.Near != 0 {
			t.Fatalf("provisional placement: %+v, sent %+v", v, b.pc)
		}
		b.run(2, nil)
		if yaw == .8 && (b.room.Off() < .015 || b.room.Off() > .06) {
			t.Fatalf("expected a small but visible correction, got %.1f mm", b.room.Off()*1000)
		}
		r.one = false
		b.run(.02, nil)
		b.want(Aligned, 6)
		if b.a.View().Rough || !b.a.View().Hold.On {
			t.Fatal("the second station did not finish the placement")
		}
	}
}

func TestFirstStationNeedsAUniqueMeasuredMatch(t *testing.T) {
	b, _, answer := startingWithOne(t, 1)
	s := b.a.layout.Stations[0]
	for name, change := range map[string]func(*link.Answer){
		"no matching id":  func(m *link.Answer) { m.Stations[0].ID = "other" },
		"only inferred":   func(m *link.Answer) { m.Stations[0].Seen = 0 },
		"one sighting":    func(m *link.Answer) { m.Stations[1].Seen = 0 },
		"stale channel":   func(m *link.Answer) { m.Stations[0].Channel = s.Channel + 1 },
		"different mount": func(m *link.Answer) { m.Stations[0].Q = geo.One },
		"weak lead":       func(m *link.Answer) { z := 1.; m.Margin = &z; m.Others = [][]link.Placed{m.Stations} },
		"same tilt":       func(m *link.Answer) { m.Stations[1].Q = geo.Yaw(3).Mul(m.Stations[0].Q) },
	} {
		t.Run(name, func(t *testing.T) {
			m := answer
			m.Stations = append([]link.Placed(nil), answer.Stations...)
			change(&m)
			b.a.Hear(m)
			b.run(.02, nil)
			if _, on := b.a.runtime.Moved(); on || b.a.Say() != NoStations {
				t.Fatal("used an unconfirmed station")
			}
		})
	}
	b.a.Hear(answer)
	b.run(.02, nil)
	b.want(Second, 100)
	b.a.Hear(link.Answer{Room: answer.Room})
	b.run(.02, nil)
	b.want(NoStations, 100)
}

func TestTheFirstPlacementStaysWhenTheHeadsetIsAway(t *testing.T) {
	b, r, answer := startingWithOne(t, 1)
	b.a.Hear(answer)
	b.run(1, nil)
	b.want(Second, 60)
	stays := func() {
		if off := b.room.Off(); off > .06 {
			t.Fatalf("%.2f, %s: off by %.0f mm", b.now, b.a.Say(), off*1000)
		}
	}
	state := link.State{Room: answer.Room, Awake: true}
	for _, step := range []string{link.StepQuiet, link.StepFind, link.StepDone} {
		state.Step = step
		b.a.Hear(state)
		b.run(.5, stays)
	}
	state.Awake = false
	b.a.Hear(state)
	b.run(.5, stays)
	b.frozen(20, stays)
	b.want(NoHeadset, 60)
	b.connect()
	b.run(.02, nil)
	b.a.Hear(answer)
	b.run(8, stays)
	r.one = false
	b.run(.02, nil)
	b.want(Aligned, 6)
}

func TestAMeasurementBeforeThePCIsNotCalledAMismatch(t *testing.T) {
	b := newBench(t, 33)
	b.room.Ceiling()
	b.connect()
	b.run(.02, nil)
	b.a.Hear(link.State{Room: b.a.room, Awake: true, Step: link.StepIdle, Locked: 2})
	b.run(14, func() {
		if s := b.a.Say(); s == Look || s == StationWait {
			t.Fatalf("%.2f: %s before the answer arrived", b.now, s)
		}
	})
	b.want(Joining, 1e6)
	b.look()
	b.run(.1, nil)
	b.want(Aligned, 6)
}

func TestOneStationAfterARestartDoesNotImplyAPreviousSync(t *testing.T) {
	b, _, answer := startingWithOne(t, 6)
	b.a.Hear(answer)
	b.run(1, nil)
	b.want(Second, 410)
	before, _ := b.a.runtime.Moved()
	b.start()
	var s *starting
	b.a.Open = func() (vr.Runtime, error) {
		r, err := b.room.SteamVR()
		s = &starting{Runtime: r, one: true, yaw: 6}
		return s, err
	}
	b.frozen(3, nil)
	v := b.a.View()
	if v.Say != NoStations || v.Hold.On || v.Stations != 1 || !v.Rough || v.Devices != 5 {
		t.Fatalf("inherited one station: %s, hold %t at %.1f mm", v.Say, v.Hold.On, b.room.Off()*1000)
	}
	if got, on := s.Moved(); !on || got != before {
		t.Fatal("the provisional driver placement did not survive the restart")
	}
	b.connect()
	b.run(1, nil)
	b.a.Hear(answer)
	b.run(8, nil)
	b.want(NoStations, 410)
	s.one = false
	b.run(.02, nil)
	b.want(Aligned, 6)
}

func TestWaitingForASecondStationIsNotASurvey(t *testing.T) {
	b, r, answer := startingWithOne(t, .8)
	b.a.Hear(answer)
	b.run(20, nil)
	if v := b.a.View(); v.Say != "second" || b.pc.Say != "second" || v.Hold.On || v.Stations != 1 {
		t.Fatalf("single station after 20 s: %s, reply %+v", v.Say, b.pc)
	}
	for _, d := range b.a.View().Things {
		if d.Valid && d.Kind == "station" && !d.Seen {
			t.Error("the station that supplied the first placement is labelled unmeasured")
		}
	}
	r.one = false
	b.run(2, nil)
	b.want(Aligned, 6)
	if b.pc.Say != string(Aligned) {
		t.Fatalf("headset still waiting: %+v", b.pc)
	}
}

func TestObservationCountIsIndependentOfCompletedBars(t *testing.T) {
	for _, stage := range []string{"three", "four"} {
		b := newBench(t, 29)
		b.room.Stage(stage)
		b.connect()
		b.run(4, nil)
		m := b.room.Answer(*b.layout)
		s := link.State{Room: m.Room, Awake: true, Step: link.StepDone, Locked: len(m.Stations)}
		for i, station := range m.Stations {
			if i >= 2 {
				m.Stations[i].Seen = 0
			}
			s.Stations = append(s.Stations, link.Part{ID: station.ID, Part: 1})
		}
		b.a.Hear(m)
		b.a.Hear(s)
		b.run(.2, nil)
		v := b.a.View()
		if v.Found != 2 || v.Stations != len(m.Stations) {
			t.Fatalf("observed %d of %d", v.Found, v.Stations)
		}
		b.room.SetSteamVR(false)
		b.run(1, nil)
		if got := b.a.View(); got.Found != 2 || got.Stations != 0 {
			t.Fatalf("after SteamVR exit: %d observed, list %d", got.Found, got.Stations)
		}
	}
}

func TestProgressBeforeTheAnswerUsesTheReportedObservations(t *testing.T) {
	p := picture{locked: 4}
	p.state.Stations = []link.Part{{Part: 1}, {Part: 1}, {}, {}}
	if v, _, _ := snapshot(p); v.Found != 2 || v.Locked != 4 {
		t.Fatalf("before the answer: %d observed, %d known", v.Found, v.Locked)
	}
	p.state.Stations = nil
	if v, _, _ := snapshot(p); v.Found != 4 {
		t.Fatalf("lost the only count available before a list: %d", v.Found)
	}
}
