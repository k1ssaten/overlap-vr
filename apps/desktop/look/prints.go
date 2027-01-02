package look

import (
	"maps"
	"slices"

	s "github.com/egoist/mygo/style"
)

// print is a point or a name as the last picture had it. In the window none of them comes or goes from one picture to the
// next. What is new gains its color. What is gone stays where it was and loses it, whatever has become of the room.
type print struct {
	part float64 // how much of the color is there
	on   bool    // it is in this picture
	draw func(d *drawing, part float32)
}

// print finds the one of this name. In the card, and in a picture that has to stand at once, it has all of its color.
func (d *drawing) print(name string) *print {
	m := d.Room
	if m.Along == nil {
		return &print{part: 1}
	}
	p := m.prints[name]
	if p == nil {
		p = &print{part: pick(d.atOnce, 1., 0.)}
		m.prints[name] = p
	}
	if !p.on && p.part < 1 {
		p.part, m.dirty = min(1, p.part+m.step/turning.Seconds()), true
	}
	p.on = true
	return p
}

// begin asks for each print anew.
func (d *drawing) begin() {
	m := d.Room
	if d.atOnce = m.prints == nil || m.Calm; d.atOnce {
		m.prints = map[string]*print{}
	}
	for _, p := range m.prints {
		p.on = false
	}
}

// least is how much there is of both of them.
func (m *Room) least(a, b string) float64 {
	if p, q := m.prints[a], m.prints[b]; p != nil && q != nil {
		return min(p.part, q.part)
	}
	return 1
}

// leave draws what is on its way out. It takes no place from the others.
func (d *drawing) leave() {
	m := d.Room
	trace := m.trace
	m.trace = nil
	for _, name := range slices.Sorted(maps.Keys(m.prints)) {
		p := m.prints[name]
		if p.on {
			continue
		}
		if p.part -= 2 * m.step / turning.Seconds(); p.part <= 0 || p.draw == nil {
			delete(m.prints, name)
			continue
		}
		p.draw(d, float32(p.part))
		m.dirty = true
	}
	m.trace = trace
}

// word is a part of a name.
type word struct {
	text       string
	x, y, size float64
	soft       bool
}

// say writes a name that has a print.
func (d *drawing) say(p *print, more float32, words ...word) {
	p.draw = func(d *drawing, part float32) {
		for _, w := range words {
			d.sized(w.text, w.x, w.y, w.size, pick[s.Color](w.soft, d.k.Soft, d.k.Ink).Alpha(part*more))
		}
	}
	p.draw(d, float32(p.part))
}
