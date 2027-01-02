package engine

import (
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// Way is where the one station stands that the user has to look at, seen from the way they look now. People do not know
// their stations by numbers.
type Way string

const (
	NoWay  Way = ""       // no single station is asked for
	Marked Way = "marked" // nobody can tell for sure: it has its mark in the picture
)

// ways are the eight directions to the right, 45 degrees each.
var ways = [8]Way{"ahead", "ahead-right", "right", "behind-right", "behind", "behind-left", "left", "ahead-left"}

const (
	octant  = math.Pi / 4
	overlap = 10 * math.Pi / 180 // so far beyond its edge a direction still holds
	settles = .6                 // for so long another one has to be right before the words change, s
	beside  = .6                 // a station nearer than this, m on the floor, is over the head and in no direction
)

// Compass finds the way. It keeps the words calm while the user turns to the station.
type Compass struct {
	way, next Way
	since     float64
	station   string
}

// Step tells the way now. The answer to another question comes at once.
func (c *Compass) Step(v align.View, now float64) Way {
	i := asked(v)
	if i < 0 {
		*c = Compass{}
		return NoWay
	}
	if id := v.Things[i].ID; c.station != id {
		*c = Compass{station: id}
	}
	switch to := c.look(v, i); {
	case to == c.way:
		c.next = ""
	case c.way == NoWay:
		c.way = to
	case to != c.next:
		c.next, c.since = to, now
	case now-c.since >= settles:
		c.way, c.next = to, ""
	}
	return c.way
}

// asked is the only station that helps, or -1. The place of the headset has to be known: while positions come back, a
// direction would be a guess, and any station is enough.
func asked(v align.View) int {
	if !(v.Say == align.Aligned && v.Look.On || v.Say == align.Glance) {
		return -1
	}
	at := -1
	for i, t := range v.Things {
		if t.Kind == "station" && t.Wanted {
			if at >= 0 {
				return -1
			}
			at = i
		}
	}
	return at
}

func (c *Compass) look(v align.View, i int) Way {
	// Me is nil without a pose of the last second.
	if v.Me == nil || !v.Head || v.Away || !v.Linked || v.Things[i].Headset == nil {
		return Marked
	}
	front, right := v.Me.Q.Rot(geo.V3{0, 0, -1}), v.Me.Q.Rot(geo.V3{1, 0, 0})
	turn := func(p *align.Pose) (float64, bool) {
		to := p.P.Sub(v.Me.P)
		if math.Hypot(to[0], to[2]) < beside {
			return 0, false
		}
		// The right hand stays level when the user looks up or down, and the front does not.
		if math.Hypot(right[0], right[2]) < .5 {
			right = geo.V3{-front[2], 0, front[0]}
		}
		return math.Atan2(to[0]*right[0]+to[2]*right[2], to[0]*right[2]-to[2]*right[0]), true
	}
	angle, ok := turn(v.Things[i].Headset)
	if !ok {
		return Marked
	}
	off := func(angle float64, k int) float64 {
		return math.Abs(math.Remainder(angle-float64(k)*octant, 2*math.Pi))
	}
	k := int(math.Round(angle/octant)+8) % 8
	// A small sway must not restart the settling time at every crossing.
	// Keep the current word first, then the one that is settling.
	for old, w := range ways {
		if (w == c.way || w == c.next) && off(angle, old) < octant/2+overlap {
			k = old
			if w == c.way {
				break
			}
		}
	}
	for j, t := range v.Things {
		if j == i || t.Kind != "station" || t.Headset == nil {
			continue
		}
		if other, ok := turn(t.Headset); ok && off(other, k) < octant/2 {
			return Marked // two stand there
		}
	}
	return ways[k]
}
