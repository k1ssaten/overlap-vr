package match

import (
	"math"
	"slices"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// PairGap is the longest interval between predictions that can vote together.
// Each of them still needs a separately timed headset pose.
const PairGap = .08

// CheckFrame compares two predictions for the same SteamVR samples. Use the
// fitted point, axes and lead: a moving head can travel several cm in 40 ms.
// With no new frame, test the old fit alone. Return consecutive votes and the latest paired time.
func (m *Matcher) CheckFrame(since float64, next *Move) (local, world int, at float64) {
	off := m.last.Offset
	point := Move{P: off.P, Q: geo.FromVec(off.Turn)}
	last, _ := m.Headset.Last()
	// SteamVR predicts ahead. A packet boundary can put the first two
	// predictions just beyond the newest measurement. Estimate at most
	// one short interval from motion entirely inside the new frame.
	start := max(since+.001, last.T-.04)
	base, _, _, have := m.Headset.At(start)
	span := last.T - start
	for i := len(m.SteamVR.v) - 1; i >= 0; i-- {
		v := m.SteamVR.v[i]
		t := v.T + off.Lead
		if t < since || at != 0 && at-t > PairGap {
			break
		}
		if i > 0 && v.P == m.SteamVR.v[i-1].P && v.Q == m.SteamVR.v[i-1].Q {
			continue
		}
		var h Pose
		if t > last.T {
			if !have || span < .02 || t-last.T > span {
				continue
			}
			dp, dq := last.P.Sub(base.P), base.Q.Inv().Mul(last.Q).Vec()
			if dp.Len() > useP*span || dq.Len() > useR*span {
				continue
			}
			k := (t - last.T) / span
			h.P, h.Q = last.P.Add(dp.Mul(k)), last.Q.Mul(geo.FromVec(dq.Mul(k)))
		} else {
			var ok bool
			h, _, _, ok = m.Headset.At(t)
			if !ok {
				continue
			}
		}
		if at == 0 {
			at = t
		}
		head := (Move{P: h.P, Q: h.Q}).Of(point)
		errorAt := func(w Move) float64 {
			p := w.Of(head)
			return p.P.Dist(v.P) + .6*p.Q.Angle(v.Q)
		}
		a, b := math.Inf(1), errorAt(m.last.World)
		if next != nil {
			a = errorAt(*next)
		}
		switch {
		case a < .012 && 2*a < b && world == 0:
			local++
		case b < .012 && 2*b < a && local == 0:
			world++
		default:
			return
		}
	}
	return
}

// Reframe keeps the window in local space, expressed in the axes of the
// latest world. Old samples become inverse(R_new) * R_old * W. Thus the
// match still returns world -> SteamVR and no per-pose conversion is needed.
func (m *Matcher) Reframe(since float64, by Move) {
	back := by.Inv()
	for i := range m.Headset.v {
		h := &m.Headset.v[i]
		if h.T >= since {
			break
		}
		h.P, h.Q = back.At(h.P), back.Q.Mul(h.Q)
	}
	m.last.World = m.last.World.Of(by)
}

// Skip the transition. The streamer may continue to predict from the
// earlier frame until the new origin reaches it.
func (m *Matcher) Skip(since, until float64) {
	m.SteamVR.v = slices.DeleteFunc(m.SteamVR.v, func(p Pose) bool {
		return p.T >= since-leadMax && p.T+m.last.Offset.Lead < until
	})
}
