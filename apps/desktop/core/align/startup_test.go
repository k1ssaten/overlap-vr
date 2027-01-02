package align

import (
	"fmt"
	"math"
	"math/rand/v2"
	"slices"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

type motion struct {
	name                   string
	sway, yaw, pitch, roll float64 // m, degrees
}

var motions = []motion{
	{"quiet", .01, 6, 3, 1},
	{"standing", .075, 22, 9, 3},
	{"play", .19, 37, 15, 5},
	{"little turn", .055, 2, 1.5, .8},
}

// Exact station alignment isolates the head match. Measure the move sent to the driver,
// including the delay while the mover glides and any old answer that stays in force.
type stream struct {
	vr.Frame
	world, shown   geo.Move
	own            []match.Pose
	head           func(float64) geo.Move
	learned, wrong match.Offset
}

func (s *stream) Poll() (vr.Frame, error)        { f := s.Frame; s.Heads = nil; return f, nil }
func (s *stream) Move(m geo.Move, on bool) error { s.shown = m; return nil }
func (s *stream) Moved() (geo.Move, bool)        { return geo.Still, false }
func (s *stream) Close()                         {}

const epoch = 100.0

func recording(seed uint64, m motion) stream {
	rng := rand.New(rand.NewPCG(seed, 83))
	noise := func(sd float64) geo.V3 {
		return geo.V3{rng.NormFloat64() * sd, rng.NormFloat64() * sd, rng.NormFloat64() * sd}
	}
	s := stream{world: geo.Move{Q: geo.Yaw(6*rng.Float64() - 3), P: noise(.7)}, shown: geo.Still}
	s.Streamer = "stream"
	s.Devices = []vr.Device{
		{Kind: vr.Station, Serial: "base", Valid: true, Pose: geo.Still},
		{Kind: vr.Station, Serial: "other", Valid: true, Pose: geo.Move{Q: geo.One, P: geo.V3{3}}},
	}
	x, y, z := smooth(rng, .33, m.sway), smooth(rng, .3, m.sway*.2), smooth(rng, .27, m.sway)
	yaw, pitch, roll := smooth(rng, .34, geo.Rad(m.yaw)), smooth(rng, .41, geo.Rad(m.pitch)), smooth(rng, .37, geo.Rad(m.roll))
	s.head = func(t float64) geo.Move {
		q := geo.Yaw(yaw(t)).Mul(geo.FromVec(geo.V3{pitch(t) - .13, 0, roll(t)}))
		return geo.Move{Q: q, P: geo.V3{x(t), 1.5 + y(t), z(t)}.Add(q.Rot(geo.V3{0, .1, -.09}))}
	}
	off := []match.Offset{
		{Lead: .04},
		{P: noise(.003), Turn: noise(.002), Lead: .02},
		{P: geo.V3{0, -.003, -.051}, Turn: geo.V3{.01}, Lead: .045},
		{P: geo.V3{.003, .025, -.075}, Turn: geo.V3{.035, -.003, .002}, Lead: .055},
	}[seed%4]
	s.learned = match.Offset{P: off.P.Add(noise(.0015)), Turn: off.Turn.Add(noise(.0008)), Lead: off.Lead + rng.NormFloat64()*.006}
	s.wrong = off
	// Include a change along the least observable axis, without a telltale change of lead.
	if seed/4%2 == 0 {
		s.wrong.P[1] -= .04
	} else {
		s.wrong.P[2] += .055
		s.wrong.Turn[0] -= .02
		s.wrong.Lead -= .035
	}

	phase := rng.Float64() * 2 * math.Pi
	for i := range 90 * 30 {
		t := float64(i) / 90
		p := s.head(t)
		clock := .01 * math.Sin(phase+t*.032)
		s.own = append(s.own, match.Pose{T: epoch + t + clock, P: p.P.Add(noise(.00024)), Q: p.Q.Mul(geo.FromVec(noise(.0004)))})
	}
	hz := []int{24, 60, 90}[seed%3]
	lag := rng.Float64() * .012
	stall := .7 + rng.Float64()*2
	for i := range hz * 30 {
		t := float64(i) / float64(hz)
		at := epoch + t
		if t >= stall && t < stall+.12 {
			if seed%2 == 0 {
				p := s.Heads[len(s.Heads)-1]
				p.T = at
				s.Heads = append(s.Heads, p)
			}
			continue
		}
		if t >= stall+.12 {
			stall += 2 + rng.Float64()*3
		}
		// Smooth two frames, then extrapolate with a jittery prediction horizon.
		a, b := s.head(t-2*lag), s.head(t)
		p := a.P.Mix(b.P, .5)
		q := a.Q.Mix(b.Q, .5)
		a, b = s.head(t-lag-.01), s.head(t-lag+.01)
		l := off.Lead + .0015*rng.NormFloat64()
		q = q.Mul(geo.FromVec(a.Q.Inv().Mul(b.Q).Vec().Mul(l / .02)))
		p = p.Add(b.P.Sub(a.P).Mul(l / .02)).Add(q.Rot(off.P))
		s.Heads = append(s.Heads, match.Pose{T: at, P: s.world.At(p.Add(noise(.00026))), Q: s.world.Q.Mul(q).Mul(geo.FromVec(off.Turn)).Mul(geo.FromVec(noise(.0013)))})
	}
	return s
}

type outcome struct {
	first        float64
	mm           [4]float64
	bad, aligned int
	prompt       bool
}

func (s stream) run(prior *match.Offset) outcome {
	a := New()
	a.Open = func() (vr.Runtime, error) { return &s, nil }
	st := &store{offsets: map[string]match.Offset{}, rooms: map[string]string{}}
	a.Store = st
	if prior != nil {
		st.KeepOffset("model | stream", *prior)
	}
	a.Hear(link.Connected{Hello: link.Hello{Model: "model"}})
	a.Hear(link.Answer{Room: "room", Stations: []link.Placed{{ID: "base", Q: geo.One}, {ID: "other", Q: geo.One, P: geo.V3{3}}}})
	heads := s.Heads
	s.Heads = nil
	var out outcome
	out.first = math.Inf(1)
	for tick := 0; tick <= 30*50; tick++ {
		t := float64(tick) / 50
		for len(s.own) > 0 && s.own[0].T <= epoch+t-.02 {
			a.match.Headset.Add(s.own[0])
			s.own = s.own[1:]
		}
		n := 0
		for n < len(heads) && heads[n].T <= epoch+t {
			n++
		}
		s.Heads, heads = heads[:n], heads[n:]
		a.Step(epoch + t)
		if a.say == Turn && t <= 4 {
			out.prompt = true
		}
		if a.say != Aligned {
			continue
		}
		h := s.head(t)
		worst := 0.0
		for _, d := range []geo.V3{{-.4, -.5, -.4}, {.4, -.5, -.4}, {0, -.68, .14}, {-.14, -1.42, .02}, {.15, -1.42, .06}} {
			p := h.P.Add(d)
			worst = max(worst, s.shown.At(p).Dist(s.world.At(p)))
		}
		if worst <= .01 {
			out.first = min(out.first, t)
		}
		out.aligned++
		if worst > .02 {
			out.bad++
		}
		for j, sec := range []int{3, 5, 10, 30} {
			if tick == sec*50 {
				out.mm[j] = worst * 1e3
			}
		}
	}
	return out
}

func TestStartupWithAnotherStreamersOffset(t *testing.T) {
	for i, m := range motions {
		s := recording(uint64(i), m)
		r := s.run(&s.wrong)
		if r.bad > 0 || r.first > 4 || r.prompt || r.mm[3] > 10 {
			t.Errorf("%s: %+v", m.name, r)
		}
	}
}

func TestFirstPlacementTakesOneStep(t *testing.T) {
	b := newBench(t, 29)
	b.room.Ceiling()
	b.connect()
	b.run(8, nil)
	if _, on := b.a.runtime.Moved(); on {
		t.Fatal("moved before the headset placed the stations")
	}
	b.look()
	b.run(.02, nil)
	b.want(Aligned, 6)

	// SteamVR keeps the last move while the desktop app is closed.
	for _, shift := range []geo.Move{
		{Q: geo.Yaw(2), P: geo.V3{0, -.6}},
		{Q: geo.One, P: geo.V3{0, .04}},
	} {
		old, _ := b.a.runtime.Moved()
		b.room.RecenterBy(shift)
		b.start()
		b.connect()
		b.run(8, nil)
		if got, on := b.a.runtime.Moved(); !on || got != old {
			t.Fatal("lost the last move while waiting for the stations")
		}
		b.look()
		b.run(.02, nil)
		b.want(Aligned, 6)
	}
}

func TestSwitchingStreamsDropsTheOldWorld(t *testing.T) {
	a := New()
	a.Store = &store{offsets: map[string]match.Offset{}, rooms: map[string]string{}}
	a.streamer, a.sure, a.near = "old", true, .002
	a.mover.aim(geo.Still, geo.V3{})
	a.match.SteamVR.Add(match.Pose{T: 1, Q: geo.One})
	a.runtime = &stream{Frame: vr.Frame{Streamer: "new", Heads: []match.Pose{{T: 2, Q: geo.One}}}}
	a.poll()
	p, ok := a.match.SteamVR.Last()
	if a.sure || a.mover.on || !ok || a.match.SteamVR.Len() != 1 || p.T != 2 {
		t.Fatalf("sure %v, moving %v, last %v, poses %d", a.sure, a.mover.on, p, a.match.SteamVR.Len())
	}
}

// Run with go test ./core/align -run '^$' -bench '^BenchmarkStartup$' -benchtime=1x -v.
// Missing times count as infinity. Error percentiles are conditional on Aligned.
func BenchmarkStartup(b *testing.B) {
	summary := func(v []float64) string {
		if len(v) == 0 {
			return "-"
		}
		slices.Sort(v)
		return fmt.Sprintf("%.1f/%.1f (%d)", v[(len(v)-1)/2], v[(len(v)*95-1)/100], len(v))
	}
	for range b.N {
		for _, m := range motions {
			var times []float64
			var errors [4][]float64
			var bad, aligned, fail [3]int
			for seed := range uint64(40) {
				s := recording(seed, m)
				for k, p := range []*match.Offset{nil, &s.learned, &s.wrong} {
					r := s.run(p)
					times = append(times, r.first)
					bad[k] += r.bad
					aligned[k] += r.aligned
					if r.bad > 0 {
						fail[k]++
					}
					for j, e := range r.mm {
						if e > 0 {
							errors[j] = append(errors[j], e)
						}
					}
				}
			}
			b.Logf("%s: s %s, mm %s %s %s %s, bad ticks %v of %v, bad sessions %v", m.name, summary(times), summary(errors[0]), summary(errors[1]), summary(errors[2]), summary(errors[3]), bad, aligned, fail)
		}
	}
}

// The streamer can settle on its room while the very first match is still accumulating poses.
func TestRecenterBeforeTheFirstMatch(t *testing.T) {
	for _, seconds := range []float64{1.6, 1.72, 1.85, 1.96} {
		b := newBench(t, 41)
		b.connect()
		b.run(seconds, nil)
		b.look()
		b.room.RecenterBy(geo.Move{Q: geo.One, P: geo.V3{.3}})
		start, wrong, back := b.now, 0., 0.
		b.run(4, func() {
			v := b.a.View()
			if b.room.Off() > .05 && (v.Say == Aligned || v.Hold.On || b.pc.Say == string(Aligned)) {
				wrong += .02
			}
			if back == 0 && v.Say == Aligned && b.room.Off() < .005 {
				back = b.now - start
			}
		})
		t.Logf("at %.2fs: false confirmation %.2fs, back at %.2fs", seconds, wrong, back)
		if wrong != 0 || back == 0 {
			t.Error("first match used poses before the recenter")
		}
	}
}
