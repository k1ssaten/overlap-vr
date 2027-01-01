package look

import (
	"slices"
	"strings"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// The panel of the devices on the card.

// deviceID is in front of the ID of a target that is a device.
const deviceID = "device "

// offID is the target that switches devices off, and onID the way back for a station.
const offID, onID = "off", "on"

func (c *Card) device(id string) *words.Device { return deviceOf(c.page.Devices, id) }

// lookUp shows in the room what the laser is on, or what was pressed last. The room comes close for all that somebody
// wears.
func (c *Card) lookUp() {
	if c.sheet == deviceSheet && c.device(c.of) == nil {
		c.sheet, c.armed = pick(c.home, noSheet, devicesSheet), nil
	}
	if c.sheet == devicesSheet && len(c.page.Devices) == 0 {
		c.sheet = noSheet
	}
	c.home = c.home && c.sheet == deviceSheet
	open := c.sheet == devicesSheet || c.sheet == deviceSheet
	if !open {
		c.of = ""
	}
	if c.armed != nil && !(open && counts(c.armed, c.page.Devices, pick(c.sheet == deviceSheet, c.of, ""))) {
		// The first press was for other devices.
		c.armed, c.changed = nil, true
	}
	pressed := c.device(c.of)
	c.room.Body(open && c.room.one && c.status.View.Me != nil && (pressed == nil || pressed.Kind != "station"))
	id := c.of
	if over, ok := strings.CutPrefix(c.over, deviceID); ok && c.sheet == devicesSheet {
		id = over
	}
	if c.hand.over != "" {
		id = c.hand.over
	}
	c.room.Mark(id)
}

func (n *pen) board(size float32) *board {
	return &board{p: n.p, k: n.k, font: face(n.lang), l: deviceWords[n.lang], size: size, small: size * .84}
}

func (n *pen) devices() {
	c := n.Card
	l := deviceWords[n.lang]
	n.title(l.title)
	n.y += 6
	// The laser needs a height of least. Many devices stand two in a line, and even then some can be too much: a station has
	// nothing to set here, so it goes first.
	const least, most, gap, apart = 32, 44, 24, 12
	b, high := n.board(19), float32(0)
	worn, stations := rowsOf(c.page.Devices, false)
	alone := func(rows [][]words.Device) (out [][]words.Device) {
		for _, d := range slices.Concat(rows...) {
			out = append(out, []words.Device{d})
		}
		return out
	}
	fits := func(rows int) bool {
		high = min(most, (n.low-n.y-apart)/float32(rows))
		return high >= least
	}
	if one, other := alone(worn), alone(stations); fits(len(one) + len(other)) {
		worn, stations = one, other
	} else {
		worn, stations = rowsOf(c.page.Devices, true)
		b = n.board(17)
		b.slim = true
		if !fits(len(worn) + len(stations)) {
			fits(len(worn))
			stations = nil
		}
	}
	put := func(rows [][]words.Device) {
		for _, row := range rows {
			wide := (cardWords - gap*float32(len(row)-1)) / float32(len(row))
			if b.slim {
				wide = (cardWords - gap) / 2
			}
			for i, d := range row {
				at := ui.Rect{X: n.r.X + cardLeft + float32(i)*(wide+gap), Y: n.y, W: wide, H: high}
				b.line(at, d, n.add(Target{Text: d.Name, id: deviceID + d.ID, here: func() {
					c.of, c.sheet = d.ID, deviceSheet
				}}, at))
			}
			n.y += high
		}
	}
	put(worn)
	n.y += apart
	put(stations)
	n.foot = n.y - n.r.Y
	if t := n.text(l.of(c.page.Devices, c.page.Synced), cardWords, n.k.Soft, s.FontSize(15.5), s.FixedLineHeight(23)); n.y+4+t.Height <= n.low {
		n.p.Text(t, n.r.X+cardLeft, n.y+4, n.k.Soft)
		n.foot = n.y + 4 + t.Height - n.r.Y
	}
}

// device is the page of one. For a tracker the app finds out where it is worn, or the user says it.
func (n *pen) device() {
	c, l := n.Card, deviceWords[n.lang]
	known := c.device(n.a.of)
	if known == nil {
		return // it is gone, and so is its page
	}
	d := *known
	n.title(d.Name)
	b := n.board(18)
	left := n.r.X + cardLeft
	if d.Kind != "tracker" {
		n.y = b.facts(left, n.y+8, cardWords, 40, d)
		if d.Help != "" {
			t := n.text(whole(n.lang, d.Help), cardWords, n.k.Soft, s.FontSize(15.5), s.FixedLineHeight(23), s.Balance(true))
			n.p.Text(t, left, n.y+8, n.k.Soft)
			n.y += 8 + t.Height
		}
		n.foot = n.y - n.r.Y
		return
	}
	n.y = b.facts(left, n.y+12, cardWords, 32, d)
	const high, gap = 43, 0
	put := func(row ...string) {
		wide := (cardWords - gap*float32(len(row)-1)) / float32(len(row))
		for i, part := range row {
			at := ui.Rect{X: left + float32(i)*(wide+gap), Y: n.y, W: wide, H: high}
			on := n.add(Target{Text: words.Part(n.lang, part), id: "part " + part, Act: func(a Actions) (*About, error) { return nil, a.SetPart(d.ID, part) }}, at)
			if part == align.PartAuto {
				b.choice(at, l.auto, l.automatic(d, c.page.Devices, c.page.Synced), !d.Chosen, on)
				continue
			}
			b.choice(at, words.Part(n.lang, part), pick(d.Part != part && has(c.page.Devices, part), l.swap, ""), d.Chosen && d.Part == part, on)
		}
		n.y += high + gap
	}
	put(align.PartAuto)
	for _, pair := range pairs {
		put(pair[0], pair[1])
	}
	n.foot = n.y - gap - n.r.Y
}
