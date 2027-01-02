package align

import (
	"math"
	"math/rand/v2"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// Real step widths, loose clips, swinging arms, busy hands and lost poses. Small rooms allow only steps on the spot.
func TestFeetInHardWalks(t *testing.T) {
	type gait struct {
		name                      string
		half, stride, cycle       float64 // m, m, s
		path                      string
		lost, hands, slip, mounts float64
		noWaist, calf             bool
	}
	for _, g := range []gait{
		{name: "back and forth", half: .05, stride: .5, cycle: 1.2, path: "line", hands: .4},
		{name: "3 cm beside the middle", half: .03, stride: .5, cycle: 1.2, path: "line", hands: .4},
		{name: "small circle", half: .05, stride: .3, cycle: 1.3, path: "circle", hands: .4},
		{name: "on the spot", half: .05, stride: 0, cycle: 1.2, path: "spot", hands: .4},
		{name: "on the spot, arms hang", half: .05, stride: 0, cycle: 1.2, path: "spot", hands: 1},
		{name: "turn on the spot", half: .06, stride: .1, cycle: 1.4, path: "turn", hands: .4},
		{name: "side steps", half: .10, stride: .3, cycle: 1.4, path: "side", hands: .4},
		{name: "on the calves", half: .06, stride: .4, cycle: 1.2, path: "line", hands: .4, calf: true},
		{name: "every fifth pose lost", half: .05, stride: .5, cycle: 1.2, path: "line", hands: .4, lost: .2},
		{name: "no waist, busy hands", half: .05, stride: .5, cycle: 1.2, path: "line", hands: .4, noWaist: true},
		{name: "no waist, arms swing", half: .05, stride: .5, cycle: 1.2, path: "line", hands: 1, noWaist: true},
		{name: "belt turned by 90 deg", half: .05, stride: .5, cycle: 1.2, path: "line", hands: .4, slip: math.Pi / 2},
		{name: "seated", half: .1, stride: 0, cycle: 2, path: "sit", hands: .6},
		{name: "still", half: .08, stride: 0, cycle: 0, path: "still", hands: .8},
	} {
		right, wrong, slowest := 0, 0, 0
		for seed := uint64(1); seed <= 100; seed++ {
			r := rand.New(rand.NewPCG(seed, 9))
			eye := 1.4 + .5*r.Float64()
			if g.path == "sit" {
				eye = 1.1
			}
			yaw0, phase0 := r.Float64()*2*math.Pi, r.Float64()
			mount := geo.FromVec(geo.V3{3 * r.Float64(), 3 * r.Float64(), 3 * r.Float64()})
			high, ahead := .06+.05*r.Float64(), .1*r.Float64()
			if g.calf {
				high = .19 + .06*r.Float64()
			}
			axisErr := geo.Rad(20*r.Float64() - 10)
			parts := map[string]string{}
			if !g.noWaist {
				parts[hashed("w")] = PartWaist
			}
			a := New()
			a.Store, a.say, a.place, a.state.Floor = &store{parts: parts}, Aligned, geo.Still, new(0.)
			body := func(s float64) geo.Move {
				switch g.path {
				case "line":
					// back and forth over 1.6 m with a turn at each end
					way := math.Mod(s*2*g.stride, 3.2)
					q, x := geo.Yaw(yaw0), way
					if way > 1.6 {
						x = 3.2 - way
						q = geo.Yaw(yaw0 + math.Pi)
					}
					return geo.Move{Q: q, P: geo.Yaw(yaw0).Rot(geo.V3{0, 0, -x})}
				case "circle":
					an := s * 2 * g.stride / .5
					return geo.Move{Q: geo.Yaw(yaw0 + an), P: geo.Yaw(yaw0 + an).Rot(geo.V3{-.5, 0, 0})}
				case "turn":
					return geo.Move{Q: geo.Yaw(yaw0 + s*.7)}
				case "side":
					return geo.Move{Q: geo.Yaw(yaw0), P: geo.Yaw(yaw0).Rot(geo.V3{.5 * math.Sin(s*.6), 0, 0})}
				}
				return geo.Move{Q: geo.Yaw(yaw0)}
			}
			first := 0
			for n := 1; n <= 400; n++ {
				tm := float64(n) / 10
				s := phase0
				if g.cycle > 0 {
					s += tm / g.cycle
				}
				m := body(s)
				sway := .02 * math.Sin(2*math.Pi*s)
				head := match.Pose{T: 10 + tm, P: m.At(geo.V3{sway + .01*r.NormFloat64(), eye - .015*math.Abs(math.Sin(2*math.Pi*s)), -.03}), Q: m.Q.Mul(geo.Yaw(.3 * math.Sin(tm*.9)))}
				var devices []vr.Device
				beside := math.Mod(tm+phase0*10, 10) < 10*g.hands
				for i, sign := range []float64{-1, 1} {
					hand := geo.V3{.02 * sign, .75 * eye, -.35}
					if beside {
						swing := .15 * math.Sin(2*math.Pi*s+float64(i)*math.Pi)
						hand = geo.Yaw(axisErr).Rot(geo.V3{sign * .24, .48 * eye, swing})
					}
					devices = append(devices, vr.Device{Kind: vr.Controller, Role: i + 1, Valid: true, T: head.T, Pose: geo.Move{P: m.At(hand)}})
				}
				for i, sign := range []float64{-1, 1} {
					// planted for 60 % of the cycle, then swings to the next place
					ph := s + float64(i)*.5
					k := math.Floor(ph)
					f := ph - k
					x, lift := 0., 0.
					if f > .6 && g.cycle > 0 && g.path != "sit" {
						u := (f - .6) / .4
						x, lift = u*u*(3-2*u), math.Sin(math.Pi*u)
					}
					at := func(kk float64) geo.V3 {
						return body(kk - float64(i)*.5 + .3).At(geo.V3{sign*g.half + .01*math.Sin(kk*7+float64(seed)), 0, -ahead})
					}
					p := at(k).Mix(at(k+1), x)
					p[1] = high + .06*lift + .001*r.NormFloat64()
					if g.path == "sit" {
						p = m.At(geo.V3{sign * g.half, high, -.35})
					}
					if r.Float64() < g.lost {
						continue
					}
					devices = append(devices, vr.Device{Kind: vr.Tracker, Index: 6 + i, Serial: []string{"b", "a"}[i], Valid: true, T: head.T, Pose: geo.Move{P: p, Q: m.Q}})
				}
				if !g.noWaist {
					q := m.Q.Mul(geo.Yaw(.12 * math.Sin(2*math.Pi*s))).Mul(mount)
					if n > 200 {
						q = m.Q.Mul(geo.Yaw(g.slip)).Mul(mount)
					}
					devices = append(devices, vr.Device{Kind: vr.Tracker, Index: 5, Serial: "w", Valid: true, T: head.T, Pose: geo.Move{P: m.At(geo.V3{sway, .6 * eye, -.12}), Q: q}})
				}
				a.now, a.top, a.frame.Devices = head.T, math.Max(a.top, eye), devices
				a.match.Headset.Add(head)
				a.match.SteamVR.Add(head)
				a.identifyTrackers()
				l, rr := a.parts.known[hashed("b")], a.parts.known[hashed("a")]
				if l == PartRightFoot || rr == PartLeftFoot {
					wrong++
				}
				if first == 0 && l == PartLeftFoot && rr == PartRightFoot {
					first = n
				}
			}
			if first != 0 {
				right++
				slowest = max(slowest, first)
			}
		}
		t.Logf("%s: %d of 100, the slowest after %.1f s, wrong samples %d", g.name, right, float64(slowest)/10, wrong)
		want := 100
		if g.path == "sit" || g.path == "still" {
			want = 0 // nothing shows that they are worn
		}
		if wrong != 0 || right != want {
			t.Errorf("%s: feet named for %d of 100, %d wrong samples", g.name, right, wrong)
		}
	}
}
