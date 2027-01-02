package engine_test

import (
	"cmp"
	"io"
	"log/slog"
	"math"
	"strings"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/sim"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// TestTheWayOnThePage goes from the messages of a headset to the words on the page. The true way comes from the simulated
// room, not from what the app made of it.
func TestTheWayOnThePage(t *testing.T) {
	e := engine.New(engine.Options{Data: t.TempDir(), Log: slog.New(slog.NewTextHandler(io.Discard, nil))})
	now := 100.
	room := sim.New(1, func() float64 { return now })
	room.Ceiling()
	var layout link.Layout
	a := e.Aligner()
	a.Open = room.SteamVR
	a.HeadsetTime = func() (float64, bool) { return 0, true }
	a.Send = func(v any) {
		if m, ok := v.(link.Layout); ok {
			layout = m
		}
	}
	e.Hear(link.Connected{Hello: link.Hello{ID: "headset"}})
	var world string
	var heads []geo.Move // since the last run began
	run := func(seconds float64) {
		heads = nil
		for end := now + seconds; now < end; {
			from := now
			now += .02
			name, poses := room.HeadsInHeadset(from, now)
			world = name
			if n := len(poses); n > 0 {
				heads = append(heads, geo.Move{Q: poses[n-1].Q, P: poses[n-1].P})
			}
			e.Hear(link.Heads{Room: name, Poses: poses})
			a.Step(now)
		}
	}
	run(3)
	e.Hear(link.State{Room: world, Awake: true, Known: true})
	run(.5)
	answer := room.Answer(layout)
	e.Hear(answer)
	run(10)
	if s := e.StatusAt(now); s.View.Say != align.Aligned || s.LookWay != engine.NoWay {
		t.Fatalf("%s, and a way nobody asked for: %q", s.View.Say, s.LookWay)
	}
	names := [...]string{"前方", "右前方", "右侧", "右后方", "身后", "左后方", "左侧", "左前方"}
	told := map[string]bool{}
	for _, x := range answer.Stations {
		e.Hear(link.State{Room: world, Awake: true, Step: link.StepQuiet, Look: &link.Look{On: true}, Unseen: []string{x.ID}})
		for range 20 {
			run(1)
			s := e.StatusAt(now)
			s.Setup = engine.Setup{Found: true, Driver: true, Running: true} // there is no SteamVR on this computer
			page := words.For(words.Chinese, s)
			if len(page.Do) != 1 {
				t.Fatalf("%q asks for %q", page.Title, page.Do)
			}
			// The text that points to the picture is never wrong.
			said := page.Do[0]
			right := strings.Contains(said, "图中标出")
			var at float64
			for _, head := range heads {
				front, to := head.Q.Rot(geo.V3{0, 0, -1}), x.P.Sub(head.P)
				at = math.Mod((math.Atan2(to[0], -to[2])-math.Atan2(front[0], -front[2]))*180/math.Pi+720, 360)
				for i, name := range names {
					// The words wait for more than half a second, and keep a direction for 10 degrees more.
					right = right || said == "看向"+name+"的基站" && math.Abs(math.Remainder(at-45*float64(i), 360)) <= 22.5+10+1
				}
			}
			if !right {
				t.Errorf("%s stands at %.0f degrees, and the page says %q", x.ID, at, said)
			}
			told[said] = true
		}
	}
	t.Log(told)
	if len(told) < 2 {
		t.Errorf("only %v", told)
	}
}

// With the display back on but no live list, a background headset cannot
// report a search yet. The next list can bring the saved room back.
func TestWakeBeforeSteamVRReturns(t *testing.T) {
	now := 100.
	r := sim.New(34, func() float64 { return now })
	r.SetSteamVR(false)
	r.Stream(false)
	e := engine.New(engine.Options{Data: t.TempDir(), Log: slog.New(slog.DiscardHandler)})
	e.Aligner().Open = r.SteamVR
	e.Store.KeepRoom("hs", "before")
	e.Hear(link.Connected{Hello: link.Hello{ID: "hs"}})
	state := link.State{Room: "after", Step: link.StepIdle}
	page := func(running bool) words.Page {
		e.Hear(state)
		e.Aligner().Step(now)
		s := e.StatusAt(now)
		s.Setup = engine.Setup{Found: true, Driver: true, Running: running}
		if s.View.Hold.On || s.View.Say == align.Aligned {
			t.Fatal("the previous room cannot place the devices")
		}
		return words.For(words.English, s)
	}
	page(false)
	state.Awake = true
	now++
	if p := page(false); len(p.Do) != 0 || len(p.Buttons) != 1 || p.Buttons[0].Deed != words.StartSteamVR {
		t.Errorf("before the list: %s %v", p.Title, p.Do)
	}
	r.SetSteamVR(true)
	now += 30
	if p := page(true); len(p.Do) != 0 {
		t.Errorf("list sent but not answered: %s %v", p.Title, p.Do)
	}
	state.Known = true
	now++
	if p := page(true); len(p.Do) != 1 || p.Do[0] != "Look around" {
		t.Errorf("a look around can restore the room: %s %v", p.Title, p.Do)
	}
}

// TestOnlyTheStreamIsMissing: SteamVR has ended and runs again, and nobody streams yet. As long as the headset stands by the
// places of the stations, the page asks for the stream alone. The sync then comes back without a look at a station.
func TestOnlyTheStreamIsMissing(t *testing.T) {
	for name, x := range map[string]struct {
		change func(s *link.State, heads *link.Heads)
		look   bool
	}{
		"measured, and never compared":  {func(*link.State, *link.Heads) {}, false},
		"the same room":                 {func(*link.State, *link.Heads) {}, false},
		"the places have to be checked": {func(_ *link.State, h *link.Heads) { h.Recheck = true }, true},
		"the places are too old":        {func(s *link.State, _ *link.Heads) { s.SD, s.PlacementSD = .07, new(.06) }, true},
		"the headset tells no error":    {func(s *link.State, _ *link.Heads) { s.SD, s.PlacementSD = 0, nil }, true},
		"another map": {func(s *link.State, h *link.Heads) {
			*s, h.Room = link.State{Awake: true, Room: "after", Step: link.StepIdle, Revision: s.Revision, Locked: 2, SD: .02}, "after"
		}, true},
		"back in another map": {func(s *link.State, h *link.Heads) {
			*s, h.Room = link.State{Awake: true, Room: "after", Step: link.StepIdle, Revision: s.Revision, Locked: 2, SD: .04, Known: true}, "after"
		}, false},
		"back, but only roughly": {func(s *link.State, h *link.Heads) {
			*s, h.Room = link.State{Awake: true, Room: "after", Step: link.StepIdle, Revision: s.Revision, Locked: 2, SD: .07, Known: true}, "after"
		}, true},
	} {
		now := 100.
		r := sim.New(34, func() float64 { return now })
		e := engine.New(engine.Options{Data: t.TempDir(), Log: slog.New(slog.DiscardHandler)})
		a := e.Aligner()
		a.Open = r.SteamVR
		var layout link.Layout
		a.Send = func(v any) {
			if m, ok := v.(link.Layout); ok {
				layout = m
			}
		}
		e.Hear(link.Connected{Hello: link.Hello{ID: "hs"}})
		var state *link.State
		heads := link.Heads{}
		live := true
		run := func(seconds float64) words.Page {
			for range int(seconds * 50) {
				from := now
				now += .02
				room, poses := r.HeadsInHeadset(from, now)
				if heads.Room != "" {
					room = heads.Room
				}
				e.Hear(link.Heads{Room: room, Poses: poses, Recheck: heads.Recheck})
				a.Step(now)
			}
			if state != nil {
				e.Hear(*state)
				a.Step(now)
			}
			s := e.StatusAt(now)
			s.Setup = engine.Setup{Found: true, Driver: true, Running: live}
			return words.For(words.English, s)
		}
		run(2)
		answer := r.Answer(layout)
		answer.Revision, answer.TrackingSD, answer.SurveySD, answer.PlacementSD = 1, .024, .02, new(.007)
		state = &link.State{Awake: true, Room: answer.Room, Step: link.StepIdle, Revision: 1, Locked: len(answer.Stations), SD: .024, PlacementSD: new(.007)}
		first := name == "measured, and never compared"
		if first {
			// The headset has pictures of the stations, but no places yet, so it tells no error.
			state.Revision, state.SD, state.PlacementSD = 0, 0, nil
		} else {
			e.Hear(answer)
		}
		if p := run(32); p.Synced == first {
			t.Fatalf("%s: the sync at first: %s", name, p.Title)
		}
		r.SetSteamVR(false)
		r.Stream(false)
		live = false
		run(5)
		x.change(state, &heads)
		// The page before SteamVR runs says the same.
		for _, title := range []string{"SteamVR is not running", "Stream to SteamVR"} {
			p := run(5)
			if only := p.Title == title && !strings.Contains(p.Lead, "look at"); only == x.look {
				t.Errorf("%s: %s: %s", name, p.Title, p.Lead)
			}
			r.SetSteamVR(true)
			live = true
			if (heads.Room != "" || first) && !x.look {
				// The headset has pictures of the stations, or knows this room, so it answers the list at once.
				run(1)
				answer = r.Answer(layout)
				answer.Room = cmp.Or(heads.Room, answer.Room)
				answer.Revision, answer.TrackingSD, answer.SurveySD, answer.PlacementSD = 2, .04, .02, new(.035)
				state.Revision, state.SD, state.PlacementSD = 2, .04, new(.035)
				e.Hear(answer)
			}
		}
		if x.look {
			continue
		}
		// Nothing but the stream comes back.
		r.Stream(true)
		if p := run(8); !p.Synced {
			t.Errorf("%s: the stream is not enough: %s %v", name, p.Title, p.Do)
		}
	}
}
