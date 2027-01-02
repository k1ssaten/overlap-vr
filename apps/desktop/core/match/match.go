package match

import (
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

const (
	// Window of the poses that are compared, s.
	Window = 60.0
	// first is the shortest window with an answer, s.
	first = 1.8
	most  = 192 // samples in one solution
	least = 40

	// The streamer predicts the head pose ahead. The errors of the prediction grow with the speed and last for some
	// time: independent is how many samples a second count as independent of each other.
	independent = 15.0
	noiseP      = 0.00055  // m
	noiseR      = 0.0018   // rad
	slip        = 0.0025   // s, times the speed
	useP, useR  = 0.9, 2.2 // m/s and rad/s: quicker samples are left out

	// Limits for a good answer.
	roughP, roughR = 0.02, 0.026 // left over, m and rad
	goodNear       = 0.010       // m, RMS at the hands, hip and feet

	leadMin, leadMax = -0.08, 0.16
)

// Offset is what the streamer does to the head pose: it reports another point of the head (P, m, in the axes of the
// head), in slightly other axes (Turn, a rotation vector), and predicts it (Lead, s). It is the same in each session
// with the same headset and streamer.
type Offset struct {
	P    V3      `json:"p"`
	Turn V3      `json:"turn"`
	Lead float64 `json:"lead"`
}

// How well an offset is known: before the first session, and from an earlier one. A head is the same left and right,
// so a point beside its middle or a turn to one side is not expected.
type spread struct {
	p, turn V3
	lead    float64
}

var (
	unknown = spread{V3{0.02, 0.06, 0.06}, V3{0.05, 0.004, 0.004}, 0.05}
	known   = spread{V3{0.004, 0.005, 0.005}, V3{0.004, 0.002, 0.002}, 0.015}
)

// State of a match.
type State string

const (
	NoPoses  State = "no_poses"  // one of the two sides is silent
	Rough    State = "rough"     // the two do not show the same head
	NeedMove State = "need_move" // the head has not moved enough
	Good     State = "good"
)

// Result of a match.
type Result struct {
	State State
	// World carries points of the headset's world into SteamVR's.
	World  Move
	Offset Offset
	// Expected RMS error in metres. Near is the worst of the hands, hip and feet.
	Hands, Hip, Feet float64
	Near, Far        float64
	// Left over between the two heads, median: m and rad.
	RestP, RestR  float64
	Samples       int
	Seconds       float64
	PriorRejected bool // the saved offset disagreed with a good independent match
}

type sample struct {
	Pose
	acc, spin V3
	v, w      V3
	smooth    bool
}

// The stream may extrapolate at constant speed. Then its pose falls short
// of the true future pose by acceleration times half the squared horizon.
// Estimate acceleration over a wider interval to suppress tracking noise.
func prediction(p Pose, own *Track) sample {
	// Adjacent poses give very noisy speeds when the head hardly turns.
	// Centre the difference near the start of the prediction interval.
	const dt = .12
	t := max(own.v[0].T+dt+.001, min(p.T+.01, own.v[own.Len()-1].T-dt))
	a, _, _, left := own.At(t - dt)
	b, _, _, mid := own.At(t)
	c, _, _, right := own.At(t + dt)
	s := sample{Pose: p}
	if left && mid && right {
		s.smooth = true
		s.v = c.P.Sub(a.P).Mul(.5 / dt)
		s.w = a.Q.Inv().Mul(c.Q).Vec().Mul(.5 / dt)
		s.acc = c.P.Sub(b.P).Add(a.P.Sub(b.P)).Mul(1 / (dt * dt))
		s.spin = b.Q.Inv().Mul(c.Q).Vec().Add(b.Q.Inv().Mul(a.Q).Vec()).Mul(1 / (dt * dt))
	}
	return s
}

// Solve compares two tracks. start is the offset of earlier sessions, or nil.
func Solve(vr, own *Track, start *Offset) Result {
	r := fit(vr, own, start)
	if _, changed := r.jumped(vr, own); changed {
		r.State = Rough
	}
	return r
}

func fit(vr, own *Track, start *Offset) Result {
	last, ok := vr.Last()
	if !ok || own.Len() < least || vr.Len() < least {
		return Result{State: NoPoses}
	}
	from := 0
	for from < vr.Len() && vr.v[from].T < max(last.T-Window, own.v[0].T-leadMax) {
		from++
	}
	// A regular sample of a repeated stream can land only on copies.
	// Keep the first timestamp of each pose before spacing out the samples.
	fresh := make([]int, 0, vr.Len()-from)
	for i := from; i < vr.Len(); i++ {
		if i == 0 || vr.v[i].P != vr.v[i-1].P || vr.v[i].Q != vr.v[i-1].Q {
			fresh = append(fresh, i)
		}
	}
	if len(fresh) < least {
		return Result{State: NoPoses}
	}
	size := min(len(fresh), most)
	s := make([]sample, 0, size)
	for i := range size {
		j := fresh[i*(len(fresh)-1)/(size-1)]
		s = append(s, prediction(vr.v[j], own))
	}

	// First check what these poses alone say. A wrong saved point can hide in
	// the world translation with almost no residual until the head turns.
	prior := Offset{Lead: .04}
	yaw, shift, ok := begin(s, own, prior.Lead)
	if !ok {
		return Result{State: NoPoses}
	}
	r := Result{World: Move{Q: geo.Yaw(yaw), P: shift}, Offset: prior}
	var near V3
	var lag float64 // coefficient of acceleration, s²
	var eq equations
	var restP, restR [most]float64
	for round := range 5 {
		eq = equations{}
		off, turn := r.Offset, r.World.Q
		tilt := geo.FromVec(off.Turn)
		n, t0, t1, count := 0, math.Inf(1), math.Inf(-1), 0.0
		for _, e := range s {
			h, v, w, ok := own.At(e.T + off.Lead)
			if e.smooth {
				v, w = e.v, e.w
			}
			if !ok || v.Len() > useP || w.Len() > useR {
				continue
			}
			// A gap does not increase the number of independent samples.
			count += min(1, independent*(e.T-t1))
			t0, t1 = min(t0, e.T), e.T
			near = h.P
			axes := turn.Mul(h.Q)
			g := turn.Rot(h.P).Add(axes.Rot(off.P))
			seen := axes.Mul(tilt)
			ap, ar := turn.Rot(e.acc), tilt.Inv().Rot(e.spin)
			dp := e.P.Sub(g).Sub(r.World.P).Add(ap.Mul(lag))
			dr := seen.Inv().Mul(e.Q).Vec().Add(ar.Mul(lag))
			restP[n], restR[n] = dp.Len(), dr.Len()
			n++

			// The first update may still have to move the reference point several cm.
			vp := noiseP*noiseP + slip*slip*v.Dot(v)
			va := noiseR*noiseR + slip*slip*w.Dot(w)
			if round == 0 {
				vp += .01 * .01
				va += .01 * .01
			}
			wp := 1 / (vp + dp.Dot(dp)/16)
			wr := 1 / (va + dr.Dot(dr)/16)
			// columns: yaw, shift (3), point (3), turn (3), lead, prediction error
			dv := turn.Rot(v).Add(axes.Rot(w.Cross(off.P)))
			dw := tilt.Inv().Rot(w)
			jp := [12]V3{
				0: {g[2], 0, -g[0]}, 1: {1}, 2: {0, 1}, 3: {0, 0, 1},
				4: axes.Rot(V3{1}), 5: axes.Rot(V3{0, 1}), 6: axes.Rot(V3{0, 0, 1}),
				10: dv, 11: ap.Mul(-1),
			}
			jr := [12]V3{0: seen.Inv().Rot(V3{0, 1}), 7: {1}, 8: {0, 1}, 9: {0, 0, 1}, 10: dw, 11: ar.Mul(-1)}
			eq.add(&jp, []int{0, 1, 2, 3, 4, 5, 6, 10, 11}, dp, wp)
			eq.add(&jr, []int{0, 7, 8, 9, 10, 11}, dr, wr)
		}
		if n < least {
			return Result{State: NoPoses, Samples: n}
		}
		r.Samples, r.Seconds = n, t1-t0
		r.RestP, r.RestR = geo.Median(restP[:n]), geo.Median(restR[:n])
		scale := count / float64(n)
		if round > 0 {
			worse := max(1, r.RestP/(2*noiseP), r.RestR/(2*noiseR))
			scale /= worse * worse
		}
		eq.scale(scale)
		eq.pull(prior, off, unknown)
		// Allow prediction ranging from none to more than 40 ms.
		const variance = .001 * .001
		eq.a[11][11] += 1 / variance
		eq.b[11] += (.5*prior.Lead*prior.Lead - lag) / variance
		delta, ok := eq.solve(&r, &lag)
		if !ok {
			return Result{State: NoPoses, Samples: n}
		}
		if round > 0 && delta < 1e-5 {
			break
		}
	}
	cov := geo.Inverse(eq.rows())
	if cov == nil {
		return Result{State: NoPoses, Samples: r.Samples}
	}
	r.errors(cov, near)
	switch {
	case r.RestP > roughP || r.RestR > roughR:
		r.State = Rough
	case r.Seconds < first || r.Near > goodNear:
		r.State = NeedMove
	default:
		r.State = Good
		if start != nil {
			// Keep the independent uncertainty even if the saved point agrees.
			r.PriorRejected = !eq.refine(&r, *start, near)
		}
	}
	return r
}

// A saved offset can refine a match only after this session qualifies on its own.
// Bound the effect of the entire update, including the change of yaw and lead.
func (e *equations) refine(r *Result, start Offset, head V3) bool {
	if r.Offset.P.Dist(start.P) > .01 || r.Offset.Turn.Dist(start.Turn) > .01 || math.Abs(r.Offset.Lead-start.Lead) > .03 {
		return false
	}
	next := *r
	e.b = [12]float64{}
	e.pull(start, r.Offset, known)
	var lag float64
	if _, ok := e.solve(&next, &lag); !ok {
		return false
	}
	shift := next.World.At(head).Dist(r.World.At(head))
	if shift+.6*next.World.Q.Angle(r.World.Q) > .004 {
		return false
	}
	*r = next
	return true
}

// equations stores the upper triangle of the weighted normal matrix.
type equations struct {
	a [12][12]float64
	b [12]float64
}

func (e *equations) add(j *[12]V3, indices []int, residual V3, weight float64) {
	for k, i := range indices {
		v := j[i].Mul(weight)
		e.b[i] += v.Dot(residual)
		for _, m := range indices[k:] {
			e.a[i][m] += v.Dot(j[m])
		}
	}
}

func (e *equations) scale(k float64) {
	for i := range e.a {
		e.b[i] *= k
		for j := i; j < len(e.a); j++ {
			e.a[i][j] *= k
			e.a[j][i] = e.a[i][j]
		}
	}
}

func (e *equations) pull(want, now Offset, sd spread) {
	add := func(i int, d, sd float64) {
		e.a[i][i] += 1 / (sd * sd)
		e.b[i] += d / (sd * sd)
	}
	for i := range 3 {
		add(4+i, want.P[i]-now.P[i], sd.p[i])
		add(7+i, want.Turn[i]-now.Turn[i], sd.turn[i])
	}
	add(10, want.Lead-now.Lead, sd.lead)
}

func (e *equations) rows() [][]float64 {
	h := make([][]float64, 12)
	for i := range h {
		h[i] = e.a[i][:]
	}
	return h
}

func (e equations) solve(r *Result, lag *float64) (float64, bool) {
	g := e.b[:]
	if !geo.Solve(e.rows(), g) {
		return 0, false
	}
	r.World.Q = geo.Yaw(g[0]).Mul(r.World.Q)
	for i := range 3 {
		r.World.P[i] += g[1+i]
		r.Offset.P[i] += g[4+i]
		r.Offset.Turn[i] += g[7+i]
	}
	r.Offset.Lead = max(leadMin, min(leadMax, r.Offset.Lead+g[10]))
	*lag += g[11]
	big := 0.0
	for _, v := range g {
		big += math.Abs(v)
	}
	return big, true
}

func (r *Result) errors(cov [][]float64, head V3) {
	// Trace of J cov Jᵀ at the head. The yaw derivative is (z, 0, -x).
	g := r.World.Q.Rot(head)
	y := cov[0][0]
	base := cov[1][1] + cov[2][2] + cov[3][3] + y*(g[0]*g[0]+g[2]*g[2]) + 2*(g[2]*cov[0][1]-g[0]*cov[0][3])
	// Worst direction at each horizontal reach. With common gravity, height
	// does not amplify a yaw error.
	slope := math.Hypot(y*g[0]-cov[0][3], y*g[2]+cov[0][1])
	at := func(reach float64) float64 {
		return math.Sqrt(max(0, base+reach*(2*slope+reach*y)))
	}
	r.Hands, r.Hip, r.Feet = at(.57), at(.14), at(.16)
	r.Near = max(r.Hands, r.Hip, r.Feet)
	r.Far = at(2.35)
}

func begin(s []sample, own *Track, lead float64) (yaw float64, shift V3, ok bool) {
	var sn, cs float64
	n := 0
	var a, b V3
	for _, e := range s {
		if h, _, _, ok := own.At(e.T + lead); ok {
			f := e.Q.Mul(h.Q.Inv()).Rot(V3{0, 0, 1})
			sn, cs = sn+f[0], cs+f[2]
			a, b = a.Add(h.P), b.Add(e.P)
			n++
		}
	}
	if n < least {
		return 0, V3{}, false
	}
	yaw = math.Atan2(sn, cs)
	return yaw, b.Sub(geo.Yaw(yaw).Rot(a)).Mul(1 / float64(n)), true
}
