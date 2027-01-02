package look

import (
	"math"
	"strings"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// The radius of a point, px.
func radius(kind string) float64 {
	switch kind {
	case "station":
		return 10.5
	case "head":
		return 12.5
	case "tracker":
		return 6
	}
	return 7.5
}

func (m *Room) radius(kind string, at spot) float64 {
	return radius(kind) * clamp(m.cam.h/420, .8, 1.2) * clamp(m.cam.far/at.far, .85, 1.25)
}

// Draw paints the room into at.
func (m *Room) Draw(p *ui.Painter, at ui.Rect, k *Inks, font s.Attr) {
	m.points = m.points[:0]
	if !m.placed {
		return
	}
	m.move(spot{x: float64(at.X), y: float64(at.Y)})
	p.Clip(at, 0, func() {
		m.draw(p, k, font)
		if m.shade > 0 {
			p.Fill(at, k.Paper.Alpha(float32(shaded*m.shade)), 0)
		}
	})
}

// move takes the picture to another place of the page, with the names that are on their way.
func (m *Room) move(to spot) {
	dx, dy := to.x-m.cam.x, to.y-m.cam.y
	m.cam.x, m.cam.y, m.goal.x, m.goal.y = to.x, to.y, to.x, to.y
	for _, c := range m.captions {
		c.nowX, c.nowY = c.nowX+dx, c.nowY+dy
	}
}

func (m *Room) draw(p *ui.Painter, k *Inks, font s.Attr) {
	m.drawn = true
	view, blue := m.cam.view(), k.Blue
	if m.one {
		// The color goes when the two worlds are one.
		blue = k.Blue.Mix(k.Ink, float32(1-clamp(m.join/.3, 0, 1)))
	} else if m.fade > 0 {
		blue = k.Blue.Mix(k.Ink, float32(m.fade))
	}
	if m.veil > 0 {
		// The two empty floors go while the room comes.
		defer func() {
			c := &m.cam
			p.Fill(ui.Rect{X: float32(c.x), Y: float32(c.y), W: float32(c.w), H: float32(c.h)}, k.Paper.Alpha(float32(m.veil)), 0)
			m.old.cam.x, m.old.cam.y = c.x, c.y
			m.old.floors.paint(p, m.old.before.floors(m.old.cam, m.old.apart, k, m.glow, float32(m.veil)))
			if m.Along != nil {
				// Whoever stood on them goes back into the floor.
				now, was := m.cam, m.old.before
				was.head, was.hangs = was.head*m.veil, was.hangs*m.veil
				m.cam = m.old.cam
				(&drawing{Room: m, p: p, k: k, font: font, view: m.cam.view()}).sketch(&was)
				m.cam = now
			}
		}()
	} else {
		m.old = old{}
	}
	if m.trace != nil {
		*m.trace = trace{}
	}
	v, d := m.view, &drawing{Room: m, p: p, k: k, font: font, view: view}
	d.begin()
	if m.Empty() {
		d.waiting()
		d.leave()
		return
	}
	// First all find their places, then the picture is drawn from the floor up.
	d.place()
	if m.join > 0 {
		orange := k.Orange.Alpha(m.arriving())
		for i := range m.inside {
			if i.Headset != nil && i.SteamVR != nil {
				at := m.coming().At(i.blue.P)
				d.point("orange "+i.ID, at, i.Kind, orange.Alpha(m.arriving()*m.part(i)), i.full, m.coming().P[1], false)
			}
		}
		d.passing = len(d.posts)
	}
	for i := range m.inside {
		if i.SteamVR == nil || m.one && i.Headset != nil {
			continue
		}
		// The height of the floor of SteamVR is known only when a station relates the two worlds.
		under := math.NaN()
		if m.gap != nil {
			under = m.gap.P[1]
		}
		if v.Open != nil {
			under = 0 // a guess stands in the headset's world
		}
		d.point("orange "+i.ID, i.orange.P, i.Kind, i.paler(k.Orange, k).Alpha(m.part(i)), i.full, under, false)
		if i.Headset == nil && i.ID == m.marked {
			d.ring(d.target, targetReach)
		}
	}
	for i := range m.inside {
		if i.Headset != nil {
			d.point("blue "+i.ID, i.blue.P, i.Kind, i.paler(blue, k).Alpha(m.part(i)), i.full, 0, i.Seen)
			if i.guess && i.ID == m.sway.station {
				d.ring(d.dial, dialReach)
			}
			// One ring at a time: what somebody looks up goes before what they have to look at.
			if i.ID == m.marked || m.marked == "" && i.name.Wanted {
				d.ring(d.target, targetReach)
			}
		}
	}
	// The head is the reference for both prints.
	if v.Me != nil {
		d.point("head", m.head.P, "head", k.Ink, 1, 0, false)
	}
	d.name()
	m.floor(p, k, blue, d.script(1))
	for _, w := range m.wires {
		d.wire(w)
	}
	for i := range m.inside {
		if !i.station() || i.Headset == nil || i.SteamVR == nil {
			continue
		}
		blue, orange := view(i.blue.P), view(i.orange.P)
		if m.one {
			orange = view(m.coming().At(i.blue.P))
		}
		switch {
		case !m.one:
			d.tie(blue, orange, m.part(i)*float32(m.glow[ofBoth]*m.least("blue "+i.ID, "orange "+i.ID)))
		case m.join > 0 && m.Along != nil:
			// It becomes shorter until the two meet.
			long := math.Hypot(blue.x-orange.x, blue.y-orange.y)
			d.tie(blue, orange, m.part(i)*float32(clamp(long/24-1, 0, 1)))
		}
	}
	d.lines()
	d.leave()
	d.show()
	d.write()
}

// coming is where SteamVR is on its way to the headset.
func (m *Room) coming() geo.Move {
	return m.from.Mix(geo.Still, m.way(), m.ground.at)
}

// arriving is how much of its color is left. The last of it goes when it has arrived.
func (m *Room) arriving() float32 { return float32(clamp(m.join/(1-arrived), 0, 1)) }

// paler is the ink of a thing that steps back. A guess lets the floor shine through, and no line shows in a station.
func (i *item) paler(ink s.Color, k *Inks) s.Color {
	if i.guess {
		return ink.Alpha(float32(i.left))
	}
	return k.Paper.Mix(ink, float32(i.left))
}

// part: the stations are not in the picture of the person.
func (m *Room) part(i *item) float32 {
	if i.station() {
		return float32(1 - m.near)
	}
	return 1
}

// drawing is one picture of the room on its way.
type drawing struct {
	*Room
	p     *ui.Painter
	k     *Inks
	font  s.Attr
	view  func(geo.V3) spot
	posts []post
	names []*caption // of the devices
	ways  [][]spot   // from them to their points
	inks  []float32  // how much of its color each of them has
	late  []func()   // the names of the rest
	boxes []box      // where all of them lie
	taken []box

	atOnce  bool // no print has to come softly
	passing int  // so many of the first posts are only there until the two worlds are one
}

// script is what the floor has to know about the names. part: how far it has given way.
func (d *drawing) script(part float64) script {
	s := script{boxes: d.boxes, ways: d.ways, size: d.Type, part: part}
	for _, g := range d.gaps {
		s.gaps = append(s.gaps, gap{g.box.by(d.corner), g.part})
	}
	return s
}

// post is a point of the picture. All of them find their places before the first is drawn, so that the names can lie
// beside them and the floor can give way to the names.
type post struct {
	at    geo.V3
	kind  string
	ink   s.Color
	full  float64
	floor float64
	tick  bool
	ring  func(at spot, r float64)
	print *print
}

func line(from, to spot) *ui.Path {
	return new(ui.Path).MoveTo(float32(from.x), float32(from.y)).LineTo(float32(to.x), float32(to.y))
}

// tie is a dotted line between the two places of one thing.
func (d *drawing) tie(a, b spot, part float32) {
	if math.Hypot(a.x-b.x, a.y-b.y) >= 24 {
		d.p.StrokePath(line(a, b).Dash(0, .1, 7), 2.5, d.k.Soft.Alpha(.7*part))
	}
}

// point takes the place of a point.
func (d *drawing) point(name string, at geo.V3, kind string, ink s.Color, full, floor float64, tick bool) {
	sp := d.view(at)
	r := d.Room.radius(kind, sp)
	if part := d.glow.of(kind); part < 1 {
		left := ink.A
		ink.A = d.k.Paper.A
		ink = d.k.Paper.Mix(ink, float32(part)) // it still covers what is behind it
		ink.A = left
	}
	ink = ink.Alpha(d.cam.inside(sp, r))
	d.posts = append(d.posts, post{at, kind, ink, full, floor, tick, nil, d.print(name)})
	if ink.A > 0 {
		b := box{sp.x - r, sp.y - r, sp.x + r, sp.y + r}
		d.taken = append(d.taken, b)
		if ink.A > 60 { // what has almost gone cannot be meant
			_, id, _ := strings.Cut(name, " ")
			d.points = append(d.points, pointAt{id, spot{x: sp.x - d.cam.x, y: sp.y - d.cam.y}, r})
		}
		if d.trace != nil {
			d.trace.points = append(d.trace.points, traced{at, kind, b, strings.HasPrefix(name, "orange "), tick})
		}
	}
}

// ring puts one around the last point. It reaches so far beyond it, px.
func (d *drawing) ring(paint func(at spot, r float64), reach float64) {
	last := &d.posts[len(d.posts)-1]
	last.ring = paint
	at := d.view(last.at)
	r := d.Room.radius(last.kind, at) + reach
	d.taken = append(d.taken, box{at.x - r, at.y - r, at.x + r, at.y + r})
}

// show paints the points, and first the lines that show how high they are over their floors, if that is known.
func (d *drawing) show() {
	for _, m := range d.posts {
		if d.Room.view.Floor && !math.IsNaN(m.floor) {
			at, foot, ink := d.view(m.at), d.view(geo.V3{m.at[0], m.floor, m.at[2]}), m.ink.Alpha(float32(m.print.part))
			// It ends at the first words that lie on the room, and does not come out below them.
			end, part := 1., 0.
			for _, g := range d.gaps {
				if t, ok := g.box.by(spot{x: d.corner.x, y: d.corner.y - 3}).met(at, foot); ok && t < end {
					end, part = t, g.part
				}
			}
			cut := spot{x: mix(at.x, foot.x, end), y: mix(at.y, foot.y, end)}
			d.pole(at, cut, ink)
			if part > 0 && part < 1 {
				d.pole(cut, foot, ink.Alpha(float32(1-part)))
			}
		}
	}
	// No line goes through a name or other words. It ends a little before, or it would seem to touch the signs.
	const clear = 3
	for _, g := range d.gaps {
		b := g.box.by(d.corner)
		d.p.Fill(ui.Rect{X: float32(b.left), Y: float32(b.top - clear), W: float32(b.right - b.left), H: float32(b.bottom - b.top + 2*clear)}, d.k.Paper.Alpha(float32(g.part)), 3)
	}
	for _, b := range d.boxes {
		d.p.Fill(ui.Rect{X: float32(b.left), Y: float32(b.top - clear), W: float32(b.right - b.left), H: float32(b.bottom - b.top + 2*clear)}, d.k.Paper, 3)
	}
	for _, m := range d.posts {
		if m.kind == "head" {
			d.gaze(float32(m.print.part * d.glow[ofPerson]))
		}
		d.paint(m)
		if m.ring != nil {
			at, k := d.view(m.at), d.k
			d.k = k.pale(d.glow.of(m.kind))
			m.ring(at, d.Room.radius(m.kind, at))
			d.k = k
		}
	}
}

// pole shows how high a point is over its floor.
func (d *drawing) pole(at, foot spot, ink s.Color) {
	d.p.StrokePath(line(at, foot), 1.25, ink.Alpha(.45))
}

// paint draws a point.
func (d *drawing) paint(m post) {
	sp := d.view(m.at)
	r, foot := d.Room.radius(m.kind, sp), sp
	if d.Room.view.Floor && !math.IsNaN(m.floor) {
		foot = d.view(geo.V3{m.at[0], m.floor, m.at[2]})
	}
	m.print.draw = func(d *drawing, part float32) {
		d.pole(sp, foot, m.ink.Alpha(part))
		d.dot(sp, r, m, part)
	}
	d.dot(sp, r, m, float32(m.print.part))
}

func (d *drawing) dot(sp spot, r float64, m post, part float32) {
	kind, ink, full := m.kind, m.ink.Alpha(part), m.full
	// A gap of paper keeps the point apart from the floor and from its neighbours.
	circle(d.p, sp.x, sp.y, r+2, d.k.Paper.Alpha(float32(ink.A)/255))
	if full < 1 {
		ring := new(ui.Path).Circle(float32(sp.x), float32(sp.y), float32(r-1))
		// A station that is not measured has a broken ring, as in the headset. A device that lost its tracking has a closed one.
		if kind == "station" {
			step := float32((r - 1) * 2 * math.Pi / 8)
			ring.Cap(ui.ButtCap).Dash(0, step*.55, step*.45)
		}
		d.p.StrokePath(ring, 2, ink.Alpha(float32(1-full)))
	}
	if full > 0 {
		circle(d.p, sp.x, sp.y, r*mix(.4, 1, full), ink.Alpha(float32(full)))
	}
	// A station that the headset has measured has the same tick as there.
	if m.tick && full == 1 {
		check(d.p, sp.x, sp.y, r, d.k.Paper.Alpha(float32(ink.A)/255))
	}
}

const targetReach = 6.

// target is the ring around a station that the user has to look at, and around what somebody looks up. The point has the
// radius r.
func (d *drawing) target(at spot, r float64) {
	r += targetReach
	d.p.StrokePath(new(ui.Path).Circle(float32(at.x), float32(at.y), float32(r)), 2, d.k.Ink.Alpha(d.cam.inside(at, r)))
}

// check is the tick of the whole app, in a disc of the radius r.
func check(p *ui.Painter, x, y, r float64, c s.Color) {
	f := func(a, b float64) (float32, float32) { return float32(x + a*r), float32(y + b*r) }
	var path ui.Path
	path.MoveTo(f(-.42, .04))
	path.LineTo(f(-.13, .33))
	path.LineTo(f(.42, -.3))
	p.StrokePath(&path, float32(r/5), c)
}

// gaze is where the person looks.
func (d *drawing) gaze(part float32) {
	h := &d.head
	to := func(turn float64) spot { return d.view(h.P.Add(h.Q.Mul(geo.Yaw(turn)).Rot(geo.V3{0, 0, -d.sight}))) }
	d.light(d.view(h.P), to(.38), to(-.38), part)
}

// cone is the same for a direction, which has the length 1.
func (d *drawing) cone(from, way geo.V3, long float64, part float32) {
	to := func(turn float64) spot { return d.view(from.Add(geo.Yaw(turn).Rot(way).Mul(long))) }
	d.light(d.view(from), to(.38), to(-.38), part)
}

// light goes from the head to the line between a and b.
func (d *drawing) light(at, a, b spot, part float32) {
	cone := line(at, a)
	cone.LineTo(float32(b.x), float32(b.y)).Close()
	area := cone.Bounds()
	if area.W < 1 || area.H < 1 {
		return
	}
	// It ends softly, so no light is left at the nearest point of its far side. Somebody who looks at us has no cone, only
	// a smear.
	x, y := b.x-a.x, b.y-a.y
	near := clamp(((at.x-a.x)*x+(at.y-a.y)*y)/max(1e-6, x*x+y*y), 0, 1)
	long := math.Hypot(a.x+x*near-at.x, a.y+y*near-at.y)
	ink := part * float32(.55*clamp(long/d.Room.radius("head", at)-1, 0, 1))
	d.p.FillPathRadialGradient(cone, ui.RadialGradient{
		Center: ui.Point{X: (float32(at.x) - area.X) / area.W, Y: (float32(at.y) - area.Y) / area.H},
		Radius: float32(max(1, long)),
		Stops:  []ui.GradientStop{{Color: d.k.Ink.Alpha(ink), At: 0}, {Color: d.k.Ink.Alpha(0), At: 1}},
	})
}
