package look

import (
	"math"
	"slices"
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"
)

// The desk is the window without its title bar. It has two arrangements, and the page says which one it needs.
//
// While the user has something to do, the window is divided by the golden section: the words at the left, the room at the
// right. The sign and the words are one block. The free space above it and below it, and at its left and its right, has the
// same proportion again, for a block of the usual size. All blocks begin on that line at the left, and at that height: so
// the sign and the title stand still from page to page, and only the words change. A block that is much higher has a second
// height, by the same rule. A page has its place by its own height, whatever was there before.
//
// When there is nothing to do, the room has the whole window, and the state is one line in the lower left corner.
//
// The lower left corner always tells how far things are: the four steps until there is a sync, and then the state in their
// place. What belongs to the picture stands at the lower right. A window has one line at its left edge and one at its right.
//
// From page to page the sign and the words go where they stand, and others come where they will stand. Nothing slides. Only
// the room moves, when it takes the window or gives a part of it back, and the steps come together into the sign of the
// state. The layout always is the one of the newest state. What moves on the way there is only painted somewhere else for a
// moment: when a movement is over, or never begins, nothing is left of it. A state that comes on the way turns the movement
// from where it is now. Nothing waits for it.

const golden = .382 // the smaller part of the golden section

// The sizes that the places are for, px. Half of all pages are 180 to 264 high in the common window, in all languages, and one
// in twenty is over highFrom. All pages on the way to a sync are under it.
const (
	usualWide, usualHigh = 221, 210
	highFrom, highBlock  = 340, 370
)

// sits is where a block of words begins in this space, by its height.
func sits(split, high, all float32) ui.Point {
	return ui.Point{X: golden * (split - usualWide), Y: golden * (high - pick[float32](all > highFrom, highBlock, usualHigh))}
}

// All movements of the window have one of three paces, and what travels has one curve.
const (
	soon      = 120 * time.Millisecond // a control answers
	wordDelay = 80 * time.Millisecond  // a page waits for the old words to leave
	turning   = 280 * time.Millisecond // another page takes the place of this one
	opening   = 700 * time.Millisecond // the room takes the window, or gives a part of it back
	yielding  = 360 * time.Millisecond // the room goes out of the way of what opens over the last line
	answers   = yielding * 6 / 10      // and that comes when the room has almost gone
)

var glides = ui.CubicBezier(.5, 0, .2, 1)

func travel(d time.Duration) ui.Animation { return ui.Animation{Duration: d, Ease: glides} }

// passes lets words go while others come at the same place.
func passes() s.Attr {
	return s.Of(s.Enter(s.Opacity(0)), s.Exit(s.Opacity(0)), ui.Animate(&ui.Transition{
		Animation: ui.Animation{Duration: turning - wordDelay, Delay: wordDelay, Ease: glides},
		Opacity:   true, ExitDuration: turning / 2, ExitDelay: -1,
	}))
}

// stays shows what there is, and lets it go before the next one comes. What leaves a layout has no size there from that moment
// on: what stands on its lower edge falls, and what is below it comes up, while it can still be seen. So it keeps its place
// until nobody sees it any more. A change of mind turns it from where it is. Those of one stack have one column: none comes
// while another one goes.
func stays[T any](of *stack, want func() T, none func(T) bool, show func(T)) {
	is := func(x T) float32 { return pick[float32](none(x), 0, 1) }
	first := ui.Untrack(want)
	now, part := ui.NewSignalFunc(first, same[T]).OwnedWrite(), ui.NewAnimated(is(first), travel(turning))
	seen := ui.NewMemo(func() bool { return part.Get() > 0 })
	goes := func() bool { return !same(want(), now.Get()) }
	here := ui.NewSignal(true)
	leaves := func() bool { return here.Get() && goes() && seen.Get() }
	of.goes = append(of.goes, &leaves)
	ui.OnCleanup(func() {
		of.goes = slices.DeleteFunc(of.goes, func(x *func() bool) bool { return x == &leaves })
		here.Set(false) // for those that wait
	})
	ui.Effect(func() {
		next := want()
		to := is(next)
		switch {
		case !goes():
		case seen.Get():
			to = 0
		case of.full():
			return
		default:
			now.Set(next)
		}
		if part.Target() != to {
			part.Animate(to, travel(pick(to == 0, soon, turning)))
		}
	})
	ui.DynamicOnFunc(now.Get, func(x T) {
		if !none(x) {
			ui.Column().IgnoreInput(goes).AccessHidden(goes).Style(ui.LiveOpacity(part)).Children(func() { show(x) })
		}
	}, same)
}

// stack is a column of parts that come and go.
type stack struct{ goes []*func() bool }

// full: something is still on its way out.
func (s *stack) full() bool {
	out := false
	for _, goes := range s.goes {
		out = (*goes)() || out
	}
	return out
}

func wordless(x string) bool { return x == "" }
func not(x bool) bool        { return !x }

// The new page has its buttons in place before any of its words are visible.
// A change of the room or the steps can keep the whole block hidden longer.
func waitsForWords(part *ui.Animated) func() bool {
	delay := ui.NewAnimated(0, travel(wordDelay))
	delay.Set(1)
	return func() bool { return !delay.Settled() || part != nil && part.Get() == 0 }
}

const (
	statusSign = 20 // the sign in the line of the state
	statusSize = 16
	statusLine = 24
	statusFrom = statusSign + 10 // where its words begin
	overPad    = 14              // around what opens over it
)

// seat is where the sign stands: its upper left corner and its size.
type seat struct{ x, y, size float32 }

// desk places the parts of the window.
type desk struct {
	w    *Window
	at   *ui.Memo[layout]
	calm func() bool   // nothing to do: the room has the window
	page func() string // which page stands in the block
	open func() bool   // the user has opened an answer over the last line, and the room stands beside it

	root, picture, stage, legend, foot, ways ui.Element // the room, and what stands below it
	sign, block, line, tail, over            ui.Element

	hop, blink *ui.Animated         // of the sign and of the words, 1 at rest
	hops       seat                 // where the sign goes from
	sat        *ui.Signal[seat]     // where it stands
	inset      *ui.Signal[ui.Point] // where the words of the newest page stand, seen from the usual place
	usual      ui.Point             // of the words
	crowds     *ui.Signal[bool]     // all names of the steps leave no room for the colors
	raised     *ui.Signal[float32]  // where the newest colors stand, seen from the last line
	left       *ui.Animated         // where the room begins in its picture

	begun, was bool
	one        bool // and that is a sync
	shown      string
	said       bool // the room knows where the words over the last line lie
	above      *box // the colors stand over that line too
	size       ui.Size
	blocked    ui.Size // of the last block, and of the last line
	lined      ui.Rect
}

// signs carries the sign. It goes at its old place and comes at the new one. Where the steps become the sign of the state, or
// come out of it, they are the sign for that time.
func (d *desk) signs() s.Attr {
	return s.Of(s.Origin(0, 0), ui.LivePose(func() s.Transform {
		if p := d.sat.Get(); d.hop.Get() < .5 {
			return s.Transform{X: d.hops.x - p.x, Y: d.hops.y - p.y, Scale: d.hops.size / p.size}
		}
		return s.Transform{Scale: 1}
	}), ui.LiveOpacity(func() float32 {
		hop, t := d.hop.Get(), d.w.trail
		if p := pick(hop < .5, d.hops, d.sat.Get()); p.size == statusSign && (t.holds.Get() || t.mode.Get() == rowSteps && t.parts) {
			return 0
		}
		return abs(2*hop - 1)
	}))
}

// leaf is around the words of one page. Their box always is at the usual place, and a page with another place stands beside it.
// The words of the last page know nothing of that, so they go where they stood.
func (d *desk) leaf() s.Attr {
	return s.Of(passes(), ui.LivePose(func() s.Transform {
		off := d.inset.Get()
		return s.Transform{X: off.X, Y: off.Y, Scale: 1}
	}))
}

func (w *Window) newDesk(at *ui.Memo[layout], calm func() bool, page func() string, open func() bool) *desk {
	still := func(v float32) *ui.Animated { return ui.NewAnimated(v, travel(turning)) }
	d := &desk{w: w, at: at, calm: calm, page: page, open: open, hop: still(1), blink: still(1), left: still(0),
		sat: ui.NewSignal(seat{size: 1}), inset: ui.NewSignal(ui.Point{}), crowds: ui.NewSignal(false), raised: ui.NewSignal[float32](0)}
	return d
}

// ContentSize is not asked for: the desk fills the window.
func (d *desk) ContentSize() (float32, float32) { return 0, 0 }

const unbounded = 1e30

// Place puts everything where the newest page has it. It runs again when a part has another size.
func (d *desk) Place(w, h float32) {
	l, calm, page := d.at.Peek(), ui.Untrack(d.calm), ui.Untrack(d.page)
	turned, spoke := d.shown != page, !d.was
	pace := pick(d.was != calm, opening, turning)
	if !d.begun || d.size != l.size || d.w.stale {
		turned, pace = true, 0
	}
	d.begun, d.size, d.was, d.shown, d.w.stale = true, l.size, calm, page, false
	d.one = calm && d.w.page.Peek().Synced

	from := pick(calm, l.edge, l.split)
	wide, whole := w-l.edge-from, w-2*l.edge
	d.foot.Place(l.edge, h-footHigh, whole, footHigh)
	// The colors are explained on the last line too, and over it where that has no room for them. While all names of the steps
	// show, the colors can have to go.
	ways, _ := d.ways.MeasureWithin(unbounded, unbounded)
	key, _ := d.legend.MeasureWithin(unbounded, unbounded)
	key = min(key, whole)
	_, keyHigh := d.legend.MeasureWithin(whole, unbounded)
	above := key > 0 && (ways > 0 || d.w.trail.most+32+key > whole)
	d.crowds.Set(!calm && !above && d.w.trail.all+32+key > whole)
	high := h - footHigh
	// Their box stays at the last line, and the newest ones stand beside it: see leaf.
	if key > 0 {
		d.raised.Set(pick(above, high-keyHigh-4, h-lastLine-keyHigh/2) - (h - footHigh))
	}
	d.legend.Place(l.edge, h-footHigh, whole, footHigh)
	if above && !calm {
		high -= keyHigh + 4
	}
	high = max(0, high)
	d.picture.Place(l.edge, 0, whole, high)
	d.stage.Place(from, 0, wide, high)
	d.cover(pace, 0)

	// A note and a new version stand over the last line.
	floor := h - footHigh - 6
	_, tail := d.tail.MeasureWithin(l.col, unbounded)
	d.tail.Place(l.edge, floor-tail, l.col, tail)
	if tail > 0 {
		floor -= tail + pick[float32](calm, 0, 24)
	}

	var sign seat
	if calm {
		tw, _ := d.line.MeasureWithin(max(0, wide-statusFrom-ways-24), unbounded)
		mid := h - lastLine
		sign = seat{l.edge, mid - statusSign/2, statusSign}
		// Always as high: the words of the last state go where they stood.
		d.lined = ui.Rect{X: l.edge + statusFrom, Y: mid - footHigh/2, W: tw, H: footHigh}
		// The words that leave stay where they were. Without a place the next page would come at once.
		d.block.Place(d.usual.X, d.usual.Y+signSize+signGap, max(1, d.blocked.Width), max(1, d.blocked.Height))
	} else {
		bw, bh := d.block.MeasureWithin(l.col, unbounded)
		all := signSize + signGap + bh
		usual := sits(l.split, l.size.Height, 0)
		usual = ui.Point{X: round(usual.X), Y: round(usual.Y - (l.size.Height - h))}
		to := sits(l.split, l.size.Height, all)
		to = ui.Point{X: max(l.edge, min(round(to.X), l.split-24-bw)), Y: max(4, min(round(to.Y-(l.size.Height-h)), floor-all))}
		sign = seat{to.X, to.Y, signSize}
		d.usual, d.blocked = usual, ui.Size{Width: bw, Height: bh}
		d.inset.Set(ui.Point{X: to.X - usual.X, Y: to.Y - usual.Y})
		d.block.Place(usual.X, usual.Y+signSize+signGap, bw, bh)
	}
	d.line.Place(d.lined.X, d.lined.Y, max(1, d.lined.W), max(1, d.lined.H))
	d.sign.Place(sign.x, sign.y, sign.size, sign.size)
	d.goes(sign, pace, turned, spoke)
	switch {
	case pace == 0:
		d.blink.Jump(1)
	case !calm && pace == opening:
		// The words wait until the room has left their place.
		d.blink.Jump(0)
		d.blink.Animate(1, ui.Animation{Duration: turning, Delay: opening / 3, Ease: glides})
	}

	// What opens over the line of the state. The names in the room give way to it.
	ow, oh := d.over.MeasureWithin(l.col+2*overPad, unbounded)
	d.over.Place(l.edge-overPad, floor-oh, ow, oh)
	d.said, d.above = false, nil
	if calm && above {
		// The room is as high as without it, so that it does not move when it comes.
		d.above = &box{float64(whole - key), float64(high - keyHigh - 4), float64(whole), float64(high)}
	}
	d.w.canvas.Repaint() // it asks for the words then
}

// lying is a text that can stand over the last line, on the room.
type lying struct {
	e     ui.Element
	lines func(wide float32) *ui.TextLayout // nil: it is no text
}

// lies tells the room about it, as long as it is there.
func (w *Window) lies(e ui.Element, lines func(wide float32) *ui.TextLayout) ui.Element {
	x := &lying{e, lines}
	w.words = append(w.words, x)
	ui.OnCleanup(func() {
		w.words = slices.DeleteFunc(w.words, func(o *lying) bool { return o == x })
		if d := w.desk; d != nil {
			d.said = false
		}
	})
	return e
}

// tell gives the room each line of the words that lie on it. It runs before the room is drawn, when all have their places.
func (d *desk) tell() {
	if d.said {
		return
	}
	d.said = true
	var all []box
	if d.was {
		canvas := d.picture.LayoutBounds()
		for _, part := range []ui.Rect{d.over.LayoutBounds(), d.tail.LayoutBounds()} {
			for _, x := range d.w.words {
				r := x.e.LayoutBounds()
				if r.H == 0 || r.Y < part.Y-1 || r.Y+r.H > part.Y+part.H+1 || r.X < part.X-1 || r.X > part.X+part.W {
					continue
				}
				lines := []ui.Rect{{W: r.W, H: r.H}}
				if x.lines != nil {
					if l := x.lines(r.W); abs(l.Height-r.H) < 1 {
						lines = lines[:0]
						for _, line := range l.Lines {
							lines = append(lines, ui.Rect{X: line.X, Y: line.Y, W: line.Width, H: line.Height})
						}
					}
				}
				for _, at := range lines {
					y := float64(r.Y + at.Y - canvas.Y)
					all = append(all, box{0, y, float64(r.X+at.X+at.W-canvas.X) + 6, y + float64(at.H)})
				}
			}
		}
	}
	if d.above != nil {
		d.w.room.Keep(all, *d.above)
		return
	}
	d.w.room.Keep(all)
}

// goes lets the sign go where it is, and come at its new place.
func (d *desk) goes(to seat, pace time.Duration, turned, spoke bool) {
	was := d.sat.Peek()
	if d.sat.Set(to); pace == 0 {
		d.hop.Jump(1)
		return
	}
	if was == to {
		return
	}
	now := d.hop.Peek()
	if now >= .5 {
		d.hops, now = was, 1-now
	}
	if d.hops == to { // it comes back
		now = 1 - now
	}
	d.hop.Jump(now)
	d.hop.Animate(1, travel(turning))
	if !turned && spoke && pace == turning {
		// More words on the same page need another place for all of them.
		d.blink.Jump(0)
		d.blink.Animate(1, travel(turning))
	}
}

func round(x float32) float32 { return float32(math.Round(float64(x))) }

// cover lets the room begin where the words end, or a side page. after: what stands there now needs so long to go.
func (d *desk) cover(in, after time.Duration) {
	l := d.at.Peek()
	to := pick(d.was && !ui.Untrack(d.open), 0, l.split-l.edge)
	if ui.Untrack(d.w.aside) {
		to = l.side + gutter + melts
	}
	switch {
	case in == 0:
		d.left.Jump(to)
	case d.left.Target() != to:
		d.left.Animate(to, ui.Animation{Duration: in, Delay: after, Ease: glides})
	}
}

func abs(x float32) float32 { return float32(math.Abs(float64(x))) }
