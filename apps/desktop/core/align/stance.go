package align

import (
	"maps"
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// In a normal walk each foot passes only 5 cm beside the middle of the body, and the hips sway as
// much. But the left foot stays left of the right one. So compare the two with each other, over
// whole strides: what one foot is ahead of the other then cancels.
type stance struct {
	feet       [2]string // serial numbers
	from       [3]geo.V3 // the feet and the head at the beginning
	walks      [2]bool   // each foot has gone where the head has gone
	near, far  float64   // the shortest and longest way between the feet: a stride changes it
	low        [2]float64
	raised     [2]int // samples off the floor
	lifted     int    // the foot of the last step, from 1
	steps      int    // steps on the spot, one foot after the other
	n          int
	apart      float64 // how far the second foot is to the right of the first one, in eye heights
	last       float64
	left, wins int // the foot of the last answer, and how many answers in a row agree
}

const (
	stanceSamples = 32   // seconds with a glance down in between count together
	stanceClear   = .035 // 5 cm between the feet
	stanceClose   = .02  // half of that needs twice the time
	stancePause   = 10.  // s
	stepHeight    = .03  // m
)

func (s *stance) add(ids [2]string, at [2]geo.V3, head, right geo.V3, now, height float64) {
	if ids[0] > ids[1] {
		ids[0], ids[1], at[0], at[1] = ids[1], ids[0], at[1], at[0]
	}
	if ids != s.feet || now-s.last > stancePause {
		*s = stance{feet: ids, from: [3]geo.V3{at[0], at[1], head}, near: math.Inf(1), low: [2]float64{at[0][1], at[1][1]}}
	}
	s.last = now
	s.n++
	s.apart += at[1].Sub(at[0]).Dot(right) / height
	way := head.Sub(s.from[2])
	for i, p := range at {
		// A tracker on the floor stays behind, and a leg that only crosses the other goes elsewhere.
		s.walks[i] = s.walks[i] || flat(way) > .15*.15*height*height && flat(p.Sub(s.from[i]).Sub(way)) < .25*flat(way)
	}
	var up [2]float64
	for i, p := range at {
		s.low[i] = min(s.low[i], p[1])
		up[i] = p[1] - s.low[i]
	}
	for i := range at {
		// One sample can be a jump. The other foot carries the body: both do not sway up and down.
		if up[i] < stepHeight || up[1-i] > stepHeight/2 {
			s.raised[i] = 0
		} else if s.raised[i]++; s.raised[i] == 2 && s.lifted != i+1 {
			s.lifted = i + 1
			s.steps++
		}
	}
	between := math.Sqrt(flat(at[1].Sub(at[0])))
	s.near, s.far = min(s.near, between), max(s.far, between)
}

// answer tells which foot is the left one. It begins a new count each time.
func (s *stance) answer(height float64) (left, right string, wins int) {
	// Legs that only cross each other lift once each.
	walked := s.walks[0] && s.walks[1] && s.far-s.near >= .05*height
	if s.n < stanceSamples || !walked && s.steps < 4 {
		return "", "", 0
	}
	mean := s.apart / float64(s.n)
	if math.Abs(mean) < stanceClose || math.Abs(mean) < stanceClear && s.n < 2*stanceSamples {
		if s.n >= 4*stanceSamples {
			*s = stance{} // side by side in the picture of both: this walk tells nothing
		}
		return "", "", 0
	}
	first := 0
	if mean < 0 {
		first = 1
	}
	if s.wins == 0 || s.left != first {
		s.left, s.wins = first, 0
	}
	s.wins++
	s.n, s.apart, s.walks, s.steps = 0, 0, [2]bool{}, 0
	return s.feet[first], s.feet[1-first], s.wins
}

// nameFeet takes the answer for feet without a name at once. To change a name takes three of them,
// as with any other estimate. A choice of the user and a role in SteamVR stay.
func (p *trackerParts) nameFeet(height float64) bool {
	left, right, wins := p.stance.answer(height)
	if wins == 0 {
		return false
	}
	want := map[string]string{hashed(left): PartLeftFoot, hashed(right): PartRightFoot}
	current := p.automatic()
	same, named := 0, false
	for key, part := range want {
		if _, ok := p.roles[key]; ok || p.chosen[key] != "" && p.chosen[key] != part {
			return false
		}
		if other := owner(p.chosen, part); other != "" && other != key {
			return false
		}
		if current[key] == part || p.chosen[key] == part {
			same++
			continue
		}
		named = named || current[key] != "" || owner(current, part) != "" || p.known[key] != "" || owner(p.known, part) != ""
	}
	if same == 2 || named && wins < 3 {
		return false
	}
	next := maps.Clone(p.known)
	for key, part := range want {
		if p.chosen[key] == part {
			continue
		}
		maps.DeleteFunc(next, func(k, v string) bool { return k == key || v == part && want[k] == "" })
		next[key] = part
	}
	p.known = next
	return true
}
