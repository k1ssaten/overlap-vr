package look

import (
	"math"
	"strconv"
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// icon paints the icon of the app: two circles on a diagonal, and what both of them cover.
func icon(p *ui.Painter, r ui.Rect, k *Inks) {
	small := float64(r.W) / (2 + signBeside)
	x, y := float64(r.X)+small, float64(r.Y)+small
	off := signBeside * small
	circle(p, x+off, y+off, small, k.Orange)
	circle(p, x, y, small, k.Blue)
	p.Clip(ui.Rect{X: r.X, Y: r.Y, W: float32(2 * small), H: float32(2 * small)}, float32(small), func() { circle(p, x+off, y+off, small, k.Both) })
}

const (
	// The sign has so many points in a row. In the window the grid falls on whole pixels.
	signPoints = 9
	// How long the circles take to become one, and to part again, s.
	uniting, parting = 1.3, .5
	// Without a sync they come closer and go back, so often and so long, s. Then they stand like those of the icon.
	swing, swings = 4., 5
	// The time between two pictures of that.
	swingStep = 80 * time.Millisecond
)

// mark is the sign over the title: the icon of the app in points of light. The two circles become one when the worlds are
// one, and a disc with a tick takes the place of the points. The points stay on their grid, only their size changes.
type mark struct {
	one, bad, begun, calm bool
	// card: only the way to a sync is shown, because each step paints the whole card.
	card bool
	// front: somebody can be looking, so the circles may swing.
	front bool
	about string  // the page that they swing for
	swung float64 // s
	t     float64 // 0: two, 1: one
	alarm float64 // 1: grey, with a red badge
	last  time.Time
}

// set tells if it has changed. The first one does not move.
func (m *mark) set(one, bad bool, about string) bool {
	bad = bad && !one
	if m.begun && m.one == one && m.bad == bad && m.about == about {
		return false
	}
	if about != m.about {
		m.swung = 0
	}
	still := !m.begun
	m.one, m.bad, m.about, m.begun, m.last = one, bad, about, true, time.Time{}
	if still || m.card && !one {
		m.t = m.goal()
	}
	if still || m.card {
		m.alarm = pick(bad, 1., 0.)
	}
	return true
}

func (m *mark) goal() float64 { return pick(m.one, 1., 0.) }

// changing: it is on its way to another state.
func (m *mark) changing() bool { return m.t != m.goal() || m.alarm != pick(m.bad, 1., 0.) }

func (m *mark) swings() bool {
	return m.front && !m.calm && !m.one && !m.bad && m.swung < swing*swings
}

// step moves it on, and tells when it wants the next step: 0 is never.
func (m *mark) step(now time.Time) time.Duration {
	dt := clamp(now.Sub(m.last).Seconds(), 0, .1)
	if m.last.IsZero() {
		dt = .016
	}
	m.last = now
	if m.calm {
		m.t, m.alarm = m.goal(), pick(m.bad, 1., 0.)
	}
	// On the card it has the pace of all that moves there.
	m.t = clamp(m.t+pick(m.one, dt/pick(m.card, opening.Seconds(), uniting), -dt/parting), 0, 1)
	m.alarm = clamp(m.alarm+pick(m.bad, dt, -dt)/.25, 0, 1)
	if m.changing() {
		return time.Second / 60
	}
	if m.swings() {
		m.swung = min(m.swung+dt, swing*swings)
		return swingStep
	}
	return 0
}

// draw paints it into a square.
func (m *mark) draw(p *ui.Painter, x, y, side float64, k *Inks) {
	between := func(from, to float64) float64 {
		t := clamp((m.t-from)/(to-from), 0, 1)
		return t * t * (3 - 2*t)
	}
	half, small := side/2, side/(2+signBeside)
	one := between(0, .55)
	r := small + (half-small)*one
	off := signBeside * small / 2 * (1 - .34*(1-math.Cos(2*math.Pi*m.swung/swing))/2) * (1 - one)
	cx, cy := x+half, y+half
	disc := half * between(.4, .7)
	badge := spot{x: x + side*.79, y: y + side*.79}
	pitch := side / signPoints
	// How far the point is in a circle, in points. At the edge it gets smaller.
	in := func(dx, dy float64) float64 { return clamp((r-math.Hypot(dx, dy))/pitch+.35, 0, 1) }
	for i := range signPoints * signPoints {
		if disc == half {
			break
		}
		dx, dy := (float64(i%signPoints)+.5)*pitch-half, (float64(i/signPoints)+.5)*pitch-half
		blue, orange := in(dx+off, dy+off), in(dx-off, dy-off)
		size := max(blue, orange) * pitch * (.41 + .14*between(.3, .6))
		// The points melt into a disc that grows from the middle. Before its edge is there, those outside are gone.
		size += (min(size, max(0, half-math.Hypot(dx, dy))) - size) * one
		size *= 1 - between(.46, .62)
		if m.alarm > 0 {
			size = min(size, max(0, math.Hypot(cx+dx-badge.x, cy+dy-badge.y)-side*.27*m.alarm))
			// Beyond the badge only crumbs would be left.
			size *= 1 - m.alarm*clamp(((dx+dy)/side-.17)/.08, 0, 1)
		}
		if size < .1 || math.Hypot(dx, dy)+size < disc {
			continue
		}
		both := clamp((min(blue, orange)/max(blue, orange)-.35)/.45, 0, 1)
		ink := pick(blue > orange, k.Blue, k.Orange).Mix(k.Both, float32(max(both, between(.2, .5))))
		ink = ink.Mix(k.Faint.Mix(k.Soft, float32(both)), float32(m.alarm))
		dot(p, cx+dx, cy+dy, size, ink)
	}
	if disc > 0 {
		circle(p, cx, cy, disc, k.Ink)
	}
	if t := between(.68, 1); t > 0 {
		f := func(a, b float64) (float32, float32) { return float32(cx + a*r), float32(cy + b*r) }
		path := new(ui.Path).MoveTo(f(-.42, .04))
		path.LineTo(f(-.13, .33))
		path.LineTo(f(.42, -.3))
		p.StrokePath(path.Trim(0, float32(t)), float32(r/5), k.Paper)
	}
	if m.alarm > 0 {
		exclaim(p, badge.x, badge.y, side*.21*m.alarm, k)
	}
}

// dot is a small circle with its true size and place. A box would move to whole pixels.
func dot(p *ui.Painter, x, y, r float64, c s.Color) {
	p.FillPath(new(ui.Path).Circle(float32(x), float32(y), float32(r)), c)
}

// exclaim is a disc with a mark: something is wrong here.
func exclaim(p *ui.Painter, x, y, size float64, k *Inks) {
	dot(p, x, y, size, k.Alarm)
	p.StrokePath(line(spot{x: x, y: y - .5*size}, spot{x: x, y: y + .1*size}), float32(size*.24), k.Paper)
	dot(p, x, y+.52*size, size*.14, k.Paper)
}

var (
	screenShape  = ui.MustParsePath("M4.3 3.5H15.7A1.8 1.8 0 0 1 17.5 5.3V11.7A1.8 1.8 0 0 1 15.7 13.5H4.3A1.8 1.8 0 0 1 2.5 11.7V5.3A1.8 1.8 0 0 1 4.3 3.5ZM7.5 16.5H12.5")
	maskShape    = ui.MustParsePath("M4 5.8H16A1.7 1.7 0 0 1 17.7 7.5V12.1A2.1 2.1 0 0 1 15.6 14.2H13.9C13.2 14.2 12.6 13.9 12.2 13.3L11.4 12.2A1.7 1.7 0 0 0 8.6 12.2L7.8 13.3C7.4 13.9 6.8 14.2 6.1 14.2H4.4A2.1 2.1 0 0 1 2.3 12.1V7.5A1.7 1.7 0 0 1 4 5.8Z")
	gearShape    = ui.MustParsePath("M7.74 4.24Q8.44 3.95 8.52 3.2L8.58 2.76Q8.66 2.01 9.41 2.01L10.59 2.01Q11.34 2.01 11.42 2.76L11.48 3.2Q11.56 3.95 12.26 4.24L12.48 4.33Q13.17 4.61 13.76 4.15L14.12 3.87Q14.7 3.41 15.23 3.94L16.06 4.77Q16.59 5.3 16.13 5.88L15.85 6.24Q15.39 6.83 15.67 7.52L15.76 7.74Q16.05 8.44 16.8 8.52L17.24 8.58Q17.99 8.66 17.99 9.41L17.99 10.59Q17.99 11.34 17.24 11.42L16.8 11.48Q16.05 11.56 15.76 12.26L15.67 12.48Q15.39 13.17 15.85 13.76L16.13 14.12Q16.59 14.7 16.06 15.23L15.23 16.06Q14.7 16.59 14.12 16.13L13.76 15.85Q13.17 15.39 12.48 15.67L12.26 15.76Q11.56 16.05 11.48 16.8L11.42 17.24Q11.34 17.99 10.59 17.99L9.41 17.99Q8.66 17.99 8.58 17.24L8.52 16.8Q8.44 16.05 7.74 15.76L7.52 15.67Q6.83 15.39 6.24 15.85L5.88 16.13Q5.3 16.59 4.77 16.06L3.94 15.23Q3.41 14.7 3.87 14.12L4.15 13.76Q4.61 13.17 4.33 12.48L4.24 12.26Q3.95 11.56 3.2 11.48L2.76 11.42Q2.01 11.34 2.01 10.59L2.01 9.41Q2.01 8.66 2.76 8.58L3.2 8.52Q3.95 8.44 4.24 7.74L4.33 7.52Q4.61 6.83 4.15 6.24L3.87 5.88Q3.41 5.3 3.94 4.77L4.77 3.94Q5.3 3.41 5.88 3.87L6.24 4.15Q6.83 4.61 7.52 4.33ZM12.6 10A2.6 2.6 0 1 1 7.4 10A2.6 2.6 0 1 1 12.6 10Z")
	listShape    = ui.MustParsePath("M7.5 5.5H17M7.5 10H17M7.5 14.5H17M3.4 5.5H3.6M3.4 10H3.6M3.4 14.5H3.6")
	powerShape   = ui.MustParsePath("M10 2.5V9M6.2 4.9A6.6 6.6 0 1 0 13.8 4.9")
	boltShape    = ui.MustParsePath("M6.2 0L1 7H4.4L3.8 12L9 5H5.6Z")
	downShape    = ui.MustParsePath("M8.5 6.5L12 10L15.5 6.5")
	talkShape    = ui.MustParsePath("M4.6 4H15.4A1.9 1.9 0 0 1 17.3 5.9V12A1.9 1.9 0 0 1 15.4 13.9H9.6L6.2 16.6V13.9H4.6A1.9 1.9 0 0 1 2.7 12V5.9A1.9 1.9 0 0 1 4.6 4Z")
	folderShape  = ui.MustParsePath("M4.4 4.2H7.9L9.7 6.2H15.6A1.8 1.8 0 0 1 17.4 8V14A1.8 1.8 0 0 1 15.6 15.8H4.4A1.8 1.8 0 0 1 2.6 14V6A1.8 1.8 0 0 1 4.4 4.2Z")
	plusShape    = ui.MustParsePath("M10 4V16M4 10H16")
	displayShape = ui.MustParsePath("M4.3 3.8H15.7A1.6 1.6 0 0 1 17.3 5.4V11.8A1.6 1.6 0 0 1 15.7 13.4H4.3A1.6 1.6 0 0 1 2.7 11.8V5.4A1.6 1.6 0 0 1 4.3 3.8ZM10 13.4V16.4M7 16.4H13")
	sunShape     = ui.MustParsePath("M13.3 10A3.3 3.3 0 1 1 6.7 10A3.3 3.3 0 1 1 13.3 10ZM10 2.4V3.9M10 16.1V17.6M2.4 10H3.9M16.1 10H17.6M4.63 4.63L5.69 5.69M14.31 14.31L15.37 15.37M4.63 15.37L5.69 14.31M14.31 5.69L15.37 4.63")
	moonShape    = ui.MustParsePath("M16.6 11.9A7 7 0 1 1 8.1 3.4A5.6 5.6 0 0 0 16.6 11.9Z")
	loadShape    = ui.MustParsePath("M10 3V12.4M6.2 8.8L10 12.6L13.8 8.8M3 16.4H17")
	backShape    = ui.MustParsePath("M9.5 3.5L5 8L9.5 12.5")
	upShape      = ui.MustParsePath("M8.5 9.5L12 6L15.5 9.5")
)

// place is a small picture of the PC or of the headset, in a box of 20 px.
func place(p *ui.Painter, at words.Place, r ui.Rect, c s.Color) {
	shape(p, pick(at == words.PC, screenShape, maskShape), r, 1.4, c)
}

func shape(p *ui.Painter, path *ui.Path, r ui.Rect, width float32, c s.Color) {
	p.Transform(ui.Translation(r.X, r.Y), func() { p.StrokePath(path, width, c) })
}

// symbol fills a box of any size with a shape for 20 px.
func symbol(p *ui.Painter, path *ui.Path, r ui.Rect, c s.Color) {
	k := r.W / 20
	p.Transform(ui.Scaling(k, k).Then(ui.Translation(r.X, r.Y)), func() { p.StrokePath(path, 1.5, c) })
}

// digits are drawn in a field of 5 by 7 points, a row in each byte.
var digits = [10]uint64{0x0e11111111110e, 0x040c040404040e, 0x0e11010204081f, 0x1f02040201110e, 0x02060a121f0202, 0x1f101e0101110e, 0x0608101e11110e, 0x1f010204080808, 0x0e11110e11110e, 0x0e11110f01020c}

// lights shows a number in points of light, large enough to be read through the cameras of the headset.
func lights(p *ui.Painter, code string, r ui.Rect, k *Inks) {
	const wide = 6*7 - 2 + 3 // dots: six digits, the room between them, and more in the middle
	size := min(float64(r.W)/wide, float64(r.H)/7, 13)
	x0, y0 := float64(r.X)+(float64(r.W)-wide*size)/2, float64(r.Y)+(float64(r.H)-7*size)/2
	for i, c := range code {
		n, err := strconv.Atoi(string(c))
		if err != nil || i > 5 {
			continue
		}
		left := x0 + size*float64(i*7+pick(i > 2, 3, 0))
		for y := range 7 {
			for x := range 5 {
				on := digits[n]>>(8*(6-y)+4-x)&1 == 1
				circle(p, left+(float64(x)+.5)*size, y0+(float64(y)+.5)*size, size*pick(on, .4, .12), pick(on, k.Ink, k.Faint))
			}
		}
	}
}
