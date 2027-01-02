package geo

import (
	"math"
	"slices"
)

// Solve solves a small dense system, a in rows. It reports false when the system is singular. a and b are changed.
func Solve(a [][]float64, b []float64) bool {
	n := len(b)
	for i := range n {
		p := i
		for r := i + 1; r < n; r++ {
			if math.Abs(a[r][i]) > math.Abs(a[p][i]) {
				p = r
			}
		}
		if !(math.Abs(a[p][i]) > 1e-12) {
			return false
		}
		a[i], a[p], b[i], b[p] = a[p], a[i], b[p], b[i]
		for r := range n {
			if f := a[r][i] / a[i][i]; r != i && f != 0 {
				for c := i; c < n; c++ {
					a[r][c] -= f * a[i][c]
				}
				b[r] -= f * b[i]
			}
		}
	}
	for i := range n {
		b[i] /= a[i][i]
	}
	return true
}

// Inverse of a small dense matrix; nil when it is singular.
func Inverse(a [][]float64) [][]float64 {
	n := len(a)
	out := make([][]float64, n)
	for i := range out {
		out[i] = make([]float64, n)
	}
	for c := range n {
		m := make([][]float64, n)
		for r := range m {
			m[r] = slices.Clone(a[r])
		}
		b := make([]float64, n)
		b[c] = 1
		if !Solve(m, b) {
			return nil
		}
		for r := range n {
			out[r][c] = b[r]
		}
	}
	return out
}

const (
	// Arm is how far beside a pose its direction is compared, for FitPoses.
	Arm = 0.3
	// Reach is where a wrong direction is judged: about as far as the user stands from a station.
	Reach = 2.0
)

// FitPoses finds the move that carries the poses a onto b, by least squares over their places and, with the lever Arm,
// their directions. It also returns the largest miss that is left: the distance between two places, or the way that
// the turn between two directions makes at Reach. Places alone say too little: when one of two stations goes to the
// side, the distance between them stays the same and the whole room turns with it.
func FitPoses(a, b []Move) (Move, float64) {
	if len(a) == 0 {
		return Still, math.Inf(1)
	}
	m := b[0].Of(a[0].Inv())
	axes := []V3{{}, {Arm}, {0, Arm}, {0, 0, Arm}}
	for range 12 {
		h := make([][]float64, 6)
		for i := range h {
			h[i] = make([]float64, 6)
		}
		g := make([]float64, 6)
		c := V3{}
		for i := range a {
			c = c.Add(m.At(a[i].P).Mul(1 / float64(len(a))))
		}
		for i := range a {
			for _, x := range axes {
				p := m.At(a[i].At(x))
				r := b[i].At(x).Sub(p)
				d := p.Sub(c)
				// p moves by turn x d + shift
				rows := [3][6]float64{
					{0, d[2], -d[1], 1, 0, 0},
					{-d[2], 0, d[0], 0, 1, 0},
					{d[1], -d[0], 0, 0, 0, 1},
				}
				for k, row := range rows {
					for u := range 6 {
						g[u] += row[u] * r[k]
						for v := range 6 {
							h[u][v] += row[u] * row[v]
						}
					}
				}
			}
		}
		if !Solve(h, g) {
			break
		}
		turn := Move{Q: FromVec(V3{g[0], g[1], g[2]})}
		turn.P = c.Sub(turn.Q.Rot(c)).Add(V3{g[3], g[4], g[5]})
		m = turn.Of(m)
		if math.Abs(g[0])+math.Abs(g[1])+math.Abs(g[2])+math.Abs(g[3])+math.Abs(g[4])+math.Abs(g[5]) < 1e-12 {
			break
		}
	}
	worst := 0.0
	for i := range a {
		at := m.Of(a[i])
		worst = max(worst, at.P.Dist(b[i].P), at.Q.Angle(b[i].Q)*Reach)
	}
	return m, worst
}

// Median of the values; NaN when there are none. v is sorted.
func Median(v []float64) float64 {
	if len(v) == 0 {
		return math.NaN()
	}
	slices.Sort(v)
	n := len(v)
	return (v[n/2] + v[(n-1)/2]) / 2
}
