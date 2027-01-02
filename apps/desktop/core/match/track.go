// Package match finds how the headset's world lies in SteamVR's, from the same head seen in both.
package match

import (
	"sort"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

type (
	V3   = geo.V3
	Q    = geo.Q
	Move = geo.Move
)

// Pose is a head pose at a time in seconds on the PC clock.
type Pose struct {
	T float64
	P V3
	Q Q
}

// gap is the longest hole between two poses that is still filled, s.
const gap = 0.06

// Track has poses in time order.
type Track struct {
	keep float64
	v    []Pose
}

// NewTrack keeps the poses of the last seconds.
func NewTrack(seconds float64) *Track { return &Track{keep: seconds} }

func (k *Track) Len() int { return len(k.v) }

// Last pose; false when there is none.
func (k *Track) Last() (Pose, bool) {
	if len(k.v) == 0 {
		return Pose{}, false
	}
	return k.v[len(k.v)-1], true
}

// MedianY gives the typical vertical position since t, or NaN without a pose.
func (k *Track) MedianY(t float64) float64 {
	i := sort.Search(len(k.v), func(i int) bool { return k.v[i].T >= t })
	y := make([]float64, len(k.v)-i)
	for j, p := range k.v[i:] {
		y[j] = p.P[1]
	}
	return geo.Median(y)
}

func (k *Track) Clear() { k.v = k.v[:0] }

// After drops the poses up to t.
func (k *Track) After(t float64) {
	i := sort.Search(len(k.v), func(i int) bool { return k.v[i].T > t })
	k.v = append(k.v[:0], k.v[i:]...)
}

// Add appends a pose. A pose that is not newer is left out; a large step back in time starts a new track.
func (k *Track) Add(p Pose) {
	if !(Move{Q: p.Q, P: p.P}).Finite() {
		return
	}
	if last, ok := k.Last(); ok {
		if p.T < last.T-0.5 {
			k.Clear()
		} else if p.T <= last.T {
			return
		}
	}
	if len(k.v) > 0 && len(k.v) == cap(k.v) || len(k.v) > 64 && k.v[len(k.v)/2].T < p.T-k.keep {
		k.After(p.T - k.keep)
	}
	k.v = append(k.v, p)
}

// At is the pose at a time between two close poses, with the speeds there: m/s, and rad/s in the axes of the head.
func (k *Track) At(t float64) (p Pose, v, w V3, ok bool) {
	i := sort.Search(len(k.v), func(i int) bool { return k.v[i].T >= t })
	if i == 0 || i == len(k.v) {
		return
	}
	a, b := k.v[i-1], k.v[i]
	dt := b.T - a.T
	if dt > gap {
		return
	}
	s := (t - a.T) / dt
	return Pose{t, a.P.Mix(b.P, s), a.Q.Mix(b.Q, s)}, b.P.Sub(a.P).Mul(1 / dt), a.Q.Inv().Mul(b.Q).Vec().Mul(1 / dt), true
}

// Before drops poses from t on.
func (k *Track) Before(t float64) {
	k.v = k.v[:sort.Search(len(k.v), func(i int) bool { return k.v[i].T >= t })]
}
