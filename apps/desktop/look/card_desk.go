package look

import (
	"slices"
	"strings"
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// The card has the two arrangements of the window, by the same rules: see desk.go. While there is something to do, the words
// are one block beside the room. All blocks begin on one line at the left, and at one of two heights. When there is nothing
// to do, the room has the card, and the state is one line in the lower left corner. The ways to the devices and into the
// settings stand in the lower right corner of every page, so a hand that knows them finds them.
//
// From page to page the sign and the words go where they stand, and others come where they will stand. Only the room moves.
// So what can be pressed is at its place from the first picture on. The card draws itself, some ten times for another page,
// and only while somebody has it open.

// The parts of the card, px.
const (
	cardSign, cardGap = 46, 20 // the sign over the title, and the space below it
	lineSign, lineTop = 30, 24 // the sign and the letters of the line of the state
	lineFrom          = lineSign + 13
	cardFloor         = 505 // the room ends there, and what the last line has no room for
	sheetTop          = 52  // the sign over the settings and the devices, which need all of the height
)

// The two heights of the card, as usualHigh and highFrom of the window. Its letters are larger.
const (
	cardUsual           = 230
	cardFrom, cardBlock = 360, 410
)

var calmRoom = ui.Rect{X: 20, Y: 15, W: CardWidth - 40, H: cardFloor - 15}

// scene is what the words of the card are now.
type scene struct {
	sheet sheet
	page  words.Page
	about *About
	of    string
	calm  bool
}

func (c *Card) scene() scene {
	return scene{c.sheet, c.page, c.about, c.of, c.sheet == noSheet && c.page.Idle}
}

// other tells if this is another page. The same title is the same page, as in the window.
func (a *scene) other(b *scene) bool {
	return a.sheet != b.sheet || a.calm != b.calm || a.of != b.of || a.sheet == noSheet && keyOf(a.page) != keyOf(b.page)
}

// keyed: the page explains the two colors in the lower left corner, where the others have a line.
func (a *scene) keyed() bool { return a.sheet == noSheet && !a.calm && a.page.Code == "" }

// stand is where the sign and the room of a page are. The words begin below the sign, or beside it.
type stand struct {
	sign seat
	room ui.Rect
}

// passage is how far one thing has gone away and another one has come in its place.
type passage struct {
	gone time.Duration
	had  float32 // how much of the last one was there when it went
}

// again starts it anew.
func (g *passage) again() { *g = passage{had: g.comes()} }

func (g *passage) comes() float32 {
	return share(g.gone, 80*time.Millisecond, turning-80*time.Millisecond)
}
func (g *passage) goes() float32 { return g.had * (1 - share(g.gone, 0, turning/2)) }

func share(gone, from, long time.Duration) float32 {
	return glides(float32(clamp((gone-from).Seconds()/long.Seconds(), 0, 1)))
}

func between(a, b, part float32) float32 { return a + (b-a)*part }

// begin finds out if there is another page, and where its parts have to be.
func (c *Card) begin(p *ui.Painter) {
	next := c.scene()
	still := !c.placed || c.Calm
	if turned := !c.placed || c.shown.other(&next); turned {
		c.last, c.top = c.shown, c.at.sign.y
		c.words.again()
		if c.shown.calm != next.calm {
			c.from, c.grown = c.frame(), 0
			c.pace = pick(c.shown.sheet == next.sheet, opening, turning)
		}
	}
	to := c.stands(p, next)
	if c.placed && (to.sign != c.at.sign || c.seen.one && !c.mark.one || c.seen.bad != c.mark.bad) {
		c.was, c.old = c.at.sign, c.seen
		c.signs.again()
		c.mark.t = c.mark.goal() // nobody sees the way from one state to the other
	}
	if c.shown, c.at, c.placed = next, to, true; still {
		c.words.gone, c.signs.gone, c.grown = opening, opening, opening
	}
}

// frame is where the room is now.
func (c *Card) frame() ui.Rect {
	at := c.at.room
	if c.shown.calm {
		at = amid(at, c.beside, glides(float32(c.yields)))
	}
	if c.grown < c.pace {
		at = amid(c.from, at, share(c.grown, 0, c.pace))
	}
	return at
}

func amid(a, b ui.Rect, part float32) ui.Rect {
	switch part {
	case 0:
		return a
	case 1:
		return b
	}
	return ui.Rect{X: between(a.X, b.X, part), Y: between(a.Y, b.Y, part), W: between(a.W, b.W, part), H: between(a.H, b.H, part)}
}

// moves takes all that is on its way on. It tells if there is something.
func (c *Card) moves(dt float64) (busy bool) {
	goal := pick(c.page.Code != "" && c.sheet == noSheet, 1., 0.)
	was, by := c.coded, pick(c.Calm || !c.placed, 1, dt/turning.Seconds())
	c.coded = clamp(goal, c.coded-by, c.coded+by)
	// The room goes first, and then the answer comes. On the way back the answer goes first.
	open, answer, yields := c.asks && c.sheet == noSheet, c.answer, c.yields
	by = pick(c.Calm || !c.placed, 1, dt/yielding.Seconds())
	c.yields = clamp(pick(open || answer > 0, 1., 0.), c.yields-by, c.yields+by)
	goal = pick(open && c.yields >= answers.Seconds()/yielding.Seconds(), 1., 0.)
	by = pick(c.Calm || !c.placed, 1, dt/pick(goal == 1, turning, soon).Seconds())
	c.answer = clamp(goal, c.answer-by, c.answer+by)
	if busy = c.coded != was || c.answer != answer || c.yields != yields; !c.placed {
		return
	}
	for gone, long := range map[*time.Duration]time.Duration{&c.words.gone: turning, &c.signs.gone: turning, &c.grown: c.pace} {
		if *gone < long {
			*gone += time.Duration(dt * float64(time.Second))
			busy = true
		}
	}
	return
}

func (c *Card) letter() float32 { return pick[float32](c.lang == words.Japanese, 30, 34) }

// stands finds the places of a page, by its own height.
func (c *Card) stands(p *ui.Painter, a scene) stand {
	switch {
	case a.calm:
		return stand{seat{cardLeft, cornerY - lineSign/2, lineSign}, calmRoom}
	case a.sheet != noSheet:
		return stand{seat{cardLeft, sheetTop, cardSign}, CardRoom}
	}
	n := &pen{Card: c, p: p, k: &dark, dry: true, a: a}
	n.say()
	all := cardSign + cardGap + n.y
	y := golden * (CardHeight - pick[float32](all > cardFrom, cardBlock, cardUsual))
	return stand{seat{cardLeft, max(16, min(round(y), cardFloor-all)), cardSign}, CardRoom}
}

// draw paints the words of one page, whose sign is at top. mute is for the last one: nobody can press what goes.
func (c *Card) draw(p *ui.Painter, r ui.Rect, a scene, top, part float32, mute bool) {
	if part <= 0 {
		return
	}
	n := &pen{Card: c, p: p, r: r, k: dark.at(part), mute: mute, a: a, x: cardLeft, y: r.Y + top + cardSign + cardGap, low: r.Y + cardLow}
	switch {
	case a.sheet == noSheet && !a.calm:
		n.say()
	case a.sheet == noSheet:
		n.line()
	default:
		n.backs()
		switch a.sheet {
		case settingsSheet:
			n.settings()
		case devicesSheet:
			n.devices()
		case deviceSheet:
			n.device()
		}
		if c.failed != "" && !mute {
			l := n.text(whole(c.lang, c.failed), cardWords, n.k.Alarm, s.FontSize(16), s.FixedLineHeight(24))
			n.low -= l.Height
			p.Text(l, r.X+cardLeft, n.low, n.k.Alarm)
		}
	}
	if !mute {
		c.head, c.foot, c.broad, c.low = n.head, n.foot, n.broad, pick(a.sheet == noSheet, cardFloor+5, n.low-r.Y)
	}
}

// line is a state in which nobody has to do anything.
func (n *pen) line() {
	c, pg, p, r := n.Card, n.a.page, n.p, n.r
	t := n.text(oneLine(n.lang, pg.Title), 0, n.k.Ink, s.FontSize(lineTop), s.FontWeight(s.Semibold))
	if !n.dry {
		p.Text(t, r.X+cardLeft+lineFrom, r.Y+cornerY-t.Height/2, n.k.Ink)
	}
	n.head, n.foot, n.broad = cardTitle, cornerY, lineFrom+t.Width
	x, end := cardLeft+n.broad+24, c.ways(nil, r)-30
	if h := pg.Help; h != nil {
		x = n.lift(Target{Text: h.Text, id: "help", here: func() { c.asks = !c.asks }}, x, pick(c.asks, downShape, upShape)) + 24
	}
	for _, b := range pg.Buttons {
		x = n.lift(target(b), x, nil) + 24
	}
	n.aside = end - x
	if t := tells(pg); t != "" && !n.above() && !n.dry {
		look := []s.Attr{s.FontSize(17), s.FixedLineHeight(23)}
		dry := &pen{Card: c, p: p, k: n.k, dry: true}
		dry.write(t, 0, n.aside, 0, n.k.Soft, look...)
		(&pen{Card: c, p: p, r: r, k: n.k, x: x, y: r.Y + cornerY - dry.y/2}).write(t, 0, n.aside, 0, n.k.Soft, look...)
	}
	n.over(r)
}

// tells is what stands beside the title, as in the window. What a sync that goes on has to say is told over the line.
func tells(p words.Page) string {
	all := append([]string{pick(p.Synced, "", p.Lead)}, append(p.Do, p.Facts...)...)
	return strings.Join(slices.DeleteFunc(all, func(x string) bool { return x == "" }), " ")
}

// above tells if that needs more than two lines behind the title.
func (n *pen) above() bool {
	return n.aside < 120 || n.text(whole(n.lang, tells(n.a.page)), n.aside, n.k.Soft, s.FontSize(17), s.FixedLineHeight(23)).Height > 2*23+1
}

// over is what stands over the last line: what there is to say, which lies on the room, and the open answer, beside which the
// room goes.
func (n *pen) over(r ui.Rect) {
	c, pg, p := n.Card, n.a.page, n.p
	floor, broad := r.Y+cardFloor, float32(0)
	if !n.mute {
		c.taken, c.aside = c.taken[:0], n.aside
	}
	put := func(t string, color s.Color) {
		if t == "" {
			return
		}
		dry := &pen{Card: c, p: p, k: n.k, dry: true}
		dry.write(t, 0, cardWords+60, 0, color, cardSmall)
		on := *n
		on.x, on.y, on.lies = cardLeft, floor-dry.y, true
		on.write(t, 0, cardWords+60, 0, color, cardSmall)
		floor, broad = floor-dry.y-14, max(broad, dry.broad)
	}
	if n.failed != "" && !n.mute {
		put(n.failed, n.k.Alarm)
	}
	if t := tells(pg); t != "" && n.above() {
		put(t, n.k.Soft)
	}
	if pg.Note != nil {
		put(pg.Note.Text, n.k.Soft)
	}
	put(told(pg), n.k.Ink)
	if (c.asks || c.answer > 0) && pg.Help != nil {
		dry := &pen{Card: c, p: p, k: n.k, dry: true}
		dry.answers(pg.Help.Do)
		on := *n
		on.k, on.mute = n.k.at(glides(float32(c.answer))), n.mute || !c.asks
		on.x, on.y, on.lies = cardLeft, floor-dry.y, true
		on.answers(pg.Help.Do)
		floor, broad = floor-dry.y, max(broad, dry.broad)
	}
	n.foot = floor - r.Y
	if !n.mute {
		// One of two places, so that the room does not move with each word.
		c.beside = CardRoom
		if end := cardLeft + broad + 15; end > CardRoom.X {
			c.beside.X, c.beside.W = CardRoom.X+55, CardRoom.W-55
		}
	}
}

// answers are the steps of the open answer. Their numbers stand at the left edge.
func (n *pen) answers(all []string) {
	const number = 22
	for i, t := range all {
		n.y += pick[float32](i > 0, 6, 0)
		top := n.y
		n.write(t, number, cardWords-number, 0, n.k.Ink, cardSmall)
		bottom := n.y
		n.y = top
		n.write(string(rune('1'+i)), 0, number, 0, n.k.Soft, cardSmall)
		n.y = bottom
	}
}

// lie lets the room give way to one line of words. A box for all of them would cut a straight edge into the floor.
func (n *pen) lie(at ui.Rect) {
	const side = 6
	if x, y := at.X-n.r.X, at.Y-n.r.Y; !n.mute {
		n.taken = append(n.taken, box{float64(x - side), float64(y), float64(x + at.W + side), float64(y + at.H)})
	}
}

// lift is something to press in the last line. It has no ground: that is for what a page asks for. It gives its right end.
func (n *pen) lift(t Target, x float32, sign *ui.Path) float32 {
	const high, icon, more = 56, 16, 10
	l := n.text(t.Text, 0, n.k.Ink, s.FontSize(18))
	wide := l.Width + pick[float32](sign == nil, 0, 6+icon)
	if n.dry {
		return x + wide
	}
	on := n.add(t, ui.Rect{X: n.r.X + x - more, Y: n.r.Y + cornerY - high/2, W: wide + 2*more, H: high})
	ink, mid := on.of(n.k.Soft, n.k.Ink, n.k.Ink), n.r.Y+cornerY+on.lift()
	if n.busy {
		ink = n.k.Faint
	}
	n.p.Text(l, n.r.X+x, mid-l.Height/2, ink)
	if sign != nil {
		shape(n.p, sign, ui.Rect{X: n.r.X + x + l.Width - 1, Y: mid - icon/2}, 1.75, ink)
	}
	return x + wide
}

// target is a button of a page.
func target(b words.Button) Target {
	return Target{Deed: b.Deed, Text: b.Text, id: string(b.Deed), Act: func(a Actions) (*About, error) { return nil, a.Do(b.Deed) }}
}

// ways are those to the devices and into the settings. The settings always stand at the end. The one that is open is lit, and
// a second press closes it. It gives their left end. Without a painter it only measures.
func (c *Card) ways(p *ui.Painter, r ui.Rect) float32 {
	const box, gap = 22, 11
	l := sheetWords[c.lang]
	x := float32(CardWidth - cardLeft)
	put := func(text string, lit bool, t Target, icon func(ui.Rect, s.Color)) {
		w := ui.ShapeText(text, s.Of(face(c.lang), s.FontSize(18)), 0).Width
		x -= box + gap + w
		if p != nil {
			t.Text = text
			(&pen{Card: c, p: p, r: r, k: &dark}).wayIn(r.X+x, box, t, "", lit, icon)
		}
		x -= 30
	}
	put(l.settings, c.sheet == settingsSheet, Target{id: "settings", here: func() {
		c.sheet = pick(c.sheet == settingsSheet, noSheet, settingsSheet)
	}, Act: func(a Actions) (*About, error) {
		all := a.About()
		return &all, nil
	}}, func(at ui.Rect, ink s.Color) { symbol(p, gearShape, at, ink) })
	if len(c.page.Devices) > 0 && c.page.Code == "" {
		open := c.sheet == devicesSheet || c.sheet == deviceSheet
		t := Target{id: "devices", here: func() { c.sheet, c.of = pick(open, noSheet, devicesSheet), "" }}
		if !open {
			t.Act = checkStations
		}
		put(deviceWords[c.lang].title, open, t, func(at ui.Rect, ink s.Color) {
			p.Transform(ui.Matrix{A: 1.1, D: 1.1, X: at.X, Y: at.Y}, func() { shape(p, listShape, ui.Rect{}, 1.75, ink) })
		})
	}
	return x + 30
}

// key tells what the two colors mean, in the lower left corner, where a state without a step has its line.
func (c *Card) key(p *ui.Painter, r ui.Rect) {
	part := float32(1)
	switch now, was := c.shown.keyed(), c.last.keyed(); {
	case now && !was:
		part = c.words.comes()
	case !now && was:
		part = c.words.goes()
	case !now:
		return
	}
	k := dark.at(part)
	inks := pick(c.shown.keyed(), &c.shown, &c.last).page.Inks
	blue, orange := c.room.Inks()
	x, mid := r.X+cardLeft, r.Y+cornerY
	put := func(text string, ink s.Color, ring bool) {
		if text == "" {
			return
		}
		if ring {
			p.StrokePath(new(ui.Path).Circle(x+5, mid, 4), 1.75, ink)
		} else {
			circle(p, float64(x)+4, float64(mid), 4, ink)
		}
		l := p.ShapeText(text, s.Of(face(c.lang), s.FontSize(15)), 0)
		p.Text(l, x+16, mid-l.Height/2, k.Soft)
		x += 16 + l.Width + 24
	}
	if blue {
		put(inks.Headset, k.Blue, false)
	}
	if orange {
		put(inks.SteamVR, k.Orange, inks.Ring)
	}
}
