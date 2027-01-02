package look

import (
	"fmt"
	"math"
	"slices"
	"strings"
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// The panel of the devices: what is tracked, how much charge is left, and where each tracker is worn. The window and the
// card draw it with the same hand.

// lowBattery is the charge that the picture of the room tells too, %.
const lowBattery = 20

// fullCharge is the widest number of a battery.
const fullCharge = "100%"

// The sign of a battery stands behind its number, so that the signs and the numbers of all rows have one edge each.
const (
	batteryCap = 2.75 // behind its body, px
	batteryGap = 7    // before it
)

// pairs are the parts of the body from the head down. What belongs to the left hand side stands left, as the user has it.
var pairs = [][2]string{{align.PartLeftElbow, align.PartRightElbow}, {align.PartChest, align.PartWaist}, {align.PartLeftKnee, align.PartRightKnee}, {align.PartLeftFoot, align.PartRightFoot}}

// found are the parts that the app finds out by itself.
var found = []string{align.PartWaist, align.PartLeftFoot, align.PartRightFoot}

// rowsOf puts the devices into rows of one or two, from the head down. The stations come last. tight: nothing has a row for
// itself that can share one.
func rowsOf(all []words.Device, tight bool) (worn, stations [][]words.Device) {
	at := map[string]*words.Device{}
	var rest, still []words.Device
	for i, d := range all {
		key := pick(d.Kind == "tracker", d.Part, d.Kind)
		switch {
		case d.Kind == "station":
			still = append(still, d)
		case key != "" && key != "controller" && at[key] == nil:
			at[key] = &all[i]
		default:
			rest = append(rest, d)
		}
	}
	next := func() *words.Device {
		if len(rest) == 0 {
			return nil
		}
		d := rest[0]
		rest = rest[1:]
		return &d
	}
	for _, pair := range append([][2]string{{"left", "right"}}, pairs...) {
		a, b := at[pair[0]], at[pair[1]]
		if a == nil && b == nil {
			continue
		}
		// The missing side is most likely one that is not known yet. The middle of the body has no sides.
		if tight || pair[0] != align.PartChest {
			if a == nil {
				a = next()
			} else if b == nil {
				b = next()
			}
		}
		var row []words.Device
		for _, d := range []*words.Device{a, b} {
			if d != nil {
				row = append(row, *d)
			}
		}
		worn = append(worn, row)
	}
	return slices.AppendSeq(worn, slices.Chunk(rest, 2)), slices.Collect(slices.Chunk(still, 2))
}

// unknown tells what to do about a tracker without a part of the body. Empty: there is none.
func (l deviceText) of(all []words.Device, synced bool) string {
	none := func(d words.Device) bool { return d.Kind == "tracker" && d.Part == "" }
	switch {
	case !slices.ContainsFunc(all, none):
		return ""
	case !learns(all):
		return l.choose
	case !synced:
		return l.later
	}
	return l.unknown
}

// learns: the app can still find out where a tracker is worn.
func learns(all []words.Device) bool {
	return slices.ContainsFunc(found, func(part string) bool { return !has(all, part) })
}

// worn are the controllers and trackers that SteamVR can switch off. Only a hand at the device can take it back.
func worn(all []words.Device) (ids []string) {
	for _, d := range all {
		if d.Kind != "station" && d.TurnsOff {
			ids = append(ids, d.ID)
		}
	}
	return ids
}

// A group press also covers stations still being checked or missed by the last read.
func switches(all []words.Device, on bool) (ids []string) {
	for _, d := range all {
		if d.Kind == "station" && (d.GroupSwitch == "both" || d.GroupSwitch == pick(on, "on", "off")) {
			ids = append(ids, d.ID)
		}
	}
	return ids
}

// Switches is the same for the menu of the tray.
func Switches(all []words.Device, on bool) []string { return switches(all, on) }

// common is the state that all stations have, or nothing. It stands once in their heading then, and not in every line.
func common(all []words.Device) (note string) {
	n := 0
	for _, d := range all {
		if d.Kind != "station" {
			continue
		}
		if n++; n > 1 && d.Note != note {
			return ""
		}
		note = d.Note
	}
	return pick(n > 1, note, "")
}

// offOf are the devices of that kind of now that a button switches off: on the page of the device of, or on the page of all.
// Stations and what somebody wears never go in one.
func offOf(all []words.Device, of string, stations bool) []string {
	if of != "" {
		d := deviceOf(all, of)
		if d == nil {
			return nil
		}
		if stations {
			if d.Switch == "both" || d.Switch == "off" {
				return []string{d.ID}
			}
			return nil
		}
		all = []words.Device{*d}
	}
	if stations {
		return switches(all, false)
	}
	return worn(all)
}

// counts tells if a first press for these devices still counts: the same ones can be switched off now.
func counts(set []string, all []words.Device, of string) bool {
	return sameSet(set, offOf(all, of, false)) || sameSet(set, offOf(all, of, true))
}

// areStations tells what a set has. It never has both.
func areStations(set []string, all []words.Device) bool {
	d := deviceOf(all, set[0])
	return d != nil && d.Kind == "station"
}

// wornOff names the button for all that somebody wears.
func (l deviceText) wornOff(all []words.Device) string {
	return fmt.Sprintf(l.offThese, inside(l.group(all, false)))
}

// inside is how a word begins that is not the first one of its sentence.
func inside(t string) string {
	if t != "" && t[0] >= 'A' && t[0] <= 'Z' {
		return strings.ToLower(t[:1]) + t[1:]
	}
	return t
}

// group is the name of what somebody wears, or of the stations.
func (l deviceText) group(all []words.Device, stations bool) string {
	hands, trackers := false, false
	for _, d := range all {
		trackers = trackers || d.Kind == "tracker"
		hands = hands || d.Kind != "tracker" && d.Kind != "station"
	}
	switch {
	case stations:
		return l.stations
	case !trackers:
		return l.hands
	case !hands:
		return l.trackers
	}
	return l.both
}

// warns is what stands beside the second press: how a device comes back, or what becomes of the tracking.
func (l deviceText) warns(set []string, all []words.Device, closed bool) string {
	switch {
	case !areStations(set, all):
		return l.on
	case closed: // nothing is tracked
		return ""
	}
	for _, d := range all {
		if d.Kind == "station" && d.Tracked && !slices.Contains(set, d.ID) {
			return l.affects
		}
	}
	return l.stops
}

// surely is the second press on a button. It tells how many devices go.
func (l deviceText) surely(set []string) string {
	if len(set) == 1 {
		return l.sure
	}
	return fmt.Sprintf(l.sureWorn, len(set))
}

// againFor stands beside a switch that waits for its second press: what that does, and what becomes of the tracking.
func (l deviceText) againFor(set []string, all []words.Device, closed bool) string {
	warns := inside(l.warns(set, all, closed))
	switch {
	case len(set) > 1 && warns != "":
		return fmt.Sprintf(l.againOf, len(set)) + l.comma + warns
	case len(set) > 1:
		return fmt.Sprintf(l.againOf, len(set))
	case warns != "":
		return fmt.Sprintf(l.againWith, warns)
	}
	return l.again
}

// sameSet tells if two lists have the same devices, in any order.
func sameSet(a, b []string) bool {
	return slices.Equal(slices.Sorted(slices.Values(a)), slices.Sorted(slices.Values(b)))
}

// failureStays is how long nothing but the user takes away that a device stayed on. SteamVR ends in several states.
const failureStays = 20 * time.Second

func deviceOf(all []words.Device, id string) *words.Device {
	for i := range all {
		if all[i].ID == id {
			return &all[i]
		}
	}
	return nil
}

func has(all []words.Device, part string) bool {
	return slices.ContainsFunc(all, func(d words.Device) bool { return d.Part == part })
}

// board draws the panel in one size.
type board struct {
	p     *ui.Painter
	k     *Inks
	font  s.Attr
	l     deviceText
	size  float32 // of a name
	small float32 // of what stands with it
	slim  bool    // many devices: two in a line
}

func (b *board) shape(text string, size float32, st ...s.Attr) *ui.TextLayout {
	return b.p.ShapeText(text, s.Of(append([]s.Attr{b.font, s.FontSize(size)}, st...)...), 0)
}

// text stands at x with its middle at y, and gives its width.
func (b *board) text(text string, x, y, size float32, ink s.Color) float32 {
	l := b.shape(text, size)
	b.p.Text(l, x, y-l.Height/2, ink)
	return l.Width
}

// charge is a number with its battery. It gives the width, also without drawing.
func charge(p *ui.Painter, font s.Attr, x, y, size float32, percent int, charging bool, ink, alarm s.Color, draw bool) float32 {
	if percent < 0 {
		return 0
	}
	w, h := size*1.45, size*.72
	l := p.ShapeText(fmt.Sprintf("%d%%", percent), s.Of(font, s.FontSize(size)), 0)
	if draw {
		if percent <= lowBattery && !charging {
			ink = alarm
		}
		p.Text(l, x, y-l.Height/2, ink)
		battery(p, ui.Rect{X: x + l.Width + batteryGap, Y: y - h/2, W: w, H: h}, percent, charging, ink)
	}
	return l.Width + batteryGap + w + batteryCap
}

// battery has its body in at. While it is being charged its bolt stands inside, so that the sign keeps its width.
func battery(p *ui.Painter, at ui.Rect, percent int, charging bool, ink s.Color) {
	// Whole pixels of the display on all sides, or the charge would hang in its body.
	grid := func(v float32) float32 { return float32(math.Round(float64(v*p.Scale()))) / p.Scale() }
	at, in := ui.Rect{X: grid(at.X), Y: grid(at.Y), W: grid(at.W), H: grid(at.H)}, grid(2.25)
	p.Border(at, ink.Alpha(.75), 1.25, at.H*.3)
	p.Fill(ui.Rect{X: at.X + at.W + 1, Y: at.Y + at.H*.3, W: 1.75, H: at.H * .4}, ink.Alpha(.75), .8)
	p.Fill(ui.Rect{X: at.X + in, Y: at.Y + in, W: (at.W - 2*in) * max(.12, float32(percent)/100), H: at.H - 2*in}, ink.Alpha(pick[float32](charging, .4, 1)), 1)
	if charging {
		size := at.H * 1.3
		(&board{p: p}).bolt(at.X+at.W/2-size*.34, at.Y+at.H/2, size, ink)
	}
}

// bolt is the sign of a battery that is being charged. x is its left edge and y its middle.
func (b *board) bolt(x, y, size float32, ink s.Color) {
	k := size * .82 / 12
	b.p.Transform(ui.Matrix{A: k, D: k, X: x, Y: y - size*.41}, func() { b.p.FillPath(boltShape, ink) })
}

// dot is what the thing has in the picture: hollow, while its tracking is lost.
func (b *board) dot(x, y float32, full bool, ink s.Color) {
	r := b.size * .27
	if full {
		circle(b.p, float64(x), float64(y), float64(r), ink)
		return
	}
	b.p.StrokePath(new(ui.Path).Circle(x, y, r-.75), 1.5, ink)
}

// line is one device: its dot and its name, and at the right edge the charge. A slim one has no sign of a battery.
func (b *board) line(at ui.Rect, d words.Device, t touch) {
	soft := t.of(b.k.Soft, b.k.Ink, b.k.Ink)
	mid, dot := at.Y+at.H/2+t.lift(), b.size*.27
	x, end := at.X+2*dot+b.size*.6, at.X+at.W
	b.dot(at.X+dot, mid, d.Tracked, b.k.Ink)
	if d.Battery >= 0 {
		ink := pick(d.Battery <= lowBattery && !d.Charging, b.k.Alarm, soft)
		l := b.shape(fmt.Sprintf("%d%%", d.Battery), b.small, s.FontFeatures("tnum"))
		if !b.slim {
			w, h := b.small*1.4, b.small*.72
			end -= w + batteryCap
			if d.Tracked {
				battery(b.p, ui.Rect{X: end, Y: mid - h/2, W: w, H: h}, d.Battery, d.Charging, ink)
			}
			end -= batteryGap
		}
		b.p.Text(l, end-l.Width, mid-l.Height/2, ink)
		if end -= l.Width + 8; d.Charging && (b.slim || !d.Tracked) {
			end -= b.small * .6
			b.bolt(end, mid, b.small, soft)
			end -= 6
		}
	}
	name := b.shape(d.Name, b.size, s.FontWeight(s.Medium))
	if room := end - x; name.Width > room {
		name = b.shape(d.Name, b.size*max(.78, room/name.Width), s.FontWeight(s.Medium))
	}
	b.p.Text(name, x, mid-name.Height/2, b.k.Ink)
	more := pick(!d.Tracked || d.Note != "", b.l.now(d), d.Channel)
	if x += name.Width + b.size*.7; more != "" && x+b.shape(more, b.small).Width <= end {
		b.text(more, x, mid, b.small, soft)
	}
}

// now is the state of a device in one word.
func (l deviceText) now(d words.Device) string {
	switch {
	case d.Note != "":
		return d.Note
	case d.Tracked:
		return l.tracked
	case d.Gone:
		return l.gone
	}
	return l.lost
}

// fact is a line of the page of one device.
type fact struct{ name, value string }

func (l deviceText) facts(d words.Device) []fact {
	out := []fact{{l.state, l.now(d)}}
	if d.Battery >= 0 {
		out = append(out, fact{l.battery, pick(d.Charging, l.charging, "")})
	}
	if d.Generation > 0 {
		out = append(out, fact{l.model, strings.TrimSpace(fmt.Sprintf("%d.0  %s", d.Generation, d.Channel))})
	}
	if d.Serial != "" {
		out = append(out, fact{l.serial, d.Serial})
	}
	return out
}

// facts puts them under each other from y on, each with its value at the right edge, and gives the lower edge.
func (b *board) facts(x, y, wide, row float32, d words.Device) float32 {
	for _, f := range b.l.facts(d) {
		mid, end := y+row/2, x+wide
		name := b.text(f.name, x, mid, b.size, b.k.Ink)
		if f.name == b.l.battery {
			w := charge(b.p, b.font, 0, 0, b.small, d.Battery, d.Charging, b.k.Soft, b.k.Alarm, false)
			charge(b.p, b.font, end-w, mid, b.small, d.Battery, d.Charging, b.k.Soft, b.k.Alarm, true)
			end -= w + 12
		}
		value := b.shape(f.value, b.small)
		if room := end - x - name - 16; value.Width > room {
			value = b.shape(f.value, b.small*room/value.Width)
		}
		b.p.Text(value, end-value.Width, mid-value.Height/2, b.k.Soft)
		y += row
	}
	return y
}

// choice is a part of the body, or that the app finds it out. more stands after it. A dot stands under the chosen one.
func (b *board) choice(at ui.Rect, name, more string, on bool, t touch) {
	soft := t.of(b.k.Soft, b.k.Ink, b.k.Ink)
	l, mid := b.shape(name, b.size, s.FontWeight(s.Medium)), at.Y+at.H/2
	b.p.Text(l, at.X, mid+t.lift()-l.Height/2, pick(on, b.k.Ink, soft))
	if on {
		circle(b.p, float64(at.X+l.Width/2), float64(mid+b.size*.95), 3, b.k.Ink)
	}
	if more != "" {
		b.text(more, at.X+l.Width+b.size*.6, mid+t.lift(), b.small, soft)
	}
}

// automatic tells what the app has found out about a tracker, or what it needs for that.
func (l deviceText) automatic(d words.Device, all []words.Device, synced bool) string {
	switch {
	case !d.Chosen && d.Part != "":
		return d.Name
	case !learns(all):
		return l.only
	case !synced:
		return l.synced
	}
	return l.walk
}
