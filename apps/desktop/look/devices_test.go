package look

import (
	"fmt"
	"math"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// wearing is a synced room with so many trackers and stations. named: the user has told where all of them are worn.
func wearing(t testing.TB, trackers, stations int, named bool) stories.Frame {
	f := frame(t, "ceiling/settled")
	me := f.Status.View.Me
	var out []align.Thing
	var mid geo.V3
	for _, x := range f.Status.View.Things {
		if x.Kind == "station" {
			mid = mid.Add(x.Headset.P.Mul(.5))
		}
	}
	for _, x := range f.Status.View.Things {
		switch x.Kind {
		case "left":
			x.Battery, x.CanPowerOff = new(76), true
		case "right":
			x.Battery, x.Charging, x.CanPowerOff = new(64), new(true), true
		case "tracker":
			continue
		}
		out = append(out, x)
	}
	for i := 2; i < stations; i++ {
		x := out[slices.IndexFunc(out, func(t align.Thing) bool { return t.Kind == "station" })]
		d := x.Headset.P.Sub(mid)
		d = geo.Yaw(float64(2*i-3) * 1.5708).Rot(d)
		at := align.Pose{P: mid.Add(d), Q: x.Headset.Q}
		x.ID, x.Channel, x.Headset, x.SteamVR, x.Number = fmt.Sprint("station ", i), x.Channel+2*i, &at, &at, 0
		if named && i == 3 {
			// SteamVR has it in another place than the headset.
			x.Headset, x.Seen, x.Misplaced = nil, false, true
		}
		out = append(out, x)
	}
	places := []struct {
		part string
		at   geo.V3
	}{
		{"waist", geo.V3{0, 1, .08}}, {"leftFoot", geo.V3{-.13, .1, .02}}, {"rightFoot", geo.V3{.14, .1, 0}}, {"chest", geo.V3{.02, 1.32, .06}},
		{"leftKnee", geo.V3{-.14, .5, -.05}}, {"rightKnee", geo.V3{.15, .5, -.06}}, {"leftElbow", geo.V3{-.3, 1.12, .05}}, {"rightElbow", geo.V3{.31, 1.1, .05}},
		{"", geo.V3{.45, .8, .3}}, {"", geo.V3{-.45, .8, .3}}, {"", geo.V3{.5, .4, .3}}, {"", geo.V3{-.5, .4, .3}},
	}
	for i := range trackers {
		x := places[i]
		at := align.Pose{P: me.P.Add(geo.Yaw(me.Q.YawOf()).Rot(geo.V3{x.at[0], 0, x.at[2]})), Q: geo.One}
		at.P[1] = x.at[1]
		d := align.Thing{ID: fmt.Sprint("tracker ", i), Kind: "tracker", Valid: i != 0, CanPowerOff: true, Headset: &at, SteamVR: &at, Battery: new([]int{88, 12, 71, 55, 60, 91, 47, 100, 33, 82, 9, 67}[i])}
		if named || i < 2 {
			d.Part = x.part
		}
		d.Chosen = named && d.Part != ""
		out = append(out, d)
	}
	f.Status.View.Things, f.Status.View.Stations, f.Status.View.Found = out, stations, stations
	return f
}

func (c *Card) rest(now time.Time) time.Time {
	for c.Step(now) != Same {
		ui.RenderDraw(CardWidth, CardHeight, .2, c.Draw)
		now = now.Add(16 * time.Millisecond)
	}
	return now
}

func (c *Card) press(id string) {
	ui.RenderDraw(CardWidth, CardHeight, .2, c.Draw)
	if at := slices.IndexFunc(c.targets, func(t Target) bool { return t.id == id }); at >= 0 {
		r := c.targets[at].Rect
		x, y := float64(r.X+r.W/2), float64(r.Y+r.H/2)
		c.Point("move", x, y)
		c.Point("down", x, y)
		c.Point("up", x, y)
		c.Done(nil, nil)
	}
}

// wardrobe is how many trackers and stations people have, from nothing to more than anybody wears.
var wardrobe = []struct {
	trackers, stations int
	named              bool
}{{0, 2, false}, {1, 2, false}, {3, 2, false}, {3, 1, true}, {8, 2, true}, {9, 4, false}, {9, 4, true}, {12, 4, false}}

// oneOfEach has the last device of every kind that has a page of its own.
func oneOfEach(all []words.Device) (out []words.Device) {
	kinds := map[string]bool{}
	for _, d := range slices.Backward(all) {
		if kind := d.Kind + pick(d.Part == "", "", "+") + pick(d.Tracked, "", "-"); !kinds[kind] {
			kinds[kind], out = true, append(out, d)
		}
	}
	return out
}

// TestRows: each device has its place, the left hand side stands left, and the stations come last.
func TestRows(t *testing.T) {
	for _, x := range wardrobe {
		f := wearing(t, x.trackers, x.stations, x.named)
		all := words.For(words.Chinese, f.Status).Devices
		if len(all) != 2+x.trackers+max(2, x.stations) {
			t.Fatalf("%+v: %d devices", x, len(all))
		}
		for _, tight := range []bool{false, true} {
			worn, stations := rowsOf(all, tight)
			seen := map[string]bool{}
			for i, row := range slices.Concat(worn, stations) {
				if len(row) == 0 || len(row) > 2 {
					t.Errorf("%+v: a row of %d", x, len(row))
				}
				for k, d := range row {
					if seen[d.ID] {
						t.Errorf("%+v: %s is there twice", x, d.Name)
					}
					seen[d.ID] = true
					if (d.Kind == "station") != (i >= len(worn)) {
						t.Errorf("%+v: %s among the others", x, d.Name)
					}
					left, right := d.Kind == "left" || strings.HasPrefix(d.Part, "left"), d.Kind == "right" || strings.HasPrefix(d.Part, "right")
					if len(row) == 2 && (left && k == 1 || right && k == 0) {
						t.Errorf("%+v: %s is on the wrong side", x, d.Name)
					}
				}
			}
			if len(seen) != len(all) {
				t.Errorf("%+v: %d of %d devices", x, len(seen), len(all))
			}
		}
	}
}

// TestCardDevices walks through the panel of the card with the laser.
func TestCardDevices(t *testing.T) {
	for _, l := range tongues {
		for _, x := range wardrobe {
			f := wearing(t, x.trackers, x.stations, x.named)
			c, a := NewCard(l), newApp()
			c.room.Calm, c.Calm = true, true
			c.Show(f.Status)
			now := c.rest(time.Unix(1_000_000, 0))
			var bad problems
			sound := func(where string) {
				now = c.rest(now)
				ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw)
				for i, a := range c.targets {
					r := boxOf(a.Rect)
					bad.add(a.inPlace(), "%s: %q is outside its column: %v", where, a.Text, r)
					bad.add(r.bottom == cornerY+28 || r.bottom <= cardLow+.5, "%s: %q is on the way back", where, a.Text)
					for _, b := range c.targets[i+1:] {
						bad.add(!r.hits(boxOf(b.Rect), -.5), "%s: %q is on %q", where, a.Text, b.Text)
					}
				}
				bad.add(c.sheet == noSheet || c.foot <= cardLow+.5, "%s: the words end at %.0f", where, c.foot)
			}
			// do presses a target and lets the app do what it says.
			do := func(id string) {
				ui.RenderDraw(CardWidth, CardHeight, .2, c.Draw)
				at := slices.IndexFunc(c.targets, func(t Target) bool { return t.id == id })
				if at < 0 {
					bad.add(false, "nothing to press: %s", id)
					return
				}
				r := c.targets[at].Rect
				px, py := float64(r.X+r.W/2), float64(r.Y+r.H/2)
				c.Point("move", px, py)
				c.Point("down", px, py)
				if t, ok := c.Point("up", px, py); ok {
					c.Done(t.Act(a))
				}
				c.Point("leave", 0, 0)
			}
			sound("first page")
			do("devices")
			sound("panel")
			bad.add(c.room.body, "the room does not come close")
			for _, d := range c.page.Devices {
				there := slices.ContainsFunc(c.targets, func(t Target) bool { return t.id == deviceID+d.ID })
				bad.add(there || d.Kind == "station" && x.trackers > 9, "%s is not in the panel", d.Name)
			}
			for _, d := range oneOfEach(c.page.Devices) {
				if d.Kind == "station" && x.trackers > 9 {
					continue
				}
				do(deviceID + d.ID)
				sound(d.Name)
				bad.add(c.sheet == deviceSheet && c.of == d.ID && c.room.marked == d.ID, "%s: no page, or no ring", d.Name)
				bad.add(c.room.body == (d.Kind != "station"), "%s: the wrong view", d.Name)
				if d.Kind == "tracker" {
					a.parts = nil
					do("part " + align.PartChest)
					do("part " + align.PartAuto)
					bad.add(slices.Equal(a.parts, [][2]string{{d.ID, align.PartChest}, {d.ID, align.PartAuto}}), "%s: %v", d.Name, a.parts)
				}
				do("back")
			}
			a.offs = nil
			do("off")
			sound("before the second press")
			bad.add(len(a.offs) == 0, "one press switches them off")
			do("off")
			bad.add(len(a.offs) == 2+x.trackers, "switched off: %v", a.offs)
			do("off")
			for range 60 {
				now = now.Add(100 * time.Millisecond)
				c.Step(now)
			}
			a.offs = nil
			do("off")
			bad.add(len(a.offs) == 0, "a press of long ago counts")
			do("back")
			bad.add(c.sheet == noSheet && !c.room.body && c.room.marked == "", "the room stays close")

			// What is looked up can go, and all of SteamVR can.
			do("devices")
			do(deviceID + c.page.Devices[slices.IndexFunc(c.page.Devices, func(d words.Device) bool { return d.Kind == "left" })].ID)
			g := f
			g.Status.View.Things = slices.DeleteFunc(slices.Clone(f.Status.View.Things), func(t align.Thing) bool { return t.ID == c.of })
			c.Show(g.Status)
			sound("after it has gone")
			bad.add(c.sheet == devicesSheet, "the page of a device that has gone")
			g.Status.View.Things = nil
			c.Show(g.Status)
			sound("after all have gone")
			bad.add(c.sheet == noSheet, "a panel without devices")
			report(t, bad, "%v %+v", l, x)
		}
	}
}

// TestWindowDevices does the same with the pointer.
func TestWindowDevices(t *testing.T) {
	for _, l := range tongues {
		for _, size := range [][2]float32{{820, 580}, {980, 660}} {
			for _, x := range wardrobe {
				f := wearing(t, x.trackers, x.stations, x.named)
				p := play(l, size[0], size[1], false)
				p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
				var bad problems
				text := deviceWords[l]
				sound := func(where string) {
					p.Advance(200 * time.Millisecond)
					all := p.leaves()
					for i, a := range all {
						b := boxOf(a.UnclippedBounds)
						bad.add(b.left >= -.5 && b.right <= float64(size[0])+.5, "%s: %q is outside", where, a.Name)
						for _, o := range all[i+1:] {
							// What has scrolled away is on nothing.
							c, d := boxOf(a.Bounds), boxOf(o.Bounds)
							bad.add(p.overRoom(a, o) || c.bottom <= c.top || d.bottom <= d.top || !c.hits(d, -.5), "%s: %q is on %q", where, o.Name, a.Name)
						}
					}
				}
				p.show(f)
				bad.add(p.Click(text.title) == nil, "no way to the devices")
				sound("panel")
				bad.add(p.win.room.body, "the room does not come close")
				for _, d := range oneOfEach(p.win.page.Peek().Devices) {
					// The window can be too low for all of them. Then the panel scrolls.
					if p.Click(text.tell(d)); p.win.of.Peek() != d.ID {
						p.win.of.Set(d.ID)
						p.win.aim()
						p.win.moved()
					}
					sound(d.Name)
					bad.add(p.win.of.Peek() == d.ID && p.win.room.marked == d.ID && p.win.room.body == (d.Kind != "station"), "%s: no page, or the wrong view", d.Name)
					bad.add(p.HasText(d.Name), "%s: no title", d.Name)
					if d.Kind == "tracker" {
						p.app.parts = nil
						bad.add(p.Click(words.Part(l, align.PartChest)) == nil, "%s: no parts", d.Name)
						p.Advance(time.Second / 10)
						bad.add(slices.Equal(p.app.parts, [][2]string{{d.ID, align.PartChest}}), "%s: %v", d.Name, p.app.parts)
					}
					p.Key(0, ui.KeyEscape)
					p.Advance(time.Second / 10)
					bad.add(p.win.of.Peek() == "" && p.win.devices.Peek(), "%s: no way back", d.Name)
				}
				if x.trackers <= 3 {
					p.app.offs = nil
					bad.add(p.Click(text.allOff) == nil, "no way to switch them off")
					p.Advance(time.Second / 10)
					sound("before the second press")
					bad.add(len(p.app.offs) == 0 && p.HasText(text.on), "one press is enough, or nothing is said")
					bad.add(p.Click(text.surely(worn(p.win.page.Peek().Devices))) == nil, "no second press")
					p.Advance(time.Second / 10)
					bad.add(len(p.app.offs) == 2+x.trackers, "switched off: %v", p.app.offs)
				}
				p.Key(0, ui.KeyEscape)
				p.Advance(time.Second / 10)
				bad.add(!p.win.devices.Peek() && !p.win.room.body && p.win.room.marked == "", "the panel does not close")
				p.Click(text.title)
				g := f
				g.Status.View.Things = nil
				p.show(g)
				bad.add(!p.win.devices.Peek(), "a panel without devices")
				report(t, bad, "%v %v %+v", l, size, x)
				p.Close()
			}
		}
	}
}

// TestPartsBeforeTheSync: steps help only when there is a sync, and nothing promises more.
func TestPartsBeforeTheSync(t *testing.T) {
	l := deviceWords[words.English]
	some := []words.Device{{Kind: "tracker", Part: align.PartWaist}, {Kind: "tracker"}}
	all := []words.Device{{Kind: "tracker", Part: align.PartWaist}, {Kind: "tracker", Part: align.PartLeftFoot}, {Kind: "tracker", Part: align.PartRightFoot}, {Kind: "tracker"}}
	for _, x := range []struct {
		devices    []words.Device
		synced     bool
		hint, auto string
	}{{some, true, l.unknown, l.walk}, {some, false, l.later, l.synced}, {all, true, l.choose, l.only}, {all, false, l.choose, l.only}, {all[:3], true, "", l.only}} {
		if hint, auto := l.of(x.devices, x.synced), l.automatic(words.Device{}, x.devices, x.synced); hint != x.hint || auto != x.auto {
			t.Errorf("%+v: %q, %q", x, hint, auto)
		}
	}
}

// TestDeviceState: a device that is switched off has not just lost its tracking, and one that works says no more.
func TestDeviceState(t *testing.T) {
	l := deviceWords[words.English]
	for _, x := range []struct {
		valid     bool
		connected *bool
		says      string
	}{{true, nil, l.tracked}, {true, new(true), l.tracked}, {false, nil, l.lost}, {false, new(true), l.lost}, {false, new(false), l.gone}} {
		st := frame(t, "ceiling/settled").Status
		st.View.Things = []align.Thing{{ID: "a", Kind: "right", Valid: x.valid, Connected: x.connected, SteamVR: &align.Pose{}}}
		if d := words.For(words.English, st).Devices; len(d) != 1 || l.now(d[0]) != x.says {
			t.Errorf("%+v: %+v", x, d)
		}
	}
}

// TestLowBattery: the picture tells a battery that needs the charger, and no other.
func TestLowBattery(t *testing.T) {
	for charge, weak := range map[int]bool{0: true, 12: true, lowBattery: true, lowBattery + 1: false, 100: false} {
		i := &item{Thing: align.Thing{Battery: &charge}}
		if i.weak() != weak {
			t.Errorf("%d %%: %t", charge, i.weak())
		}
		if i.Charging = new(true); i.weak() {
			t.Errorf("%d %% is being charged", charge)
		}
	}
	if (&item{}).weak() || (*item)(nil).weak() {
		t.Error("nothing is known, and it is said to be low")
	}
}

// TestNamesStayOnTheirSide: beside the picture of the person, the name of what is at the left stands at the left. A long name
// that finds no room does not send all the others across.
func TestNamesStayOnTheirSide(t *testing.T) {
	for _, l := range tongues {
		var bad problems
		sound := func(where string, all map[string]*caption) {
			bad.add(len(all) > 2, "%s: only %d names", where, len(all))
			for _, c := range all {
				if off := c.at.x - all["head"].at.x; math.Abs(off) > 18 {
					bad.add((c.nowX+c.w/2-all["head"].at.x)*off > 0, "%s: %q is at the other side", where, c.texts[0])
				}
			}
		}
		windows := []*player{play(l, 820, 580, false), play(l, 900, 640, false), play(l, 968, 643, false)}
		for _, trackers := range []int{0, 1, 3, 6, 9} {
			for _, charged := range []bool{true, false} {
				f := wearing(t, trackers, 2, true)
				for i := range f.Status.View.Things {
					if !charged {
						f.Status.View.Things[i].Battery = nil
					}
				}
				what := fmt.Sprintf("%d trackers, charge %v", trackers, charged)
				for _, p := range windows {
					p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
					p.show(f)
					p.win.showDevices()
					p.Advance(time.Second)
					sound(fmt.Sprintf("window %v, %s", p.win.at.Peek().size, what), p.win.room.captions)
					p.win.closeDevices()
				}
				c := NewCard(l)
				c.Show(f.Status)
				now := c.rest(time.Unix(1_000_000, 0))
				c.press("devices")
				c.rest(now)
				ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw)
				sound("card, "+what, c.room.captions)
			}
		}
		for _, p := range windows {
			p.Close()
		}
		report(t, bad, "%v", l)
	}
}

// DEVICE_PICTURES is a folder for pictures of the panel. DEVICES has how many trackers and stations, the languages, and if
// all parts are named: "3 2;zh;".
func TestDevicePictures(t *testing.T) {
	folder := os.Getenv("DEVICE_PICTURES")
	if folder == "" {
		t.Skip("set DEVICE_PICTURES and DEVICES to draw pictures")
	}
	of := strings.Split(os.Getenv("DEVICES"), ";")
	var trackers, stations int
	fmt.Sscan(of[0], &trackers, &stations)
	f := wearing(t, trackers, stations, of[2] != "")
	name := fmt.Sprintf("%d-%d%s", trackers, stations, of[2])
	for _, l := range strings.Fields(of[1]) {
		c, now := NewCard(words.Of(l)), time.Unix(1_000_000, 0)
		c.Show(f.Status)
		now = c.rest(now)
		shot := func(what string) {
			now = c.rest(now)
			save(t, filepath.Join(folder, "card-"+name+"-"+what+"."+l+".png"), ui.RenderDraw(CardWidth, CardHeight, 2, c.Draw))
		}
		shot("0")
		c.press("devices")
		c.Point("leave", 0, 0)
		shot("1")
		c.press(deviceID + "tracker 1")
		c.Point("leave", 0, 0)
		shot("2")
		c.press("back")
		c.press(deviceID + f.Status.View.Things[slices.IndexFunc(f.Status.View.Things, func(t align.Thing) bool { return t.Kind == "right" })].ID)
		c.press("off")
		c.Point("leave", 0, 0)
		shot("3")
		c.press("back")
		c.press(deviceID + f.Status.View.Things[slices.IndexFunc(f.Status.View.Things, func(t align.Thing) bool { return t.Kind == "station" })].ID)
		c.Point("leave", 0, 0)
		shot("4")
		for _, isDark := range []bool{false, true} {
			p := play(words.Of(l), 980, 660, isDark)
			p.SetScale(2)
			p.show(f)
			shot := func(what string) {
				p.Advance(2 * time.Second)
				save(t, filepath.Join(folder, "window-"+name+"-"+what+pick(isDark, "-dark", "")+"."+l+".png"), p.picture(2))
			}
			shot("0")
			p.Click(deviceWords[words.Of(l)].title)
			shot("1")
			for i, id := range []string{"tracker 1", "right"} {
				for _, d := range p.win.page.Peek().Devices {
					if d.ID == id || d.Kind == id {
						p.win.of.Set(d.ID)
					}
				}
				p.win.aim()
				p.win.moved()
				p.win.armed.Set(pick(i == 1, offOf(p.win.page.Peek().Devices, p.win.of.Peek(), false), nil))
				shot(fmt.Sprint(i + 2))
			}
			p.Close()
		}
	}
}
