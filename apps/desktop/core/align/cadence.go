package align

import (
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
)

const longGap = .15 // s, outside the jitter of a 10 Hz stream

// Passthrough sends one new pose every 100 ms. The PC can see a frame
// early or late at either end of an interval. Check the mean as well.
type cadence struct {
	gaps   [5]float64
	run    int
	lateAt float64 // last gap too long for a pair
	slowAt float64 // last sparse pair or steady low rate
	issue  Say
}

// Keep the last command while the first slow pairs are still ambiguous.
func (c *cadence) paused() bool {
	return c.slowAt != 0 && c.issue != NoHead
}

// A second long gap can outlast the check of the old origin.
func (s *silent) stream(now float64) Say {
	if s.rate.issue == "" && s.rate.gaps[0] > longGap && now-s.c.T > longGap {
		return NoHead
	}
	return s.rate.issue
}

func (c *cadence) regular() bool {
	if c.run < len(c.gaps) {
		return false
	}
	var span float64
	for _, dt := range c.gaps {
		span += dt
	}
	return math.Abs(span/float64(len(c.gaps))-.1) <= .01
}

func (c *cadence) add(at, dt float64) {
	if dt > lostAfter {
		*c = cadence{}
		return
	}
	// Long holes can be separated by a burst of good predictions.
	if dt > longGap && c.lateAt != 0 && at-c.lateAt < 1 {
		c.issue = NoHead
	}
	if dt > match.PairGap {
		c.lateAt = at
	}
	copy(c.gaps[1:], c.gaps[:])
	c.gaps[0] = dt
	if math.Abs(dt-.1) <= .03 {
		c.run++
	} else {
		c.run = 0
	}
	// After a burst, require a full second at the new rate.
	if c.regular() && (c.issue != NoHead || c.run >= 10) {
		c.issue, c.slowAt = Paused, at
		return
	}
	if c.issue == NoHead {
		if at-c.lateAt >= 1 {
			*c = cadence{}
		}
		return
	}
	// Short bursts cannot clear a pause or a pending comparison.
	if c.slowAt != 0 && at-c.lateAt >= .35 {
		*c = cadence{}
		return
	}
	if c.issue == Paused {
		if at-c.slowAt > .55 {
			c.issue = NoHead
		}
		return
	}
	if dt > match.PairGap && c.gaps[1] > match.PairGap {
		c.slowAt = at
	}
	// Give a possible pause time to establish its rate before warning.
	if c.slowAt != 0 && dt > match.PairGap && (c.run < 2 || c.run > len(c.gaps)) {
		c.issue = NoHead
	}
}
