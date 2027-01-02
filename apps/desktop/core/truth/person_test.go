package truth

import (
	"math"
	"math/rand/v2"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// wave is a smooth random movement: a sum of slow sines with this size (rms).
func wave(rng *rand.Rand, hz, size float64) func(t float64) float64 {
	var a, f, p [8]float64
	sum := 0.0
	for i := range a {
		f[i], p[i], a[i] = 2*math.Pi*hz*(0.2+1.6*rng.Float64()), rng.Float64()*7, 0.4+rng.Float64()
		sum += a[i] * a[i] / 2
	}
	return func(t float64) float64 {
		v := 0.0
		for i := range a {
			v += a[i] * math.Sin(f[i]*t+p[i])
		}
		return v * size / math.Sqrt(sum)
	}
}

func waves(rng *rand.Rand, hz, size float64) func(t float64) V3 {
	x, y, z := wave(rng, hz, size), wave(rng, hz, size), wave(rng, hz, size)
	return func(t float64) V3 { return V3{x(t), y(t), z(t)} }
}

// scene is what is wrong in the room, and how the user behaves.
type scene struct {
	noiseP, noiseR float64 // of the device against the head, on each axis: m and rad
	delay          float64 // s, the head comes late; a part of it is predicted
	uneven         float64 // the part by which the delay goes up and down (rms), as in a busy network
	wrongP, wrongR float64 // error of the alignment: m at the head, rad
	grow           float64 // the lighthouse world is larger by this part
	sway           float64 // times the usual

	slipP, slipR float64 // the device slips once by this
	slipAt       float64 // s after the first look; 0: at a random time
	creep        bool    // it slips slowly all the time instead
	lost         float64 // the part of the directions in which no station sees the device
	flat         bool    // the user only turns left and right
	stays        bool    // the user does not walk
	others       bool    // two controllers in the hands and a tracker on a desk
	none         bool    // nothing is tied to the headset
	desk         bool    // the headset lies on a desk at first and is then picked up
	outlier      bool    // the stations show the device at a wrong place during one look
	soft         float64 // the strap is soft: the device leans over by this part of the pitch of the head
	hangs        bool    // the stream stops for half a second now and then
	correct      bool    // the app corrects the move during the measurement
	jump         float64 // SteamVR's world jumps at this time, and the app follows
}

type outcome struct {
	status  Status
	result  Result
	device  int
	seconds float64   // from the first instruction to the end
	off     []float64 // m: the mistake of each place, and of all places at the end
	want    []Error
	guide   *Guide
}

const tiedIndex = 9

// play lets a simulated person follow the guide.
func play(c scene, seed uint64, tap func(f vr.Frame, m Move)) outcome {
	rng := rand.New(rand.NewPCG(seed, 77))
	u := func(a, b float64) float64 { return a + (b-a)*rng.Float64() }
	dir := func() V3 {
		v := V3{rng.NormFloat64(), rng.NormFloat64(), rng.NormFloat64()}
		return v.Mul(1 / v.Len())
	}
	// Where the lighthouse world really lies in SteamVR's, and the move that the app has found.
	right := Move{Q: geo.Yaw(u(-3, 3)).Mul(geo.FromVec(dir().Mul(u(0, 0.03)))), P: V3{u(-2, 2), u(-1, 2.5), u(-2, 2)}}
	start := V3{u(-1, 1), u(1.45, 1.75), u(-1, 1)}
	facing := u(-3, 3)
	turn := geo.FromVec(dir().Mul(c.wrongR))
	wrong := Move{Q: turn, P: start.Sub(turn.Rot(start)).Add(dir().Mul(c.wrongP))}
	tied := Move{Q: geo.FromVec(dir().Mul(u(0, 3))), P: V3{u(-0.08, 0.08), u(0.05, 0.16), u(-0.05, 0.2)}}

	sway := 1.0
	if c.sway > 0 {
		sway = c.sway
	}
	swayP, swayR := waves(rng, 0.25, 0.003*sway), waves(rng, 0.3, geo.Rad(0.35)*sway)
	// Nearly all of the noise is slow, so that the mean over one look does not remove it.
	slowP, slowR := waves(rng, 0.15, c.noiseP*0.9), waves(rng, 0.15, c.noiseR*0.9)
	drift := waves(rng, 0.02, 0.004)
	white := func(s float64) V3 { return V3{rng.NormFloat64() * s, rng.NormFloat64() * s, rng.NormFloat64() * s} }

	// The person: yaw, pitch, roll and the place of the neck go smoothly from one goal to the next.
	type goal struct {
		yaw, pitch, roll float64
		neck             V3
	}
	at := goal{yaw: facing, pitch: -0.1, neck: start.Sub(V3{0, 0.1, 0})}
	from, to, begin, long := at, at, 0.0, 1.0
	ease := func(t float64) goal {
		s := max(0, min(1, (t-begin)/long))
		s = s * s * s * (10 - 15*s + 6*s*s)
		mix := func(a, b float64) float64 { return a + (b-a)*s }
		return goal{mix(from.yaw, to.yaw), mix(from.pitch, to.pitch), mix(from.roll, to.roll), from.neck.Mix(to.neck, s)}
	}
	level := func(t float64) (body float64, neck V3) { return ease(t).yaw, ease(t).neck }
	head := func(t float64) Move {
		p := ease(t)
		q := geo.Yaw(p.yaw).Mul(geo.FromVec(V3{p.pitch})).Mul(geo.FromVec(V3{0, 0, p.roll})).Mul(geo.FromVec(swayR(t)))
		return Move{Q: q, P: p.neck.Add(swayP(t)).Add(q.Rot(V3{0, 0.10, -0.09}))}
	}

	slipAt, slipTo := math.Inf(1), geo.Still
	if c.slipP > 0 || c.slipR > 0 {
		slipTo = Move{Q: geo.FromVec(dir().Mul(c.slipR)), P: dir().Mul(c.slipP)}
		slipAt = c.slipAt
		if slipAt == 0 {
			slipAt = u(8, 45)
		}
	}
	holds := func(t float64) Move {
		switch {
		case c.creep:
			return tied.Of(geo.Still.Mix(slipTo, min(1, t/60), V3{}))
		case t > slipAt:
			return tied.Of(slipTo)
		}
		return tied
	}
	// Some directions of the headset are hidden from the stations.
	blind := [2]float64{u(-1, 1), u(-0.6, 0.6)}
	hidden := func(m Move) bool {
		if c.lost == 0 {
			return false
		}
		yaw, p := geo.Wrap(m.Q.YawOf()-facing), pitch(m.Q)
		return math.Hypot(yaw-blind[0], p-blind[1]) < c.lost
	}
	bad, off := rng.IntN(12), Move{Q: geo.FromVec(dir().Mul(geo.Rad(6))), P: dir().Mul(0.03)}
	lead := u(0, 1) * c.delay
	busy := wave(rng, 0.7, c.uneven*c.delay)
	hang := math.Inf(-1)
	moved := func(t float64) Move {
		m := wrong
		if c.correct {
			d := drift(t)
			m = Move{Q: geo.FromVec(d.Mul(0.5)), P: d}.Of(m)
		}
		return m.Of(right)
	}
	world := func(t float64) Move { return geo.Still }
	if c.jump > 0 {
		by := Move{Q: geo.Yaw(0.3), P: V3{0.2, 0.01, -0.1}}
		world = func(t float64) Move {
			if t > c.jump {
				return by
			}
			return geo.Still
		}
	}

	g := NewGuide()
	var said Say
	var hinted Hint
	place := 0
	act, heard := math.Inf(1), 0.0
	more := 1.0
	out := outcome{guide: g}
	centres, sum, count := make([]V3, 3), make([]V3, 3), make([]float64, 3)
	fronts := make([]float64, 3)
	var lastHead Move
	tableUntil := 0.0
	if c.desk {
		tableUntil = u(6, 12)
	}
	const hz = 180.0
	for i := 0; i < 260*hz; i++ {
		t := float64(i) / hz
		real := head(t)
		if t < tableUntil {
			q := geo.Yaw(0.5).Mul(geo.FromVec(V3{0.1}))
			real = Move{Q: q, P: V3{0.5, 0.8, 0.5}}
			if t > tableUntil-3 {
				real = real.Mix(head(t), (t-tableUntil+3)/3, V3{})
			}
		}
		f := vr.Frame{Session: 1}
		if i%2 == 0 {
			if c.hangs && rng.IntN(90*6) == 0 {
				hang = t + 0.5
			}
			if t > hang {
				late := max(0, c.delay+busy(t))
				a, b := head(t-late-0.01), head(t-late)
				if t < tableUntil {
					a, b = real, real
				}
				w := a.Q.Inv().Mul(b.Q).Vec().Mul(lead / 0.01)
				lastHead = Move{Q: b.Q.Mul(geo.FromVec(w)), P: b.P.Add(b.P.Sub(a.P).Mul(lead / 0.01))}
				lastHead.P = lastHead.P.Add(white(0.0003))
				lastHead.Q = lastHead.Q.Mul(geo.FromVec(white(0.0003)))
			}
			h := world(t).Of(lastHead)
			f.Heads = []match.Pose{{T: 1000 + t, P: h.P, Q: h.Q}}
		}
		show := func(index int, kind vr.Kind, m Move, valid bool) {
			m = m.Of(geo.Still)
			grown := start.Add(m.P.Sub(start).Mul(1 + c.grow))
			raw := right.Inv().Of(Move{Q: m.Q, P: grown.Add(slowP(t)).Add(white(c.noiseP * 0.45))})
			raw.Q = raw.Q.Mul(geo.FromVec(slowR(t).Add(white(c.noiseR * 0.45))))
			f.Devices = append(f.Devices, vr.Device{Index: index, Kind: kind, Valid: valid, T: 1000 + t, Pose: raw, Serial: "LHR-SECRET"})
		}
		if !c.none {
			k := holds(t)
			if c.soft > 0 {
				lean := geo.FromVec(V3{-c.soft * pitch(real.Q)})
				k = Move{Q: lean, P: V3{0, 0.1, 0}.Sub(lean.Rot(V3{0, 0.1, 0}))}.Of(k)
			}
			if c.outlier && len(g.looks) == bad {
				k = k.Of(off)
			}
			show(tiedIndex, vr.Tracker, real.Of(k), !hidden(real))
		}
		if c.others {
			body, neck := level(t)
			b := Move{Q: geo.Yaw(facing + 0.4*geo.Wrap(body-facing)), P: neck}
			show(3, vr.Controller, b.Of(Move{Q: geo.FromVec(V3{-0.4}.Add(swayR(t + 9))), P: V3{-0.25, -0.55, -0.3}.Add(swayP(t + 3))}), true)
			show(4, vr.Controller, b.Of(Move{Q: geo.FromVec(V3{-0.4, 0.2}.Add(swayR(t + 5))), P: V3{0.25, -0.55, -0.3}.Add(swayP(t + 7))}), true)
			show(5, vr.Tracker, Move{Q: geo.One, P: V3{1, 0.7, 1}}, true)
		}
		m := world(t).Of(moved(t))
		if tap != nil {
			tap(f, m)
		}
		s := g.Step(f, m, true, 1000+t)
		out.status = s
		if s.Say == Finished {
			out.result, out.device = g.Result()
			out.seconds = t
			break
		}
		if t < tableUntil {
			continue
		}
		if s.Place != place {
			place = s.Place
		}
		// Hears the instruction, thinks, and moves. A hint makes the movement larger.
		// The program says a hint again and again.
		if s.Say != said || s.Hint != hinted || s.Hint != "" && t > heard+Again {
			if s.Say != said {
				more = 1
			} else if s.Hint == Further {
				more += 0.6
			}
			said, hinted, heard = s.Say, s.Hint, t
			act = t + u(1.0, 2.2)
		}
		if t > act {
			act = math.Inf(1)
			from = ease(t)
			begin, long = t, u(0.5, 1.2)
			to = goal{yaw: facing + u(-0.08, 0.08), pitch: u(-0.2, 0), roll: u(-0.05, 0.05), neck: from.neck.Add(V3{u(-0.02, 0.02), u(-0.005, 0.005), u(-0.02, 0.02)})}
			// Every sixth look is too short at first.
			size := more
			if rng.IntN(6) == 0 {
				size *= 0.4
			}
			switch said {
			case Up:
				to.pitch = size * geo.Rad(u(20, 45))
				if c.flat {
					to.pitch = 0
				}
			case Down:
				to.pitch = -size * geo.Rad(u(24, 50))
				if c.flat {
					to.pitch = -0.1
				}
			case Left:
				to.yaw = facing + size*geo.Rad(u(32, 65))
			case Right:
				to.yaw = facing - size*geo.Rad(u(32, 65))
			case Walk:
				if c.stays {
					break
				}
				a := facing + math.Pi/2*[]float64{1, -1, 1}[place] + u(-0.6, 0.6)
				d := size * u(0.65, 1.2)
				if place == 2 {
					d *= 2
				}
				to.neck = from.neck.Add(geo.Yaw(a).Rot(V3{0, 0, -d}))
				long = d / 0.6
			}
		}
		if place < 3 {
			sum[place], count[place] = sum[place].Add(real.P), count[place]+1
			centres[place] = sum[place].Mul(1 / count[place])
			fronts[place] = facing
		}
	}
	return out.compare(c, g, world, moved, right, start)
}

// compare says how far the answer is from the truth, at the points that the answer is about.
func (o outcome) compare(c scene, g *Guide, world, moved func(float64) Move, right Move, start V3) outcome {
	if o.status.Say != Finished || o.status.Failure != NoFailure {
		return o
	}
	first := g.facing[0]
	var h []Hold
	for _, l := range g.looks {
		if d, ok := l.devices[o.device]; ok {
			h = append(h, Hold{T: l.t, Place: l.place, Head: l.head, Device: d, Moved: l.moved})
		}
	}
	h, facing := full(h, g.facing)
	var all V3
	var size float64
	for place := range facing {
		var centre, mean V3
		var n, length float64
		for _, x := range h {
			if x.Place == place {
				centre, n = centre.Add(x.Head.P), n+1
			}
		}
		centre = centre.Mul(1 / n)
		for _, p := range hands {
			at := centre.Add(geo.Yaw(facing[place]).Rot(p))
			var by V3
			for _, x := range h {
				if x.Place != place {
					continue
				}
				// Where the device at this point is shown.
				t := x.T - 1000
				real := world(t).Inv().At(at)
				raw := right.Inv().At(start.Add(real.Sub(start).Mul(1 + c.grow)))
				by = by.Add(world(t).Of(moved(t)).At(raw).Sub(at).Mul(1 / n))
			}
			by = geo.Yaw(-first).Rot(by)
			mean = mean.Add(by.Mul(1 / float64(len(hands))))
			length += by.Len() / float64(len(hands))
		}
		o.want = append(o.want, Error{Mean: mean, Size: length})
		o.off = append(o.off, mean.Dist(o.result.Places[place].Mean))
		all = all.Add(mean.Mul(1 / float64(len(facing))))
		size += length / float64(len(facing))
	}
	o.want = append(o.want, Error{Mean: all, Size: size})
	o.off = append(o.off, all.Dist(o.result.All.Mean))
	return o
}
