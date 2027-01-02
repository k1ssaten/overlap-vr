package look

import (
	"math"
	"slices"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// While nothing has told which station is which, the room shows what is known: the places of the stations stand, and one
// device of the user is there once for each order. The user looks at a station and moves sideways. A ring of ticks around
// it fills with the way, as in the headset, and what does not go with the head fades.

const (
	ticks = 36
	sweep = .46             // the way that fills the ring, m
	lasts = 4 * time.Second // older movement does not count, neither here nor in core/align
	aside = .16             // how much color a guess keeps when it is ruled out
	calms = .35             // so much closer to the middle of the view must another station be to get the ring, rad
)

// sway is how far the head goes sideways in front of a station.
type sway struct {
	station  string // it has the ring
	from     geo.V3 // where the head was when it got it
	aside    geo.V3 // to the right of somebody who looks at it, seen from there
	way      []passed
	low, top float64 // the ends of the way
}

type passed struct {
	t time.Time
	x float64
}

// guesses are the things of a room whose order is open.
func guesses(o *align.Open) (all []align.Thing, out map[string]bool) {
	out = map[string]bool{}
	for _, g := range slices.Concat(o.Stations, o.Device) {
		all, out[g.ID] = append(all, g.Thing), g.Out
	}
	return
}

// follow finds the station that the user looks at, and how far they have gone in front of it.
func (m *Room) follow(v align.View) {
	w := &m.sway
	if v.Open == nil || v.Me == nil {
		*w = sway{}
		return
	}
	front := v.Me.Q.Rot(geo.V3{0, 0, -1})
	var best *align.Guess
	least := math.Inf(1)
	for i := range v.Open.Stations {
		g := &v.Open.Stations[i]
		if !g.Seen {
			continue
		}
		way := g.Headset.P.Sub(v.Me.P)
		off := math.Acos(clamp(way.Dot(front)/max(1e-6, way.Len()), -1, 1))
		if g.ID == w.station {
			off -= calms
		}
		if off < least {
			least, best = off, g
		}
	}
	if best == nil {
		*w = sway{}
		return
	}
	if best.ID != w.station {
		way := best.Headset.P.Sub(v.Me.P)
		right := geo.V3{-way[2], 0, way[0]}
		*w = sway{station: best.ID, from: v.Me.P, aside: right.Mul(1 / max(1e-6, right.Len()))}
	}
	x := v.Me.P.Sub(w.from).Dot(w.aside)
	w.way = append(w.way, passed{m.last, x})
	w.way = slices.DeleteFunc(w.way, func(p passed) bool { return m.last.Sub(p.t) > lasts })
	w.low, w.top = x, x
	for _, p := range w.way {
		w.low, w.top = min(w.low, p.x), max(w.top, p.x)
	}
}

const dialReach = 13.5

// dial is the ring. The lowest tick is where the user began. It fills to the side to which they go.
func (d *drawing) dial(at spot, r float64) {
	w := &d.Room.sway
	low, top := w.low/sweep, w.top/sweep
	outer := r + dialReach
	inner := outer - 6.5
	for k := range ticks {
		turn := (float64(k) + .5) / ticks
		x, y := math.Sin(2*math.Pi*turn), math.Cos(2*math.Pi*turn)
		ink, wide := d.k.Ink.Alpha(.22), float32(1.5)
		if turn >= low && turn <= top || turn-1 >= low && turn-1 <= top || top-low >= 1 {
			ink, wide = d.k.Ink, 2
		}
		d.p.StrokePath(line(spot{x: at.x + x*inner, y: at.y + y*inner}, spot{x: at.x + x*outer, y: at.y + y*outer}), wide, ink)
	}
}
