package look

import (
	"errors"
	"slices"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

func leftOf(all []words.Device) words.Device {
	return all[slices.IndexFunc(all, func(d words.Device) bool { return d.Kind == "left" })]
}

func without(st engine.Status, id string) engine.Status {
	st.View.Things = slices.DeleteFunc(slices.Clone(st.View.Things), func(x align.Thing) bool { return x.ID == id })
	return st
}

func with(f stories.Frame, st engine.Status) stories.Frame { f.Status = st; return f }

// The second press on the card switches off what the first one was for, or nothing.
func TestCardConfirmsOneSet(t *testing.T) {
	for _, what := range []string{"same", "gone", "gone before it is drawn", "one more", "other page", "late"} {
		t.Run(what, func(t *testing.T) {
			f, a := wearing(t, 1, 2, true), newApp()
			c := NewCard(words.English)
			c.room.Calm, c.Calm = true, true
			c.Show(f.Status)
			now := c.rest(time.Unix(1_000_000, 0))
			draw := func() { ui.RenderDraw(CardWidth, CardHeight, .2, c.Draw) }
			var at ui.Point
			point := func() {
				x, y := float64(at.X), float64(at.Y)
				c.Point("move", x, y)
				c.Point("down", x, y)
				if v, ok := c.Point("up", x, y); ok {
					c.Done(v.Act(a))
				}
				c.Step(now)
			}
			press := func(id string) {
				draw()
				i := slices.IndexFunc(c.targets, func(t Target) bool { return t.id == id })
				if i < 0 {
					t.Fatalf("no %q", id)
				}
				r := c.targets[i].Rect
				at = ui.Point{X: r.X + r.W/2, Y: r.Y + r.H/2}
				point()
			}
			press("devices")
			left, all := leftOf(c.page.Devices).ID, worn(c.page.Devices)
			if what != "one more" {
				press(deviceID + left)
			}
			press(offID)
			draw()
			if len(a.offs) > 0 {
				t.Fatal("one press is enough")
			}
			switch what {
			case "gone":
				c.Show(without(f.Status, left))
				draw()
			case "gone before it is drawn":
				c.Show(without(f.Status, left))
			case "one more":
				c.Show(wearing(t, 2, 2, true).Status)
				draw()
			case "other page":
				press("back")
				press(offID)
			case "late":
				now = now.Add(6 * time.Second)
				c.Step(now)
				draw()
			}
			if what != "other page" {
				point() // at the same place
			}
			want := []string(nil)
			if what == "same" {
				want = []string{left}
			}
			if !slices.Equal(a.offs, want) {
				t.Fatalf("%v are switched off, not %v", a.offs, want)
			}
			// It still works for those that are there now.
			if what == "one more" {
				press(offID)
				if len(a.offs) != len(all)+1 {
					t.Errorf("%v are switched off", a.offs)
				}
			}
		})
	}
}

// The same in the window.
func TestWindowConfirmsOneSet(t *testing.T) {
	l := deviceWords[words.English]
	for _, what := range []string{"same", "gone", "one more", "other page"} {
		t.Run(what, func(t *testing.T) {
			f, p := wearing(t, 1, 2, true), play(words.English, 980, 660, false)
			defer p.Close()
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			press := func(name string) {
				t.Helper()
				if err := p.Click(name); err != nil {
					t.Fatal(err)
				}
				p.Advance(time.Second / 5)
			}
			p.show(f)
			press(l.title)
			left := leftOf(p.win.page.Peek().Devices)
			if what == "one more" {
				press(l.allOff)
			} else {
				press(l.tell(left))
				press(l.off)
			}
			switch what {
			case "same":
				press(l.sure)
				if !slices.Equal(p.app.offs, []string{left.ID}) {
					t.Errorf("%v are switched off", p.app.offs)
				}
				return
			case "gone":
				p.show(with(f, without(f.Status, left.ID)))
			case "one more":
				p.show(wearing(t, 2, 2, true))
			case "other page":
				p.Key(0, ui.KeyEscape)
			}
			p.Advance(time.Second / 5)
			if p.HasText(l.sure) || p.HasText(l.on) || p.win.armed.Peek() != nil {
				t.Error("the first press still counts")
			}
			press(l.allOff)
			if len(p.app.offs) > 0 {
				t.Errorf("%v are switched off", p.app.offs)
			}
		})
	}
}

// A key that is held down is one press, and it counts as the first one.
func TestHeldKeyConfirmsNothing(t *testing.T) {
	l := deviceWords[words.English]
	for name, key := range map[string]ui.Key{"Enter": ui.KeyEnter, "Space": ui.KeySpace} {
		t.Run(name, func(t *testing.T) {
			p := play(words.English, 980, 660, false)
			defer p.Close()
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			p.show(wearing(t, 1, 2, true))
			p.Click(l.title)
			p.Advance(time.Second / 5)
			if err := p.Focus(l.allOff); err != nil {
				t.Fatal(err)
			}
			p.KeyPress(0, key)
			for range 20 {
				p.KeyRepeat(0, key)
				p.Advance(30 * time.Millisecond)
			}
			// Some keyboards do not tell that it is the same press.
			p.KeyPress(0, key)
			p.KeyRelease(0, key)
			p.Advance(time.Second / 5)
			if len(p.app.offs) > 0 || p.win.armed.Peek() == nil {
				t.Fatalf("one long press: armed for %v, switched off %v", p.win.armed.Peek(), p.app.offs)
			}
			p.KeyPress(0, key)
			p.KeyRelease(0, key)
			p.Advance(time.Second / 5)
			if len(p.app.offs) != 3 {
				t.Errorf("%v are switched off after the second press", p.app.offs)
			}
		})
	}
}

// A device that stayed on is told where the user is then: SteamVR can take the panel away before or after the answer.
func TestFailureOutlastsThePanel(t *testing.T) {
	for _, x := range []struct {
		why         string
		ends, later bool // SteamVR ends, and only after the answer
	}{{"device did not disconnect", false, false}, {"SteamVR session ended", true, false}, {"device did not disconnect", true, true}} {
		for _, l := range tongues {
			w, f := deviceWords[l], wearing(t, 1, 2, true)
			told := words.Failure(l, errors.New(x.why))
			off := f.Status
			off.View.Things, off.View.Say, off.Setup.Running = nil, align.NoSteamVR, false

			p := play(l, 980, 660, false)
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			p.app.fail = errors.New(told)
			p.show(f)
			p.Click(w.title)
			p.Advance(time.Second / 5)
			p.Click(w.allOff)
			var act func()
			p.win.away = func(f func()) { act = f }
			p.Advance(time.Second / 5)
			if err := p.Click(w.surely(worn(p.win.page.Peek().Devices))); err != nil {
				t.Fatal(err)
			}
			p.Advance(10 * time.Second)
			if !p.HasText(w.turning) {
				t.Errorf("%v: it does not tell that it still works", l)
			}
			if x.later {
				act()
				p.Advance(time.Second)
			}
			if x.ends {
				p.show(with(f, off))
			}
			if !x.later {
				act()
				p.Advance(time.Second)
			}
			if x.ends {
				// SteamVR ends in several states, one after the other.
				off.Setup.Restart = true
				p.show(with(f, off))
			}
			p.Advance(time.Second)
			if !p.HasText(told) {
				t.Errorf("%v: nobody tells that %q", l, x.why)
			}
			if x.ends && p.win.devices.Peek() {
				t.Errorf("%v: an empty panel", l)
			}
			p.Close()

			c := NewCard(l)
			c.Show(f.Status)
			c.busy, c.turning = true, true
			if !x.later && x.ends {
				c.Show(off)
			}
			c.Done(nil, errors.New(told))
			if x.later {
				c.Show(off)
			}
			if c.failed != told {
				t.Errorf("%v: the card tells %q", l, c.failed)
			}
		}
	}
}
