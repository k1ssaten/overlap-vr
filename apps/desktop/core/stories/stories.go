// Package stories plays a set of rooms and gives the status at each point where the app shows something else. The tests of
// the window and of the card draw all of them.
package stories

import (
	"fmt"
	"path/filepath"
	"strconv"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/sim"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// Frame is one of these points.
type Frame struct {
	Name   string
	Status engine.Status
}

// troubled is a SteamVR with a driver that cannot listen, or with devices that stop to report.
type troubled struct {
	vr.Runtime
	deaf, stale bool
	passthrough bool
	skip        int
	last        map[string]vr.Device
}

func (r *troubled) Poll() (vr.Frame, error) {
	f, err := r.Runtime.Poll()
	if r.deaf {
		f.TapFailed, f.Heads, f.Devices = true, nil, nil
	}
	if r.passthrough {
		kept := f.Heads[:0]
		for _, p := range f.Heads {
			if r.skip == 0 {
				kept = append(kept, p)
			}
			r.skip = (r.skip + 1) % 9
		}
		f.Heads = kept
	}
	for i, d := range f.Devices {
		if d.Kind == vr.Station || d.Kind == vr.Head {
			continue
		}
		if old, ok := r.last[d.Serial]; ok && r.stale {
			f.Devices[i] = old
		} else {
			r.last[d.Serial] = d
		}
	}
	return f, err
}

var scenes = []string{"ceiling", "floor", "far", "one", "three", "four", "gen1", "seated", "lying", "desk", "empty", "ambiguous", "none", "still", "mismatch", "driver", "unlisted", "trouble", "alike", "corner", "recall", "paused", "devices", "stations"}

// All plays the rooms. The installation and the messages of the headset are inputs, a View is never filled in by hand. It
// keeps its files in dir.
func All(dir string, seed uint64) ([]Frame, error) { return play(dir, seed, scenes, false) }

// Film plays one room and gives every status, 20 a second. The ones where something new begins have a name.
func Film(dir string, seed uint64, scene string) ([]Frame, error) {
	return play(dir, seed, []string{scene}, true)
}

func play(dir string, seed uint64, scenes []string, film bool) ([]Frame, error) {
	var frames []Frame
	for i, scene := range scenes {
		now := 100.0
		r := sim.New(seed+uint64(i), func() float64 { return now })
		r.Stage(scene)
		if scene == "devices" {
			r.Pace()
		}
		a := align.New()
		a.Open, a.Store = r.SteamVR, store.Open(filepath.Join(dir, scene+".json"))
		if scene == "driver" {
			a.Open = func() (vr.Runtime, error) { return nil, vr.ErrVersion }
		}
		var trouble *troubled
		if scene == "trouble" || scene == "paused" {
			a.Open = func() (vr.Runtime, error) {
				v, err := r.SteamVR()
				if err != nil {
					return nil, err
				}
				trouble = &troubled{Runtime: v, last: map[string]vr.Device{}}
				return trouble, nil
			}
		}
		head := r
		if scene == "mismatch" {
			head = sim.New(seed+100, func() float64 { return now })
			head.Stage("ceiling")
		}
		var layout link.Layout
		a.Send = func(v any) {
			if m, ok := v.(link.Layout); ok {
				layout = m
			}
		}
		var rival align.Rival
		a.Rivals = func() align.Rival { return rival }
		setup := engine.Setup{Found: true, Driver: true, Running: true, Follows: true}
		var power engine.StationPower
		connected := false
		var pairing *link.Pairing
		var compass engine.Compass
		status := func() engine.Status {
			v := a.View()
			v.Pairing = pairing // as the engine does
			return engine.Status{View: v, Setup: setup, StationPower: power, LookWay: compass.Step(v, now)}
		}
		state := link.State{Awake: true, Step: link.StepIdle}
		tick := func() {
			from := now
			now += 0.05
			if connected {
				name, poses := head.HeadsInHeadset(from, now)
				a.Hear(link.Heads{Room: name, Poses: poses})
			}
			a.Step(now)
			if film {
				frames = append(frames, Frame{Status: status()})
			}
		}
		take := func(label string, ticks int) {
			for range ticks {
				tick()
			}
			frames = append(frames, Frame{scene + "/" + label, status()})
		}
		if scene == "stations" {
			a.Step(now)
			power.Manual, power.State = true, "idle"
			states := []string{"on", "on", "asleep", "no-answer"}
			for _, d := range a.View().Things {
				if d.Kind == "station" {
					i := len(power.Stations)
					power.Stations = append(power.Stations, engine.StationState{
						Serial: d.ID, Number: i + 1, Generation: d.Generation, Channel: strconv.Itoa(d.Channel), State: states[i],
					})
				}
			}
			setup.Running = false
			r.SetSteamVR(false)
			take("closed", 1)
			continue
		}
		floor := head.Floor()
		if scene == "ceiling" {
			r.SetSteamVR(false)
			setup = engine.Setup{}
			take("start", 1)
			setup.Found = true
			take("install", 1)
			setup.Driver, setup.Follows = true, true
			take("search", 1)
			a.Hear(link.Asking{})
			pairing = &link.Pairing{Code: "048192"}
			take("allow", 1)
			pairing = nil
			a.Hear(link.Closed{Err: link.Refused{Why: link.ByUser}})
			take("denied", 1)
		}
		a.Hear(link.Connected{Hello: link.Hello{ID: "demo", Model: "PICO Space Pro"}})
		connected = true
		if scene == "ceiling" {
			take("no-floor", 3)
			setup.Running = true
			r.SetSteamVR(true)
			r.Stream(false)
			take("no-head", 45)
			r.Stream(true)
		}
		if scene == "unlisted" {
			setup.Running = false
			r.SetSteamVR(false)
			sightings := r.Unlisted()
			a.Hear(link.State{Awake: true, Step: link.StepMore, Locked: 1, Places: sightings[:1]})
			take("first", 4)
			a.Hear(link.State{Awake: true, Step: link.StepIdle, Locked: 2, Places: sightings, Floor: &floor})
			take("ready", 5)
			setup.Running = true
			r.SetSteamVR(true)
			take("stream", 45)
			a.Hear(r.Answer(layout))
			take("settled", 280)
			continue
		}
		if scene == "recall" {
			setup.Running = false
			r.SetSteamVR(false)
			state.Known = true
			a.Hear(state)
			take("rest", 1)
			state.Step = link.StepQuiet
			a.Hear(state)
			take("looks", 1)
			setup.Running = true
			r.SetSteamVR(true)
			r.Stream(false)
			take("no-head", 45)
			continue
		}
		if scene != "lying" {
			state.Floor = &floor
		}
		a.Hear(state)
		take("stream", 6)
		if scene == "devices" {
			readings := map[string]steamvr.Battery{}
			for _, d := range a.View().Things {
				if d.Kind != "station" {
					readings[d.ID] = steamvr.Battery{Percent: new(92 - 20*len(readings)), Charging: new(d.Kind == "right")}
				}
			}
			a.SetBatteries(readings)
		}
		if scene == "driver" {
			setup.Hidden, setup.Restart = true, true
			take("hidden", 120)
			continue
		}
		if scene == "one" || scene == "none" {
			continue
		}
		answer := head.Answer(layout)
		if len(answer.Stations) < 2 {
			return nil, fmt.Errorf("%s: missing layout", scene)
		}
		state.Step = link.StepFind
		a.Hear(state)
		if scene == "ceiling" {
			take("find", 3)
		}
		state.Step = link.StepOther
		state.Places = answer.Stations[:1]
		state.Stations = []link.Part{{ID: answer.Stations[0].ID, Part: 1}}
		a.Hear(state)
		take("first", 5)
		if len(answer.Stations) > 2 {
			// The guide may finish after two sightings and infer the rest.
			for j := 2; j < len(answer.Stations) && scene != "alike"; j++ {
				answer.Stations[j].Seen = 0
			}
		}
		if scene == "gen1" {
			answer.SD = 0
		}
		state.Stations = nil
		state.Step, state.Locked, state.Places = link.StepDone, len(answer.Stations), answer.Stations[:2]
		a.Hear(state)
		a.Hear(answer)
		take("fit", 1)
		if scene == "ambiguous" || scene == "alike" || scene == "corner" {
			// To one side, back over the middle, and to it again.
			r.Walk(geo.V3{0.24, 0, 0}, .9)
			take("aside", 20)
			r.Walk(geo.V3{-0.46, 0, 0}, 1.5)
			for n := 0; a.View().Open != nil && !a.View().Open.Device[0].Out; n++ {
				if tick(); n > 60 {
					return nil, fmt.Errorf("%s: nothing is ruled out", scene)
				}
			}
			take("told-apart", 1)
			take("doubtful", 60)
			if !a.View().Doubtful || !a.Refuse() {
				return nil, fmt.Errorf("%s: %+v", scene, a.View())
			}
			take("refused", 20)
			if scene != "alike" {
				a.Refuse()
				take("nothing-left", 1)
				a.Restore()
			}
			a.Restore()
			r.Walk(geo.V3{-0.65, 0, 0}, 1)
		}
		take("settled", 280)
		if scene == "ceiling" && a.Say() != align.Aligned {
			return nil, fmt.Errorf("never reached a sync: %s", a.Say())
		}
		if scene == "trouble" {
			trouble.stale = true
			take("stale", 20)
			trouble.stale, trouble.deaf, setup.Restart = false, true, true
			take("deaf", 20)
			setup = engine.Setup{Found: true, OtherDriver: `D:\Programs\Overlap portable\driver\overlap`}
			take("other-driver", 1)
		}
		if scene == "paused" {
			trouble.passthrough = true
			take("passthrough", 40)
			trouble.passthrough = false
			take("resumed", 40)
			r.Stream(false)
			take("off", 45)
		}
		if scene != "ceiling" {
			continue
		}

		setup.Old = "lhsync"
		take("legacy", 1)
		setup.Old = ""
		state.Pauses = true
		a.Hear(state)
		for range 60 {
			r.RecenterBy(geo.Move{Q: geo.One, P: geo.V3{0.0006, 0, 0}})
			tick()
		}
		take("drift", 1)
		r.Recenter()
		take("recenter", 2)
		take("recovered", 150)
		rival.Aligns = "LHSync"
		take("other", 1)
		rival = align.Rival{Moves: "01spacecalibrator"}
		take("conflict", 1)
		setup.Waiting = rival.Moves
		take("pending", 1)
		rival, setup.Waiting = align.Rival{}, ""
		take("resume", 30)
		setup.Running = false
		r.SetSteamVR(false)
		take("stopped", 1)
		setup.Running = true
		r.SetSteamVR(true)
		take("restart", 1)
		take("back", 241)
		r.Sleep()
		a.Hear(link.State{Awake: false})
		take("sleep", 25)
		r.Wake()
		floor = r.Floor()
		a.Hear(link.State{Awake: true, Floor: &floor})
		take("wake", 4)
		a.Hear(link.State{Awake: true, Step: link.StepQuiet, Floor: &floor})
		take("quiet", 10)
		answer = r.Answer(layout)
		state.Places = answer.Stations
		a.Hear(state)
		a.Hear(answer)
		take("awake", 241)
		connected = false
		take("silent", 25)
		a.Hear(link.Closed{})
		take("offline", 3)
		r.PushStation(0, geo.V3{0.24, 0, 0.12})
		take("pushed", 5)
	}
	return frames, nil
}
