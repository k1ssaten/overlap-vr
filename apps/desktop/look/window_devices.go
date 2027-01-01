package look

import (
	"fmt"
	"slices"
	"strings"
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// The panel of the devices in the window. It stands in the place of the words, as the settings do, but the room stays in
// front: that is where a device is found.

func (w *Window) showDevices() { w.toDevices("", false) }

// openDevice leads from a point of the room to the page of its device. The way back is to where the user was: to the list if
// that was open, or else to the first page.
func (w *Window) openDevice(id string) { w.toDevices(id, w.home || !w.devices.Peek()) }

func (w *Window) toDevices(id string, home bool) {
	w.failed.Set("")
	w.wrong.Set(trouble{})
	w.typing.Set(false)
	w.telling.Set(false)
	w.armed.Set(nil)
	w.home, w.over = home, ""
	w.of.Set(id)
	w.devices.Set(true) // before the other goes, so that their ground stays
	w.settings.Set(false)
	w.aim()
	w.moved()
}

// pointed is for another place of the pointer in the room.
func (w *Window) pointed() {
	w.points.Set(w.hand.over != "")
	w.aim()
	w.moved()
}

func (w *Window) closeDevices() {
	w.leaveDevice()
	w.over = ""
	w.devices.Set(false)
	w.aim()
	w.moved()
}

func (w *Window) leaveDevice() {
	w.armed.Set(nil)
	w.of.Set("")
	w.home = false
}

// back goes one step back.
func (w *Window) back() {
	if w.of.Peek() == "" || w.home {
		w.closeDevices()
		return
	}
	w.leaveDevice()
	w.aim()
	w.moved()
}

// device is the one that was pressed last. nil: none, or it is gone.
func (w *Window) device() *words.Device { return deviceOf(w.page.Peek().Devices, w.of.Peek()) }

// aim shows in the room what the user has chosen, and what is looked up in the panel. The room comes close for all that
// somebody wears. That stands around them only when the worlds are one.
func (w *Window) aim() {
	body, id := w.body.Peek(), ""
	if w.devices.Peek() {
		d := w.device()
		body = w.room.view.Me != nil && (d == nil || d.Kind != "station")
		// On the page of a device the pointer is on no other one.
		if id = w.over; d != nil {
			id = d.ID
		}
	}
	if w.hand.over != "" {
		id = w.hand.over
	}
	w.room.Body(body && w.room.one)
	w.room.Mark(id)
}

func (w *Window) board(p *ui.Painter) *board {
	l := w.lang.Peek()
	return &board{p: p, k: inksOf(p), font: face(l), l: deviceWords[l], size: 14, small: 12}
}

func (w *Window) panel(l deviceText) {
	w.reads()
	ui.DynamicOn(w.of.Get, func(id string) {
		ui.Column().IgnoreInput(waitsForWords(nil)).Style(passes()).Children(func() {
			if id == "" {
				w.list(l)
			} else {
				w.one(l, id)
			}
		})
	})
}

// list has what somebody wears, from the head down, and then the stations. Each of the two groups has its name in its first
// line, and at the end of that line what switches all of the group. Nothing switches both.
func (w *Window) list(l deviceText) {
	groups := func() (out [2][]string) {
		worn, stations := rowsOf(w.page.Get().Devices, false)
		for i, rows := range [][][]words.Device{worn, stations} {
			for _, d := range slices.Concat(rows...) {
				out[i] = append(out[i], d.ID)
			}
		}
		return out
	}
	ui.DynamicOnFunc(groups, func(all [2][]string) {
		ui.Column().Style(w.grouped(), first(w.slim)).Children(func() {
			for i, ids := range all {
				if len(ids) == 0 {
					continue
				}
				stations := i == 1
				ui.Column().Role(ui.RoleGroup).Label(func() string { return l.group(w.page.Get().Devices, stations) }).Children(func() {
					w.heading(l, stations, len(ids))
					for _, id := range ids {
						ui.Row().Children(func() {
							if !stations {
								w.entryOf(l, id, nil)
								return
							}
							f := w.flipOf(l, id)
							w.entryOf(l, id, f)
							ui.Show(func() bool { return switchable(deviceNow(w, id)) }, func() { w.flip(f) })
						})
					}
					hint := func() string { return l.of(w.page.Get().Devices, w.page.Get().Synced) }
					where := "off"
					if stations {
						where = "stations"
						hint = func() string {
							p := w.page.Get().Power
							return pick(p.ByHand || p.Room, whole(w.lang.Peek(), p.Text), "")
						}
					}
					ui.Text(hint).Style(little, muted, s.Margin(8, 0, 0, 0), s.Balance(true)).Hidden(func() bool { return hint() == "" })
					// What did not work, if the hint does not already say why.
					ui.Show(func() bool { return !stations || hint() == "" }, func() { w.trouble(where) })
				})
			}
		})
	}, same)
	ui.Text(func() string {
		why := w.setup.Get().CardRefused
		return whole(w.lang.Peek(), pick(why == engine.RestartHelps, l.refusedOnce, pick(why == engine.StartAsUsual, l.refused, l.noCard)))
	}).
		Style(little, muted, s.Margin(12, 0, 0, 0), s.Balance(true)).Hidden(func() bool { return !w.setup.Get().PanelUnavailable })
}

// heading is the first line of a group. What somebody wears can only be switched off, so that is a button.
func (w *Window) heading(l deviceText, stations bool, n int) {
	all := func() []words.Device { return w.page.Get().Devices }
	name := func() string { return l.group(all(), stations) }
	label := func(more func() string, red func() bool) {
		ui.Row().Style(s.Gap(10), s.Grow(1), s.MinWidth(0)).Children(func() {
			ui.Text(func() string { return pick(more() != "", more(), name()) }).
				Style(muted, s.FontSize(12), s.NoWrap(true), s.Ellipsis("…"), s.MinWidth(0), s.When(red, s.TextColor(s.Palette.Danger)))
			same := func() string { return pick(stations && more() == "", common(all()), "") }
			ui.Text(same).Style(muted, s.FontSize(12), s.NoWrap(true)).Hidden(func() bool { return same() == "" })
		})
	}
	ui.Row().Style(s.Height(w.slim)).Children(func() {
		if stations {
			if f := w.flipAll(l); n > 1 {
				label(f.says, f.armed)
				ui.Show(func() bool {
					return slices.ContainsFunc(all(), func(d words.Device) bool { return d.GroupSwitch != "" })
				}, func() { w.flip(f) })
			} else { // the line of the only one has all of it
				label(func() string { return "" }, func() bool { return false })
			}
			return
		}
		set := func() []string { return worn(all()) }
		label(func() string { return pick(w.arms(set), l.on, "") }, func() bool { return false })
		ui.Show(func() bool { return len(set()) > 0 || w.busy.Get() == turningOff }, func() {
			w.offButton(l, l.allOff, set, func(text func() string, do func()) ui.Element { return act(ui.Untrack(name), text, do) })
		})
	})
}

// many devices stand closer together, so that all can be seen at once.
const many = 10

// slim is the height of a device in the list.
func (w *Window) slim() float32 { return pick(len(w.page.Get().Devices) > many, 28, w.at.Get().row-4) }

// entryOf is the way to the page of a device. It shows the charge, or why the device is not tracked.
// f is the switch beside it, or nil.
func (w *Window) entryOf(l deviceText, id string, f *flip) {
	now := func() words.Device { return deviceNow(w, id) }
	e := pressable(pill).Group().Label(func() string { return l.tell(now()) }).Style(faint, s.Height(w.slim), s.Grow(1), s.MinWidth(0),
		s.Margin(func() s.Edges { return s.Pad(0, pick[float32](f == nil || !switchable(now()), -12, 0), 0, -12) }))
	e.Children(func() {
		ui.Row().Style(rises, s.Grow(1), s.MinWidth(0), s.Gap(8)).Children(func() {
			dot := ui.Box().Style(s.Width(8), s.Height(8), s.NoShrink(true)).Draw(func(p *ui.Painter, r ui.Rect) {
				b := board{p: p, size: 14}
				b.dot(r.X+r.W/2, r.Y+r.H/2, ui.Untrack(now).Tracked, inksOf(p).Ink)
			})
			ui.Watch(func() bool { return now().Tracked }, func(bool, bool) { dot.Repaint() })
			ui.Row().Style(s.Grow(1), s.MinWidth(0), s.Gap(10), s.Align(s.Baseline)).Children(func() {
				ui.Text(func() string { return now().Name }).Style(s.FontSize(14), s.FontWeight(s.Medium), s.FontFeatures("tnum"), s.TextColor(s.Palette.Text), s.NoWrap(true), s.Ellipsis("…"), s.MinWidth(0))
				more := func() string {
					d := now()
					if f != nil && switchable(d) {
						if says := f.says(); says != "" {
							return says
						}
					}
					if d.Kind == "station" && (d.Tracked && d.Note == "" || d.Note != "" && d.Note == common(w.page.Get().Devices)) {
						return d.Channel
					}
					return pick(d.Tracked && d.Note == "", "", l.now(d))
				}
				ui.Text(more).Style(s.NoWrap(true), s.NoShrink(true), s.When(func() bool { return f != nil && f.armed() }, s.TextColor(s.Palette.Danger))).Hidden(func() bool { return more() == "" })
			})
			w.chargeOf(now)
		})
	})
	e.OnHover(func(in bool) {
		w.over = pick(in, id, "")
		w.aim()
		w.moved()
	})
	e.OnClick(func() {
		w.of.Set(id)
		w.over = ""
		w.armed.Set(nil)
		w.aim()
		w.moved()
	})
}

// chargeOf is the battery of a device. The signs and the numbers of all rows stand below each other.
func (w *Window) chargeOf(now func() words.Device) {
	const high = 20
	font := s.Of(face(w.lang.Peek()), s.FontSize(13), s.FontFeatures("tnum"))
	const body = 17
	number := w.c.ShapeText(fullCharge, font, 0).Width
	e := ui.Box().Style(s.Width(number+batteryGap+body+batteryCap), s.Height(high), s.NoShrink(true)).AccessHidden(true).Hidden(func() bool { return now().Battery < 0 })
	e.Draw(func(p *ui.Painter, r ui.Rect) {
		d, k := ui.Untrack(now), inksOf(p)
		ink := pick(d.Battery <= lowBattery && !d.Charging, k.Alarm, k.Soft)
		l := p.ShapeText(fmt.Sprintf("%d%%", d.Battery), font, 0)
		x, mid := r.X+r.W-body-batteryCap, r.Y+r.H/2
		p.Text(l, x-batteryGap-l.Width, mid-l.Height/2, ink)
		if d.Tracked {
			battery(p, ui.Rect{X: x, Y: mid - 4.5, W: body, H: 9}, d.Battery, d.Charging, ink)
		}
	})
	ui.WatchFunc(now, func(words.Device, words.Device) { e.Repaint() }, same[words.Device])
}

// tell is what a screen reader says about a device.
func (l deviceText) tell(d words.Device) string {
	all := []string{d.Name}
	if d.Channel != "" {
		all = append(all, d.Channel)
	}
	if d.Battery >= 0 {
		all = append(all, fmt.Sprintf("%d%%", d.Battery))
	}
	if d.Charging {
		all = append(all, l.charging)
	}
	if !d.Tracked {
		all = append(all, l.now(d))
	}
	return strings.Join(all, ", ")
}

// deviceNow follows a device. Without it there is nothing to show.
func deviceNow(w *Window, id string) words.Device {
	if d := deviceOf(w.page.Get().Devices, id); d != nil {
		return *d
	}
	return words.Device{Battery: -1}
}

// one is the page of a device.
func (w *Window) one(l deviceText, id string) {
	now := func() words.Device { return deviceNow(w, id) }
	f := w.flipOf(l, id)
	ui.Column().Style(w.grouped(), first(func() float32 { return w.at.Get().row })).Children(func() {
		ui.Column().Role(ui.RoleGroup).Label(func() string { return l.tell(now()) }).Children(func() {
			names := func() (out []string) {
				for _, f := range l.facts(now()) {
					out = append(out, f.name)
				}
				return out
			}
			ui.DynamicOnFunc(names, func(all []string) {
				for _, name := range all {
					value := func() string {
						if name == l.state && switchable(now()) && f.says() != "" {
							return f.says()
						}
						for _, f := range l.facts(now()) {
							if f.name == name {
								return f.value
							}
						}
						return ""
					}
					w.row(row{id: name, name: name, what: func() {
						ui.Text(value).Style(little, muted, s.NoWrap(true), s.When(func() bool { return name == l.state && f.armed() }, s.TextColor(s.Palette.Danger))).Hidden(func() bool { return value() == "" })
						if name == l.state {
							ui.Show(func() bool { return switchable(now()) }, func() { w.flip(f) })
						}
						if name == l.battery {
							w.chargeOf(now)
						}
					}})
				}
			}, same)
			ui.Text(func() string { return whole(w.lang.Peek(), now().Help) }).
				Style(little, muted, s.Margin(8, 0, 0, 0), s.Balance(true)).Hidden(func() bool { return now().Help == "" })
		})
		switch ui.Untrack(now).Kind {
		case "tracker":
			w.parts(l, id, now)
		case "station":
			ui.Show(func() bool { return now().Help == "" }, func() { w.trouble("stations") })
		}
	})
}

// parts: the app finds out where a tracker is worn, or the user says it.
func (w *Window) parts(l deviceText, id string, now func() words.Device) {
	lang := w.lang.Peek()
	// more stands after the name: what the app has found, or that another tracker is there now.
	option := func(part, name string, on func() bool, more func() string) {
		ui.Row().Style(s.Width(s.Percent(50)), s.NoShrink(true), s.Gap(8)).Children(func() {
			choice(name, on, func() {
				w.change("part", nil, func(About) error { return w.do.SetPart(id, part) })
			}).Style(s.Margin(0, -12, 0, -12))
			ui.Text(more).Style(little, muted, s.FontSize(12), s.Margin(0, 0, 0, 12), s.NoWrap(true)).Hidden(func() bool { return more() == "" })
		})
	}
	ui.Column().Role(ui.RoleRadioGroup).FocusGroup(ui.Horizontal | ui.Vertical).Label(l.worn).Children(func() {
		ui.Text(l.worn).Style(muted, s.FontSize(12), s.FixedLineHeight(18), s.Margin(0, 0, 2, 0))
		line := func(what func()) { ui.Row().Style(s.Height(w.line)).Children(what) }
		line(func() {
			option(align.PartAuto, l.auto, func() bool { return !now().Chosen }, func() string {
				return l.automatic(now(), w.page.Get().Devices, w.page.Get().Synced)
			})
		})
		for _, pair := range pairs {
			line(func() {
				for _, part := range pair {
					on := func() bool { d := now(); return d.Chosen && d.Part == part }
					option(part, words.Part(lang, part), on, func() string {
						return pick(!on() && now().Part != part && has(w.page.Get().Devices, part), l.swap, "")
					})
				}
			})
		}
		w.trouble("part")
	})
}

// offs is the foot of the page of a controller or a tracker: the way to switch it off. A station has its switch.
func (w *Window) offs(l deviceText) {
	ui.DynamicOn(w.of.Get, func(id string) {
		set := func() []string { return offOf(w.page.Get().Devices, id, false) }
		if id == "" || ui.Untrack(func() bool { return deviceNow(w, id).Kind == "station" }) {
			return
		}
		ui.Column().Style(s.Align(s.Start), s.Gap(8), s.Grow(1), s.MinWidth(0)).Children(func() {
			ui.Row().Style(s.Gap(12), s.Width(s.Fill)).Children(func() {
				ui.Show(func() bool { return len(set()) > 0 }, func() {
					w.offButton(l, l.off, set, func(text func() string, do func()) ui.Element {
						return signed(text, func(p *ui.Painter, r ui.Rect, k *Inks) {
							powerSign(p, r, pick(w.armed.Peek() != nil, k.Alarm, k.Soft))
						}, do)
					})
				})
				ui.Text(l.on).Style(little, muted, s.MinWidth(0), s.Balance(true)).Hidden(func() bool { return !w.arms(set) })
			})
			// The device can be gone before the answer comes.
			w.trouble("off")
		})
	})
}

func powerSign(p *ui.Painter, r ui.Rect, c s.Color) {
	p.Transform(ui.Matrix{A: .8, D: .8, X: r.X, Y: r.Y}, func() { shape(p, powerShape, ui.Rect{}, 2, c) })
}

// turningOff is the button that works while devices are switched off through SteamVR.
const turningOff = "off"

// arms tells if the next press switches off this set.
func (w *Window) arms(set func() []string) bool {
	armed := w.armed.Get()
	return armed != nil && sameSet(armed, set())
}

// offButton switches off a set of controllers and trackers. It needs a second press: only a hand at the device can take it
// back. The first press fixes for which devices that is, and the words of the second one tell how many.
func (w *Window) offButton(l deviceText, name string, set func() []string, make func(text func() string, do func()) ui.Element) {
	armed := func() bool { return w.arms(set) }
	e := make(func() string {
		switch {
		case w.busy.Get() == turningOff:
			return l.turning
		case armed():
			return l.surely(w.armed.Get())
		}
		return name
	}, func() {
		now := w.armed.Peek()
		if now == nil || !ui.Untrack(armed) {
			w.sure.Set("")
			w.armed.Set(ui.Untrack(set))
			return
		}
		w.armed.Set(nil)
		v := w.visit
		v.busy.Set(turningOff)
		// They go one after the other, and each one can take some seconds.
		w.change("off", nil, func(About) error {
			err := w.do.PowerOff(now...)
			v.c.Post(func() { v.busy.Set("") })
			return err
		})
	}).Style(s.When(armed, alarmed))
	ui.Watch(armed, func(bool, bool) { e.Repaint() })
	// It waits as long as the pointer or the focus stays.
	once(e, func() { w.armed.Set(nil) })
	e.Disabled(func() bool { return w.busy.Get() != "" })
}

// stayedOn tells on the page that a device is still on: the panel is gone with SteamVR.
func (w *Window) stayedOn(why string) {
	w.failed.Set(why)
	w.stays = time.Now().Add(failureStays)
}
