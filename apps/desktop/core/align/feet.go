package align

import (
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// Small steps need not move the head. Look for a low pair taking turns
// lifting or landing while the other foot stays planted.
type footPair struct {
	feet                [2]*partTrack
	history             [4][2]geo.V3 // 400 ms at 10 Hz
	run, seen, windows  int
	moving, last, moves int
}

func (f *footPair) add(left, right *partTrack, axis bool, now, floor, height float64) {
	// A brief hand occlusion can show motion but gives no side votes.
	if !axis {
		left, right = f.feet[0], f.feet[1]
	}
	feet := [2]*partTrack{left, right}
	if left == nil || right == nil || left.sampled != now || right.sampled != now {
		f.run, f.moving = 0, 0
		return
	}
	if feet != f.feet {
		*f = footPair{feet: feet}
	}
	pos := [2]geo.V3{left.pos, right.pos}
	for _, p := range pos {
		if y := p[1] - floor; y < .03 || y > .15*height {
			f.run, f.moving = 0, 0
			return
		}
	}
	if axis {
		f.seen++
	}
	slot := &f.history[f.run%len(f.history)]
	before := *slot
	*slot = pos
	f.run++
	if f.run <= len(f.history) {
		return
	}
	// The height of an instep strap and small lifts vary little with stature.
	moving := 0
	for i, p := range pos {
		if math.Abs(p[1]-before[i][1]) > .008 && p.Dist(before[i]) > .015 &&
			pos[1-i].Dist(before[1-i]) < .006 {
			moving = i + 1
		}
	}
	// Ignore isolated pose jumps.
	if moving != 0 && moving == f.moving && moving != f.last {
		f.last = moving
		f.moves++
	}
	f.moving = moving
}

// Only fill blanks. A correction still needs three strong windows.
func (f *footPair) finish() [2]*partTrack {
	if f.seen < partQuorum {
		*f = footPair{}
		return [2]*partTrack{}
	}
	f.seen = 0
	f.windows++
	if f.windows >= 2 && f.moves >= 4 {
		pair := f.feet
		*f = footPair{}
		return pair
	}
	if f.windows >= 4 {
		*f = footPair{}
	}
	return [2]*partTrack{}
}
