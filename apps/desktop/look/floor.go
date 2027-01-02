package look

import (
	"image"
	"math"
	"slices"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// lamp is the light of a station on the floor.
type lamp struct{ p, way geo.V3 }

// Light for the two empty floors, so that they have a grain. No station stands there, and none is drawn.
var grain = []lamp{{geo.V3{-1.9, 2, 1.9}, geo.V3{.52, -.68, -.52}}, {geo.V3{1.9, 2, -1.9}, geo.V3{-.52, -.68, .52}}}

func (t *thing) lamp() lamp { return lamp{t.P, t.Q.Rot(geo.V3{0, 0, -1})} }

// screen is one floor in its color. It is like a printer's screen: every dot is as large as the light of the stations that
// falls on it.
type screen struct {
	lamps []lamp
	ink   s.Color
	move  geo.Move
	tide  tide
	wash  wash
}

// floors is the picture of the floors. It has many hundred dots, and they rarely change: only when the view moves. So it is
// kept as pixels, and people walk over it for nothing.
type floors struct {
	screens []screen
	cam     camera
	ground  ground
	near    float64
	under   geo.V3 // the person, while only the floor around them shows
	scale   float32
	script  script

	pix *image.RGBA
	pic *ui.Bitmap
	row []float32
	all []speck
	due []span // for each line of pixels
}

// speck is a dot of the picture before the floor gives way to the names: its place in the window and its radius, px.
type speck struct {
	x, y, r, more float64
	ink           s.Color
	left          float64 // how much of it is left, 0: it is not in the picture
}

// span is a part of a line of pixels.
type span struct{ from, to int }

// wordsSoft is over how many lines of text the floor gives way to words that lie on it. They are more than a name, and so the
// hole is larger: its edge must not look as if it was cut.
const wordsSoft = 2.2

// script is what lies on the floor. Its dots get smaller toward them, and none is cut.
type script struct {
	boxes []box
	ways  [][]spot // the lines from the names to their points
	gaps  []gap    // other words
	size  float64  // of the text, px
	part  float64  // how far the floor has given way
}

func (w *script) like(o *script) bool {
	near := func(a, b float64) bool { return math.Abs(a-b) < .25 }
	return w.part == o.part && w.size == o.size && slices.Equal(w.gaps, o.gaps) &&
		slices.EqualFunc(w.boxes, o.boxes, func(a, b box) bool {
			return near(a.left, b.left) && near(a.top, b.top) && near(a.right, b.right) && near(a.bottom, b.bottom)
		}) &&
		slices.EqualFunc(w.ways, o.ways, func(a, b []spot) bool {
			return slices.EqualFunc(a, b, func(a, b spot) bool { return near(a.x, b.x) && near(a.y, b.y) })
		})
}

// left is how much of a dot is left: nothing under a name, and all of it a line of text away from them.
func (w *script) left(x, y, rx, ry float64) float64 {
	line, near := 1.15*w.size, 1.
	from := func(b *box, reach float64) float64 { // 1: far enough
		dx, dy := max(b.left-x, 0, x-b.right), 1.25*max(b.top-y, 0, y-b.bottom)
		if dx >= reach || dy >= reach {
			return 1
		}
		return min(1, math.Sqrt(dx*dx+dy*dy)/reach)
	}
	grows := func(near float64) float64 {
		k := clamp((near-.12)/.88, 0, 1)
		return k * (2 - k)
	}
	for i := range w.boxes {
		near = min(near, from(&w.boxes[i], max(line, 2*rx)))
	}
	k := 1.
	if near < 1 {
		k = grows(near)
	}
	all := 1.
	for i := range w.gaps {
		if near := from(&w.gaps[i].box, max(wordsSoft*line, 2*rx)); near < 1 {
			all = min(all, 1-w.gaps[i].part*(1-grows(near)))
		}
	}
	for _, way := range w.ways {
		for i := 1; i < len(way) && k > 0; i++ {
			k = min(k, beside(way[i-1], way[i], x, y, rx, ry))
		}
	}
	return min(all, 1-w.part*(1-k))
}

// beside is how much of a dot is left when it must not touch the line from a to b.
func beside(a, b spot, x, y, rx, ry float64) float64 {
	if far := max(rx, ry) + 2; x < min(a.x, b.x)-far || x > max(a.x, b.x)+far || y < min(a.y, b.y)-far || y > max(a.y, b.y)+far {
		return 1
	}
	dx, dy := b.x-a.x, b.y-a.y
	long := math.Hypot(dx, dy)
	if long < 1e-6 {
		return 1
	}
	dx, dy = dx/long, dy/long
	t := clamp((x-a.x)*dx+(y-a.y)*dy, 0, long)
	away := math.Hypot(x-a.x-t*dx, y-a.y-t*dy)
	return clamp((away-2)/math.Hypot(rx*dy, ry*dx), 0, 1)
}

// Forget gives the memory of the picture back until it is drawn again.
func (m *Room) Forget() {
	m.floors, m.old, m.gone, m.going, m.fade = floors{}, old{}, floors{}, floors{}, 0
}

// kept is what these floors are, without their picture.
func (f *floors) kept() floors {
	o := *f
	o.pix, o.pic, o.row, o.all, o.due = nil, nil, nil, nil, nil
	return o
}

// thinner takes a part of the color away.
func thinner(all []screen, left float64) []screen {
	out := slices.Clone(all)
	for i := range out {
		out[i].ink = out[i].ink.Alpha(float32(left))
	}
	return out
}

func (m *Room) floor(p *ui.Painter, k *Inks, blue s.Color, on script) {
	now := floors{cam: m.cam, ground: m.ground, near: m.near, script: on}
	if m.fade > 0 {
		was := m.gone
		was.screens = thinner(was.screens, m.fade)
		if !m.Empty() {
			was.cam, was.script = m.cam, on
		}
		m.going.paint(p, &was)
	} else {
		m.gone, m.going = floors{}, floors{}
	}
	switch {
	case m.Empty():
		empty := m.before.floors(m.cam, m.apart, k, m.glow, float32(1-m.fade))
		empty.script = on
		m.floors.paint(p, empty)
		return
	case !m.view.Floor:
		return
	default:
		var here, there []lamp
		for i := range m.inside {
			if i.station() && i.Headset != nil {
				here = append(here, i.blue.lamp())
			}
			if i.station() && i.SteamVR != nil {
				there = append(there, i.orange.lamp())
			}
		}
		if m.gap != nil {
			now.screens = append(now.screens, screen{lamps: there, ink: k.Orange.Alpha(float32(m.glow[ofSteamVR])), move: *m.gap})
		}
		if x, ok := m.before.rise(here, k); ok {
			x.ink = x.ink.Alpha(float32(m.glow[ofSteamVR]))
			now.screens = append(now.screens, x)
		}
		if m.join > 0 {
			// Its light comes along.
			way, light := m.coming(), make([]lamp, len(here))
			for i, l := range here {
				light[i] = lamp{way.At(l.p), way.Q.Rot(l.way)}
			}
			comes := screen{lamps: light, ink: k.Orange.Alpha(m.arriving()), move: way}
			if w, ok := m.wash(k); ok {
				w.leaves = true
				comes.ink, comes.wash = k.Orange, w
			}
			now.screens = append(now.screens, comes)
		}
		own := screen{lamps: here, ink: pick(len(here) > 0, blue, k.Faint), move: geo.Still}
		if w, ok := m.wash(k); ok {
			own.ink, own.wash = k.Ink, w
		} else {
			own.ink = own.ink.Alpha(float32(m.glow[ofHeadset]))
		}
		now.screens = append(now.screens, own)
	}
	if m.near > 0 {
		now.under = m.head.P
	}
	if m.fade > 0 {
		now.screens = thinner(now.screens, 1-m.fade)
	}
	m.floors.paint(p, &now)
}

// paint shows what the floors are now. It prints them only if that is something else than before.
func (f *floors) paint(p *ui.Painter, now *floors) {
	now.scale = p.Scale()
	// The picture begins and ends at whole pixels.
	d := float64(now.scale)
	c := &now.cam
	x0, y0 := math.Floor(c.x*d), math.Floor(c.y*d)
	w, h := int(math.Ceil((c.x+c.w)*d)-x0), int(math.Ceil((c.y+c.h)*d)-y0)
	fits := f.pix != nil && f.pix.Rect.Dx() == w && f.pix.Rect.Dy() == h
	if same := fits && f.like(now); !same || !f.script.like(&now.script) {
		if !fits {
			f.pix, f.row, f.due = image.NewRGBA(image.Rect(0, 0, w, h)), make([]float32, w), make([]span, h)
		}
		if same {
			// The rest stays what the dots were made for. Otherwise a slow walk would never be seen: each step is too small.
			f.script = now.script
		} else {
			now.pix, now.pic, now.row, now.all, now.due = f.pix, f.pic, f.row, f.all[:0], f.due
			*f = *now
			for _, s := range f.screens {
				f.spread(s)
			}
		}
		f.print(x0, y0, !same)
		if f.pic == nil {
			f.pic = ui.NewBitmap(f.pix)
		} else {
			f.pic.Update(f.pix)
		}
	}
	p.Image(f.pic, ui.Rect{X: float32(x0 / d), Y: float32(y0 / d), W: float32(float64(w) / d), H: float32(float64(h) / d)}, ui.FillBox)
}

// like: apart from the names on them, nobody could see the difference.
func (f *floors) like(o *floors) bool {
	return f.cam == o.cam && f.ground == o.ground && f.near == o.near && f.scale == o.scale && f.under.Dist(o.under) < .01 &&
		slices.EqualFunc(f.screens, o.screens, func(a, b screen) bool {
			return a.ink == b.ink && a.move == b.move && a.tide == b.tide && a.wash.like(b.wash) && slices.EqualFunc(a.lamps, b.lamps, func(a, b lamp) bool {
				return a.p.Dist(b.p) < .02 && a.way.Dist(b.way) < .02
			})
		})
}

// flat is how high a dot is for its width.
func (f *floors) flat() float64 { return mix(max(.1, math.Sin(f.cam.pitch)), 1, .15) }

// print puts the dots into the picture, whose corner is at x0, y0 of the window in its pixels. People move all the time, and
// the names with them. If nothing else has changed, only those parts of the lines are drawn again where a dot has another
// size now. All dots that reach into them are drawn there, in the same order, so every pixel is as in a whole picture.
func (f *floors) print(x0, y0 float64, whole bool) {
	d, flat, w := float64(f.scale), f.flat(), f.pix.Rect.Dx()
	at := func(p *speck) (x, y, rx, ry float64) {
		return p.x*d - x0, p.y*d - y0, p.r * p.left * d, p.r * p.left * flat * d
	}
	for y := range f.due {
		f.due[y] = pick(whole, span{0, w}, span{w, 0})
	}
	mark := func(p *speck) {
		if p.left == 0 {
			return
		}
		left, top, right, bottom := extent(at(p))
		for y := max(0, top); y < min(len(f.due), bottom); y++ {
			f.due[y] = span{min(f.due[y].from, max(0, left)), max(f.due[y].to, min(w, right))}
		}
	}
	for i := range f.all {
		p := &f.all[i]
		left := f.script.left(p.x, p.y, p.r, p.r*flat)
		if p.r*left < .25 {
			left = 0
		}
		if left == p.left {
			continue
		}
		if !whole {
			mark(p)
		}
		if p.left = left; !whole {
			mark(p)
		}
	}
	for y, part := range f.due {
		if part.from < part.to {
			clear(f.pix.Pix[f.pix.PixOffset(part.from, y):][:4*(part.to-part.from)])
		}
	}
	for i := range f.all {
		if p := &f.all[i]; p.left > 0 {
			x, y, rx, ry := at(p)
			f.dot(x, y, rx, ry, p.more, p.ink)
		}
	}
}

// extent is the box of pixels of a dot.
func extent(x, y, rx, ry float64) (left, top, right, bottom int) {
	ry = max(ry, least)
	return int(math.Floor(x - rx)), int(math.Floor(y - ry)), int(math.Ceil(x + rx)), int(math.Ceil(y + ry))
}

// spread finds the dots of one floor.
func (f *floors) spread(s screen) {
	r, c, view := f.ground, &f.cam, f.cam.view()
	x, z := axes(r.turn)
	nu, nv := int(math.Ceil((r.w/2+.6)/gapOfDots)), int(math.Ceil((r.d/2+.6)/gapOfDots))
	for i := -nu; i <= nu; i++ {
		for j := -nv; j <= nv; j++ {
			u, v := float64(i)*gapOfDots, float64(j)*gapOfDots
			// The room ends softly.
			over := math.Hypot(max(0, math.Abs(u)-r.w/2+.2), max(0, math.Abs(v)-r.d/2+.2))
			edge := clamp(1-over/.75, 0, 1)
			at := r.at.Add(x.Mul(u)).Add(z.Mul(v))
			if f.near > 0 {
				edge = mix(edge, clamp(1.3-math.Hypot(at[0]-f.under[0], at[2]-f.under[2])*1.3, 0, .45), f.near)
			}
			if edge < .02 {
				continue
			}
			q := s.move.At(at)
			shine := .25
			if len(s.lamps) > 0 {
				shine = shineOn(q, s.lamps)
			}
			sp := view(q)
			// So does the picture, but for its top, where the floor is far away.
			edge *= clamp(min(sp.x-c.x, c.x+c.w-sp.x, c.y+c.h-sp.y)/28, 0, 1)
			ink, swell, more := s.ink, 1., 1.
			if s.tide.r > 0 {
				ink, swell = s.tide.on(at, ink)
			}
			if s.wash.reach > 0 {
				ink, more = s.wash.on(at, ink)
				if ink.A == 0 {
					continue
				}
			}
			if size := (.011 + .05*shine) * swell * edge * f.cam.scale(sp.far); size >= .25 {
				f.all = append(f.all, speck{sp.x, sp.y, size, more, ink, 0})
			}
		}
	}
}

// shineOn is how much light of the stations falls on a point of the floor, 0 to 1.
func shineOn(p geo.V3, lamps []lamp) float64 {
	sum := 0.
	for _, l := range lamps {
		v := p.Sub(l.p)
		d := max(1e-6, v.Len())
		w := clamp((v.Dot(l.way)/d-.3)/.65, 0, 1)
		sum += w * w * (3 - 2*w) * math.Pow(min(1, 2.7/d), 2.6)
	}
	return min(1, sum)
}

// least is the smallest height of a dot, px. A flatter one is paler.
const least = .4

// dot adds an ellipse with smooth edges, where the lines are due. Each row of pixels is the mean of four lines, whose ends are
// exact.
func (f *floors) dot(x, y, rx, ry, more float64, ink s.Color) {
	const lines = 4
	part := .28 * more / lines * float64(ink.A) / 255
	if ry < least {
		part, ry = part*ry/least, least
	}
	left, right := max(0, int(math.Floor(x-rx))), min(f.pix.Rect.Dx(), int(math.Ceil(x+rx)))
	top, bottom := max(0, int(math.Floor(y-ry))), min(f.pix.Rect.Dy(), int(math.Ceil(y+ry)))
	if left >= right {
		return
	}
	row := f.row[:right-left]
	for line := top; line < bottom; line++ {
		due := f.due[line]
		if due.from >= right || due.to <= left {
			continue
		}
		clear(row)
		for k := range lines {
			v := (float64(line) + (float64(k)+.5)/lines - y) / ry
			if v*v >= 1 {
				continue
			}
			half := rx * math.Sqrt(1-v*v)
			a, b := float32(max(0, x-half-float64(left))), float32(min(float64(len(row)), x+half-float64(left)))
			if a >= b {
				continue
			}
			i, last := int(a), int(b)
			if i == last {
				row[i] += b - a
				continue
			}
			row[i] += float32(i+1) - a
			for i++; i < last; i++ {
				row[i]++
			}
			if last < len(row) {
				row[last] += b - float32(last)
			}
		}
		pix := f.pix.Pix[f.pix.PixOffset(left, line):]
		for i := max(0, due.from-left); i < min(len(row), due.to-left); i++ {
			cover := row[i]
			if cover == 0 {
				continue
			}
			a := cover * float32(part)
			q := pix[4*i : 4*i+4 : 4*i+4]
			for n, c := range [4]uint8{ink.R, ink.G, ink.B, 255} {
				q[n] = uint8(float32(c)*a + float32(q[n])*(1-a) + .5)
			}
		}
	}
}
