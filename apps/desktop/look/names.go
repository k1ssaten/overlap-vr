package look

import (
	"math"
	"slices"
	"strings"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

type box struct{ left, top, right, bottom float64 }

func (b box) hits(o box, free float64) bool {
	return b.left < o.right+free && b.right > o.left-free && b.top < o.bottom+free && b.bottom > o.top-free
}

func (b box) by(o spot) box { return box{b.left + o.x, b.top + o.y, b.right + o.x, b.bottom + o.y} }

// met is how far the way from one point to another one goes before it comes to the box, 0 to 1. ok: it does.
func (b box) met(from, to spot) (far float64, ok bool) {
	out := 1.
	for _, x := range [][4]float64{{from.x, to.x - from.x, b.left, b.right}, {from.y, to.y - from.y, b.top, b.bottom}} {
		if math.Abs(x[1]) < 1e-9 {
			if x[0] < x[2] || x[0] > x[3] {
				return 0, false
			}
			continue
		}
		a, b := (x[2]-x[0])/x[1], (x[3]-x[0])/x[1]
		far, out = max(far, min(a, b)), min(out, max(a, b))
	}
	return far, far <= out
}

// caption is a name beside its point. It moves softly to its place.
type caption struct {
	id    string
	texts []string // the first one that has room is used
	at    spot
	rests spot // where the point will be when the view has come to rest
	r     float64
	side  float64 // -1: left of the point, 1: right
	wish  float64 // the better side. A small window can have room only on the other one.
	w     float64
	x, y  float64 // left edge and middle of the text, where it shall be
	nowX  float64
	nowY  float64
	of    *item // nil: the head
}

// weak is a battery that needs the charger soon. The picture tells no other, so that it stays calm.
func (i *item) weak() bool {
	return i != nil && i.Battery != nil && *i.Battery <= lowBattery && !(i.Charging != nil && *i.Charging)
}

// kind is what it is the name of.
func (c *caption) kind() string {
	if c.of == nil {
		return "head"
	}
	return c.of.Kind
}

// charge is the battery behind a name. It gives the room that it takes.
func (d *drawing) charge(c *caption, part float32) float64 {
	if !c.of.weak() {
		return 0
	}
	const gap = 7
	x := float32(0)
	if part > 0 {
		x = float32(c.nowX + d.wide(c.texts[0]) + gap)
	}
	return gap + float64(charge(d.p, d.font, x, float32(c.nowY), float32(d.Type*small), *c.of.Battery, false, d.k.Soft.Alpha(part), d.k.Alarm.Alpha(part), part > 0))
}

// row is the way between two names of a column, and half the height of one, px.
func (m *Room) row() (float64, float64) { return m.Type * 1.7, m.Type * .7 }

// small is the size of what stands behind a name, as part of the size of the name.
const small = .85

func (d *drawing) shape(text string, size float64) *ui.TextLayout {
	return d.p.ShapeText(text, s.Of(d.font, s.FontSize(d.Type*size)), 0)
}
func (d *drawing) wide(text string) float64 { return math.Ceil(float64(d.shape(text, 1).Width)) }

func (d *drawing) text(text string, x, y float64, c s.Color) { d.sized(text, x, y, 1, c) }

func (d *drawing) sized(text string, x, y, size float64, c s.Color) {
	l := d.shape(text, size)
	if d.trace != nil && text != "" {
		d.trace.texts = append(d.trace.texts, text)
		d.trace.names = append(d.trace.names, box{x, y - d.Type*size/2, x + float64(l.Width), y + d.Type*size/2})
	}
	d.p.Text(l, float32(x), float32(y)-l.Height/2, c)
}

// lay tells where words will lie, so that the floor can give way to them. The middle of them is at y.
func (d *drawing) lay(x, y, w float64) {
	high := .44 * d.Type
	d.boxes = append(d.boxes, box{x - 2, y - high, x + w + 2, y + high})
}

// path is the way from a name to its point: from the inner edge of the name a short level piece, then straight. Nil: the
// name stands at the point.
func (c *caption) path() []spot {
	edge := pick(c.side < 0, c.nowX+c.w+6, c.nowX-6)
	if c.side*(edge-c.at.x) < c.r+8 {
		return nil
	}
	from, knee := spot{x: edge, y: c.nowY}, spot{x: edge - c.side*8, y: c.nowY}
	dx, dy := c.at.x-knee.x, c.at.y-knee.y
	far := math.Hypot(dx, dy)
	if far <= c.r {
		return []spot{from, knee}
	}
	return []spot{from, knee, {x: c.at.x - dx/far*(c.r+2), y: c.at.y - dy/far*(c.r+2)}}
}

// place finds the places of the names. They stand in two columns beside the person, as beside a figure in an atlas.
func (d *drawing) place() {
	m, v := d.Room, d.Room.view
	var all []*caption
	// On which side a name stands is chosen for the view that the window moves to. The way there leaves no trace then.
	rests := d.view
	if m.Along != nil {
		rests = m.goal.view()
	}
	put := func(id string, texts []string, p geo.V3, kind string, of *item) {
		at := d.view(p)
		if d.cam.inside(at, m.radius(kind, at)) == 0 {
			return
		}
		c := m.captions[id]
		if c == nil {
			c = &caption{id: id, nowX: math.NaN()}
		}
		c.texts, c.at, c.r, c.of, c.rests = texts, at, m.radius(kind, at), of, rests(p)
		all = append(all, c)
	}
	if v.Me != nil {
		put("head", []string{m.headName}, m.head.P, "head", nil)
	}
	// Every point of the picture keeps its place free, also the second print of a device.
	blocked := m.closed()
	block := func(p geo.V3, kind string) {
		at := d.view(p)
		r := m.radius(kind, at)
		blocked = append(blocked, box{at.x - r, at.y - r, at.x + r, at.y + r})
	}
	if v.Me != nil {
		block(m.head.P, "head")
	}
	for i := range m.inside {
		if !i.station() && i.name.Name != "" {
			texts := []string{i.name.Name}
			if i.name.Note != "" {
				texts = []string{i.name.Name + "  " + i.name.Note, i.name.Name}
			}
			put(i.ID, texts, i.at().P, i.Kind, i)
		}
		if i.station() && m.near > .5 {
			continue
		}
		if i.Headset != nil {
			block(i.blue.P, i.Kind)
		}
		if i.SteamVR != nil && !(m.one && i.Headset != nil) {
			block(i.orange.P, i.Kind)
		}
	}
	groups := [][]*caption{all}
	if !m.body {
		groups = together(all)
	}
	for _, g := range groups {
		if len(g) > 0 {
			blocked = d.group(g, blocked)
		}
	}
	k := pick(m.Calm, 1, 1-math.Exp(-14*m.step))
	clear(m.captions)
	for _, c := range all {
		m.captions[c.id] = c
		if math.IsNaN(c.nowX) || math.Hypot(c.x-c.nowX, c.y-c.nowY) < .4 {
			c.nowX, c.nowY = c.x, c.y
		} else {
			c.nowX, c.nowY = mix(c.nowX, c.x, k), mix(c.nowY, c.y, k)
			m.dirty = true
		}
		d.lay(c.nowX, c.nowY, c.w)
		d.print("name " + c.id)
	}
	d.names = all
	for _, c := range all {
		if path := c.path(); path != nil {
			d.ways, d.inks = append(d.ways, path), append(d.inks, float32(d.print("name "+c.id).part*d.glow.of(c.kind())))
		}
	}
}

// lines ties the names of the devices to their points. They are drawn before the points, so that they end behind them.
func (d *drawing) lines() {
	for i, way := range d.ways {
		path := line(way[0], way[1])
		for _, to := range way[2:] {
			path.LineTo(float32(to.x), float32(to.y))
		}
		d.p.StrokePath(path, 1, d.k.Faint.Alpha(.9*d.inks[i]))
	}
}

// group places the names of points that are close to each other, and gives the places back that are taken then.
func (d *drawing) group(group []*caption, blocked []box) []box {
	area := d.cam.sides()
	row, half := d.row()
	var head *caption
	low, high, axis := math.Inf(1), math.Inf(-1), 0.
	for _, c := range group {
		if c.id == "head" {
			head = c
		}
		low, high = min(low, c.at.x-c.r), max(high, c.at.x+c.r)
		axis += c.rests.x / float64(len(group))
	}
	ahead := 0.
	if head != nil {
		axis = head.rests.x
		// The name of the headset stands behind it, away from the cone that shows where it looks.
		ahead = d.head.Q.Rot(geo.V3{0, 0, -1}).Dot(d.cam.right())
	}
	gap := pick(len(group) > 1, 30., 6.)
	// Those that are clearly on one side choose first. The rest go where the next name is farther away.
	order := slices.Clone(group)
	slices.SortStableFunc(order, func(a, b *caption) int {
		if (a == head) != (b == head) {
			return pick(a == head, -1, 1)
		}
		return int(sign(math.Abs(b.rests.x-axis) - math.Abs(a.rests.x-axis)))
	})
	for n, c := range order {
		off := c.rests.x - axis
		if c == head {
			off = -ahead * 100
		}
		if math.Abs(off) > pick(c.wish != 0 && c.wish != sign(off), 18., 6.) {
			c.side = sign(off)
		} else if c.side = c.wish; c.side == 0 {
			free := func(side float64) float64 {
				room := 200.
				for _, o := range order[:n] {
					if o.side == side {
						room = min(room, math.Abs(o.rests.y-c.rests.y))
					}
				}
				return room
			}
			c.side = pick(free(1) >= free(-1), 1., -1.)
		}
		c.wish = c.side
	}
	// turned are the names that go to the other side.
	place := func(turned func(c *caption) bool) bool {
		free := true
		for _, side := range []float64{-1, 1} {
			var column []*caption
			for _, c := range group {
				if pick(turned(c), -c.side, c.side) == side {
					column = append(column, c)
				}
			}
			slices.SortFunc(column, func(a, b *caption) int {
				if a.at.y != b.at.y {
					return int(sign(a.at.y - b.at.y))
				}
				return strings.Compare(a.id, b.id)
			})
			inner := pick(side < 0, low-gap-6, high+gap+6)
			room := pick(side < 0, inner-6-area.left, area.right-6-inner)
			ys := make([]float64, len(column))
			for i, c := range column {
				// At the edge of a small window the short form has to do.
				more := d.charge(c, 0)
				for len(c.texts) > 1 && d.wide(c.texts[0])+more > room {
					c.texts = c.texts[1:]
				}
				c.w, ys[i] = d.wide(c.texts[0])+more, c.at.y
			}
			for i, y := range spread(ys, row, area.top+half+1, area.bottom-half-1) {
				c := column[i]
				c.x, c.y = pick(side < 0, inner-c.w, inner), y
				free = free && !d.bad(c.box(c.x, c.y, half), blocked)
			}
		}
		return free
	}
	if !place(func(*caption) bool { return false }) {
		// A name in the middle can stand on either side. The others can only go there together, and not where some stand
		// left and some right: the line of each would cross the person.
		middle := func(c *caption) bool { return c == head || math.Abs(c.rests.x-axis) <= 6 }
		left, right := false, false
		for _, c := range group {
			if !middle(c) {
				left, right = left || c.rests.x < axis, right || c.rests.x > axis
			}
		}
		turned := middle
		fits := place(turned)
		if !fits && !(left && right) {
			turned = func(*caption) bool { return true }
			fits = place(turned)
		}
		if fits {
			for _, c := range group {
				if turned(c) {
					c.side = -c.side
				}
			}
		} else {
			// No column fits: each name for itself, at the closest free place.
			for _, c := range group {
				d.taken = blocked
				if x, y, ok := d.near(c.at, c.w, 2*half, c.side); ok {
					c.x, c.y = x, y+half
					c.side = pick(c.x+c.w/2 < c.at.x, -1., 1.)
				}
				blocked = append(blocked, c.box(c.x, c.y, half))
			}
			d.taken = nil
			return blocked
		}
	}
	for _, c := range group {
		blocked = append(blocked, c.box(c.x, c.y, half))
	}
	return blocked
}

func (c *caption) box(x, y, half float64) box { return box{x, y - half, x + c.w, y + half} }

// bad: the place is outside the picture or taken.
func (d *drawing) bad(b box, taken []box) bool {
	area := d.cam.sides()
	return b.left < area.left+6 || b.right > area.right-6 || b.top < area.top || b.bottom > area.bottom ||
		slices.ContainsFunc(taken, func(o box) bool { return b.hits(o, 3) })
}

// near reserves the closest free place for a label. side: beside the point first, not over it.
func (d *drawing) near(at spot, w, h, side float64) (float64, float64, bool) {
	area := d.cam.sides()
	try := func(x, y float64) bool {
		b := box{x, y, x + w, y + h}
		if y < area.top+4 || y+h > area.bottom-4 || d.bad(b, d.taken) {
			return false
		}
		d.taken = append(d.taken, b)
		return true
	}
	x, gap := clamp(at.x-w/2, area.left+6, area.right-w-6), pick(side != 0, 16., 19.)
	beside := []float64{at.x + gap, at.x - gap - w}
	if side < 0 {
		beside[0], beside[1] = beside[1], beside[0]
	}
	for n := range 4 {
		dy := float64(n) * (h + 4)
		above, below := at.y-gap-h-dy, at.y+gap+dy
		if side == 0 && try(x, above) {
			return x, above, true
		}
		for _, y := range []float64{at.y - h/2 - dy, at.y - h/2 + dy} {
			for _, x := range beside {
				if try(x, y) {
					return x, y, true
				}
			}
		}
		// In a small view another station can occupy both the side and the space just above.
		for _, dx := range []float64{0, -w / 2, w / 2, -w, w} {
			for _, y := range []float64{above, below} {
				if try(x+dx, y) {
					return x + dx, y, true
				}
			}
		}
	}
	// A long name can fit only against an edge. It keeps its line.
	for y := area.top + 6; y+h <= area.bottom-6; y += h + 4 {
		for _, x := range []float64{area.left + 6, area.right - 6 - w} {
			if try(x, y) {
				return x, y, true
			}
		}
	}
	return 0, 0, false
}

// name finds the places of the names of the stations and of what is outside, where the points and the devices leave room.
func (d *drawing) name() {
	m := d.Room
	_, half := m.row()
	half++
	d.taken = append(d.taken, m.closed()...)
	for _, c := range m.captions {
		d.taken = append(d.taken, c.box(c.nowX, c.nowY, half-1))
	}
	fixed := len(d.taken)
	d.outside(half)
	// In the window the place is chosen for the view at rest, as with the devices, and the name goes there softly. On its
	// way the picture can come so close to the upper edge that no name fits over a station.
	rests := d.view
	if m.Along != nil && m.cam != m.goal {
		rests, d.taken = m.goal.view(), append(d.resting(half), d.taken[fixed:]...)
	}
	labels := map[string]*spot{}
	for i := range m.inside {
		if !i.station() || m.near > .5 || i.name.Name == "" {
			continue
		}
		at := d.view(i.at().P)
		if m.cam.inside(at, m.radius(i.Kind, at)) == 0 {
			continue
		}
		rest := rests(i.at().P)
		name, note, channel := d.wide(i.name.Name), 0., 0.
		if i.name.Note != "" {
			note = d.wide(i.name.Note) + 6
		} else if i.name.Channel != "" {
			channel = math.Ceil(float64(d.shape(i.name.Channel, small).Width)) + 7
		}
		w := name + note + channel
		x, y, ok := d.near(rest, w, 2*half, 0)
		if !ok && channel > 0 {
			// The name alone tells enough where there is little room.
			w, channel = name, 0
			x, y, ok = d.near(rest, w, 2*half, 0)
		}
		if !ok {
			continue
		}
		if m.Along != nil {
			to := spot{x: x - rest.x, y: y - rest.y}
			l := m.labels[i.ID]
			switch {
			case l == nil || m.Calm || math.Hypot(to.x-l.x, to.y-l.y) < .4:
				l = &to
			default:
				k := 1 - math.Exp(-14*m.step)
				l.x, l.y, m.dirty = mix(l.x, to.x, k), mix(l.y, to.y, k), true
			}
			labels[i.ID] = l
			if x, y = at.x+l.x, at.y+l.y; m.cam != m.goal {
				area := d.cam.sides()
				x, y = clamp(x, area.left+6, area.right-6-w), clamp(y, area.top+4, area.bottom-4-2*half)
			}
		}
		// The stations go when the view of the body comes.
		left := float32(m.glow[ofStations])
		if m.Along != nil {
			left *= float32(clamp(1-2*m.near, 0, 1))
		}
		// The name of the headset and the one of SteamVR stand at two places.
		p := d.print("name " + pick(i.Headset != nil, "blue ", "orange ") + i.ID)
		d.lay(x, y+half, w)
		d.late = append(d.late, func() {
			// Keep a displaced label tied to its own point when several are close.
			ax, ay := clamp(at.x, x, x+w), clamp(at.y, y, y+2*half)
			if far := math.Hypot(ax-at.x, ay-at.y); far > 24 {
				d.p.StrokePath(line(spot{x: mix(at.x, ax, 14/far), y: mix(at.y, ay, 14/far)}, spot{x: ax, y: ay}), 1, d.k.Faint.Alpha(.9*left*float32(p.part)))
			}
			all := []word{{i.name.Name, x, y + half, 1, note+channel == 0 || i.back}}
			if i.name.Note != "" {
				all = append(all, word{i.name.Note, x + name + 6, y + half, 1, true})
			}
			if channel > 0 {
				all = append(all, word{i.name.Channel, x + name + 7, y + half + .5, small, true})
			}
			d.say(p, left, all...)
		})
	}
	m.labels = labels
}

// resting is what has its place in the view at rest while the view is still on its way.
func (d *drawing) resting(half float64) []box {
	out, view := d.closed(), d.goal.view()
	for _, p := range d.posts[d.passing:] {
		at := view(p.at)
		r := d.radius(p.kind, at)
		out = append(out, box{at.x - r, at.y - r, at.x + r, at.y + r})
	}
	for _, c := range d.names {
		out = append(out, c.box(c.x+c.rests.x-c.at.x, c.y+c.rests.y-c.at.y, half-1))
	}
	return out
}

// write puts the names on the picture.
func (d *drawing) write() {
	for _, f := range d.late {
		f()
	}
	for _, c := range d.names {
		p, left := d.print("name "+c.id), float32(d.glow.of(c.kind()))
		d.say(p, left, word{c.texts[0], c.nowX, c.nowY, 1, c.of == nil || c.of.ID != d.marked})
		d.charge(c, float32(p.part)*left)
	}
}

// outside names what is too far away for the picture, with an arrow that points there.
func (d *drawing) outside(half float64) {
	type badge struct {
		text string
		w    float64
	}
	var all []badge
	total := -24.
	from := d.ground.at
	if d.Room.view.Me != nil {
		from = d.head.P
	}
	for _, i := range d.items {
		if !i.stray || i.station() {
			continue
		}
		way := d.lost[i.ID].Sub(from)
		angle := math.Atan2(-way.Dot(d.cam.up()), way.Dot(d.cam.right()))
		arrow := []string{"→", "↘", "↓", "↙", "←", "↖", "↑", "↗"}[(int(math.Round(angle*4/math.Pi))+8)%8]
		text := arrow + "  " + i.name.Name + "  " + i.name.Away
		b := badge{text, d.wide(text)}
		all = append(all, b)
		total += b.w + 24
	}
	area := d.cam.sides()
	x := (area.left + area.right - total) / 2
	for _, b := range all {
		if bx, by, ok := d.near(spot{x: x + b.w/2, y: area.top + 40}, b.w, 2*half, 0); ok {
			d.lay(bx, by+half, b.w)
			d.late = append(d.late, func() { d.text(b.text, bx, by+half, d.k.Soft.Alpha(float32(d.glow[ofDevices]))) })
		}
		x += b.w + 24
	}
}

// together finds the points that are close to each other in the picture. They share their columns.
func together(all []*caption) (groups [][]*caption) {
	for _, c := range all {
		one := []*caption{c}
		groups = slices.DeleteFunc(groups, func(g []*caption) bool {
			if !slices.ContainsFunc(g, func(o *caption) bool {
				return math.Abs(o.rests.x-c.rests.x) < 110 && math.Abs(o.rests.y-c.rests.y) < 170
			}) {
				return false
			}
			one = append(one, g...)
			return true
		})
		groups = append(groups, one)
	}
	return groups
}

// spread moves sorted places apart by as little as possible, so that two are at least a row apart.
func spread(at []float64, row, low, high float64) []float64 {
	type block struct {
		sum float64
		n   int
	}
	mean := func(b block) float64 { return b.sum / float64(b.n) }
	var blocks []block
	for i, y := range at {
		blocks = append(blocks, block{y - float64(i)*row, 1})
		for n := len(blocks); n > 1 && mean(blocks[n-2]) > mean(blocks[n-1]); n-- {
			blocks[n-2] = block{blocks[n-2].sum + blocks[n-1].sum, blocks[n-2].n + blocks[n-1].n}
			blocks = blocks[:n-1]
		}
	}
	end := max(low, high-float64(len(at)-1)*row)
	var out []float64
	for _, b := range blocks {
		for range b.n {
			out = append(out, clamp(mean(b), low, end)+float64(len(out))*row)
		}
	}
	return out
}
