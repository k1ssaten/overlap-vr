package look

import (
	"slices"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// wire is a fine line between two stations that are neighbours on the way round the room. Together they are the circuit
// that the headset shows as light. They are there only while the two worlds are one: before, the dotted line between the
// two places of one station has another meaning, see tie.
type wire struct {
	a, b      string // the serial numbers
	from, to  geo.V3
	on        bool    // it belongs to the circuit of now
	goal, now float64 // 1: the headset has seen both ends
}

const (
	unseen = .4 // how much is left of a wire to a station that the headset has not seen
	fading = .5 // how long a wire needs to come or go, s
	// Which stations are neighbours is decided once. It is asked again only when one has moved by this, m.
	moved = .3
)

// wireUp joins the stations. The wires that stay are left alone when one more station comes, or one goes.
func (m *Room) wireUp(fresh bool) {
	var all []*item
	if m.one {
		for i := range m.inside {
			if i.station() && i.Headset != nil {
				all = append(all, i)
			}
		}
	}
	other := len(all) != len(m.strung)
	for _, i := range all {
		at, ok := m.strung[i.ID]
		other = other || !ok || at.Dist(i.blue.P) > moved
	}
	if other {
		m.strung = map[string]geo.V3{}
		places := make([]geo.V3, len(all))
		for k, i := range all {
			places[k], m.strung[i.ID] = i.blue.P, i.blue.P
		}
		for _, w := range m.wires {
			w.on = false
		}
		order, closed := geo.Circuit(places)
		for k := range order {
			if k+1 == len(order) && !closed {
				break
			}
			a, b := all[order[k]].ID, all[order[(k+1)%len(order)]].ID
			at := slices.IndexFunc(m.wires, func(w *wire) bool { return w.a == a && w.b == b || w.a == b && w.b == a })
			if at < 0 {
				at, m.wires = len(m.wires), append(m.wires, &wire{a: a, b: b})
			}
			m.wires[at].on = true
		}
		m.dirty = true
	}
	for _, w := range m.wires {
		w.goal = pick(w.on, 1., 0.)
		for _, i := range all {
			switch i.ID {
			case w.a:
				w.from = i.blue.P
			case w.b:
				w.to = i.blue.P
			default:
				continue
			}
			if w.on && !i.Seen {
				w.goal = unseen
			}
		}
		if fresh {
			w.now = w.goal
		}
	}
}

// pull moves the wires on. It tells if one has changed. A new circuit waits until SteamVR has arrived.
func (m *Room) pull(dt float64) (busy bool) {
	for _, w := range m.wires {
		goal, was := pick(m.join > 0, 0, w.goal), w.now
		if by := dt / fading; m.Calm {
			w.now = goal
		} else {
			w.now = clamp(goal, was-by, was+by)
		}
		busy = busy || w.now != was
	}
	m.wires = slices.DeleteFunc(m.wires, func(w *wire) bool { return !w.on && w.now == 0 })
	return busy
}

// wire paints one of them, under the points and the names.
func (d *drawing) wire(w *wire) {
	ink := w.now * (1 - d.Room.near)
	if ink == 0 {
		return
	}
	// In a close view the eye can stand between two stations.
	a, b := w.from, w.to
	deep := func(p geo.V3) float64 { return d.cam.far - p.Sub(d.cam.at).Dot(d.cam.toward()) - .2 }
	switch p, q := deep(a), deep(b); {
	case p <= 0 && q <= 0:
		return
	case p < 0:
		a = b.Mix(a, q/(q-p))
	case q < 0:
		b = a.Mix(b, p/(p-q))
	}
	d.p.StrokePath(line(d.view(a), d.view(b)), 1.25, d.k.Ink.Alpha(float32(.3*ink)))
	if d.trace != nil {
		d.trace.wires = append(d.trace.wires, *w)
	}
}
