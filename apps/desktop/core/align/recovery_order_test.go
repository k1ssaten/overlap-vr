package align

import (
	"fmt"
	"math"
	"slices"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

// Knowledge at the boundary, independent of the head fitter. A place is
// usable only in the world in which it was seen. A link owns the numbering,
// SteamVR owns the command, and neither can supply a missing observation.
type visit struct {
	world, frames             int
	revision                  uint64
	asleep, offline, checking bool
	evidence                  string
}

func (s visit) next(event string) (visit, bool) {
	switch event {
	case "sleep":
		if s.asleep || s.offline {
			return s, false
		}
		s.asleep, s.checking, s.evidence = true, false, ""
	case "wake":
		if !s.asleep {
			return s, false
		}
		s.world++
		s.asleep = false
	case "close", "restart PC", "restart headset":
		if s.offline {
			return s, false
		}
		s.offline, s.revision, s.evidence = true, 0, ""
		if event == "restart headset" {
			s.world++
			s.asleep, s.checking = false, false
		}
	case "link":
		if !s.offline || s.asleep {
			return s, false
		}
		s.offline = false
	case "restart SteamVR":
	case "frame":
		s.frames++
	default:
		if s.offline || s.asleep {
			return s, false
		}
		if event == "gap" {
			if s.checking || s.evidence == "" {
				return s, false
			}
			s.checking = true
		} else {
			s.revision++
			s.evidence = event
			if event == "withdraw" {
				s.evidence = ""
			}
			s.checking = false
		}
	}
	return s, true
}

// Use the public inputs of the real PC. Outcomes of the headset's solver
// are inputs here. A withdrawal represents a conflicting station.
func TestRecoveryOrders(t *testing.T) {
	const depth = 4
	events := []string{"sleep", "wake", "close", "link", "restart PC", "restart headset", "restart SteamVR", "frame", "gap", "withdraw", "rough", "exact"}
	type key struct {
		visit
		say, sent                                       Say
		command                                         mover
		room                                            string
		linked, running, placed, pending, sure, recheck bool
	}
	queue := [][]string{nil}
	seen := map[key]bool{}
	var longest, worst, excess float64
	var checked int
	for len(queue) > 0 {
		path := queue[0]
		queue = queue[1:]
		b := newBench(t, 41)
		b.a.Log = func(string) {}
		b.connect()
		// Feed the initial track in batches before exploring packet orders.
		for range 3 {
			room, poses := b.room.HeadsInHeadset(b.now, b.now+.75)
			b.now += .75
			b.a.Hear(link.Heads{Room: room, Poses: poses})
			b.a.Step(b.now)
		}
		// Keep a physical reference even while the link or SteamVR is down.
		list := *b.layout
		s := visit{evidence: "exact", revision: 1}
		send := func() {
			m := b.room.Answer(list)
			m.Revision, m.TrackingSD = s.revision, .008
			switch s.evidence {
			case "":
				m.Stations = nil
			case "rough":
				m = slip(m, 3, .09, s.revision)
			}
			b.a.Hear(m)
		}
		frame := func() {
			b.now += .02
			if !s.offline && !s.asleep {
				room, poses := b.room.HeadsInHeadset(b.now-.02, b.now)
				b.a.Hear(link.Heads{Room: room, Poses: poses, Recheck: s.checking})
			}
			b.a.Step(b.now)
		}
		send()
		frame()
		if b.a.Say() != Aligned {
			t.Fatal("missing initial match")
		}
		for _, e := range path {
			s, _ = s.next(e)
			switch e {
			case "sleep":
				b.room.Sleep()
				b.a.Hear(link.State{Room: b.room.Answer(list).Room, Revision: s.revision, Awake: false})
			case "wake":
				b.room.Wake()
				if !s.offline {
					b.a.Hear(link.State{Room: b.room.Answer(list).Room, Revision: s.revision, Awake: true, Known: true})
				}
			case "close", "restart headset":
				b.layout = nil
				b.a.Hear(link.Closed{})
				if e == "restart headset" {
					b.room.Wake()
				}
			case "restart PC":
				b.start()
				b.a.Log = func(string) {}
			case "link":
				b.connect()
				frame()
			case "restart SteamVR":
				b.room.SetSteamVR(false)
				b.a.Step(b.now)
				b.room.SetSteamVR(true)
			case "gap", "frame":
				frame()
			default:
				send()
			}
		}
		a := b.a
		v := a.View()
		if a.Say() != v.Say {
			t.Fatalf("%v: tray %s, page %s", path, a.Say(), v.Say)
		}
		if v.Say == Aligned && (s.offline || s.checking || s.asleep || s.evidence != "exact" || b.room.Off()*1000 > float64(v.NearMM)) {
			t.Fatalf("%v: confirmed %+v, %.1f mm off", path, s, 1000*b.room.Off())
		}
		if a.answer != nil && a.answer.Room != b.room.Answer(list).Room && !s.asleep && !s.offline && a.headsetNow() {
			t.Fatalf("%v: carried an old measurement into the new world", path)
		}
		k := key{s, v.Say, Say(b.pc.Say), a.mover, a.room, v.Linked, v.SteamVR, a.placed, a.pending, a.sure, a.recheck}
		if seen[k] {
			continue
		}
		seen[k] = true
		if len(path) < depth {
			for _, e := range events {
				if b.layout == nil && (e == "withdraw" || e == "exact" || e == "rough") {
					continue
				}
				if _, ok := s.next(e); ok {
					queue = append(queue, append(slices.Clone(path), e))
				}
			}
		}

		// Fair continuation: both apps and SteamVR run, the list arrives,
		// the person looks at both stations. No button or fresh start.
		start := b.now
		if s.asleep {
			b.room.Wake()
			s.asleep = false
		}
		if s.offline {
			b.connect()
			s.offline = false
		}
		s.checking = false
		b.a.Hear(link.State{Awake: true, Room: b.room.Answer(list).Room, Revision: s.revision, Known: true})
		frame()
		for !b.a.View().SteamVR && b.now-start < 3 {
			frame()
		}
		s.revision++
		s.evidence = "exact"
		send()
		back := 0.
		for b.now-start < 8 {
			frame()
			v = b.a.View()
			if v.Say != Say(b.pc.Say) || b.a.Say() != v.Say {
				t.Fatalf("%v: page %s, reply %+v", path, v.Say, b.pc)
			}
			if v.Say == Aligned {
				mm := b.room.Off() * 1000
				checked++
				worst = max(worst, mm)
				excess = max(excess, mm-float64(v.NearMM))
				if b.pc.Revision != s.revision || v.NearMM != int(math.Round(b.pc.Near*1000)) ||
					mm > 50 || mm > float64(v.NearMM) {
					t.Fatalf("%v: wrong confirmation %+v, %.1f mm off", path, b.pc, b.room.Off()*1000)
				}
				if back == 0 {
					back = b.now - start
				}
				if b.now-start-back >= 1 {
					break
				}
			} else if back > 0 {
				t.Fatalf("%v: lost alignment to %s without a change", path, v.Say)
			}
		}
		if back == 0 || back > 7 {
			t.Fatalf("%v: no stable recovery by 7 s: %s", path, v.Say)
		}
		longest = max(longest, back)
	}
	t.Logf("depth %d, %d distinct states, longest %.2f s", depth, len(seen), longest)
	t.Logf("%d aligned frames: worst %.2f mm, worst excess over estimate %.2f mm", checked, worst, excess)
}

// The survey survives sleep. Evidence for a placement belongs to just one world.
func TestSurveyAndPlacementOrders(t *testing.T) {
	for _, survey := range []float64{.045, .0495, .055, .062} {
		for first := range 2 {
			for second := range 2 {
				for _, sleep := range []bool{false, true} {
					name := fmt.Sprintf("%.1fmm/%d-%d/sleep=%t", 1000*survey, first, second, sleep)
					t.Run(name, func(t *testing.T) {
						surveyAndPlacement(t, survey, first, second, sleep)
					})
				}
			}
		}
	}
}

func surveyAndPlacement(t *testing.T, survey float64, first, second int, sleep bool) {
	b := newBench(t, 41)
	b.connect()
	b.run(4, nil)
	var revision uint64
	check := func(want Say) {
		t.Helper()
		v := b.a.View()
		if v.Say != want || b.pc.Say != string(want) || b.a.Say() != want || v.Hold.On != (want == Aligned) {
			t.Fatalf("want %s, got %s, hold %t, reply %+v, history %v", want, v.Say, v.Hold.On, b.pc, b.seen)
		}
	}
	wake := func() {
		b.room.Sleep()
		b.a.Hear(link.State{Revision: revision})
		b.run(1.2, nil)
		check(Asleep)
		b.room.Wake()
		b.a.Hear(link.State{Awake: true, Known: true, Revision: revision, Room: b.room.Answer(*b.layout).Room})
		b.run(4, nil)
		check(Slept)
	}
	send := func(sd, placement float64, k int) {
		revision++
		m := b.room.Answer(*b.layout)
		m.Revision, m.SurveySD, m.TrackingSD, m.PlacementSD = revision, sd, math.Hypot(sd, placement), &placement
		if k >= 0 {
			m.Stations[1-k].Seen = 0
		}
		b.a.Hear(m)
		b.run(.1, nil)
	}
	// The second station still helps a limited survey. Its own limit is told once nothing else is left to do.
	want, single := Aligned, Glance
	if survey >= lostSD {
		want = Remeasure
	}
	send(survey, 0, -1)
	check(want)
	wake()
	send(survey, .055, first)
	check(single)
	if sleep {
		wake()
		send(survey, .055, second)
		check(single)
	} else if first == second {
		// More pictures of the same mount cannot corroborate its yaw.
		b.a.Hear(link.State{Revision: revision, Awake: true, SD: math.Hypot(survey, .055), PlacementSD: new(.055), Locked: 1})
		b.run(1.2, nil)
		check(single)
	}
	// A pair may improve the estimate without moving the devices or sending another answer.
	total := math.Hypot(survey, .0105)
	b.a.Hear(link.State{Revision: revision, Awake: true, SD: total, PlacementSD: new(.0105), Locked: 2})
	b.run(2, nil)
	check(want)
	if b.room.Off() > .006 || b.a.View().LookMM < total*1000-.001 || !b.a.mover.on {
		t.Fatalf("driver or total estimate lost: %.1f mm off, %.1f mm reported", b.room.Off()*1000, b.a.View().LookMM)
	}

	if survey >= lostSD && sleep {
		b.a.Hear(link.State{Revision: revision, Awake: true, Step: link.StepFind})
		b.run(.1, nil)
		check(Looking)
	}
	// The last camera fit can arrive after the user has left the guide.
	b.a.Hear(link.State{Revision: revision + 1, Awake: true, SD: .018, PlacementSD: new(.0)})
	send(.018, 0, -1)
	b.a.Hear(link.State{Revision: revision - 1, Awake: true, SD: total})
	b.run(1.2, nil)
	check(Aligned)
	if b.a.View().NearMM > 25 || b.pc.Revision != revision {
		t.Fatal("a late packet restored the previous survey")
	}
}

func TestPlacementThresholdDoesNotAlternatePrompts(t *testing.T) {
	b := newBench(t, 41)
	b.connect()
	b.run(4, nil)
	m := b.room.Answer(*b.layout)
	m.Revision, m.SurveySD, m.TrackingSD, m.PlacementSD = 1, .0495, .074, new(.055)
	b.a.Hear(m)
	b.run(.2, nil)
	b.want(Glance, 6)
	b.seen = nil
	for i := range 12 {
		placement := []float64{.048, .051}[i%2]
		b.a.Hear(link.State{Revision: 1, Awake: true, SD: math.Hypot(m.SurveySD, placement), PlacementSD: &placement})
		b.run(.3, nil)
	}
	if !slices.Equal(b.seen, []Say{Glance}) {
		t.Fatalf("oscillating placement: %v", b.seen)
	}
	b.a.Hear(link.State{Revision: 1, Awake: true, SD: .0506, PlacementSD: new(.0105)})
	b.run(1.2, nil)
	b.want(Aligned, 6)
	b.seen = nil
	for i := range 12 {
		placement := []float64{.003, .0105}[i%2]
		b.a.Hear(link.State{Revision: 1, Awake: true, SD: math.Hypot(m.SurveySD, placement), PlacementSD: &placement})
		b.run(.3, nil)
	}
	if !slices.Equal(b.seen, []Say{Aligned}) {
		t.Fatalf("oscillating total: %v", b.seen)
	}
}
