package look

import (
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
)

// The settings of the card are those that somebody needs with the headset on. What would end the sync, as removing the
// driver, what is about the window, and the files stay at the desk.

// backs is the way back from a sheet, at the lower left, and what belongs to it. They have no ground: that is for what a page
// asks for. The ways to the devices and into the settings stand at the lower right of all pages, see ways.
func (n *pen) backs() {
	c := n.Card
	to := pick(n.a.sheet == deviceSheet && !c.home, devicesSheet, noSheet)
	right := n.wayIn(n.r.X+cardLeft, 8, Target{Text: sheetWords[n.lang].done, id: "back", here: func() { c.sheet = to }}, "", false, func(at ui.Rect, ink s.Color) {
		shape(n.p, backShape, ui.Rect{X: at.X - 4.5, Y: at.Y + 3}, 1.75, ink)
	})
	if n.a.sheet != settingsSheet {
		n.power(right)
	}
}

// power switches off all that somebody wears, or the device of the page, and on that of a station it leads both ways. All
// stations at once are for the desk. To switch off needs a second press.
func (n *pen) power(left float32) {
	c, all, of := n.Card, n.a.page.Devices, pick(n.a.sheet == deviceSheet, n.a.of, "")
	l, d := deviceWords[c.lang], deviceOf(all, of)
	station := d != nil && d.Kind == "station"
	sign := func(at ui.Rect, ink s.Color) {
		n.p.Transform(ui.Matrix{A: 1.1, D: 1.1, X: at.X, Y: at.Y}, func() { shape(n.p, powerShape, ui.Rect{}, 1.75, ink) })
	}
	ids := offOf(all, of, station)
	armed := c.armed != nil && sameSet(c.armed, ids)
	if station && (d.Switch == "on" || d.Switch == "both") { // it stays, so that the second press is where the first one was
		left = n.wayIn(left+30, 22, Target{Text: l.start, id: onID, Act: func(a Actions) (*About, error) { return nil, a.SwitchStations(true, of) }}, "", false, sign)
	}
	if len(ids) == 0 {
		return
	}
	t := Target{Text: pick(of == "", l.wornOff(all), l.off), id: offID}
	t.here = func() { c.armed, c.since = ids, time.Time{} }
	more := ""
	if armed {
		t.Text, more = l.surely(ids), l.warns(ids, all, false)
		t.here = func() { c.armed, c.turning = nil, !station }
		t.Act = func(a Actions) (*About, error) {
			if station {
				return nil, a.SwitchStations(false, ids...)
			}
			return nil, a.PowerOff(ids...)
		}
	}
	if c.busy && c.turning {
		// They go one after the other, and each one can take some seconds.
		t.Text = l.turning
	}
	n.wayIn(left+30, 22, t, more, false, sign)
}

// wayIn is one of them, with its name and what stands under that. Lit: it is open. A note means that it waits for a second
// press. icon paints into a box of 22 px, and takes the width box of it. It gives the right edge.
func (n *pen) wayIn(left, box float32, t Target, note string, lit bool, icon func(ui.Rect, s.Color)) float32 {
	const high, icons, gap, more = 56, 22, 11, 8
	text := n.text(t.Text, 0, n.k.Ink, s.FontSize(18))
	// A hand that points is not exact.
	on := n.add(t, ui.Rect{X: left - more, Y: n.r.Y + cornerY - high/2, W: box + gap + text.Width + 2*more, H: high})
	mid, ink := n.r.Y+cornerY+on.lift(), pick(note != "", n.k.Alarm, on.of(pick(lit, n.k.Ink, n.k.Soft), n.k.Ink, pick(lit, n.k.Soft, n.k.Ink)))
	icon(ui.Rect{X: left, Y: mid - icons/2, W: icons, H: icons}, ink)
	if note == "" {
		n.p.Text(text, left+box+gap, mid-text.Height/2, ink)
		return left + box + gap + text.Width
	}
	below := n.text(note, 0, n.k.Soft, s.FontSize(14))
	n.p.Text(text, left+box+gap, mid-3-text.Height/2-below.Height/2, ink)
	n.p.Text(below, left+box+gap, mid+5, n.k.Soft)
	return left + box + gap + max(text.Width, below.Width)
}

// row is one setting. right paints what belongs to it, in a box that ends at the right edge.
func (n *pen) row(t Target, wide float32, right func(at ui.Rect, on touch)) {
	l := n.text(whole(n.lang, t.Text), cardWords-wide-14, n.k.Ink, s.FontSize(19), s.FixedLineHeight(25))
	at := ui.Rect{X: n.r.X + cardLeft, Y: n.y, W: cardWords, H: max(54, l.Height+18)}
	on := n.add(t, at)
	n.p.Text(l, at.X, at.Y+(at.H-l.Height)/2+on.lift(), n.k.Ink)
	right(ui.Rect{X: at.X + at.W - wide, Y: at.Y, W: wide, H: at.H}, on)
	n.y += at.H
}

// turn is a row with a switch. The action captures only the selected value and field.
func (n *pen) turn(id, text string, on func(*store.Settings) *bool) {
	c := n.Card
	now := *on(&n.a.about.Settings)
	t := Target{Text: text, id: id, here: func() {
		a := *c.about
		*on(&a.Settings) = !now
		c.about = &a
	}, Act: func(a Actions) (*About, error) {
		err := a.UpdateSettings(func(v *store.Settings) { *on(v) = !now })
		all := a.About()
		return &all, err
	}}
	n.row(t, 48, func(at ui.Rect, _ touch) {
		flipLook{at: pick[float32](now, 1, 0), known: 1, breath: 1}.draw(n.p, ui.Rect{X: at.X, Y: at.Y + (at.H-28)/2, W: 48, H: 28}, n.k)
	})
}

func (n *pen) settings() {
	l, about := sheetWords[n.lang], n.a.about
	if about == nil {
		n.title(l.settings)
		return
	}
	n.titled(l.settings, about.Version)
	n.y++
	n.turn("with", l.with, func(v *store.Settings) *bool { return &v.WithSteamVR })
	n.turn("together", l.together, func(v *store.Settings) *bool { return &v.Together })
	n.languages(l)
	n.foot = n.y - n.r.Y
}

// languages stand under their name, as wide as the words of the card, so that the laser can hit each of them.
func (n *pen) languages(l sheetText) {
	c := n.Card
	n.write(l.language, 0, cardWords, 20, n.k.Soft, s.FontSize(16), s.FixedLineHeight(23))
	all := tongueOptions(l)
	const high = 60
	wide := float32(int(cardWords) / len(all))
	for i, x := range all {
		at := ui.Rect{X: n.r.X + cardLeft + float32(i)*wide, Y: n.y, W: wide, H: high}
		chosen := n.a.about.Language == x.value
		on := n.add(Target{Text: x.name, id: "language " + x.value, here: func() {
			a := *c.about
			a.Language = x.value
			c.about = &a
		}, Act: func(a Actions) (*About, error) {
			err := a.SetLanguage(x.value)
			all := a.About()
			return &all, err
		}}, at)
		ink := pick(chosen, n.k.Ink, on.of(n.k.Soft, n.k.Ink, n.k.Ink))
		// The first one begins where the words begin.
		width, mid := float32(24), at.Y+high/2+on.lift()
		if x.shape != nil {
			symbol(n.p, x.shape, ui.Rect{X: at.X - 3, Y: mid - 12, W: 24, H: 24}, ink)
			width = 18
		} else {
			t := n.text(x.short, 0, ink, s.FontSize(19))
			n.p.Text(t, at.X, mid-t.Height/2, ink)
			width = t.Width
		}
		if chosen {
			circle(n.p, float64(at.X+width/2), float64(at.Y+high/2+19), 3, n.k.Ink)
		}
	}
	n.y += high
}
