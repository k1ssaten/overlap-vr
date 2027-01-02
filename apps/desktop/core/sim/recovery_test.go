package sim

import (
	"math"
	"path/filepath"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
)

// Use the same physical hands, motion, noise and packet times with both protocols.
// Only the new headset reports the relation between the two tracking spaces.
func TestRecovery(t *testing.T) {
	for _, scene := range []string{"large", "fixed", "small", "twice", "recenter", "world", "neither",
		"late", "burst", "restart", "silent", "steam-late", "steam-first", "ordinary", "queued", "tiny", "slip", "lead"} {
		t.Run(scene, func(t *testing.T) {
			old := recoverHands(t, scene, 41, false)
			now := recoverHands(t, scene, 41, true)
			t.Logf("mm at 0.1/0.5/2/10 s: %.1f -> %.1f", old, now)
			for i, v := range now {
				if scene != "slip" && v > old[i]+1 && v > 5 {
					t.Errorf("worse at sample %d: %.1f mm", i, v)
				}
			}
		})
	}
}

func recoverHands(t *testing.T, scene string, seed uint64, frames bool) [4]float64 {
	t.Helper()
	now := 100.
	r := New(seed, func() float64 { return now })
	r.devices = r.devices[:2]
	local := geo.Move{Q: geo.Yaw(.73), P: geo.V3{.3, -.2, .4}}
	g := r.steam.Of(r.headset.Inv()).Of(local.Inv())
	// Define the step at the head. Its effect at the two hands also depends on yaw.
	step := func(mm, degrees float64) geo.Move {
		at := r.steam.At(r.move(now).P)
		q := geo.Yaw(geo.Rad(degrees))
		return geo.Move{P: at.Sub(q.Rot(at)).Add(geo.V3{mm / 1000}), Q: q}
	}
	change := func(by geo.Move) {
		local = g.Inv().Of(by).Of(g).Of(local)
	}
	path := filepath.Join(t.TempDir(), "state.json")
	var a *align.Aligner
	var layout link.Layout
	start := func() {
		a = align.New()
		a.Open, a.Store = r.SteamVR, store.Open(path)
		a.Send = func(m any) {
			if l, ok := m.(link.Layout); ok {
				layout = l
			}
		}
		a.Hear(link.Connected{Hello: link.Hello{ID: "test", Model: "sim"}})
	}
	start()
	var pending []link.Heads
	var out [4]float64
	var delayed geo.Move
	var before geo.Move
	var worst float64
	nextBatch := now
	if scene == "lead" {
		r.offset.Lead = .065
	}
	// First valid headset sample at tick 0, 50 PC polls per second.
	for i := -1300; i < 500; i++ {
		if i == -1250 || scene == "restart" && i == -550 {
			a.Hear(r.Answer(layout))
		}
		if scene == "restart" {
			switch i {
			case -750:
				by := step(-75, 7)
				change(by)
				r.RecenterBy(by)
			case -600:
				start()
			}
		}
		if i == -150 {
			if a.Say() != align.Aligned || r.Off() > .005 {
				t.Fatalf("bad starting alignment: %s, %.1f mm", a.Say(), r.Off()*1000)
			}
			if scene == "fixed" || scene == "steam-first" {
				r.Hang(true)
			}
			if scene == "fixed" {
				pose := r.move(now)
				r.move = func(t float64) match.Pose { pose.T = t; return pose }
			}
		}
		if scene == "steam-first" && i == -89 {
			r.Hang(true)
		}
		if scene == "steam-first" && (i == -90 || i == -50) {
			// The PC can step twice while the headset still has no valid position.
			r.Hang(false)
			by := step(160, 13)
			change(by)
			r.RecenterBy(by)
		}
		if i == 0 {
			before = r.moved
			r.Hang(false)
			by := step(454, 26)
			switch scene {
			case "slip":
				// Same SteamVR step as "large", but world itself also
				// moved against the room. The old stations are now wrong.
				before := r.steam
				r.Slip(geo.Move{P: geo.V3{.383}, Q: geo.Yaw(geo.Rad(5.1))})
				by = by.Of(before).Of(r.steam.Inv())
			case "fixed":
				by = step(63, .4)
			case "small":
				by = step(15, .1)
			case "tiny":
				by = step(1, 0)
			case "ordinary", "steam-first":
				by = geo.Still
			}
			if scene != "recenter" && scene != "ordinary" && scene != "steam-first" {
				change(by)
			}
			switch scene {
			case "world":
			case "neither":
				r.RecenterBy(step(-240, -16))
			case "steam-late":
				delayed = by
			default:
				r.RecenterBy(by)
			}
		}
		if (scene == "twice" || scene == "queued") && i == 20 {
			before = r.moved
			by := step(-63, -7)
			change(by)
			r.RecenterBy(by)
		}
		if scene == "steam-late" && i == 6 {
			r.RecenterBy(delayed)
		}
		from := now
		now = 126 + float64(i+1)/50
		room, poses := r.HeadsInHeadset(from, now)
		gap := i >= -150 && i < 0 && scene != "ordinary" && scene != "recenter"
		if !gap && !(scene == "silent" && i >= 0 && i < 50) {
			m := link.Heads{Room: room, Poses: poses}
			if frames {
				f := local
				m.Local = &f
				m.Recheck = i >= 0 && scene != "recenter" && scene != "ordinary" && (i < 150 || scene == "slip")
			}
			pending = append(pending, m)
		}
		send := now >= nextBatch
		if send {
			nextBatch += .045
		}
		if i >= 0 {
			switch scene {
			case "late":
				send = i >= 14
			case "burst":
				send = i%10 == 9
			case "queued":
				send = i >= 30
			default:
				send = send || i == 0 || scene == "twice" && i == 20
			}
		}
		if send {
			for _, m := range pending {
				a.Hear(m)
			}
			pending = pending[:0]
		}
		a.Step(now)
		mm := r.Off() * 1000
		switch i + 1 {
		case 5:
			out[0] = mm
		case 25:
			out[1] = mm
		case 100:
			out[2] = mm
		case 500:
			out[3] = mm
		}
		if !frames || i < 0 {
			continue
		}
		if scene == "slip" {
			if v := a.View(); v.Say == align.Aligned || v.Hold.On {
				t.Fatal("the head match alone cannot confirm station placement")
			}
			if i >= 4 && (mm < 300 || mm > 480) {
				t.Fatalf("expected the unobserved world slip, got %.1f mm", mm)
			}
			continue
		}
		// Check every driver command after the first correction. A second application
		// can be undone before the next snapshot and still throw the hands away.
		switch scene {
		case "large", "small", "fixed", "twice", "lead":
			if r.moved != before && mm > 5 {
				t.Fatalf("wrong intermediate move at %d ms: %.1f mm", (i+1)*20, mm)
			}
		}
		due := 4
		switch scene {
		case "late":
			due = 14
		case "burst":
			due = 9
		case "queued":
			due = 30
		case "silent":
			due = 54
		case "steam-late":
			due = 10
			if i < 6 && mm > 5 {
				t.Fatal("moved before SteamVR")
			}
		case "twice":
			if i >= 20 {
				due = 24
			}
		case "neither", "recenter":
			due = 499
		}
		if i >= due {
			worst = math.Max(worst, mm)
		}
		if scene == "neither" && mm > 450 {
			t.Fatal("used an unverified frame")
		}
		if scene == "tiny" && i > 155 && a.Say() != align.Aligned {
			t.Fatal("lost a good match on a change below tracking noise")
		}
	}
	if frames && scene == "slip" {
		// Supply a new measurement after the last snapshot. The simulator
		// cannot decide when a real camera will see the stations again.
		a.Hear(r.Answer(layout))
		room, poses := r.HeadsInHeadset(now, now+.02)
		a.Hear(link.Heads{Room: room, Poses: poses, Local: &local})
		now += .02
		a.Step(now)
		worst = r.Off() * 1000
		t.Logf("after a new station measurement: %.1f mm", worst)
	}
	if frames && (worst > 5 || a.Say() != align.Aligned) {
		t.Errorf("worst after deadline %.1f mm, ended %s", worst, a.Say())
	}
	// The record describes the streamer even when station positions were wrong.
	follows, known := store.Open(path).Local("test", "sim PICO Space Pro")
	changed := frames && scene != "ordinary" && scene != "recenter" && scene != "tiny"
	if known != changed || known && follows != (scene != "world" && scene != "neither") {
		t.Errorf("unexpected stream history: follows %t, known %t", follows, known)
	}
	return out
}
