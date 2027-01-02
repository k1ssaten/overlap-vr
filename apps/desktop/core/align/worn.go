package align

import (
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// Two stations that stand alike look the same when they change places. Then the pictures cannot tell which station is
// which. But only the right placement lets a device that the user wears or holds walk with the head: in the other one
// it walks to another side. No other feature of a station is needed, so this is the same for 1.0 and 2.0.

const (
	watch   = 4.0  // s: one judgement looks at the ways of this time
	stride  = 0.1  // s between two samples
	lag     = 10   // samples: a way is compared over one second
	walked  = 0.15 // m, rms: the head must go this far in a second
	follows = 0.5  // a device follows when the rest is less than this part of the head's way
	clearer = 1.8  // and the rest is this much larger in every other placement
	strays  = 0.6  // and there it is at least this part of the head's way
	beside  = 1.0  // m from the head, seen from above
)

// These observations only explain an unresolved walk. They never vote for a placement.
type walkEvidence uint8

const (
	noWalkEvidence walkEvidence = iota
	shortWalk
	unmatchedWalk
)

// Keep a walk in one frame even when the raw origin moves.
type worn struct {
	tracks   map[int]*match.Track
	evidence walkEvidence
	raw      geo.Move // start of the walk -> current raw world
	// rest is what the last judgement had left of the head's way in each order. nil: the head has not gone far enough.
	rest []float64
}

func (w *worn) clear() { *w = worn{} }

func (w *worn) add(list []vr.Device) {
	if w.tracks == nil {
		w.raw = geo.Still
	}
	back := w.raw.Inv()
	for _, d := range list {
		if d.Kind != vr.Controller && d.Kind != vr.Tracker || !d.Valid {
			continue
		}
		if w.tracks == nil {
			w.tracks = map[int]*match.Track{}
		}
		k := w.tracks[d.Index]
		if k == nil {
			k = match.NewTrack(watch + 3)
			w.tracks[d.Index] = k
		}
		p := back.Of(d.Pose)
		k.Add(match.Pose{T: d.T, P: p.P, Q: p.Q})
	}
}

// Stations may update before the hands. Require the change to explain
// each live pair and at least one to agree within tracking noise.
func (w *worn) followed(previous, current []vr.Device, by geo.Move) bool {
	seen := false
	for _, d := range current {
		if !d.Valid || d.Kind != vr.Controller && d.Kind != vr.Tracker {
			continue
		}
		for _, p := range previous {
			if p.Index != d.Index || p.Kind != d.Kind || p.Serial != d.Serial || !p.Valid || d.T <= p.T || d.T-p.T > match.PairGap {
				continue
			}
			// A hand in motion can cover several cm between polls.
			track := w.tracks[d.Index]
			if track == nil {
				continue
			}
			last, v, _, ok := track.At(p.T)
			if !ok {
				continue
			}
			at := w.raw.At(last.P.Add(v.Mul(d.T - p.T)))
			left := d.Pose.P.Dist(by.At(at))
			if left >= d.Pose.P.Dist(at) {
				return false
			}
			seen = seen || left < restP
			break
		}
	}
	return seen
}

// judge says in which of the ways a device walks with the head, up to now. Each way carries the raw world of the
// lighthouse into the headset's. A device that lies on a desk is no evidence, and neither is a head that only turns.
// rest has the smallest rest for each way, as a part of the head's way.
// A negative best means that a clear walk contradicts every listed direction.
func (w *worn) judge(head *match.Track, ways []geo.Move, now float64) (best int, rest []float64, ok bool) {
	missing := false
	rest = make([]float64, len(ways))
	for i := range rest {
		rest[i] = math.Inf(1)
	}
	n := int(watch/stride) + 1
	heads, seen := make([]geo.V3, n), make([]bool, n)
	for i := range n {
		p, _, _, there := head.At(now - watch + float64(i)*stride)
		heads[i], seen[i] = p.P, there
	}
	sampled, moved := false, false
	for _, k := range w.tracks {
		at, there := make([]geo.V3, n), make([]bool, n)
		for i := range n {
			if seen[i] {
				p, _, _, fine := k.At(now - watch + float64(i)*stride)
				at[i], there[i] = w.raw.At(p.P), fine
			}
		}
		path, pairs := 0.0, 0
		for i := lag; i < n; i++ {
			if there[i] && there[i-lag] {
				path, pairs = path+flat(heads[i].Sub(heads[i-lag])), pairs+1
			}
		}
		if pairs < (n-lag)/2 {
			continue
		}
		sampled = true
		if path/float64(pairs) < walked*walked {
			continue
		}
		moved = true
		if !missing && outside(ways, heads, at, there) {
			missing = true
		}
		for j, m := range ways {
			distance2 := 0.0
			var offset geo.V3
			sum, count := 0.0, 0
			for i := range n {
				if !there[i] {
					continue
				}
				// Opposite swings must not cancel when checking proximity.
				delta := m.At(at[i]).Sub(heads[i])
				distance2 += flat(delta)
				offset = offset.Add(delta)
				count++
				if i >= lag && there[i-lag] {
					sum += flat(m.Q.Rot(at[i].Sub(at[i-lag])).Sub(heads[i].Sub(heads[i-lag])))
				}
			}
			// A periodic swing can vanish at the one-second lag. Also check the
			// spread of the device about its mean offset over the whole walk.
			spread := distance2/float64(count) - flat(offset.Mul(1/float64(count)))
			if distance2 < float64(count)*beside*beside && spread < follows*follows*path/float64(pairs) {
				rest[j] = min(rest[j], math.Sqrt(sum/path))
			}
		}
	}
	for j := range rest {
		if rest[j] < rest[best] {
			best = j
		}
	}
	w.rest = nil
	if moved {
		w.rest = rest
	}
	switch {
	case !sampled || missing || rest[best] < follows:
		w.evidence = noWalkEvidence
	case moved:
		w.evidence = unmatchedWalk
	default:
		w.evidence = shortWalk
	}
	if missing && len(ways) >= 2 && rest[best] >= strays {
		return -1, rest, false
	}
	if len(ways) < 2 || rest[best] >= follows {
		return best, rest, false
	}
	for j := range rest {
		if j != best && rest[j] < max(clearer*rest[best], strays) {
			return best, rest, false
		}
	}
	return best, rest, true
}

// Fit a yaw without assuming any of the station orders. Only a close match
// over the whole path can rule out the list. Never apply this fit to devices.
func outside(ways []geo.Move, head, device []geo.V3, seen []bool) bool {
	var h, d geo.V3
	var n float64
	for i, ok := range seen {
		if ok {
			h, d, n = h.Add(head[i]), d.Add(device[i]), n+1
		}
	}
	h, d = h.Mul(1/n), d.Mul(1/n)
	var x, z, a, b float64
	for i, ok := range seen {
		if ok {
			u, v := head[i].Sub(h), device[i].Sub(d)
			x += u[0]*v[0] + u[2]*v[2]
			z += v.Cross(u)[1]
			a, b = a+flat(u), b+flat(v)
		}
	}
	// A full step and less than a quarter of its motion left unexplained.
	if a < n*walked*walked || a+b-2*math.Hypot(x, z) > a/16 {
		return false
	}
	yaw := math.Atan2(z, x)
	for _, m := range ways {
		if math.Abs(geo.Wrap(m.Q.YawOf()-yaw)) < math.Pi/4 {
			return false
		}
	}
	return true
}

// flat is the square of the length, seen from above.
func flat(v geo.V3) float64 { return v[0]*v[0] + v[2]*v[2] }
