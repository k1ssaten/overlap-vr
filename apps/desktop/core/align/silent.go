package align

import (
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
)

const (
	lostAfter = 1.5  // s without a new head pose
	calm      = 6    // good poses after a leap before it counts
	jumpSlack = .012 // m or rad beyond the motion of the head
)

// silent follows SteamVR's world while the headset app is frozen. Only a
// discontinuity between two smooth pieces of motion can be a recenter.
type silent struct {
	missing       bool // no first pose after taking over a command
	prev, a, b, c match.Pose
	rate          cadence
	n, dense      int // total and consecutive closely spaced predictions
	leap          geo.Move
	start         match.Pose // first of the two steps before a leap
	tilt          float64    // excess tilt at the jump, rad
	at            float64    // first pose on the other side
	wait          int
}

// The next pose can be minutes away. Copies with new timestamps do not
// advance c, so both a stalled stream and a missing stream time out.
func (s *silent) stale(now float64) bool {
	return s.missing || s.n > 0 && now-s.c.T > lostAfter
}

// One pause calls for a check. Two in succession mean the stream cannot
// supply a pair of nearby predictions, even if it can still supply a fit.
func (s *silent) sparse() bool {
	return s.a.T != 0 && s.c.T-s.b.T > match.PairGap && s.b.T-s.a.T > match.PairGap
}

func (s *silent) add(p match.Pose) (move geo.Move, moved, lost bool) {
	if s.n > 0 {
		dt := p.T - s.c.T
		// A second prediction for one frame is not a velocity sample.
		// Repeated poses belong to the start of the stall.
		if dt < 0.005 || p.P == s.c.P && p.Q == s.c.Q {
			return geo.Still, false, false
		}
		s.rate.add(p.T, dt)
		if dt > 0.025 {
			lost = dt > lostAfter || p.P.Dist(s.c.P) > 0.15+4*dt || p.Q.Angle(s.c.Q) > 0.3+12*dt
			if lost || dt > match.PairGap {
				*s = silent{a: s.b, b: s.c, c: p, rate: s.rate, n: 1, dense: 1}
				return geo.Still, false, lost
			}
			// A slower feed can show a change of vertical but is
			// not precise enough to infer a new placement.
			s.dense = 0
			if s.tilt == 0 {
				s.wait = 0
			}
		}
	}
	prev, a, b, c := s.prev, s.a, s.b, s.c
	s.prev, s.a, s.b, s.c = a, b, c, p
	s.n++
	s.dense++
	if s.n < 5 {
		return geo.Still, false, false
	}

	// Compare both sides at the midpoint of the suspect frame. A single
	// bad prediction has a large speed on at least one side of it.
	dt := c.T - b.T
	v, w := speed(a, b)
	u, r := speed(c, p)
	span := max(dt, 0.014)
	pv, pw := speed(prev, b)
	if s.wait != 0 {
		// The longer baseline can still straddle the first leap.
		pv, pw = v, w
	}
	limitP := jumpSlack + span*max(v.Len(), u.Len(), pv.Len())
	limitR := jumpSlack + span*max(w.Len(), r.Len(), pw.Len())
	if b.P.Dist(c.P) > limitP || b.Q.Angle(c.Q) > limitR {
		before := b.Q.Mul(geo.FromVec(w.Mul(dt / 2)))
		after := c.Q.Mul(geo.FromVec(r.Mul(-dt / 2)))
		delta := after.Mul(before.Inv())
		tilt := delta.Tilt()
		left, right := b.P.Add(v.Mul(dt/2)), c.P.Sub(u.Mul(dt/2))
		shifted := s.dense >= 5 && (left.Dist(right) > limitP || math.Abs(delta.YawOf()) > limitR)
		if tilt > limitR || shifted {
			if s.wait != 0 {
				s.wait, s.tilt = 0, 0 // back again before the new track settled
				return geo.Still, false, false
			}
			if tilt > limitR {
				// A different vertical cannot be followed by yaw. Require
				// more tilt in this step than in the surrounding motion.
				s.tilt = max(0, min(tilt, lean(b, c))-lean(prev, a)-lean(a, b)-lean(c, p))
				if s.tilt == 0 {
					return geo.Still, false, false
				}
			} else {
				q := geo.Yaw(delta.YawOf())
				s.leap = geo.Move{Q: q, P: right.Sub(q.Rot(left))}
				s.tilt = 0
			}
			s.start = prev
			s.at = c.T
			s.wait = calm
			return geo.Still, false, false
		}
	}
	if s.wait > 0 {
		if s.wait == calm && alongPath(s.start, a, b, p) {
			s.wait, s.tilt = 0, 0
			return geo.Still, false, false
		}
		if s.tilt > 0 {
			s.tilt -= lean(c, p)
			if s.tilt <= 0 {
				s.wait, s.tilt = 0, 0
				return geo.Still, false, false
			}
		}
		s.wait--
		if s.wait == 0 {
			if s.tilt > 0 {
				return geo.Still, false, true
			}
			return s.leap, true, false
		}
	}
	return geo.Still, false, false
}

// A streamer can alternate short and long predictions. Compare a leap
// to a full pair on either side. A change of pace alone must explain
// both travel and rotation within the length of one such pair.
func alongPath(first, a, b, last match.Pose) bool {
	v := a.P.Sub(first.P).Add(last.P.Sub(b.P))
	w := first.Q.Inv().Mul(a.Q).Vec().Add(b.Q.Inv().Mul(last.Q).Vec())
	d := v.Dot(v) + w.Dot(w)
	if d == 0 {
		return false
	}
	step := b.P.Sub(a.P)
	turn := a.Q.Inv().Mul(b.Q).Vec()
	k := min(.5, (step.Dot(v)+turn.Dot(w))/d)
	return k > 0 && step.Dist(v.Mul(k)) < jumpSlack && turn.Dist(w.Mul(k)) < jumpSlack
}

func lean(a, b match.Pose) float64 {
	return b.Q.Mul(a.Q.Inv()).Tilt()
}

func speed(a, b match.Pose) (geo.V3, geo.V3) {
	k := 1 / (b.T - a.T)
	return b.P.Sub(a.P).Mul(k), a.Q.Inv().Mul(b.Q).Vec().Mul(k)
}
