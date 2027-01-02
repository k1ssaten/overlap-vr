package look

import (
	"math"
	"math/rand/v2"
	"slices"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// meant is what a pointer on the page should mean, if the picture of the room is where the last drawing has put it. It is
// written in another way than Room.find: a thing under the pointer, the frontmost one, goes before all that is only near.
func (m *Room) meant(at ui.Point) (id string) {
	least := math.Inf(1)
	for _, q := range m.points {
		far := math.Hypot(float64(at.X)-m.cam.x-q.at.x, float64(at.Y)-m.cam.y-q.at.y)
		switch {
		case far <= q.r:
			id, least = q.id, 0
		case far-q.r <= m.Grab && far-q.r < least:
			id, least = q.id, far-q.r
		}
	}
	return
}

// spots are places on the page where a pointer means a device, one for each that can be seen.
func (m *Room) spots(all []words.Device) map[string]ui.Point {
	out := map[string]ui.Point{}
	for _, q := range m.points {
		for _, d := range [][2]float64{{0, 0}, {-.8, 0}, {.8, 0}, {0, .8}, {0, -.8}} {
			at := ui.Point{X: float32(m.cam.x + q.at.x + d[0]*q.r), Y: float32(m.cam.y + q.at.y + d[1]*q.r)}
			if deviceOf(all, q.id) != nil && m.meant(at) == q.id {
				out[q.id] = at
			}
		}
	}
	return out
}

func TestFind(t *testing.T) {
	m := NewRoom()
	m.points = []pointAt{
		{"", spot{x: 100, y: 40}, 12}, {"station", spot{x: 100, y: 100}, 10}, {"left", spot{x: 130, y: 100}, 6}, {"right", spot{x: 134, y: 104}, 6}, {"far", spot{x: 300, y: 100}, 6},
	}
	for _, x := range []struct {
		x, y     float64
		was, now string
		why      string
	}{
		{300, 100, "", "far", "on it"},
		{300, 115, "", "far", "a pointer beside it still means it"},
		{300, 117, "", "", "and not from farther away"},
		{300, 119, "far", "far", "a hand that trembles stays on it"},
		{300, 121, "far", "", "until it leaves"},
		{112, 100, "", "station", "nearer to this one"},
		{120, 100, "", "left", "nearer to that one, also inside the reach of the first"},
		{116, 100, "station", "station", "in the middle it keeps what it has"},
		{116, 100, "left", "left", "in the middle it keeps what it has"},
		{125, 100, "station", "left", "a thing under the pointer goes before the one it had"},
		{131, 101, "", "right", "of two that lie on each other the one in front"},
		{100, 40, "", "", "the headset has no page"},
		{100, 55, "", "", "nor what is beside it"},
		{200, 300, "far", "", "nothing here"},
	} {
		if got := m.find(spot{x: x.x, y: x.y}, x.was); got != x.now {
			t.Errorf("%.0f, %.0f after %q: %q, not %q: %s", x.x, x.y, x.was, got, x.now, x.why)
		}
	}
}

// laser is a card that somebody points at.
type laser struct {
	*Card
	now time.Time
	did int // what the presses asked for
}

func aimed(l words.Lang, f stories.Frame, calm bool) *laser {
	c := &laser{Card: NewCard(l), now: time.Unix(1_000_000, 0)}
	c.Calm, c.room.Calm = calm, calm
	c.Show(f.Status)
	c.settle()
	return c
}

func (c *laser) settle() { c.now = c.rest(c.now) }

// next is one more picture.
func (c *laser) next() Change {
	c.now = c.now.Add(16 * time.Millisecond)
	change := c.Step(c.now)
	if change != Same {
		ui.RenderDraw(CardWidth, CardHeight, .2, c.Draw)
	}
	return change
}

func (c *laser) point(kind string, at ui.Point) {
	if v, ok := c.Point(kind, float64(at.X), float64(at.Y)); ok {
		c.did++
		c.Done(v.Act(newApp()))
	}
}

func (c *laser) click(at ui.Point) {
	c.point("move", at)
	c.point("down", at)
	c.point("up", at)
}

func by(p ui.Point, x, y float32) ui.Point { return ui.Point{X: p.X + x, Y: p.Y + y} }

// TestLaserOpensDevices: on the first page of the card the laser puts a ring around the device it points at, and a press opens
// its page. The way back leads to the first page, and from a page that the list has opened to the list.
func TestLaserOpensDevices(t *testing.T) {
	for i, x := range wardrobe {
		for _, l := range []words.Lang{words.Chinese, words.Japanese} {
			var bad problems
			f := wearing(t, x.trackers, x.stations, x.named)
			c := aimed(l, f, i != 2)
			all := c.room.spots(c.page.Devices)
			bad.add(len(all) >= min(4, x.trackers+x.stations), "only %d devices can be seen", len(all))
			for id, at := range all {
				c.point("move", at)
				bad.add(c.room.marked == id && c.sheet == noSheet, "%s: the ring is around %q", id, c.room.marked)
				bad.add(c.next() == OnlyRoom, "%s: the ring needs more than the room", id)
				c.settle()
				c.point("down", at)
				bad.add(c.sheet == noSheet, "%s: it opens before the end of the press", id)
				did := c.did
				c.point("up", at)
				bad.add(c.sheet == deviceSheet && c.of == id && c.room.marked == id, "%s: page %d of %q", id, c.sheet, c.of)
				bad.add(c.did == did+1 && !c.busy, "%s: the stations are not read", id)
				c.settle()
				// Another device goes there at once, and the way back stays.
				for other, at := range c.room.spots(c.page.Devices) {
					c.click(at)
					bad.add(c.sheet == deviceSheet && c.of == other, "from %s to %s: page %d of %q", id, other, c.sheet, c.of)
					break
				}
				c.settle()
				c.press("back")
				bad.add(c.sheet == noSheet && c.of == "" && !c.home, "%s: back leads to page %d", id, c.sheet)
				c.point("leave", at)
				bad.add(c.room.marked == "", "a ring without a laser")
				c.settle()
			}
			// From the list.
			c.press("devices")
			c.settle()
			for id, at := range c.room.spots(c.page.Devices) {
				if deviceOf(c.page.Devices, id).Kind == "station" {
					bad.add(false, "%s is not in the picture of the person", id)
				}
				c.click(at)
				bad.add(c.sheet == deviceSheet && c.of == id, "list: page %d of %q", c.sheet, c.of)
				c.settle()
				c.press("back")
				bad.add(c.sheet == devicesSheet, "list: back leads to page %d", c.sheet)
				c.settle()
			}
			// From the settings. What is beside a device does nothing there, as before.
			c.press("settings")
			c.settle()
			for id, at := range c.room.spots(c.page.Devices) {
				c.click(ui.Point{X: CardRoom.X + 20, Y: CardRoom.Y + CardRoom.H - 10})
				bad.add(c.sheet == settingsSheet, "a press beside all devices leaves the settings")
				c.click(at)
				bad.add(c.sheet == deviceSheet && c.of == id, "settings: page %d of %q", c.sheet, c.of)
				c.settle()
				c.press("back")
				bad.add(c.sheet == noSheet, "settings: back leads to page %d", c.sheet)
				break
			}
			report(t, bad, "%v %+v", l, x)
		}
	}
}

// TestLaserPress: a press counts for the device where it began, and only without a pull.
func TestLaserPress(t *testing.T) {
	f := wearing(t, 3, 2, true)
	const id = "tracker 1"
	begin := func() (*laser, ui.Point) {
		c := aimed(words.English, f, false)
		at := c.room.spots(c.page.Devices)[id]
		c.point("move", at)
		c.point("down", at)
		return c, at
	}
	moved := func(by float64) engine.Status {
		st := f.Status
		st.View.Things = slices.Clone(st.View.Things)
		for i := range st.View.Things {
			if x := &st.View.Things[i]; x.Kind != "station" {
				p := align.Pose{P: x.Headset.P.Add(geo.V3{by, .9, 0}), Q: x.Headset.Q}
				x.Headset, x.SteamVR = &p, &p
			}
		}
		return st
	}
	open := func(c *laser, id string) bool { return c.sheet == deviceSheet && c.of == id }

	c, at := begin()
	c.Show(moved(.6))
	c.settle()
	if c.room.meant(at) == id {
		t.Fatalf("the device has not moved away from %v: %+v", at, c.room.points)
	}
	if c.room.marked != id {
		t.Errorf("the ring leaves the device that is pressed: %q", c.room.marked)
	}
	if c.point("up", at); !open(c, id) {
		t.Error("a device that moves away during the press does not open")
	}

	c, at = begin()
	c.point("move", by(at, 9, 9))
	if c.point("up", by(at, 11, 11)); !open(c, id) {
		t.Error("a hand that trembles opens nothing")
	}

	c, at = begin()
	yaw := c.room.orbit.yaw
	c.point("move", by(at, 30, 0))
	c.point("move", by(at, 60, 0))
	if c.room.marked != "" || math.Abs(c.room.orbit.yaw-yaw+(60-20)*.008) > 1e-6 {
		t.Errorf("a pull does not turn the room, or it jumps: %.3f, ring %q", c.room.orbit.yaw-yaw, c.room.marked)
	}
	if c.point("up", by(at, 60, 0)); c.sheet != noSheet {
		t.Error("a pull opens a page")
	}

	c, at = begin()
	for _, x := range []float32{40, 80, 40, 1} {
		c.point("move", by(at, x, 0))
	}
	if c.point("up", at); c.sheet != noSheet {
		t.Error("a pull that comes back opens a page")
	}

	c, at = begin()
	if c.point("up", by(at, 60, 0)); c.sheet != noSheet {
		t.Error("a press that ends elsewhere opens a page")
	}

	c, at = begin()
	c.point("leave", at)
	if c.point("up", at); c.sheet != noSheet {
		t.Error("a press outlasts a laser that has left")
	}

	// The headset has no page, and what is beside it does not answer for it.
	st := moved(0)
	for i := range st.View.Things {
		if x := &st.View.Things[i]; x.ID == id {
			p := align.Pose{P: st.View.Me.P.Add(geo.V3{0, -.13, 0}), Q: geo.One}
			x.Headset, x.SteamVR = &p, &p
		}
	}
	c = aimed(words.English, stories.Frame{Status: st}, false)
	head := c.room.cam.view()(c.room.head.P)
	at = ui.Point{X: float32(head.x), Y: float32(head.y)}
	if below := c.room.spots(c.page.Devices)[id]; math.Hypot(float64(below.X-at.X), float64(below.Y-at.Y)) > c.room.Grab+6 {
		t.Fatalf("the headset is at %v, and the tracker at %v", at, below)
	}
	if c.click(at); c.sheet != noSheet || c.room.marked != "" {
		t.Errorf("the headset opens the page of %q", c.of)
	}

	// It is switched off while the laser is on it, or while its page is open.
	gone := f.Status
	gone.View.Things = slices.DeleteFunc(slices.Clone(gone.View.Things), func(x align.Thing) bool { return x.ID == id })
	c, at = begin()
	c.Show(gone)
	if c.point("up", at); c.sheet != noSheet || c.did != 0 {
		t.Error("a device that is gone has a page")
	}
	c, at = begin()
	c.point("up", at)
	c.settle()
	if c.Show(gone); c.sheet != noSheet || c.of != "" {
		t.Errorf("the page of a device that is gone leads to page %d", c.sheet)
	}

	// The view moves to the page. A second press of the same hand does not mean what comes under it.
	crowd, others := wearing(t, 9, 4, true), 0
	c = aimed(words.English, crowd, false)
	for id, at := range c.room.spots(c.page.Devices) {
		c = aimed(words.English, crowd, false)
		c.click(at)
		for range 12 {
			c.next()
			if m := c.room.meant(at); m != id && c.device(m) != nil {
				others++
			}
			if c.click(at); !open(c, id) || c.room.marked != id {
				t.Fatalf("the press after that for %s opens %q, the ring is around %q", id, c.of, c.room.marked)
			}
		}
	}
	if others == 0 {
		t.Error("nothing came under the laser")
	}
	// At rest it does, also without a movement of the hand.
	for _, d := range c.page.Devices {
		c.settle()
		if at, seen := c.room.spots(c.page.Devices)[d.ID]; seen {
			if c.click(at); !open(c, d.ID) {
				t.Errorf("at rest: page of %q, not %q", c.of, d.ID)
			}
		}
	}
}

// TestLaserEverywhere: in each state, also while the view moves, a press opens the device that is drawn there, or nothing.
func TestLaserEverywhere(t *testing.T) {
	dice := rand.New(rand.NewPCG(5, 11))
	pages, blank := 0, 0
	try := func(c *laser, what string) {
		var at ui.Point
		if n := len(c.room.points); n > 0 && dice.IntN(4) > 0 {
			q := c.room.points[dice.IntN(n)]
			at = ui.Point{X: float32(c.room.cam.x + q.at.x + dice.NormFloat64()*12), Y: float32(c.room.cam.y + q.at.y + dice.NormFloat64()*12)}
		} else {
			at = ui.Point{X: float32(370 + dice.Float64()*560), Y: float32(20 + dice.Float64()*480)}
		}
		room := c.frame()
		if at.X < room.X || at.Y < room.Y || at.X >= room.X+room.W || at.Y >= room.Y+room.H {
			return
		}
		want := c.room.meant(at)
		if c.device(want) == nil || c.page.Code != "" {
			want = ""
		}
		sheet, of := c.sheet, c.of
		c.point("leave", at)
		c.point("down", at)
		c.point("up", at)
		switch {
		case want == "":
			blank++
			if c.sheet != sheet || c.of != of {
				t.Errorf("%s: a press on nothing opens %q", what, c.of)
			}
		case c.sheet != deviceSheet || c.of != want:
			t.Errorf("%s: %q at %v, and page %d of %q", what, want, at, c.sheet, c.of)
		default:
			pages++
		}
		if c.sheet == deviceSheet && c.device(c.of) == nil {
			t.Errorf("%s: an empty page", what)
		}
	}
	for _, f := range append(frames(t), variants(t)...) {
		try(aimed(words.English, f, true), f.Name)
	}
	for _, x := range wardrobe {
		for range 12 {
			c := aimed(words.English, wearing(t, x.trackers, x.stations, x.named), true)
			c.Calm, c.room.Calm = false, false
			c.press(pick(dice.IntN(2) == 0, "devices", "settings"))
			for range dice.IntN(20) {
				c.next()
			}
			try(c, "on the way")
		}
	}
	if t.Logf("%d pages opened, %d presses on nothing", pages, blank); pages < 200 || blank < 60 {
		t.Error("too few of them")
	}
}

// TestButtonsGoFirst: what can be pressed goes before a device that stands behind it, on the card and in the window.
func TestButtonsGoFirst(t *testing.T) {
	seen := map[string]bool{}
	for _, f := range append(frames(t), variants(t)...) {
		if seen[words.For(words.English, f.Status).Title] {
			continue
		}
		seen[words.For(words.English, f.Status).Title] = true
		for i := range aimed(words.English, f, true).targets {
			c := aimed(words.English, f, true)
			if len(c.page.Devices) == 0 || c.page.Code != "" {
				break
			}
			b := c.targets[i]
			at := ui.Point{X: b.Rect.X + b.Rect.W/2, Y: b.Rect.Y + b.Rect.H/2}
			// The room is everywhere, and all of it is a device.
			c.at.room, c.beside, c.yields, c.grown, c.pace = ui.Rect{W: CardWidth, H: CardHeight}, ui.Rect{}, 0, 0, 0
			c.room.points = []pointAt{{c.page.Devices[0].ID, spot{x: float64(at.X), y: float64(at.Y)}, 300}}
			c.point("move", at)
			if c.over != b.id || c.room.marked != "" {
				t.Errorf("%s: the laser is on %q and not on %q, the ring is around %q", f.Name, c.over, b.id, c.room.marked)
			}
			c.point("down", at)
			if c.point("up", at); c.sheet == deviceSheet {
				t.Errorf("%s: %q opens a device", f.Name, b.id)
			}
		}
	}
	if len(seen) < 20 {
		t.Errorf("only %d pages", len(seen))
	}

	f := frame(t, "ceiling/settled")
	f.Status.Update = updates["ready"]
	p := play(words.English, 980, 660, false)
	defer p.Close()
	p.show(f)
	b, ok := p.Find(p.win.page.Peek().Offer.Button.Text)
	room := p.win.canvas.LayoutBounds()
	if at := b.Center(); !ok || at.Y > room.Y+room.H {
		t.Fatalf("the button for the update is at %v, and the room at %v", b, room)
	}
	p.win.room.points = []pointAt{{p.win.page.Peek().Devices[0].ID, spot{x: 400, y: 300}, 900}}
	p.ClickAt(b.Center())
	if !slices.Contains(p.app.did, words.UpdatePC) || p.win.devices.Peek() {
		t.Errorf("a press on the button gives %v, and opens the devices: %v", p.app.did, p.win.devices.Peek())
	}
}

// TestMouseOpensDevices is the same for the window.
func TestMouseOpensDevices(t *testing.T) {
	for i, x := range wardrobe {
		for _, size := range [][2]float32{{980, 660}, {787, 545}, {480, 700}} {
			moves := i == 2
			if size[0] < 980 && !moves && i < len(wardrobe)-1 {
				continue
			}
			var bad problems
			f := wearing(t, x.trackers, x.stations, x.named)
			p := play(words.English, size[0], size[1], false)
			p.SetPreferences(ui.Preferences{ReduceMotion: !moves, TextScale: 1})
			p.show(f)
			w, l := p.win, deviceWords[words.English]
			rest := func() { p.Advance(pick(moves, 1500*time.Millisecond, 300*time.Millisecond)) }
			empty := func() (ui.Point, bool) {
				r := w.stage.LayoutBounds()
				for y := r.Y + r.H - 4; y > r.Y; y -= 7 {
					for x := r.X + r.W - 4; x > r.X; x -= 7 {
						if w.room.meant(ui.Point{X: x, Y: y}) == "" {
							return ui.Point{X: x, Y: y}, true
						}
					}
				}
				return ui.Point{}, false
			}
			all := w.room.spots(w.page.Peek().Devices)
			bad.add(len(all) >= min(4, x.trackers+x.stations), "only %d devices can be seen", len(all))
			// At a high zoom the page has moved the picture without drawing it again.
			down := pick(w.desk == nil, w.canvas.LayoutBounds().Y-float32(w.room.cam.y), 0)
			for id, at := range all {
				at = by(at, 0, down)
				if r := w.stage.LayoutBounds(); at.Y >= min(size[1], r.Y+r.H) {
					continue // below the edge of the page
				}
				p.MoveTo(at)
				bad.add(w.room.marked == id && w.points.Peek() && !w.devices.Peek(), "%s: the ring is around %q", id, w.room.marked)
				p.PressButton(at, 0, 1)
				bad.add(!w.devices.Peek(), "%s: it opens before the end of the press", id)
				p.ReleaseButton(at, 0)
				d := deviceOf(w.page.Peek().Devices, id)
				bad.add(w.devices.Peek() && w.of.Peek() == id && w.room.marked == id, "%s: page of %q, the ring is around %q", id, w.of.Peek(), w.room.marked)
				rest()
				bad.add(p.HasText(l.state) && p.HasText(d.Name) && !p.HasText(l.group(w.page.Peek().Devices, true)), "%s: it is not its page", id)
				p.Key(0, ui.KeyEscape)
				rest()
				bad.add(!w.devices.Peek() && w.of.Peek() == "" && !w.home, "%s: Escape does not lead to the first page", id)
				p.MoveTo(ui.Point{X: 2, Y: size[1] - 2})
				bad.add(w.room.marked == "" && !w.points.Peek(), "a ring without a pointer")
				rest()
			}
			if size[0] < 660 {
				report(t, bad, "%v %+v", size, x)
				p.Close()
				continue // a side page covers the room there
			}
			// From the list.
			w.showDevices()
			rest()
			for id, at := range w.room.spots(w.page.Peek().Devices) {
				p.ClickAt(at)
				bad.add(w.of.Peek() == id, "list: page of %q, not %q", w.of.Peek(), id)
				rest()
				p.Key(0, ui.KeyEscape)
				rest()
				bad.add(w.devices.Peek() && w.of.Peek() == "", "list: the way back does not lead there")
			}
			w.closeDevices()
			rest()
			// From the settings. A press beside all devices still leads out of them.
			w.open()
			rest()
			for id, at := range w.room.spots(w.page.Peek().Devices) {
				p.ClickAt(at)
				bad.add(w.devices.Peek() && !w.settings.Peek() && w.of.Peek() == id, "settings: page of %q, not %q", w.of.Peek(), id)
				rest()
				p.Key(0, ui.KeyEscape)
				rest()
				bad.add(!w.devices.Peek() && !w.settings.Peek(), "settings: the way back does not lead to the first page")
				break
			}
			w.open()
			rest()
			at, ok := empty()
			p.PressButton(at, 0, 1)
			bad.add(ok && !w.settings.Peek() && !w.devices.Peek(), "a press beside all devices does not lead out of the settings")
			p.ReleaseButton(at, 0)
			report(t, bad, "%v %+v", size, x)
			p.Close()
		}
	}
}

// TestMousePress: a pull turns the room, wherever it begins. A double click on nothing gives the usual view back.
func TestMousePress(t *testing.T) {
	f := wearing(t, 3, 2, true)
	p := play(words.English, 980, 660, false)
	defer p.Close()
	p.show(f)
	w := p.win
	const id = "tracker 1"
	at := w.room.spots(w.page.Peek().Devices)[id]
	free := ui.Point{X: 700, Y: 480}
	if m := w.room.meant(free); m != "" {
		t.Fatalf("%q is there", m)
	}
	for _, from := range []ui.Point{at, free} {
		p.Drag(from, by(from, 60, 0))
		if w.devices.Peek() || w.room.orbit.yaw == 0 {
			t.Errorf("a pull from %v: opened %v, turned %.2f", from, w.devices.Peek(), w.room.orbit.yaw)
		}
		p.ClickCount(free, 1)
		p.ClickCount(free, 2)
		if w.room.Turned() {
			t.Error("a double click does not give the usual view back")
		}
		p.Advance(2 * time.Second)
	}
	p.PressButton(at, 0, 1)
	p.MoveTo(by(at, 3, 3))
	if p.ReleaseButton(by(at, 3, 3), 0); w.of.Peek() != id {
		t.Error("a small movement during the press opens nothing")
	}
	// The second click of a double click means the same device, whatever the view has brought there, and turns nothing back.
	p.Advance(200 * time.Millisecond)
	w.room.orbit.zoom = 1.3
	p.ClickCount(at, 2)
	if w.of.Peek() != id || w.room.orbit.zoom != 1.3 {
		t.Errorf("a double click opens %q, zoom %.1f", w.of.Peek(), w.room.orbit.zoom)
	}
	p.Advance(2 * time.Second)
	// Without motion the view is there at once, and nothing but the count of the clicks tells that they belong together.
	still := play(words.English, 980, 660, false)
	defer still.Close()
	still.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
	still.show(f)
	still.ClickCount(at, 1)
	still.win.room.orbit.zoom = 1.3
	still.ClickCount(at, 2)
	if s := still.win; s.of.Peek() != id || s.room.orbit.zoom != 1.3 {
		t.Errorf("without motion a double click opens %q, zoom %.1f", s.of.Peek(), s.room.orbit.zoom)
	}
	// Somebody walks away from a pointer that does not move.
	p.Key(0, ui.KeyEscape)
	p.Advance(2 * time.Second)
	p.MoveTo(at)
	walks := f
	walks.Status.View.Things = slices.Clone(f.Status.View.Things)
	for i := range walks.Status.View.Things {
		if x := &walks.Status.View.Things[i]; x.Kind == "tracker" {
			p := align.Pose{P: x.Headset.P.Add(geo.V3{.5, .9, 0}), Q: x.Headset.Q}
			x.Headset, x.SteamVR = &p, &p
		}
	}
	if w.room.marked != id {
		t.Errorf("the ring is around %q", w.room.marked)
	}
	if p.show(walks); w.room.marked != "" || w.points.Peek() {
		t.Errorf("the ring stays around %q, which has gone from the pointer", w.room.marked)
	}
	p.show(f)
	p.ClickAt(at)
	// It is switched off while its page is open.
	gone := f
	gone.Status.View.Things = slices.DeleteFunc(slices.Clone(f.Status.View.Things), func(x align.Thing) bool { return x.ID == id })
	if p.show(gone); w.devices.Peek() || w.of.Peek() != "" {
		t.Error("the page of a device that is gone does not lead to the first page")
	}
}

// TestPointerCostsNothing: a pointer that moves asks for another picture only when it comes to another device, and without one
// nothing is drawn that was not there before.
func TestPointerCostsNothing(t *testing.T) {
	f := wearing(t, 12, 4, true)
	c := aimed(words.English, f, false)
	before := ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw)
	pictures, rings := 0, 0
	for y := float32(30); y < 480; y += 9 {
		for x := float32(40); x < 900; x += 3 {
			was := c.room.marked
			c.point("move", ui.Point{X: x, Y: y})
			rings += pick(c.room.marked != was, 1, 0)
			if change := c.next(); change != Same {
				pictures++
				if change != OnlyRoom {
					t.Fatalf("at %.0f, %.0f all of the card is drawn", x, y)
				}
			}
		}
	}
	if rings < 20 || pictures > 14*rings {
		t.Errorf("%d rings took %d pictures", rings, pictures)
	}
	t.Logf("%d rings, %d pictures", rings, pictures)
	c.point("leave", ui.Point{})
	c.settle()
	if after := ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw); !slices.Equal(before.Pix, after.Pix) {
		t.Error("the laser leaves something on the card")
	}

	p := play(words.English, 980, 660, false)
	defer p.Close()
	p.show(f)
	still := p.Image()
	for x := float32(40); x < 940; x += 3 {
		p.MoveTo(ui.Point{X: x, Y: 260})
	}
	p.MoveTo(ui.Point{X: 2, Y: 658})
	p.Advance(2 * time.Second)
	if !slices.Equal(still.Pix, p.Image().Pix) {
		t.Error("the pointer leaves something in the window")
	}
}
