package align

import (
	"math"
	"math/rand/v2"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// One foot stays planted while the other rolls or takes a short step.
// Vary the start of the stride, tracking noise and facing direction.
func smallSteps(scene string, seed uint64, sample int) (match.Pose, []vr.Device) {
	r := rand.New(rand.NewPCG(seed, 4))
	eye := 1.6
	// Instep heights and forward offsets in metres, independent of eye height.
	mount, forward := .06+.04*r.Float64(), .12+.06*r.Float64()
	rise := .012 + .012*r.Float64()
	floorError := .015
	if seed%2 == 0 {
		floorError = -.015
	}
	switch scene {
	case "short":
		eye = 1.35
	case "tall":
		eye, mount, rise, floorError = 1.95, .06, .012, -.015
	case "seated":
		eye = 1.1
	case "ankle":
		mount, forward = .18, 0
	case "instep":
		mount, forward = .10, .18
	case "knees":
		mount = .44
	case "desk":
		mount = .80
	case "floor", "outliers":
		mount = .05
	}
	t := float64(sample) / 10
	cycle := 3 + 4*r.Float64()
	phase, yaw := t/cycle+r.Float64(), r.Float64()*2*math.Pi
	body := func(x float64) geo.Move {
		if scene == "turn" || scene == "busy" {
			return geo.Move{Q: geo.Yaw(yaw + .48*x)}
		}
		m := geo.Move{Q: geo.Yaw(yaw)}
		if scene != "shift" && scene != "still" && scene != "seated" {
			m.P = m.Q.Rot(geo.V3{0, 0, -.09 * x})
		}
		return m
	}
	m := body(phase)
	if scene != "still" {
		m.P = m.At(geo.V3{.022 * math.Sin(2*math.Pi*phase)})
	}
	head := match.Pose{T: 10 + t, P: m.At(geo.V3{0, eye}), Q: m.Q}
	noise := rand.New(rand.NewPCG(seed, 5))
	r = rand.New(rand.NewPCG(seed, uint64(sample)))
	var devices []vr.Device
	for i, sign := range []float64{-1, 1} {
		shown, hand := true, geo.V3{sign * .2, .68, -.1}.Mul(eye)
		switch scene {
		case "one-hand":
			shown = i == 0
		case "occlusion":
			shown = i == 0 || sample%30 >= 3
		case "busy": // in front of the body, behind it or on a table most of the time
			shown = sample%40 < 14
		case "hanging": // both arms straight down
			hand = geo.V3{sign * .16, .46, 0}.Mul(eye)
		}
		if shown {
			devices = append(devices, vr.Device{Kind: vr.Controller, Role: i + 1, Valid: true, T: head.T,
				Pose: geo.Move{P: m.At(hand)}})
		}
		land := math.Floor(phase-float64(i)*.5) + float64(i)*.5
		step := max(0, 1-(land+1-phase)*cycle/.9)
		at := body(land + .35 + step*step*(3-2*step))
		lift := math.Sin(math.Pi * step)
		pos := at.At(geo.V3{sign * .09 * eye, mount + rise*lift, -forward - .02*lift})
		switch scene {
		case "still", "floor", "desk", "outliers":
			pos = body(0).At(geo.V3{sign * .09 * eye, mount, -forward})
			if scene == "outliers" && sample%20 == 10*i {
				pos[1] += .03
			}
		case "one-floor":
			if i == 0 {
				pos = body(0).At(geo.V3{-.09 * eye, .05, -forward})
			}
		case "cross":
			x := min(1, max(0, t/1.5-float64(i)))
			pos = body(0).At(geo.V3{sign * .09 * eye * math.Cos(math.Pi*x), mount + .04*math.Sin(math.Pi*x), sign*.06 - forward})
		}
		pos[1] += floorError
		pos = pos.Add(geo.V3{r.NormFloat64(), r.NormFloat64(), r.NormFloat64()}.Mul(.0006))
		devices = append(devices, vr.Device{Kind: vr.Tracker, Index: i + 6, Serial: []string{"a", "b"}[i], Valid: true, T: head.T,
			Pose: geo.Move{P: pos, Q: at.Q}})
	}
	if scene == "busy" {
		// The belt clip can sit anywhere on the waist, in any direction.
		mount := geo.FromVec(geo.V3{3 * noise.Float64(), 3 * noise.Float64(), 3 * noise.Float64()})
		devices = append(devices, vr.Device{Kind: vr.Tracker, Index: 5, Serial: "w", Valid: true, T: head.T,
			Pose: geo.Move{P: m.At(geo.V3{0, .58 * eye, -.1}), Q: m.Q.Mul(mount)}})
	}
	return head, devices
}

func TestSmallSteps(t *testing.T) {
	for _, scene := range []string{"still", "shift", "slow", "turn", "seated", "floor", "one-floor", "outliers", "knees", "desk", "cross",
		"ankle", "instep", "short", "tall", "one-hand", "occlusion", "busy", "hanging", "pause"} {
		t.Run(scene, func(t *testing.T) {
			want := false
			switch scene {
			case "shift", "slow", "turn", "ankle", "instep", "short", "tall", "occlusion", "busy", "hanging":
				want = true
			}
			times := map[int]int{}
			wrong := 0
			left, right := hashed("a"), hashed("b")
			for seed := uint64(1); seed <= 100; seed++ {
				a := New()
				a.Store, a.say, a.place, a.state.Floor = &store{}, Aligned, geo.Still, new(0.)
				if scene == "busy" {
					a.Store = &store{parts: map[string]string{hashed("w"): PartWaist}}
				}
				first := 0
				for n := 1; n <= 240; n++ {
					head, devices := smallSteps(scene, seed, n)
					a.now, a.top, a.frame.Devices = head.T, head.P[1], devices
					a.match.Headset.Add(head)
					if scene != "pause" || n%80 < 50 {
						a.match.SteamVR.Add(head)
					}
					a.identifyTrackers()
					l, r := a.parts.known[left], a.parts.known[right]
					// Breaks in the stream may cost the names, but never make them wrong.
					never := !want && scene != "pause"
					if (l != "" && (never || l != PartLeftFoot)) || (r != "" && (never || r != PartRightFoot)) {
						wrong++
						break
					}
					if l != "" && r != "" && first == 0 {
						first = n
					}
				}
				times[first]++
			}
			t.Logf("first pair (100 ms) %v, wrong %d", times, wrong)
			if wrong != 0 || want && times[0] != 0 {
				t.Error("unreliable foot assignment")
			}
		})
	}
}
