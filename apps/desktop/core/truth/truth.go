// Package truth measures how far the aligned devices are from the headset's world, against the head of the user and not
// by an estimate.
//
// The user ties one device to the headset. SteamVR then shows one rigid body twice: the head H, from the streamer, and
// the device R in the raw world of the lighthouse. With the right move T of the lighthouse world, T R = H K at all times,
// and K never changes. Looks into different directions give T and K together. The move M that is in force then puts each
// point p into the wrong place by M T⁻¹ p - p.
//
// T comes from the raw poses, so it does not matter when the app corrects M during the measurement. An error that moves
// with the head, such as a wrong point of the head in the streamer, looks like another K: this method cannot see it.
package truth

import (
	"math"
	"slices"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

type (
	V3   = geo.V3
	Move = geo.Move
)

const (
	// How well one hold is measured on both sides together, for the weights: m and rad.
	noiseP = 0.0015
	noiseR = 0.0045

	// Limits for a number that can be told.
	looseP = 0.012 // m, rms over the holds
	looseR = 0.030 // rad
	// A richer fit is better by so much, in the F-test, that it is something else than noise. Of 150 simulated people
	// with a firm device 1 had more than 12, and a slip of 10 mm and 3 degrees between the looks gives more than 40.
	proof  = 12.0
	slipP  = 0.003 // m: a smaller slip does no harm
	slipR  = 0.014 // rad
	badP   = 0.006 // m: a larger one leaves no number; between the two it is only less sure
	badR   = 0.035 // rad
	unsure = 0.015 // m: the expected mistake at the hand
	enough = 3     // holds in a place
)

// Hold is a moment in which the user keeps the head still: the mean poses of the head and of the device over it.
type Hold struct {
	T      float64
	Place  int  // 0, 1, 2
	Head   Move // in SteamVR's world
	Device Move // in the raw world of the lighthouse
	Moved  Move // the move in force
}

// hands are the points where the errors are judged, in level axes at the head: right, up, back.
var hands = []V3{{-0.2, -0.25, -0.3}, {0.2, -0.25, -0.3}, {-0.2, -0.25, -0.5}, {0.2, -0.25, -0.5}, {-0.2, -0.25, -0.7}, {0.2, -0.25, -0.7}}

// Error at the hands.
type Error struct {
	Mean V3      // to the right, up, and back to the user, as the user stood at the beginning; m
	Size float64 // the mean distance between the shown and the real place, m
	Most float64 // at the worst of the points, m
	Turn float64 // the part that turns, rad
	SD   float64 // the expected mistake of these numbers, m
}

// State of a result.
type State string

const (
	Good      State = "good"
	Loose     State = "loose"      // the device does not keep its place at the headset
	TooLittle State = "too_little" // the looks do not differ enough
)

// Result of a measurement.
type Result struct {
	State State
	// UpDown tells for TooLittle that the looks up and down are missing.
	UpDown bool
	All    Error
	Places []Error
	// Uneven means that the places have really different errors.
	Uneven bool
	// Left over between both trackings, rms over the holds: m and rad.
	RestP, RestR float64
	// SlipP and SlipR tell how far the device has slipped on the headset, at once or slowly: m and rad.
	SlipP, SlipR float64
	doubt        float64 // F of the best slip, also when it proves nothing
	// Corrected is how far the app has moved the devices during the measurement, m.
	Corrected float64
	Holds     int
}

// Solve needs the holds in the order of time. facing is the yaw of the user in each place.
func Solve(h []Hold, facing []float64) Result {
	h, facing = full(h, facing)
	places := len(facing)
	r := Result{State: TooLittle, Holds: len(h)}
	if places == 0 {
		return r
	}
	r.UpDown = heights(h) < geo.Rad(12)
	all, ok := solve(h, 1, nil)
	each := all
	if ok && places > 1 {
		each, ok = solve(h, places, nil)
	}
	if !ok {
		return r
	}
	r.RestP, r.RestR = each.restP, each.restR
	var p, turn float64
	if p, turn, r.doubt = slipped(h, places, each); r.doubt > proof {
		r.SlipP, r.SlipR = p, turn
	}
	if r.SlipP > badP || r.SlipR > badR || r.RestP > looseP || r.RestR > looseR {
		r.State = Loose
		return r
	}
	for i := range places {
		r.Places = append(r.Places, each.error(h, i, facing))
	}
	// One T for the room is the better known one, as long as it fits everywhere.
	if places > 1 && better(all, each) > proof {
		all, r.Uneven = each, true
	}
	r.All = all.error(h, -1, facing)
	// Simulated people show how much of a slip goes into the numbers: all of it for one place, less for the mean.
	for i := range r.Places {
		r.Places[i].slipped(r.SlipP, 0.35*r.SlipR)
	}
	r.All.slipped(r.SlipP/2, 0.12*r.SlipR)
	for _, x := range h {
		r.Corrected = max(r.Corrected, x.Moved.At(x.Device.P).Dist(h[0].Moved.At(x.Device.P)))
	}
	if r.All.SD < unsure {
		r.State = Good
	}
	return r
}

// full leaves out the places with too few holds, and numbers the others anew.
func full(h []Hold, facing []float64) (out []Hold, yaw []float64) {
	for place, f := range facing {
		from := len(out)
		for _, x := range h {
			if x.Place == place {
				x.Place = len(yaw)
				out = append(out, x)
			}
		}
		if len(out)-from < enough {
			out = out[:from]
			continue
		}
		yaw = append(yaw, f)
	}
	return out, yaw
}

// heights is the largest difference between how far up the looks of one place go.
func heights(h []Hold) float64 {
	most := 0.0
	for _, a := range h {
		for _, b := range h {
			if a.Place == b.Place {
				most = max(most, pitch(a.Head.Q)-pitch(b.Head.Q))
			}
		}
	}
	return most
}

// pitch is how far a head looks up.
func pitch(q geo.Q) float64 { return math.Asin(max(-1, min(1, q.Rot(V3{0, 0, -1})[1]))) }

// fit is one K for all holds, or two between which it slips, and one T for the room or one for each place.
type fit struct {
	tied, world  []Move
	centre       []V3
	cov          [][]float64
	restP, restR float64
	left, free   float64 // the squares that are left over, in units of the noise, and how many are free
}

// better is F of the F-test: what each further unknown of a richer fit explains, against what stays unexplained.
func better(plain, rich fit) float64 {
	return (plain.left - rich.left) / (plain.free - rich.free) / (rich.left / rich.free)
}

// slipped looks for a moment from which another K fits much better, or for a slow slip over the whole time. f is F of
// the best one.
func slipped(h []Hold, worlds int, plain fit) (p, r, f float64) {
	slow := make([]float64, len(h))
	for i, x := range h {
		slow[i] = (x.T - h[0].T) / (h[len(h)-1].T - h[0].T)
	}
	ways := [][]float64{slow}
	for at := 2; at < len(h)-1; at++ {
		w := make([]float64, len(h))
		for i := at; i < len(h); i++ {
			w[i] = 1
		}
		ways = append(ways, w)
	}
	for _, w := range ways {
		g, ok := solve(h, worlds, w)
		if !ok || g.free < 6 {
			continue
		}
		dp, dr := g.tied[0].P.Dist(g.tied[1].P), g.tied[0].Q.Angle(g.tied[1].Q)
		if s := better(plain, g); s > f && (dp > slipP || dr > slipR) {
			p, r, f = dp, dr, s
		}
	}
	return p, r, f
}

// solve fits. slip tells how much of the second K each hold has, from 0 to 1; nil: there is only one. It starts at the
// move in force. A wrong one may be turned by any angle, so four turns are tried.
func solve(h []Hold, worlds int, slip []float64) (fit, bool) {
	var best fit
	cost := math.Inf(1)
	for k := range 4 {
		about := h[0].Moved.Of(h[0].Device).P
		turn := geo.Yaw(float64(k) * math.Pi / 2)
		start := Move{Q: turn, P: about.Sub(turn.Rot(about))}.Of(h[0].Moved)
		f, c, ok := descend(h, worlds, slip, start)
		if ok && c < cost {
			best, cost = f, c
		}
	}
	return best, !math.IsInf(cost, 1)
}

func descend(h []Hold, worlds int, slip []float64, start Move) (fit, float64, bool) {
	f := fit{centre: make([]V3, worlds)}
	tied := h[0].Head.Inv().Of(start.Of(h[0].Device))
	f.tied = append(f.tied, tied)
	if slip != nil {
		f.tied = append(f.tied, tied)
	}
	for range worlds {
		f.world = append(f.world, start)
	}
	base := 6 * len(f.tied)
	size := base + 6*worlds
	cost := 0.0
	for range 30 {
		count := make([]float64, worlds)
		for i := range f.centre {
			f.centre[i] = V3{}
		}
		for _, x := range h {
			t := min(x.Place, worlds-1)
			f.centre[t] = f.centre[t].Add(f.world[t].At(x.Device.P))
			count[t]++
		}
		for i := range f.centre {
			f.centre[i] = f.centre[i].Mul(1 / count[i])
		}
		a := make([][]float64, size)
		for i := range a {
			a[i] = make([]float64, size)
		}
		b := make([]float64, size)
		add := func(row []float64, miss, weight float64) {
			for i, u := range row {
				if u == 0 {
					continue
				}
				b[i] += weight * u * miss
				for j, v := range row {
					a[i][j] += weight * u * v
				}
			}
		}
		var sumP, sumR float64
		cost = 0
		for i, x := range h {
			t := min(x.Place, worlds-1)
			tied, share := f.tied[0], []float64{1}
			if slip != nil {
				tied, share = tied.Mix(f.tied[1], slip[i], V3{}), []float64{1 - slip[i], slip[i]}
			}
			head, seen := x.Head.Of(tied), f.world[t].Of(x.Device)
			dp, dr := head.P.Sub(seen.P), seen.Q.Inv().Mul(head.Q).Vec()
			sumP, sumR = sumP+dp.Dot(dp), sumR+dr.Dot(dr)
			// One bad hold must not pull all others.
			wp, wr := 1/(noiseP*noiseP+dp.Dot(dp)/16), 1/(noiseR*noiseR+dr.Dot(dr)/16)
			cost -= math.Log(wp) + math.Log(wr)
			d := seen.P.Sub(f.centre[t])
			for k := range 3 {
				var axis V3
				axis[k] = 1
				p, r := make([]float64, size), make([]float64, size)
				arm, level := x.Head.Q.Inv().Rot(axis), seen.Q.Rot(axis)
				lever := d.Cross(axis) // turn x d · axis = turn · (d x axis)
				for g, part := range share {
					for c := range 3 {
						p[6*g+c] = -arm[c] * part
					}
					r[6*g+3+k] = -part
				}
				for c := range 3 {
					p[base+6*t+c] = lever[c]
					r[base+6*t+c] = level[c]
				}
				p[base+6*t+3+k] = 1
				add(p, dp[k], wp)
				add(r, dr[k], wr)
			}
		}
		n := float64(len(h))
		f.restP, f.restR = math.Sqrt(sumP/n), math.Sqrt(sumR/n)
		f.left = sumP/(noiseP*noiseP) + sumR/(noiseR*noiseR)
		f.cov = a
		m := make([][]float64, size)
		for i := range m {
			m[i] = slices.Clone(a[i])
		}
		if !geo.Solve(m, b) {
			return f, 0, false
		}
		step := 0.0
		for _, v := range b {
			step += math.Abs(v)
		}
		if !(step < 1e3) {
			return f, 0, false
		}
		for g := range f.tied {
			v := b[6*g:]
			f.tied[g].P = f.tied[g].P.Add(V3{v[0], v[1], v[2]})
			f.tied[g].Q = f.tied[g].Q.Mul(geo.FromVec(V3{v[3], v[4], v[5]})).Unit()
		}
		for t := range f.world {
			v := b[base+6*t:]
			q := geo.FromVec(V3{v[0], v[1], v[2]})
			by := Move{Q: q, P: f.centre[t].Sub(q.Rot(f.centre[t])).Add(V3{v[3], v[4], v[5]})}
			f.world[t] = by.Of(f.world[t])
		}
		if step < 1e-9 {
			break
		}
	}
	f.free = float64(6*len(h) - size)
	if f.cov = geo.Inverse(f.cov); f.cov == nil {
		return f, 0, false
	}
	// What is left over tells how good the holds really were.
	worse := max(1, f.left/max(1, f.free))
	for i := range f.cov {
		for j := range f.cov[i] {
			f.cov[i][j] *= worse
		}
	}
	return f, cost, true
}

// error at the hands of a user who stands in a place, or the mean of all places for -1.
func (f fit) error(h []Hold, place int, facing []float64) Error {
	heads, count := make([]V3, len(facing)), make([]float64, len(facing))
	for _, x := range h {
		heads[x.Place] = heads[x.Place].Add(x.Head.P)
		count[x.Place]++
	}
	var e Error
	var turn V3
	n := 0.0
	for at, yaw := range facing {
		if place >= 0 && at != place {
			continue
		}
		n++
		t := min(at, len(f.world)-1)
		centre, back := heads[at].Mul(1/count[at]), f.world[t].Inv()
		for _, hand := range hands {
			p := centre.Add(geo.Yaw(yaw).Rot(hand))
			// The app may have changed its move between the holds.
			var by V3
			for _, x := range h {
				if x.Place == at {
					by = by.Add(x.Moved.At(back.At(p)).Sub(p).Mul(1 / count[at]))
				}
			}
			e.Mean = e.Mean.Add(by)
			e.Size += by.Len()
			e.Most = max(e.Most, by.Len())
			e.SD += f.expect(t, p)
		}
		for _, x := range h {
			if x.Place == at {
				turn = turn.Add(x.Moved.Q.Mul(back.Q).Vec().Mul(1 / count[at]))
			}
		}
	}
	k := 1 / (n * float64(len(hands)))
	e.Mean = geo.Yaw(-facing[0]).Rot(e.Mean).Mul(k)
	e.Size, e.SD = e.Size*k, e.SD*k
	e.Turn = turn.Mul(1 / n).Len()
	return e
}

func (e *Error) slipped(a, b float64) { e.SD = math.Sqrt(e.SD*e.SD + a*a + b*b) }

// expect is the expected mistake of T at a point.
func (f fit) expect(t int, at V3) float64 {
	d := at.Sub(f.centre[t])
	from := 6 * (len(f.tied) + t)
	sum := 0.0
	for k := range 3 {
		var axis V3
		axis[k] = 1
		lever := d.Cross(axis)
		row := [6]float64{lever[0], lever[1], lever[2]}
		row[3+k] = 1
		for i, u := range row {
			for j, v := range row {
				sum += u * v * f.cov[from+i][from+j]
			}
		}
	}
	return math.Sqrt(max(0, sum))
}
