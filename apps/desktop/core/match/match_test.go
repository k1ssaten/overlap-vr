package match

import (
	"math"
	"math/rand/v2"
	"slices"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// wave is a smooth random movement: a sum of slow sines with the wanted size (rms).
func wave(rng *rand.Rand, hz, size float64) func(t float64) float64 {
	type part struct{ a, f, p float64 }
	parts := make([]part, 12)
	sum := 0.0
	for i := range parts {
		f := 0.03 + rng.Float64()*2*hz
		a := math.Exp(-(f / hz) * (f / hz))
		parts[i] = part{a, 2 * math.Pi * f, rng.Float64() * 7}
		sum += a * a / 2
	}
	return func(t float64) float64 {
		v := 0.0
		for _, p := range parts {
			v += p.a * math.Sin(p.f*t+p.p)
		}
		return v * size / math.Sqrt(sum)
	}
}

// habit is how somebody moves: m, and degrees of yaw, pitch and roll (rms).
type habit struct{ m, yaw, pitch, roll float64 }

var habits = map[string]habit{
	"sits almost still": {0.01, 6, 3, 1},
	"sits":              {0.03, 25, 8, 3},
	"stands":            {0.08, 35, 12, 4},
	"walks":             {0.45, 60, 18, 6},
}

func person(rng *rand.Rand, h habit) func(t float64) Pose {
	x, y, z := wave(rng, 0.3, h.m), wave(rng, 0.25, h.m*0.15), wave(rng, 0.3, h.m)
	yaw, pitch, roll := wave(rng, 0.35, geo.Rad(h.yaw)), wave(rng, 0.4, geo.Rad(h.pitch)), wave(rng, 0.3, geo.Rad(h.roll))
	return func(t float64) Pose {
		q := geo.Yaw(yaw(t)).Mul(geo.FromVec(V3{pitch(t) - 0.14})).Mul(geo.FromVec(V3{0, 0, roll(t)}))
		neck := V3{x(t), 1.5 + y(t), z(t)}
		return Pose{t, neck.Add(q.Rot(V3{0, 0.10, -0.09})), q}
	}
}

// scene makes both tracks of one head. The streamer predicts with constant speed over lead seconds.
type scene struct {
	seconds float64
	off     Offset
	world   Move
	scale   float64
	drift   float64
	jump    float64 // SteamVR's world jumps at this time
	jumpBy  Move
}

func (c scene) tracks(rng *rand.Rand, h habit) (vr, own *Track) {
	vr, own = NewTrack(Window+2), NewTrack(Window+2)
	head := person(rng, h)
	noise := func(s float64) V3 { return V3{rng.NormFloat64() * s, rng.NormFloat64() * s, rng.NormFloat64() * s} }
	const hz, start = 90.0, 1000.0
	for i := range int(c.seconds * hz) {
		t := float64(i) / hz
		p := head(t)
		own.Add(Pose{start + t, p.P.Add(noise(0.0005)), p.Q.Mul(geo.FromVec(noise(0.0005)))})
		a, b := head(t-0.01), head(t+0.01)
		v, w := b.P.Sub(a.P).Mul(50), a.Q.Inv().Mul(b.Q).Vec().Mul(50)
		l := c.off.Lead + rng.NormFloat64()*0.001
		pp, pq := p.P.Add(v.Mul(l)), p.Q.Mul(geo.FromVec(w.Mul(l)))
		world := c.world
		if c.drift != 0 {
			world.Q = geo.Yaw(c.drift * t).Mul(world.Q)
		}
		if c.jump > 0 && t > c.jump {
			world = c.jumpBy.Of(world)
		}
		scale := c.scale
		if scale == 0 {
			scale = 1
		}
		at := pp.Add(pq.Rot(c.off.P)).Mul(scale).Add(noise(0.0005))
		vr.Add(Pose{start + t, world.At(at), world.Q.Mul(pq).Mul(geo.FromVec(c.off.Turn))})
	}
	return vr, own
}

var place = Move{Q: geo.Yaw(2.1), P: V3{0.5, -0.1, 2}}

// beside is the largest error around the body.
func beside(got, want Move) float64 {
	e := 0.0
	for _, p := range []V3{{0.4, 0.9, 0.3}, {-0.4, 0.9, -0.3}, {0.2, 0.1, -0.2}} {
		e = max(e, got.At(p).Dist(want.At(p)))
	}
	return e
}

func TestHeadPointAndTurnAreSolvedTogether(t *testing.T) {
	limits := map[string]float64{"sits almost still": 5, "sits": 5, "stands": 4, "walks": 4}
	for name, h := range habits {
		for _, off := range []Offset{{Lead: 0.045}, {P: V3{0, -0.003, -0.051}, Lead: 0.045}, {P: V3{0, 0.03, -0.09}, Turn: V3{0.05}, Lead: 0.02}} {
			var e, near []float64
			states := map[State]int{}
			for seed := range 30 {
				c := scene{seconds: 25, off: off, world: place}
				r := fresh(c.tracks(rand.New(rand.NewPCG(uint64(seed), 1)), h))
				states[r.State]++
				e = append(e, beside(r.World, place)*1000)
				near = append(near, r.Near*1000)
			}
			slices.Sort(e)
			t.Logf("%-18s point %v: median %.1f mm, 90 %% %.1f mm, expected %.1f mm, %v", name, off.P, e[15], e[27], geo.Median(near), states)
			if e[27] > limits[name] {
				t.Errorf("%s: %.1f mm", name, e[27])
			}
		}
	}
}

func fresh(vr, own *Track) Result { return Solve(vr, own, nil) }

func TestTheOffsetOfAnEarlierSessionHelpsAtOnce(t *testing.T) {
	off := Offset{P: V3{0, -0.003, -0.051}, Turn: V3{0.02}, Lead: 0.045}
	learned := off
	learned.P[2] += 0.003
	var with []float64
	for seed := range 30 {
		vr, own := scene{seconds: 3.5, off: off, world: place}.tracks(rand.New(rand.NewPCG(uint64(seed), 2)), habits["sits"])
		r := Solve(vr, own, &learned)
		if r.State != Good {
			t.Errorf("seed %d: %s, expected error %.1f mm", seed, r.State, r.Near*1000)
		}
		with = append(with, beside(r.World, place)*1000)
	}
	slices.Sort(with)
	t.Logf("3.5 s: median %.1f mm, 90 %% %.1f mm", with[15], with[27])
	if with[27] > 6 {
		t.Errorf("90 %%: %.1f mm", with[27])
	}
}

func TestWhatDoesNotMatchIsRefused(t *testing.T) {
	for name, c := range map[string]scene{
		"scale": {seconds: 25, world: place, scale: 1.25},
		"drift": {seconds: 25, world: place, drift: 0.02},
		"tilt":  {seconds: 25, world: Move{Q: geo.FromVec(V3{0.07}), P: V3{1}}},
	} {
		t.Run(name, func(t *testing.T) {
			for seed := range 5 {
				r := fresh(c.tracks(rand.New(rand.NewPCG(uint64(seed), 3)), habits["walks"]))
				if r.State == Good {
					t.Errorf("seed %d is taken: left over %.1f mm %.2f deg", seed, r.RestP*1000, geo.Deg(r.RestR))
				}
			}
		})
	}
	// two different heads
	a, _ := scene{seconds: 25, world: place}.tracks(rand.New(rand.NewPCG(1, 4)), habits["stands"])
	_, b := scene{seconds: 25, world: place}.tracks(rand.New(rand.NewPCG(2, 4)), habits["stands"])
	if r := fresh(a, b); r.State != Rough {
		t.Errorf("another head: %+v", r)
	}
	if r := fresh(NewTrack(9), NewTrack(9)); r.State != NoPoses {
		t.Errorf("no poses: %+v", r)
	}
	vr, own := scene{seconds: 25, world: place}.tracks(rand.New(rand.NewPCG(1, 5)), habit{})
	if r := fresh(vr, own); r.State != NeedMove {
		t.Errorf("a headset on a table: %s, expected error %.1f mm", r.State, r.Near*1000)
	}
}

func TestAJumpOfAWorldStartsAnew(t *testing.T) {
	off := Offset{P: V3{0, -0.003, -0.051}, Lead: 0.045}
	by := Move{Q: geo.Yaw(0.6), P: V3{0.4, 0, -0.3}}
	for seed := range 10 {
		c := scene{seconds: 40, off: off, world: place, jump: 20, jumpBy: by}
		vr, own := c.tracks(rand.New(rand.NewPCG(uint64(seed), 6)), habits["sits"])
		m := New(nil)
		after := by.Of(place)
		back := math.Inf(1)
		i, j := 0, 0
		for now := 1000.0; now < 1040; now += 0.25 {
			for ; i < len(vr.v) && vr.v[i].T <= now; i++ {
				m.SteamVR.Add(vr.v[i])
			}
			for ; j < len(own.v) && own.v[j].T <= now; j++ {
				m.Headset.Add(own.v[j])
			}
			r := m.Step()
			want := place
			if now > 1020 {
				want = after
			}
			if e := beside(r.World, want); r.State == Good && e > 0.02 && (now < 1020 || now > 1021.5) {
				t.Fatalf("seed %d: %.2f s: %.0f mm off and called good", seed, now-1000, e*1000)
			}
			if r.State == Good && now > 1020.5 && beside(r.World, after) < 0.01 {
				back = min(back, now-1020)
			}
		}
		if m.Jumps != 1 || back > 6 {
			t.Errorf("seed %d: %d jumps, right again after %.1f s", seed, m.Jumps, back)
		}
	}
}

func BenchmarkStep(b *testing.B) {
	for _, h := range []string{"sits almost still", "stands", "walks"} {
		b.Run(h, func(b *testing.B) {
			m := New(nil)
			c := scene{seconds: Window, off: Offset{P: V3{0, -.003, -.051}, Lead: .04}, world: place}
			m.SteamVR, m.Headset = c.tracks(rand.New(rand.NewPCG(17, 1)), habits[h])
			for b.Loop() {
				m.Step()
			}
		})
	}
}

func TestAnOldOffsetCannotQualifyAnUnobservableMatch(t *testing.T) {
	// With yaw alone, any vertical point offset can hide in the world shift.
	wrong := Offset{P: V3{0, .04}, Lead: .04}
	m := New(&wrong)
	for i := range 6 * 90 {
		sec := float64(i) / 90
		q := geo.Yaw(.35 * math.Sin(sec*3))
		if sec >= 3 {
			q = q.Mul(geo.FromVec(V3{.15 * math.Sin((sec-3)*4)}))
		}
		p := V3{0, 1.55, 0}.Add(q.Rot(V3{0, .1, -.09}))
		m.Headset.Add(Pose{sec, p, q})
		m.SteamVR.Add(Pose{sec - .04, place.At(p), place.Q.Mul(q)})
		if i == 3*90-1 {
			if r := m.Step(); r.State != NeedMove || r.Near < .02 {
				t.Fatalf("yaw only: %+v", r)
			}
		}
	}
	r := m.Step()
	if r.State != Good || !r.PriorRejected || m.start != nil || beside(r.World, place) > .002 {
		t.Fatalf("with pitch: %+v", r)
	}
	if r.Near != max(r.Hands, r.Hip, r.Feet) || r.Hip <= 0 || r.Feet <= 0 || r.Far <= r.Near {
		t.Fatalf("uncertainties: %+v", r)
	}
}

func TestLocalRecoveryKeepsTheFitAcrossTheGap(t *testing.T) {
	jump := Move{Q: geo.Yaw(.45), P: V3{.454, 0, -.12}}
	c := scene{seconds: 61, off: Offset{P: V3{0, -.003, -.051}, Lead: .042}, world: place, jump: 52, jumpBy: jump}
	vr, own := c.tracks(rand.New(rand.NewPCG(21, 6)), habits["sits"])
	m := New(nil)
	for i, h := range own.v {
		if h.T < 1049 || h.T >= 1053 {
			m.Headset.Add(h)
		}
		m.SteamVR.Add(vr.v[i])
		if h.T == 1049 && m.Step().State != Good {
			t.Fatal("bad pre-loss fit")
		}
	}
	by := place.Inv().Of(jump).Of(place)
	m.Reframe(1053, by)
	got := m.Step()
	if got.State != Good || got.Seconds < 58 || m.Jumps != 0 || beside(got.World, jump.Of(place)) > .005 {
		t.Fatalf("lost the window or applied the jump twice: %+v", got)
	}
}

// The headset supplies fresh data at 90 Hz. A streamer can submit the last sample
// again between updates. The start of the solve window need not be a fresh frame.
func TestRepeatedSubmissionsDoNotHideTheFreshPoses(t *testing.T) {
	for _, lead := range []float64{-.030, .040} {
		c := scene{seconds: 25, off: Offset{Lead: lead}, world: place}
		vr, own := c.tracks(rand.New(rand.NewPCG(24, 4)), habits["sits"])
		repeated := NewTrack(Window)
		for _, p := range vr.v[:most*2] {
			repeated.Add(p)
			p.T += 1.0 / 180
			repeated.Add(p)
		}
		repeated.v = repeated.v[1 : 4*(most-1)+2]
		r := Solve(repeated, own, nil)
		var hand float64
		for _, p := range own.v[:most*2] {
			for _, reach := range []float64{.3, .5, .7} {
				h := p.P.Add(p.Q.Rot(V3{.2, -.1, -reach}))
				hand = max(hand, r.World.At(h).Dist(place.At(h)))
			}
		}
		t.Logf("lead %.1f ms: %s, %d samples, estimated %.2f ms, max hand error %.1f mm", lead*1e3, r.State, r.Samples, r.Offset.Lead*1e3, hand*1e3)
		if r.State != Good || math.Abs(r.Offset.Lead-lead) > .005 || hand > .01 {
			t.Fail()
		}
	}
}

// The user, 2026-12-27: both worlds were the same after a glitch, but the head lay still and the page asked for a turn
// for 28 s. A known match needs no turn. Another world must never pass for the old one.
func TestAKnownMatchComesBackWithAStillHead(t *testing.T) {
	still := habit{0.002, 0.3, 0.2, 0.1}
	off := Offset{P: V3{0, -0.003, -0.051}, Turn: V3{0.01}, Lead: 0.042}
	for _, c := range []struct {
		name string
		by   Move
		same bool
	}{
		{"unchanged", geo.Still, true},
		{"3 cm aside", Move{Q: geo.One, P: V3{0.03}}, false},
		{"2 cm lower", Move{Q: geo.One, P: V3{0, -0.02}}, false},
		{"turned by 2 deg around the head", Move{Q: geo.Yaw(geo.Rad(2))}, false},
	} {
		for seed := range uint64(20) {
			rng := rand.New(rand.NewPCG(seed, 5))
			m := New(nil)
			m.SteamVR, m.Headset = scene{seconds: 30, off: off, world: place}.tracks(rng, habits["stands"])
			if r := m.Step(); r.State != Good {
				t.Fatalf("no first match: %+v", r)
			}
			m.Forget()
			world := place
			if !c.same {
				// Turn around the head: its place alone cannot show the change.
				at := place.At(V3{0, 1.6, 0})
				world = Move{Q: geo.One, P: at}.Of(c.by).Of(Move{Q: geo.One, P: at.Mul(-1)}).Of(place)
			}
			m.SteamVR, m.Headset = scene{seconds: 1, off: off, world: world}.tracks(rng, still)
			r := m.Step()
			if (r.State == Good) != c.same {
				t.Fatalf("%s, seed %d: %s, near %.1f mm", c.name, seed, r.State, r.Near*1e3)
			}
			if c.same && m.Step().State != Good {
				t.Fatal("lost the recovered match while the head was still")
			}
			if c.same && beside(r.World, place) > .006 {
				t.Errorf("%.1f mm off", 1e3*beside(r.World, place))
			}
		}
	}
}

func TestFirstMatchAfterChangingOrigins(t *testing.T) {
	for _, seconds := range []float64{.2, 3} {
		c := scene{seconds: 20, world: place, jump: 20 - seconds, jumpBy: Move{P: V3{.3}, Q: geo.One},
			off: Offset{P: V3{0, -.003, -.051}, Lead: .042}}
		vr, own := c.tracks(rand.New(rand.NewPCG(4, 6)), habits["sits"])
		want := c.jumpBy.Of(place)
		if r := Solve(vr, own, nil); r.State == Good && beside(r.World, want) > .01 {
			t.Errorf("accepted the old origin: %.1f mm off, estimated %.1f mm", 1000*beside(r.World, want), 1000*r.Near)
		}
		m := New(nil)
		m.SteamVR, m.Headset = vr, own
		r := m.Step()
		if (r.State == Good) != (seconds >= first) || r.State == Good && beside(r.World, want) > .01 {
			t.Errorf("after %.1fs in the new room: %+v", seconds, r)
		}
	}
}
