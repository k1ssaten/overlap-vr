package align

import (
	"math"
	"slices"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/sim"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// Count the final label of each tracker once. The minimum also catches a
// classifier that avoids mistakes by leaving every wearable unnamed.
func TestPartScenarios(t *testing.T) {
	for _, test := range []struct {
		scene      string
		minCorrect int
	}{
		{"standing", 80}, {"still", 0}, {"walking", 290}, {"gen1", 290},
		{"seated", 0}, {"lying", 0}, {"crossed", 80}, {"cross-during-play", 290},
		{"desk", 0}, {"walk-by-desk", 190}, {"put-down", 190},
		{"swap-feet", 290}, {"swap-waist", 290}, {"one-hand", 95}, {"no-hands", 95},
		{"one-waist", 95}, {"one-foot", 95}, {"two-feet", 190}, {"waist-and-foot", 190},
		// Real feet pass 5 cm beside the middle, and the hands are not a perfect axis of the body.
		{"narrow", 290}, {"narrow-swap", 290}, {"tightrope", 95},
	} {
		t.Run(test.scene, func(t *testing.T) {
			correct, blank, wrong := 0, 0, 0
			times := map[int]int{}
			for seed := uint64(1); seed <= 100; seed++ {
				a, first := partScene(t, seed, test.scene)
				times[first]++
				for _, d := range a.frame.Devices {
					if d.Kind != vr.Tracker {
						continue
					}
					got := a.parts.known[hashed(d.Serial)]
					switch {
					case got == "":
						blank++
					case got == expectedPart(test.scene, d.Index):
						correct++
					default:
						wrong++
					}
				}
			}
			t.Logf("correct %d, blank %d, wrong %d, first pair (100 ms) %v", correct, blank, wrong, times)
			if wrong != 0 || correct < test.minCorrect {
				t.Error("unreliable assignment")
			}
		})
	}
}

func expectedPart(scene string, index int) string {
	switch scene {
	case "still", "seated", "lying":
		return ""
	case "crossed", "cross-during-play":
		return map[int]string{5: "waist", 6: "rightFoot", 7: "leftFoot"}[index]
	case "desk", "walk-by-desk", "put-down":
		if index == 5 {
			return ""
		}
	}
	return map[int]string{5: "waist", 6: "leftFoot", 7: "rightFoot"}[index]
}

// Use the simulated station correspondence to isolate classification from the solver.
func partScene(t *testing.T, seed uint64, scene string) (*Aligner, int) {
	first, samplesSeen := 0, 0
	now := 100.
	r := sim.New(seed, func() float64 { return now })
	switch scene {
	case "gen1", "seated", "lying", "still":
		r.Stage(scene)
	case "desk", "walk-by-desk":
		r.Desk(5)
		r.Walk(geo.V3{.9}, 1)
		now++
	}
	switch scene {
	case "standing", "still", "seated", "lying", "crossed", "desk":
	default:
		r.Pace()
	}
	v, err := r.SteamVR()
	if err != nil {
		t.Fatal(err)
	}
	defer v.Close()
	poll := func() vr.Frame {
		f, err := v.Poll()
		if err != nil {
			t.Fatal(err)
		}
		return f
	}
	var layout link.Layout
	var from, to []geo.Move
	for _, d := range poll().Devices {
		if d.Kind == vr.Station {
			layout.Stations = append(layout.Stations, link.Placed{ID: d.Serial})
			from = append(from, d.Pose)
		}
	}
	for _, s := range r.Answer(layout).Stations {
		to = append(to, s.Pose())
	}
	a := New()
	a.Store, a.say = &store{}, Aligned
	a.place, _ = geo.FitPoses(from, to)
	a.state.Floor = new(r.Floor())
	absent := func(d vr.Device) bool {
		switch scene {
		case "one-hand":
			return d.Index == 3
		case "no-hands":
			return d.Kind == vr.Controller
		case "one-waist":
			return d.Kind == vr.Tracker && d.Index != 5
		case "one-foot":
			return d.Kind == vr.Tracker && d.Index != 6
		case "two-feet":
			return d.Index == 5
		case "waist-and-foot":
			return d.Index == 7
		}
		return false
	}
	run := func(samples, swap int) {
		for range samples {
			before := now
			now += .1
			_, heads := r.HeadsInHeadset(before, now)
			f := poll()
			if swap != 0 {
				// Swap identities with the right foot, leaving both paths intact.
				i := slices.IndexFunc(f.Devices, func(d vr.Device) bool { return d.Index == swap })
				j := slices.IndexFunc(f.Devices, func(d vr.Device) bool { return d.Index == 7 })
				f.Devices[i].Serial, f.Devices[j].Serial = f.Devices[j].Serial, f.Devices[i].Serial
			}
			narrow(f.Devices, scene, seed, r, now)
			f.Devices = slices.DeleteFunc(f.Devices, absent)
			for _, h := range heads {
				a.top = math.Max(a.top, h.P[1])
				a.match.Headset.Add(h)
			}
			a.match.SteamVR.Add(f.Heads[len(f.Heads)-1])
			a.now, a.frame = now, f
			a.identifyTrackers()
			samplesSeen++
			if first == 0 && owner(a.parts.known, PartLeftFoot) != "" && owner(a.parts.known, PartRightFoot) != "" {
				first = samplesSeen
			}
		}
	}
	if scene == "crossed" {
		run(120, 6)
		return a, first
	}
	run(120, 0)
	switch scene {
	case "cross-during-play", "swap-feet", "swap-waist", "put-down", "narrow-swap":
		if len(a.parts.known) != 3 {
			t.Fatalf("seed %d: incomplete assignment before the change", seed)
		}
	default:
		return a, first
	}
	switch scene {
	case "cross-during-play":
		run(60, 6)
	case "swap-feet", "narrow-swap":
		run(160, 6)
	case "swap-waist":
		run(160, 5)
	case "put-down":
		r.Desk(5)
		run(160, 0)
	}
	return a, first
}

// narrow brings the feet as close to the middle of the body as in a real walk, and turns the hands.
func narrow(devices []vr.Device, scene string, seed uint64, r *sim.Room, now float64) {
	beside := .05
	switch scene {
	case "tightrope":
		beside = 0
	case "narrow", "narrow-swap":
	default:
		return
	}
	waist := devices[slices.IndexFunc(devices, func(d vr.Device) bool { return d.Index == 5 })].Pose.P
	side := r.Aside()
	turn := geo.Yaw(geo.Rad(float64(seed%25) - 12))
	for i := range devices {
		d := &devices[i]
		switch d.Index {
		case 6, 7:
			sign := float64(d.Index*2 - 13)
			off := d.Pose.P.Sub(waist).Dot(side)
			d.Pose.P = d.Pose.P.Add(side.Mul(sign*beside - off + .02*math.Sin(now*2.1+float64(seed))))
		case 3, 4:
			d.Pose.P = waist.Add(turn.Rot(d.Pose.P.Sub(waist)))
		}
	}
}

// The same walk must not teach a label from a stale or provisional picture.
func TestPartEvidence(t *testing.T) {
	for _, test := range []string{"short", "tall", "lifted", "sat-down", "no-floor", "rough", "stale-head", "stale-tracker", "invalid", "duplicate", "knee", "elbow", "chest"} {
		t.Run(test, func(t *testing.T) {
			a := New()
			height := 1.35
			if test == "tall" {
				height = 1.95
			}
			a.Store, a.say, a.place = &store{}, Aligned, geo.Still
			a.state.Floor, a.top = new(0.), height
			if test == "lifted" || test == "sat-down" {
				height, a.top = 1.65, 2.0
				if test == "sat-down" {
					height, a.top = 1.1, 1.65
				}
				// The last pose before alignment must not decide a whole walk.
				a.match.Headset.Add(match.Pose{T: 9.9, P: geo.V3{0, a.top}, Q: geo.One})
			}
			for n := range 80 {
				a.now = 10 + float64(n)/10
				head := match.Pose{T: a.now, P: geo.V3{0, height, .01 * float64(n)}, Q: geo.One}
				a.match.SteamVR.Add(head)
				if test == "stale-head" {
					head.T -= .3
				}
				a.match.Headset.Add(head)
				device := func(x, y float64) vr.Device {
					return vr.Device{Kind: vr.Tracker, Valid: true, Serial: "wearable", T: a.now, Pose: geo.Move{Q: geo.One, P: geo.V3{x * height, y * height, head.P[2]}}}
				}
				left, right, tracker := device(-.2, .65), device(.2, .65), device(0, .55)
				left.Kind, left.Role = vr.Controller, 1
				right.Kind, right.Role = vr.Controller, 2
				a.frame.Devices = []vr.Device{left, right}
				switch test {
				case "no-floor":
					a.state.Floor = nil
				case "rough":
					a.say = Rough
				case "stale-tracker":
					tracker.T -= .3
				case "invalid":
					tracker.Valid = false
				case "duplicate":
					second := tracker
					second.Serial = "second"
					a.frame.Devices = append(a.frame.Devices, second)
				case "knee":
					tracker = device(-.1, .3)
				case "elbow":
					tracker = device(.18, .6)
				case "chest":
					tracker = device(0, .8)
				}
				a.frame.Devices = append(a.frame.Devices, tracker)
				a.identifyTrackers()
			}
			if test == "short" || test == "tall" || test == "lifted" {
				if a.parts.known[hashed("wearable")] != "waist" {
					t.Fatal("did not scale with eye height")
				}
			} else if len(a.parts.known) != 0 {
				t.Fatal("learned from unreliable evidence")
			}
		})
	}
}
