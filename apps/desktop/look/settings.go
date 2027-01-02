package look

import (
	"fmt"
	"net/netip"
	"strings"
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// languages have their own names, so that those who cannot read this page find theirs. The first is that of the system.
var languages = [][2]string{{"", ""}, {"zh-Hans", "简体中文"}, {"zh-Hant", "繁體中文"}, {"en", "English"}, {"ja", "日本語"}, {"ko", "한국어"}}

func (w *Window) open() {
	if w.state.Setup.Unknown {
		return
	}
	w.failed.Set("")
	w.wrong.Set(trouble{})
	w.typing.Set(false)
	w.telling.Set(false)
	w.settings.Set(true) // before the other goes, so that their ground stays
	w.closeDevices()
	w.reload()
}

// reload asks for what the settings show.
func (w *Window) reload() {
	if v := w.visit; v.c != nil && w.do != nil && !w.state.Setup.Unknown {
		w.away(func() {
			a := w.do.About()
			v.c.Post(func() { w.about.Set(&a) })
		})
	}
}

// change does something in the settings, one after the other. where is the row that tells if it did not work. The page shows
// the wish at once, and then what came of it.
func (w *Window) change(where string, wish func(*About), do func(About) error) {
	var a About
	if now := w.about.Peek(); now != nil {
		a = *now
	}
	if wish != nil {
		wish(&a)
		w.about.Set(&a)
	}
	v, before, done := w.visit, w.last, make(chan struct{})
	v.last = done
	w.away(func() {
		if before != nil {
			<-before
		}
		err := do(a)
		now := w.do.About()
		close(done)
		v.c.Post(func() {
			v.wrong.Set(trouble{})
			switch {
			case err == nil:
			case where == "off" && !w.devices.Peek():
				w.stayedOn(err.Error())
			default:
				v.wrong.Set(trouble{where, err.Error()})
			}
			w.about.Set(&now)
		})
	})
}

// trouble is what did not work in the settings, and at which row.
type trouble struct{ where, text string }

// row is a line in a list: a name at the left, and at the right what can be done with it.
type row struct {
	id, name string
	why      func() string // what the user has to know, below the name
	press    func()        // does what the control at the right does, if the user presses the words
	what     func()
}

func (w *Window) row(r row) {
	// Above and below the words of a row.
	air := func() float32 { return (w.at.Get().row - 20) / 2 }
	pressed := func(e ui.Element) ui.Element {
		if r.press != nil {
			e.OnClick(r.press).TabStop(false).Style(s.Cursor(s.CursorPointer))
		}
		return e
	}
	ui.Column().Children(func() {
		ui.Row().Style(s.MinHeight(w.line), s.Gap(16)).Children(func() {
			pressed(ui.Row().Style(s.Grow(1), s.MinWidth(0), s.MinHeight(w.line))).Children(func() {
				ui.Text(r.name).Style(s.FontSize(14), s.FixedLineHeight(20))
			})
			ui.Row().Style(s.NoShrink(true)).Children(r.what)
		})
		if r.why != nil {
			// It has the whole width, so that it takes one line in most cases.
			pressed(ui.Text(func() string { return whole(w.lang.Peek(), r.why()) })).Hidden(func() bool { return r.why() == "" }).
				Style(little, muted, s.Balance(true), s.Margin(func() s.Edges { return s.Pad(4-air(), 0, air()-2, 0) }))
		}
		w.trouble(r.id)
	})
}

// line is the height of a row.
func (w *Window) line() s.Length { return s.Px(w.at.Get().row) }

func (w *Window) trouble(id string) {
	ui.Show(func() bool { return w.wrong.Get().where == id }, func() {
		w.reveal(ui.Text(func() string { return whole(w.lang.Peek(), w.wrong.Get().text) }).Role(ui.RoleAlert).Style(little, s.TextColor(s.Palette.Danger), s.Margin(0, 0, 6, 0)))
	})
}

// act is a button at the end of a row. Its words end where the switches end. It says its name with that of the row to a
// screen reader.
func act(name string, text func() string, do func()) ui.Element {
	return bare(func() { ui.Text(text) }).Label(func() string { return name + " " + text() }).Style(s.Margin(0, -12, 0, 0)).OnClick(do)
}

// twice is such a button for what the app cannot take back. The first press asks, and only a second one does it.
func (w *Window) twice(id, name, text, sureText string, do func()) {
	sure := func() bool { return w.sure.Get() == id }
	leave := func() {
		if w.sure.Peek() == id {
			w.sure.Set("")
		}
	}
	e := act(name, func() string { return pick(sure(), sureText, text) }, func() {
		if w.sure.Peek() != id {
			w.wrong.Set(trouble{})
			w.sure.Set(id)
			return
		}
		leave()
		do()
	})
	once(e.Style(s.When(sure, alarmed)), leave)
	ui.OnCleanup(leave)
}

// once takes a key that is held down as one press, and tells when the pointer or the focus goes away. over follows the
// pointer.
func once(e ui.Element, leave func(), over ...func(in bool)) {
	held := false
	e.OnKey(func(k ui.KeyEvent) bool {
		if k.Key != ui.KeyEnter && k.Key != ui.KeySpace {
			return false
		}
		again := held || k.Repeat
		held = true
		return again
	})
	e.OnKeyUp(func(ui.KeyEvent) bool { held = false; return false })
	e.OnFocusLeave(func() { held = false; leave() })
	e.OnHover(func(in bool) {
		if !in {
			leave()
		}
		for _, f := range over {
			f(in)
		}
	})
}

// signed is a button of a sign and a word that stands alone. Its sign begins where the words of the page begin.
func signed(name func() string, sign func(p *ui.Painter, r ui.Rect, k *Inks), do func()) ui.Element {
	return bare(func() {
		ui.Box().Style(s.Width(16), s.Height(16), s.NoShrink(true)).Draw(func(p *ui.Painter, r ui.Rect) { sign(p, r, inksOf(p)) })
		ui.Text(name)
	}).Label(name).Style(s.MinHeight(32), s.Margin(0, 0, 0, -12)).OnClick(do)
}

func stroke(path *ui.Path) func(*ui.Painter, ui.Rect, *Inks) {
	return func(p *ui.Painter, r ui.Rect, k *Inks) { symbol(p, path, r, k.Soft) }
}

// support is the foot of the settings: always in sight, and quiet.
func (w *Window) support(l sheetText) {
	ui.Column().Style(s.Grow(1), s.MinWidth(0)).Children(func() {
		w.trouble("log")
		ui.Row().Style(s.Gap(16), s.MinHeight(36)).Children(func() {
			if w.reports() != nil {
				signed(func() string { return reportWords[w.lang.Peek()].title }, stroke(talkShape), w.tell)
			}
			signed(func() string { return l.log }, stroke(folderShape), func() { w.change("log", nil, func(About) error { return w.do.ShowLog() }) })
		})
	})
}

func (w *Window) groups(l sheetText) {
	about := func() *About { return w.about.Get() }
	link := func(i int) words.Link {
		if all := w.page.Get().Links; i < len(all) {
			return all[i]
		}
		return words.Link{State: words.Done}
	}
	// A clear space parts what belongs to other things. Inside a group all rows follow each other alike.
	group := func(rows func()) { ui.Column().Children(rows) }
	turn := func(id, name string, why func() string, can func() bool, at func(*About) *bool, do func(About) error) {
		value := ui.NewSignal(*at(w.about.Peek()))
		ui.Watch(func() bool { return *at(about()) }, func(on, _ bool) { value.Set(on) })
		save := func() { on := value.Peek(); w.change(id, func(a *About) { *at(a) = on }, do) }
		w.row(row{id: id, name: name, why: why, press: func() {
			if can == nil || ui.Untrack(can) {
				value.Set(!value.Peek())
				save()
			}
		}, what: func() {
			knobFor(name, value, can).OnChange(save)
		}})
	}
	settingIf := func(id, name string, why func() string, can func() bool, at func(*store.Settings) *bool) {
		turn(id, name, why, can, func(a *About) *bool { return at(&a.Settings) }, func(a About) error {
			on := *at(&a.Settings)
			return w.do.UpdateSettings(func(v *store.Settings) { *at(v) = on })
		})
	}
	setting := func(id, name string, why func() string, at func(*store.Settings) *bool) {
		settingIf(id, name, why, nil, at)
	}

	ui.Show(func() bool { return len(about().Headsets) > 0 }, func() {
		ui.DynamicOnFunc(func() []Paired { return about().Headsets }, func(all []Paired) { w.headsets(l, all) }, same)
	})
	group(func() {
		setting("with", l.with, func() string {
			set := w.setup.Get()
			if !about().Settings.WithSteamVR || !set.Driver {
				return ""
			}
			return pick(!set.Follows, l.withNot, "")
		}, func(v *store.Settings) *bool { return &v.WithSteamVR })
		turn("login", l.login, nil, nil, func(a *About) *bool { return &a.StartAtLogin }, func(a About) error { return w.do.SetStartAtLogin(a.StartAtLogin) })
		setting("keep", l.keep, func() string {
			return pick(about().Settings.KeepRunning && w.setup.Get().TrayUnavailable, l.noTray, "")
		}, func(v *store.Settings) *bool { return &v.KeepRunning })
	})
	group(func() {
		settingIf("power", l.power, func() string {
			set, power := about().Settings, w.page.Get().Power
			// Without this app nobody switches the stations.
			return pick(set.StationPower && !power.Trouble && !(set.WithSteamVR && set.KeepRunning), l.powerNeeds, power.Text)
		}, // What is on can be switched off, also on a PC that has lost its Bluetooth.
			func() bool { return w.page.Get().Power.Able || about().Settings.StationPower },
			func(v *store.Settings) *bool { return &v.StationPower })
		setting("together", l.together, nil, func(v *store.Settings) *bool { return &v.Together })
	})
	group(func() {
		if w.about.Peek().Updates {
			w.updates(l)
		}
		w.signs("look", l.look, []option{{"", l.system, displayShape, ""}, {store.Light, l.light, sunShape, ""}, {store.Dark, l.dark, moonShape, ""}},
			func(a *About) *string { return &a.Settings.Appearance }, func(value string) error {
				return w.do.UpdateSettings(func(v *store.Settings) { v.Appearance = value })
			})
		w.signs("language", l.language, tongueOptions(l), func(a *About) *string { return &a.Language }, w.do.SetLanguage)
		driver := "SteamVR " + strings.ToLower(ui.Untrack(func() string { return link(0).Name }))
		w.row(row{id: "driver", name: driver, why: func() string {
			if x := link(0); x.State != words.Done {
				return x.Text
			}
			return ""
		}, what: func() {
			ui.Show(func() bool { return w.setup.Get().Driver }, func() {
				w.twice("driver", driver, l.uninstall, l.uninstalls, func() { w.change("driver", nil, func(About) error { return w.do.RemoveDriver() }) })
			},
				func() {
					// Nothing works without it, so this one has a ground.
					name := func() string { return pick(w.setup.Get().Off, l.enable, l.install) }
					press(name, false, func() { w.change("driver", nil, func(About) error { return w.do.InstallDriver() }) }).
						Label(func() string { return driver + " " + name() }).Style(s.MinHeight(28), s.Padding(4, 14), s.FontSize(13))
				})
		}})
	})
	if w.reports() == nil {
		group(func() {
			w.export("help", strings.ReplaceAll(l.contents, "\n", " "), ui.NewSignal(false), w.do.ExportFeedback)
		})
	}
}

// headsets are things and no settings, so each has the dot of the devices page before its name: a full one for the headset
// that is connected, a ring for the others. A small heading belongs to them, and they stand closer together than the rows of
// the settings.
func (w *Window) headsets(l sheetText, all []Paired) {
	ui.Column().Role(ui.RoleGroup).Label(l.paired).Children(func() {
		ui.Text(l.paired).Style(muted, s.FontSize(12), s.FixedLineHeight(18), s.Margin(0, 0, 2, 0))
		for _, h := range all {
			// The one that was connected last comes first.
			w.headset(l, h, h.ID == all[0].ID)
		}
	})
}

func (w *Window) headset(l sheetText, h Paired, last bool) {
	link := func() words.Link {
		if all := w.page.Get().Links; len(all) > 1 {
			return all[1]
		}
		return words.Link{}
	}
	here := func() bool { return last && link().Here }
	// The headset app shows the same four signs in its settings. A model alone, such as B3110, says little.
	name := h.Model
	if n := len(h.ID); n >= 4 {
		name = ui.Untrack(func() string { return link().Name }) + " " + strings.ToUpper(h.ID[n-4:])
	}
	id := "headset " + h.ID
	ui.Row().Style(s.Gap(8), s.Height(func() s.Length { return s.Px(w.at.Get().row - 4) })).Children(func() {
		dot := ui.Box().Style(s.Width(8), s.Height(8), s.NoShrink(true)).Draw(func(p *ui.Painter, r ui.Rect) {
			b := board{p: p, size: 14}
			b.dot(r.X+r.W/2, r.Y+r.H/2, ui.Untrack(here), inksOf(p).Ink)
		})
		ui.Watch(here, func(bool, bool) { dot.Repaint() })
		ui.Row().Style(s.Grow(1), s.MinWidth(0), s.Gap(10), s.Align(s.Baseline)).Children(func() {
			ui.Text(name).Style(s.FontSize(14), s.FixedLineHeight(20), s.FontWeight(s.Medium), s.NoWrap(true))
			ui.Text(func() string { return pick(here(), link().Text, l.offline) }).Style(little, muted, s.NoWrap(true))
		})
		w.twice(id, name, l.remove, l.removes, func() { w.change(id, nil, func(About) error { return w.do.Forget(h.ID) }) })
	})
	w.trouble(id)
}

// export writes the logs to a file on this PC. It takes some seconds.
func (w *Window) export(id, why string, saved *ui.Signal[bool], do func() error) {
	v, l, done := w.visit, sheetWords[w.lang.Peek()], reportWords[w.lang.Peek()].saved
	w.row(row{id: id, name: l.export, why: func() string { return pick(saved.Get(), done, why) }, what: func() {
		act(l.export, func() string { return pick(v.exporting.Get(), l.exporting, l.write) }, func() {
			v.exporting.Set(true)
			saved.Set(false)
			w.change(id, nil, func(About) error {
				err := do()
				v.c.Post(func() { v.exporting.Set(false); saved.Set(err == nil) })
				return err
			})
		}).Disabled(v.exporting)
	}})
}

// updates has the switch, and before it the way to look for a newer version at once.
func (w *Window) updates(l sheetText) {
	value := ui.NewSignal(w.about.Peek().Settings.CheckUpdates)
	ui.Watch(func() bool { return w.about.Get().Settings.CheckUpdates }, func(on, _ bool) { value.Set(on) })
	save := func() {
		on := value.Peek()
		w.change("updates", func(a *About) { a.Settings.CheckUpdates = on }, func(About) error {
			return w.do.UpdateSettings(func(v *store.Settings) { v.CheckUpdates = on })
		})
	}
	w.row(row{id: "updates", name: l.updates, why: func() string { return w.page.Get().Check.Why }, press: func() { value.Set(!value.Peek()); save() }, what: func() {
		look := func() words.Check { return w.page.Get().Check }
		act(l.updates, func() string { return look().Text }, func() {
			if look().Found {
				w.settings.Set(false)
				return
			}
			w.run(words.CheckUpdate)
		}).Disabled(func() bool { return look().Busy }).Style(s.Margin(0))
		knobFor(l.updates, value, nil).OnChange(save)
	}})
}

// option is one of a few things to choose from: a shape, or one or two letters.
type option struct {
	value, name string
	shape       *ui.Path
	short       string
}

// tongueOptions are the languages, each with one of its own signs, and that of the system.
func tongueOptions(l sheetText) []option {
	all := []option{{"", l.system, displayShape, ""}}
	for i, x := range languages[1:] {
		all = append(all, option{x[0], x[1], nil, []string{"简", "繁", "EN", "日", "한"}[i]})
	}
	return all
}

// signs is a row with all that can be chosen in it. A dot stands under what is chosen now.
func (w *Window) signs(id, name string, all []option, at func(*About) *string, do func(string) error) {
	w.row(row{id: id, name: name, what: func() {
		ui.Row().Role(ui.RoleRadioGroup).FocusGroup(ui.Horizontal).Label(name).Style(s.Margin(0, -9, 0, 0)).Children(func() {
			for _, x := range all {
				under, on := ui.NewSignal(false), func() bool { return *at(w.about.Get()) == x.value }
				lit := func() bool { return under.Get() || on() }
				pressable(pill).Group().Role(ui.RoleRadio).Label(name+" "+x.name).Checked(on).OnHover(under.Set).
					Style(faint, s.When(on, s.TextColor(s.Palette.Text)), s.Width(32), s.Padding(0), s.Justify(s.Center)).OnClick(func() {
					w.change(id, func(a *About) { *at(a) = x.value }, func(About) error { return do(x.value) })
				}).Children(func() {
					if x.shape == nil {
						ui.Text(x.short).Style(rises)
					} else {
						e := ui.Box().Style(s.Width(18), s.Height(18), rises).Draw(func(p *ui.Painter, r ui.Rect) {
							k := inksOf(p)
							symbol(p, x.shape, r, pick(ui.Untrack(lit), k.Ink, k.Soft))
						})
						ui.Watch(lit, func(bool, bool) { e.Repaint() })
					}
					chosen(on)
				})
			}
		})
	}})
}

// ---- The address of a headset that is not found ----

// patience is how long the user waits for an answer from an address that they have typed.
const patience = 8 * time.Second

// addressOf takes what a user types, also with a port or with spaces around it.
func addressOf(text string) (string, bool) {
	text = strings.TrimSpace(text)
	if at, err := netip.ParseAddrPort(text); err == nil {
		return text, at.Addr().Is4() && at.Port() != 0
	}
	at, err := netip.ParseAddr(text)
	return text, err == nil && at.Is4()
}

// address asks for it. The page is only for a headset that the search has not found, and leaves when one answers.
func (w *Window) address(at *ui.Memo[layout]) {
	l, v := sheetWords[w.lang.Peek()], w.visit
	kept := w.about.Peek().Settings.Address
	value, tried, late := ui.NewSignal(kept), ui.NewSignal(""), ui.NewSignal(false)
	leave := func() { v.typing.Set(false) }
	stop := func() {}
	ui.OnCleanup(func() { stop() })
	connect := func() {
		text, ok := addressOf(value.Peek())
		stop()
		tried.Set("")
		if !ok {
			v.wrong.Set(trouble{"address", l.noAddress})
			return
		}
		tried.Set(text)
		late.Set(false)
		stop = v.c.After(patience, func() { late.Set(true) })
		w.change("address", func(a *About) { a.Settings.Address = text }, func(About) error {
			// An address change restarts the link. Again would also clear
			// refusals from headsets at other addresses.
			return w.do.UpdateSettings(func(v *store.Settings) { v.Address = text })
		})
	}
	ui.Shortcut(0, ui.KeyEscape, leave)
	w.title(at, func() string { return l.address })
	ui.Text(l.addressWhy).Style(muted, s.Balance(true), s.Margin(14, 0, 0, 0))
	field := ui.TextInputBase(value).Placeholder(l.example).OnSubmit(connect)
	field.Label(l.address).Style(s.Height(40), s.Padding(8, 16), s.Margin(18, 0, 0, 0), s.Radius(20), s.Background(s.Palette.Surface), s.FontFeatures("tnum"))
	near(field.Element, pill)
	ui.Row().Style(s.Wrap(true), s.Gap(8), s.Margin(16, 0, 0, 0)).Children(func() {
		press(l.connect, true, connect)
		press(l.cancel, false, leave)
	})
	ui.Column().Role(ui.RoleStatus).Style(s.Margin(14, 0, 0, 0)).Children(func() {
		ui.Text(func() string {
			switch now := tried.Get(); {
			case now == "" || w.wrong.Get().where != "":
				return ""
			case late.Get():
				return fmt.Sprintf(l.notFound, now)
			default:
				return fmt.Sprintf(l.connecting, now)
			}
		}).Style(little, muted, s.Balance(true))
	})
	w.trouble("address")
	v.c.Post(func() { field.Focus() })
}

// answered: a headset has been found, by its address or without it.
func answered(st engine.Status) bool {
	v := st.View
	return v.Linked || v.Pairing != nil
}
