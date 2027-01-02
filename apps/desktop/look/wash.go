package look

import (
	"math"

	s "github.com/egoist/mygo/style"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// wash is the color of the floor during a sync. It is the sign of the app, as large as the room: the blue of the headset comes
// from one side, the orange of SteamVR from the other, and in the middle the two are one ink. It belongs to the room and
// turns with it. In the view of the body it is as small as the floor there, and the user stands in its middle.
type wash struct {
	at           geo.V3 // the middle, the way from blue to orange, and how far the floor goes on that way, m
	way          geo.V3
	reach        float64
	part         float64 // how much of the color there is
	turn         float64 // 0: the floor still has the ink of the headset alone, 1: the two have come together
	blue, orange s.Color
	lift         float64 // how much stronger a dot in color is
	leaves       bool    // this is the floor of SteamVR on its way: what the other one has taken over goes from it
}

// on gives the color of a dot of the floor, and how much stronger it is.
func (w *wash) on(at geo.V3, ink s.Color) (s.Color, float64) {
	t := at.Sub(w.at).Dot(w.way) / w.reach
	// The middle gets its ink first.
	come := ease(clamp(1.6*w.turn-.6*min(1, math.Abs(t)), 0, 1))
	if w.leaves {
		return ink.Alpha(float32(1 - come)), 1
	}
	side := w.part * ease(clamp((math.Abs(t)-.1)/.8, 0, 1))
	c := ink.Mix(pick(t < 0, w.blue, w.orange), float32(side))
	return w.blue.Mix(c, float32(come)), mix(1, w.lift, side*come)
}

// like: nobody could see the difference.
func (w wash) like(o wash) bool {
	near := w.at.Dist(o.at) < .01
	w.at = o.at
	return near && w == o
}

// synced: the two worlds are one, and the headset holds them together now. Only then the floor has color.
func (m *Room) synced() bool { return m.one && m.view.Say == align.Aligned }

// tints moves the color of the floor on. It tells if it is still on its way.
func (m *Room) tints(dt float64) bool {
	goal, atOnce := pick(m.synced(), 1., 0.), m.Calm || !m.washed
	m.washed = true
	switch {
	case atOnce || !m.one || m.join > 0:
		m.tint = goal // the colors come and go with the two floors
	default:
		by := dt / opening.Seconds()
		m.tint = clamp(goal, m.tint-by, m.tint+by)
	}
	to := m.yaw
	if m.body && m.view.Me != nil {
		to = m.facing
	}
	off := math.Remainder(to-m.axis, 2*math.Pi)
	if atOnce || m.tint == 0 || m.join == 1 || math.Abs(off) < .002 {
		m.axis = to
	} else {
		// Another view can turn it.
		m.axis += off * (1 - math.Exp(-7*dt))
	}
	return m.tint != goal || m.axis != to
}

// wash is the color of the floor now, or none.
func (m *Room) wash(k *Inks) (w wash, ok bool) {
	turn := clamp((.7-m.join)/.7, 0, 1)
	if k.Plain || !m.one || m.tint == 0 && turn == 1 {
		return
	}
	g := &m.ground
	way := (&camera{yaw: m.axis}).right() // blue is at the left in the view that nobody has turned
	x, z := axes(g.turn)
	at, reach := g.at, math.Hypot(way.Dot(x)*g.w/2, way.Dot(z)*g.d/2)
	if m.near > 0 {
		at, reach = at.Mix(m.head.P, m.near), mix(reach, .9, m.near)
	}
	return wash{at, way, max(.1, reach), ease(m.tint), turn, k.Blue, k.Orange, k.Lift, false}, true
}
