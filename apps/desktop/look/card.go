package look

import (
	"math"
	"slices"
	"strings"
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// The card in SteamVR's dashboard, px. It is always dark: a light one is too bright so near to the eyes.
const CardWidth, CardHeight = 960, 600

// CardRoom is the room picture beside the text. Its bounds use whole pixels of the SteamVR card.
var CardRoom = ui.Rect{X: 370, Y: 20, W: 570, H: 485}

// Change is what another picture of the card is for.
type Change int

const (
	Same     Change = iota // the picture is still right
	OnlyRoom               // only what RoomRect gives is another one
	All
)

// Target is something on the card that can be pressed.
type Target struct {
	Rect ui.Rect
	Deed words.Deed // empty: it belongs to the settings
	Text string
	// Act is what it does. It takes time and runs elsewhere, and what it gives goes to Done. nil: it is done already.
	Act  func(Actions) (*About, error)
	id   string
	here func() // what changes on the card at once
}

// Card says to somebody who wears the headset if all is right, if they have to do something, and where to press. It has
// those settings that make sense there. It reads no signals and belongs to one goroutine.
type Card struct {
	lang    words.Lang
	status  engine.Status
	page    words.Page
	room    *Room
	mark    mark
	failed  string
	busy    bool
	changed bool // more than the room
	begun   bool
	targets []Target
	head    float32 // the height of the title
	foot    float32 // where the words end
	broad   float32 // their longest line
	low     float32 // where they have to end
	over    string  // the target under the laser
	pressed string
	hand    hand // the laser in the room
	sheet   sheet
	about   *About    // what the settings show, nil: not asked yet
	asks    bool      // the help is open
	answer  float64   // how much of it can be seen
	yields  float64   // how far the room has gone out of its way
	beside  ui.Rect   // where the room is then
	of      string    // the device that was pressed last
	home    bool      // its page was opened from the room, and leads back there
	armed   []string  // the devices that the next press switches off
	stays   time.Time // until then a failure outlasts a change of the state
	since   time.Time
	turning bool // devices are being switched off
	narrow  map[lines]float32

	// Calm: nothing moves.
	Calm        bool
	rests       bool // see Rest
	time        time.Time
	placed      bool
	shown, last scene   // the page of now, and the one before it
	at          stand   // of the page of now
	top         float32 // where the page before it began
	was         seat    // where the last sign stood
	old, seen   mark    // what that one was, and what the last picture has
	words       passage
	signs       passage
	from        ui.Rect       // where the room was before it got another size
	grown, pace time.Duration // how long that goes on, and how long it takes
	coded       float64       // 1: the digits stand in the place of the room
	digits      string
	meaning     string  // what stands beside the two colors
	taken       []box   // of the room, by words
	aside       float32 // how much room there is behind the title in the line of the state
}

// lines is a text that needs more than one line, in a letter of one size. The value is the width that makes them even.
type lines struct {
	text         string
	wide, height float32
}

// sheet is what stands in the place of the words.
type sheet int

const (
	noSheet sheet = iota
	settingsSheet
	devicesSheet
	deviceSheet // one of them
)

// behind: the room steps back. The devices need it.
func (s sheet) behind() bool { return s == settingsSheet }

// NewCard has nothing to show before the first Show.
func NewCard(l words.Lang) *Card {
	c := &Card{lang: l, room: NewRoom(), mark: mark{card: true}}
	c.room.Type, c.room.Grab = 16, 18
	c.room.Along = glides
	c.room.Size(float64(CardRoom.W), float64(CardRoom.H))
	c.hand = hand{room: c.room, free: 8, loose: 20, opens: func(id string) bool { return c.page.Code == "" && c.device(id) != nil }}
	return c
}

// SetLanguage changes all words at once.
func (c *Card) SetLanguage(l words.Lang) {
	if c.lang != l {
		c.lang = l
		if c.begun {
			c.Show(c.status)
		}
	}
}

// forCard are the deeds that make sense with the headset on. The others need the desk.
var forCard = []words.Deed{words.Look, words.Refuse, words.Restore, words.Again, words.StopRival, words.StopOld}

// Rest is for a panel that takes a new picture only now and then: nothing is on its way, and the laser leaves no trace.
func (c *Card) Rest() {
	c.Calm, c.room.Calm, c.mark.calm = true, true, true
	c.rests, c.over, c.changed = true, "", true
	c.hand.leave()
}

// Show takes the newest state.
func (c *Card) Show(st engine.Status) {
	if (st.View.Say != c.status.View.Say || st.Setup != c.status.Setup) && time.Now().After(c.stays) {
		c.failed = ""
	}
	p := words.ForCard(c.lang, st)
	p.Offer = nil // an update belongs to the desk
	// Nobody types with a controller.
	if slices.ContainsFunc(p.Buttons, func(b words.Button) bool { return b.Deed == words.Feedback }) {
		p.Then += pick(p.Then == "", "", "\n") + words.AtPC(c.lang)
	}
	p.Buttons = slices.DeleteFunc(p.Buttons, func(b words.Button) bool { return !slices.Contains(forCard, b.Deed) })
	if p.Note != nil && p.Note.Button != nil && len(p.Buttons) == 0 {
		p.Buttons = []words.Button{*p.Note.Button}
	}
	c.status = st
	c.room.Show(st.View, p, words.Head(c.lang))
	was, next := c.page, p
	// The names and the numbers beside the colors belong to the room.
	was.Names, next.Names, was.Inks, next.Inks, was.Links, next.Links = nil, nil, words.Inks{}, words.Inks{}, nil, nil
	if c.sheet == noSheet {
		// Only whether there is a way to them.
		was.Devices, next.Devices = make([]words.Device, min(1, len(was.Devices))), make([]words.Device, min(1, len(next.Devices)))
	}
	if !c.begun || !same(was, next) {
		c.changed = true
	}
	if c.page.Inks != p.Inks {
		c.room.dirty = true
	}
	c.page, c.begun = p, true
	c.asks = c.asks && p.Help != nil
	c.lookUp()
	if c.mark.set(p.Synced, wrong(p), p.Title) {
		c.changed = true
	}
}

// Step moves everything on to now, and tells which part has to be drawn again.
func (c *Card) Step(now time.Time) Change {
	if !c.begun {
		return Same
	}
	c.room.Behind(c.sheet.behind())
	// A second press counts only for a while.
	if c.armed != nil {
		if c.since.IsZero() {
			c.since = now
		} else if now.Sub(c.since) > 5*time.Second {
			c.armed, c.changed = nil, true
		}
	}
	dt := 1. / 30
	if gone := now.Sub(c.time).Seconds(); !c.time.IsZero() && gone > 0 {
		dt = min(.05, gone)
	}
	c.time = now
	moves := c.mark.changing()
	c.mark.step(now)
	moves = c.moves(dt) || moves
	room := c.room.Step(now)
	blue, orange := c.room.Inks()
	meaning := pick(blue, c.page.Inks.Headset, "") + "|" + pick(orange, c.page.Inks.SteamVR, "")
	all := c.changed || moves || meaning != c.meaning
	c.meaning = meaning
	c.changed = false
	switch {
	case all:
		return All
	case room && (c.page.Code == "" || c.sheet != noSheet):
		return OnlyRoom
	}
	return Same
}

// RoomRect is the part of the card that has the picture of the room now.
func (c *Card) RoomRect() ui.Rect { return c.frame() }

// DrawRoom paints that part into r, with all that is in it.
func (c *Card) DrawRoom(p *ui.Painter, r ui.Rect) {
	p.Fill(r, dark.Paper, 0)
	c.picture(p, r)
	if c.shown.calm {
		at := c.frame()
		card := ui.Rect{X: r.X - at.X, Y: r.Y - at.Y, W: CardWidth, H: CardHeight}
		(&pen{Card: c, p: p, r: card, k: &dark, a: c.shown, aside: c.aside}).over(card)
	}
}

// picture is the room, or the digits to compare. The one goes before the other comes.
func (c *Card) picture(p *ui.Painter, r ui.Rect) {
	if c.page.Code != "" {
		c.digits = c.page.Code
	}
	at := c.frame()
	c.room.corner = spot{x: float64(r.X - at.X), y: float64(r.Y - at.Y)}
	c.room.Keep(pick(c.shown.calm, c.taken, nil))
	if c.coded > .5 {
		lights(p, c.digits, r, &dark)
	} else {
		c.room.Draw(p, r, &dark, face(c.lang))
		if c.hand.in = (spot{x: float64(at.X), y: float64(at.Y)}); c.hand.check() {
			c.lookUp()
		}
	}
	if c.coded > 0 && c.coded < 1 {
		p.Fill(r, dark.Paper.Alpha(float32(1-math.Abs(2*c.coded-1))), 0)
	}
}

// Draw paints the whole card.
func (c *Card) Draw(p *ui.Painter, r ui.Rect) {
	p.Fill(r, dark.Paper, 0)
	c.begin(p)
	if c.shown.calm {
		// The room gives way to the words that stand over the last line, so these come first.
		(&pen{Card: c, p: p, r: r, k: &dark, a: c.shown, dry: true}).line()
	}
	at := c.frame()
	c.room.Size(float64(at.W), float64(at.H))
	at.X, at.Y = at.X+r.X, at.Y+r.Y
	c.picture(p, at)

	c.targets = c.targets[:0]
	c.key(p, r)
	c.ways(p, r)
	c.draw(p, r, c.last, c.top, c.words.goes(), true)
	c.draw(p, r, c.shown, c.at.sign.y, c.words.comes(), false)
	c.old.at(p, r, c.was, c.signs.goes())
	c.mark.at(p, r, c.at.sign, c.signs.comes())
	c.seen = c.mark
}

// at paints a part of the sign where it stands on the card.
func (m *mark) at(p *ui.Painter, r ui.Rect, at seat, part float32) {
	if part > 0 {
		m.draw(p, float64(r.X+at.x), float64(r.Y+at.y), float64(at.size), dark.at(part))
	}
}

// The words of the card stand here, px.
const cardLeft, cardWords, cardTitle = 40, 310, 42

// The middle of the way into the settings, and the lower edge of all that stands over it, px.
const cornerY, cardLow = CardHeight - 44, CardHeight - 90

// pen writes one line of the words under the other.
type pen struct {
	*Card
	p     *ui.Painter
	r     ui.Rect
	k     *Inks
	a     scene
	x, y  float32
	low   float32 // no row can reach farther down
	head  float32 // the height of the title
	foot  float32 // where the words end
	broad float32 // the longest line
	dry   bool    // it only measures
	mute  bool    // nobody can press anything
	lies  bool    // the words lie on the room, which gives way to each line
	aside float32 // see Card
}

var (
	cardBody  = s.Of(s.FontSize(19), s.FixedLineHeight(28))
	cardSmall = s.Of(s.FontSize(17), s.FixedLineHeight(24)) // what stands over the last line
)

func (n *pen) text(t string, width float32, color s.Color, st ...s.Attr) *ui.TextLayout {
	return n.p.ShapeText(t, s.Of(append([]s.Attr{face(n.lang), s.TextColor(color)}, st...)...), width)
}

func (n *pen) write(t string, x, wide, gap float32, color s.Color, st ...s.Attr) {
	if t == "" {
		return
	}
	n.y += gap
	if first, rest, ok := strings.Cut(t, "\n"); ok {
		// Each paragraph has its own lines.
		n.write(first, x, wide, 0, color, st...)
		n.write(rest, x, wide, 0, color, st...)
		return
	}
	t = whole(n.lang, t)
	shape := func(wide float32) *ui.TextLayout { return n.text(t, wide, color, st...) }
	if n.lang == words.Korean {
		of := func(t string) float32 { return n.text(t, 0, color, st...).Width }
		shape = func(wide float32) *ui.TextLayout { return n.text(fold(t, wide, of), 0, color, st...) }
	}
	// Lines of about the same length: as narrow as they can be without one more.
	l := shape(wide)
	if low, high := wide/2, wide; l.Width > low {
		// The card draws the same words again and again.
		key := lines{t, wide, l.Height}
		if known, ok := n.narrow[key]; ok {
			l = shape(known)
		} else {
			// The system cuts a part that is wider than the line.
			if n.lang.Dense() {
				low = max(low, n.text(widest(t), 0, color, st...).Width-.5)
			}
			for range 6 {
				mid := (low + high) / 2
				if try := shape(mid); try.Height > l.Height {
					low = mid
				} else {
					l, high = try, mid
				}
			}
			if n.narrow == nil || len(n.narrow) > 200 {
				n.narrow = map[lines]float32{}
			}
			n.narrow[key] = high
		}
	}
	if n.lies {
		for _, line := range l.Lines {
			n.lie(ui.Rect{X: n.r.X + n.x + x + line.X, Y: n.y + line.Y, W: line.Width, H: line.Height})
		}
	}
	if !n.dry {
		n.p.Text(l, n.r.X+n.x+x, n.y, color)
	}
	n.broad = max(n.broad, x+l.Width)
	n.y += l.Height
}

func (n *pen) title(t string) { n.titled(t, "") }

// titled is a title with a small fact behind it.
func (n *pen) titled(t, more string) {
	at := n.y
	// Ten Japanese signs fit in a line: the word for a base station and one more.
	look := []s.Attr{s.FontSize(n.letter()), s.FixedLineHeight(cardTitle), s.FontWeight(s.Semibold)}
	n.write(t, 0, cardWords, 0, n.k.Ink, look...)
	if more != "" {
		l := n.text(more, 0, n.k.Soft, s.FontSize(15))
		n.p.Text(l, n.r.X+n.x+n.text(t, 0, n.k.Ink, look...).Width+14, at+cardTitle/2+4-l.Height/2, n.k.Soft)
	}
	n.head = n.y - at
	n.y += 6
}

// say is what the window says, for somebody who cannot reach the desk. The words and the buttons are one block.
func (n *pen) say() {
	const width = cardWords
	pg, p := n.a.page, n.p
	n.title(pg.Title)
	for _, f := range pg.Facts {
		n.write(f, 0, width, 4, n.k.Ink, cardBody)
	}
	n.write(pg.Lead, 0, width, 8, n.k.Soft, cardBody)
	first := pg.Lead == "" && len(pg.Facts) == 0
	if pg.Where != "" {
		n.y += pick[float32](first, 8, 22)
		if !n.dry {
			place(p, pg.Place, ui.Rect{X: n.r.X + n.x, Y: n.y + 3, W: 20, H: 20}, n.k.Soft)
		}
		n.write(pg.Where, 30, width-30, 0, n.k.Soft, s.FontSize(17), s.FixedLineHeight(26))
	}
	if pg.Where == "" && len(pg.Do) > 0 {
		n.y += pick[float32](first, 0, 12)
	}
	n.steps(pg.Do)
	n.write(pg.Then, 0, width, 12, n.k.Soft, s.FontSize(16), s.FixedLineHeight(24))
	// Somebody who has just pressed the button knows what it is for. The failure needs the room.
	if pg.Note != nil && n.failed == "" {
		n.write(pg.Note.Text, 0, width, 16, n.k.Soft, s.FontSize(16), s.FixedLineHeight(24))
	}
	if len(pg.Buttons) > 0 {
		n.y += 22
		all := float32(-buttonGap)
		for _, b := range pg.Buttons {
			all += n.wide(b.Text) + buttonGap
		}
		x := float32(0)
		for i, b := range pg.Buttons {
			if all > width { // the first one is the uppermost
				n.button(target(b), b.Main, 0)
				n.y += buttonHigh + pick[float32](i < len(pg.Buttons)-1, 12, 0)
				continue
			}
			n.button(target(b), b.Main, x)
			x += n.wide(b.Text) + buttonGap
		}
		if all <= width {
			n.y += buttonHigh
		}
	}
	if !n.mute {
		n.write(n.failed, 0, width, 14, n.k.Alarm, s.FontSize(16), s.FixedLineHeight(24))
	}
	n.foot = n.y - n.r.Y
}

func (n *pen) steps(all []string) {
	for i, d := range all {
		if len(all) == 1 {
			n.write(d, 0, cardWords, 8, n.k.Ink, cardBody)
			continue
		}
		if !n.dry {
			k := n.text(string(rune('1'+i)), 0, n.k.Soft, cardBody)
			n.p.Text(k, n.r.X+n.x+10-k.Width/2, n.y+8, n.k.Soft)
		}
		n.write(d, 30, cardWords-30, 8, n.k.Ink, cardBody)
	}
}

const buttonHigh, buttonSide, buttonGap = 56, 28, 8

func (n *pen) label(text string) *ui.TextLayout {
	return n.text(text, 0, n.k.Ink, s.FontSize(19), s.FontWeight(s.Semibold))
}

// wide is the width of a button.
func (n *pen) wide(text string) float32 { return n.label(text).Width + 2*buttonSide }

// touch is what the laser does with a target.
type touch int

const (
	free touch = iota
	over
	down
)

// of picks the color of a button for each touch.
func (t touch) of(free, over, down s.Color) s.Color { return [...]s.Color{free, over, down}[t] }

// lift is how far something without a ground rises, so that the hand sees what it points at.
func (t touch) lift() float32 { return pick[float32](t == over, -3, 0) }

func (n *pen) button(t Target, main bool, x float32) {
	l := n.label(t.Text)
	at := ui.Rect{X: n.r.X + n.x + x, Y: n.y, W: l.Width + 2*buttonSide, H: buttonHigh}
	n.broad = max(n.broad, x+at.W)
	if n.dry {
		return
	}
	on, ink := n.add(t, at), n.k.Ink
	color := on.of(n.k.Fill, n.k.Over, n.k.Down)
	if main {
		color = on.of(n.k.Press, n.k.PressOver, n.k.PressDown)
	}
	if n.busy {
		color, ink = n.k.Fill.Alpha(.5), n.k.Faint
	}
	n.p.Fill(at, color, buttonHigh/2)
	n.p.Text(l, at.X+buttonSide, at.Y+(buttonHigh-l.Height)/2, ink)
}

// add makes a part of the picture something to press. It tells what the laser does with it.
func (n *pen) add(t Target, at ui.Rect) touch {
	if n.dry || n.mute {
		return free
	}
	return n.Card.add(t, at, n.r)
}

func (c *Card) add(t Target, at, card ui.Rect) touch {
	t.Rect = ui.Rect{X: at.X - card.X, Y: at.Y - card.Y, W: at.W, H: at.H}
	c.targets = append(c.targets, t)
	switch {
	case c.over != t.id || c.busy:
		return free
	case c.pressed == t.id:
		return down
	}
	return over
}

// fold breaks a line only between words. MyGo does so in a window that is Korean, but knows no language here.
func fold(line string, wide float32, of func(string) float32) string {
	out, now := "", ""
	for _, w := range strings.FieldsFunc(line, func(r rune) bool { return r == ' ' }) {
		if next := strings.TrimSpace(now + " " + w); now == "" || of(next) <= wide {
			now = next
			continue
		}
		out, now = out+now+"\n", w
	}
	return out + now
}

// Buttons that are on the card now. Draw has put them there.
func (c *Card) Buttons() []Target { return slices.Clone(c.targets) }

// Point is what the laser of a controller does, in the pixels of the card. kind is move, down, up or leave. It gives the
// target that was pressed if there is something to do for it. The card waits then until Done.
func (c *Card) Point(kind string, x, y float64) (Target, bool) {
	in := func(r ui.Rect) bool {
		return float32(x) >= r.X && float32(x) < r.X+r.W && float32(y) >= r.Y && float32(y) < r.Y+r.H
	}
	under := ""
	hit := slices.IndexFunc(c.targets, func(t Target) bool { return in(t.Rect) })
	if hit >= 0 && kind != "leave" {
		under = c.targets[hit].id
	}
	if under != c.over && !c.rests {
		c.over, c.changed = under, true
		c.lookUp()
	}
	// What can be pressed on the card goes before what stands in the room behind it.
	room, h := c.frame(), &c.hand
	h.in = spot{x: float64(room.X), y: float64(room.Y)}
	at, inside, was := spot{x: x, y: y}, hit < 0 && in(room), h.over
	defer func() {
		if c.rests {
			h.over = ""
		}
		if h.over != was {
			c.lookUp()
		}
	}()
	switch kind {
	case "down":
		// A button can become another one between down and up. So it counts what it was, not where.
		c.pressed = under
		c.changed = c.changed || under != ""
		if h.leave(); inside && h.down(at, false) && c.sheet.behind() {
			h.leave() // nobody turns a room that has stepped back
		}
	case "move":
		if !inside && !h.held {
			h.leave()
		} else if dx, dy := h.move(at); (dx != 0 || dy != 0) && !c.sheet.behind() {
			c.room.Turn(dx, dy)
		}
	case "up":
		if id := h.up(at); id != "" && !c.busy {
			return c.open(id)
		}
		was := c.pressed
		c.pressed = ""
		c.changed = c.changed || was != ""
		if under != "" && under == was && !c.busy {
			t := c.targets[hit]
			c.changed, c.failed = true, ""
			if t.id != offID {
				c.armed = nil
			} else if t.Act != nil && c.armed == nil {
				// The devices have changed since the card was drawn.
				return Target{}, false
			}
			if t.here != nil {
				t.here()
				c.lookUp()
			}
			c.busy = t.Act != nil
			return t, c.busy
		}
	case "leave":
		c.pressed = ""
		h.leave()
	}
	return Target{}, false
}

// open leads from a point of the room to the page of its device. The way back is to where the user was: to the list if that was
// open, or else to the first page.
func (c *Card) open(id string) (Target, bool) {
	listed := c.sheet == devicesSheet || c.sheet == deviceSheet
	c.home = !listed || c.home && c.sheet == deviceSheet
	c.sheet, c.of, c.armed, c.failed, c.changed = deviceSheet, id, nil, "", true
	c.lookUp()
	t := Target{Text: c.device(id).Name, id: deviceID + id}
	if !listed {
		t.Act = checkStations
	}
	c.busy = t.Act != nil
	return t, c.busy
}

// checkStations is for the way to the devices, whichever that is. Once, see Window.reads.
func checkStations(a Actions) (*About, error) { a.CheckStations(); return nil, nil }

// Done ends the wait after Act, with what it gave. The error is in the words of the user.
func (c *Card) Done(a *About, err error) {
	c.busy, c.changed = false, true
	if a != nil {
		c.about = a
	}
	if err != nil {
		c.failed = err.Error()
		if c.turning {
			c.stays = time.Now().Add(failureStays)
		}
	}
	c.turning = false
}
