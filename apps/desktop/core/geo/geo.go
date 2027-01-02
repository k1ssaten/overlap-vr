// Package geo has vectors, rotations and rigid moves. Up is y; lengths are in metres, angles in radians.
package geo

import "math"

// V3 is a point or a direction.
type V3 [3]float64

func (a V3) Add(b V3) V3            { return V3{a[0] + b[0], a[1] + b[1], a[2] + b[2]} }
func (a V3) Sub(b V3) V3            { return V3{a[0] - b[0], a[1] - b[1], a[2] - b[2]} }
func (a V3) Mul(k float64) V3       { return V3{a[0] * k, a[1] * k, a[2] * k} }
func (a V3) Dot(b V3) float64       { return a[0]*b[0] + a[1]*b[1] + a[2]*b[2] }
func (a V3) Len() float64           { return math.Sqrt(a.Dot(a)) }
func (a V3) Dist(b V3) float64      { return a.Sub(b).Len() }
func (a V3) Mix(b V3, s float64) V3 { return a.Add(b.Sub(a).Mul(s)) }

func (a V3) Cross(b V3) V3 {
	return V3{a[1]*b[2] - a[2]*b[1], a[2]*b[0] - a[0]*b[2], a[0]*b[1] - a[1]*b[0]}
}

// Q is a unit quaternion: w, x, y, z.
type Q [4]float64

// One is no rotation.
var One = Q{1}

func (a Q) Mul(b Q) Q {
	return Q{
		a[0]*b[0] - a[1]*b[1] - a[2]*b[2] - a[3]*b[3],
		a[0]*b[1] + a[1]*b[0] + a[2]*b[3] - a[3]*b[2],
		a[0]*b[2] - a[1]*b[3] + a[2]*b[0] + a[3]*b[1],
		a[0]*b[3] + a[1]*b[2] - a[2]*b[1] + a[3]*b[0],
	}
}

// Inv is the opposite rotation.
func (a Q) Inv() Q { return Q{a[0], -a[1], -a[2], -a[3]} }

// Rot turns v.
func (a Q) Rot(v V3) V3 {
	u := V3{a[1], a[2], a[3]}
	t := u.Cross(v).Mul(2)
	return v.Add(t.Mul(a[0])).Add(u.Cross(t))
}

func (a Q) dot(b Q) float64 { return a[0]*b[0] + a[1]*b[1] + a[2]*b[2] + a[3]*b[3] }

// Unit has length 1; a zero or broken quaternion becomes One.
func (a Q) Unit() Q {
	n := math.Sqrt(a.dot(a))
	if !(n > 1e-9) || math.IsInf(n, 0) {
		return One
	}
	return Q{a[0] / n, a[1] / n, a[2] / n, a[3] / n}
}

// Mix is the rotation at the part s of the way from a to b, for rotations that are close.
func (a Q) Mix(b Q, s float64) Q {
	if a.dot(b) < 0 {
		b = Q{-b[0], -b[1], -b[2], -b[3]}
	}
	var q Q
	for i := range q {
		q[i] = a[i]*(1-s) + b[i]*s
	}
	return q.Unit()
}

// Angle is the angle between two rotations.
func (a Q) Angle(b Q) float64 { return a.Inv().Mul(b).Vec().Len() }

// Vec is the rotation vector: axis times angle.
func (a Q) Vec() V3 {
	if a[0] < 0 {
		a = Q{-a[0], -a[1], -a[2], -a[3]}
	}
	v := V3{a[1], a[2], a[3]}
	s := v.Len()
	if s < 1e-12 {
		return v.Mul(2)
	}
	return v.Mul(2 * math.Atan2(s, a[0]) / s)
}

// FromVec is the rotation about v by its length.
func FromVec(v V3) Q {
	a := v.Len()
	if a < 1e-12 {
		return Q{1, v[0] / 2, v[1] / 2, v[2] / 2}.Unit()
	}
	s := math.Sin(a/2) / a
	return Q{math.Cos(a / 2), v[0] * s, v[1] * s, v[2] * s}
}

// Yaw is a turn about up.
func Yaw(a float64) Q { return Q{math.Cos(a / 2), 0, math.Sin(a / 2), 0} }

// YawOf is the turn about up that is nearest to q.
func (a Q) YawOf() float64 {
	if a[0] < 0 {
		a = Q{-a[0], -a[1], -a[2], -a[3]}
	}
	return Wrap(2 * math.Atan2(a[2], a[0]))
}

// Tilt is the angle by which q leans up away from up.
func (a Q) Tilt() float64 {
	return math.Acos(max(-1, min(1, a.Rot(V3{0, 1, 0})[1])))
}

// Wrap brings an angle within half a turn from zero.
func Wrap(a float64) float64 { return a - 2*math.Pi*math.Round(a/(2*math.Pi)) }

// Deg and Rad convert angles.
func Deg(a float64) float64 { return a * 180 / math.Pi }
func Rad(a float64) float64 { return a * math.Pi / 180 }

// Move is a rigid move: turn, then shift. As a pose it carries the own axes of a thing into a world.
type Move struct {
	Q Q
	P V3
}

// Still moves nothing.
var Still = Move{Q: One}

func (m Move) At(v V3) V3 { return m.Q.Rot(v).Add(m.P) }

// Of is n first, then m: m.Of(n).At(v) == m.At(n.At(v)).
func (m Move) Of(n Move) Move { return Move{m.Q.Mul(n.Q).Unit(), m.At(n.P)} }

func (m Move) Inv() Move { q := m.Q.Inv(); return Move{q, q.Rot(m.P).Mul(-1)} }

// Mix goes the part s of the way from m to n. about is a point that shall move straight.
func (m Move) Mix(n Move, s float64, about V3) Move {
	q := m.Q.Mix(n.Q, s)
	return Move{q, m.At(about).Mix(n.At(about), s).Sub(q.Rot(about))}
}

// Finite tells if all numbers can be used.
func (m Move) Finite() bool {
	s := 0.0
	for _, v := range m.Q {
		s += v
	}
	for _, v := range m.P {
		s += v
	}
	return !math.IsNaN(s) && !math.IsInf(s, 0)
}
