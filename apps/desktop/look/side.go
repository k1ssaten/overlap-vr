package look

import (
	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// The settings, the devices and the feedback are side pages. Each slides in from the left over the words of the page, which
// stay where they are, and out again. They are long, so they begin at the top. All that can be pressed in a row ends at one
// line at the right.

const (
	gutter = 26 // between that line and the edge of the side page: the scroll bar has its place there
	melts  = 28 // so soon the page is seen again beside a side page
)

// side makes the ground of a side page, which slides in with what show puts on it. covered: another one lies over it.
func (w *Window) side(at *ui.Memo[layout], open, covered func() bool, show func()) {
	ui.Show(open, func() {
		away := s.Of(s.TranslatePercent(-100, 0))
		move := ui.Transition{Animation: travel(turning), Pose: true, Opacity: true}
		if ui.Untrack(w.c.Preferences).ReduceMotion {
			away, move.Animation.Duration = s.Opacity(0), soon
		}
		ui.Column().IgnoreInput(covered).AccessHidden(covered).Style(s.Position(s.Absolute), s.Left(0), s.Top(0), s.Bottom(0), s.Background(s.Palette.Background),
			s.Width(func() s.Length { l := at.Get(); return s.Px(l.edge + l.side + pick(l.narrow, l.edge, gutter)) }),
			s.Enter(away), s.Exit(away), ui.Animate(&move)).Children(func() {
			show()
			melt(90).Style(s.Top(0), s.Bottom(0), s.Right(-melts), s.Width(melts))
		})
	})
}

// sheet is what stands on a side page: head is its title and foot what stands below, always in sight, so high. The rest
// scrolls.
func (w *Window) sheet(at *ui.Memo[layout], head, body, foot func(), high func() float32) {
	pad := func(top func(layout) float32, bottom float32) s.Attr {
		return s.Padding(func() s.Edges { l := at.Get(); return s.Pad(top(l), pick(l.narrow, l.edge, gutter), bottom, l.edge) })
	}
	none := func(layout) float32 { return 0 }
	ui.Column().IgnoreInput(waitsForWords(nil)).Style(passes(), s.Grow(1), s.MinHeight(0)).Children(func() {
		ui.Row().Style(s.NoShrink(true), s.Gap(10), pad(func(l layout) float32 { return l.top }, 0)).Children(head)
		ui.Column().Style(s.Grow(1), s.MinHeight(0)).Children(func() {
			ui.ScrollView().Style(s.Grow(1), s.MinHeight(0), pad(none, 0)).Children(func() {
				ui.Column().Style(s.MinHeight(s.Fill), s.Padding(lead, 0, 4, 0)).Children(body)
			})
			// What scrolls does not end at a hard edge.
			melt(180).Style(s.Top(0), s.Left(0), s.Right(gutter/2), s.Height(lead))
			melt(0).Style(s.Bottom(0), s.Left(0), s.Right(gutter/2), s.Height(lead))
		})
		if foot != nil {
			ui.Row().Style(little, muted, s.NoShrink(true), s.MinHeight(high), pad(none, 2*lastLine-footHigh)).Children(foot)
		}
	})
}

// melt lets something end softly in the ground of the window. angle is where the ground gets clear: 0 up, 90 to the right,
// 180 down.
func melt(angle float32) ui.Element {
	return ui.Box().Style(s.Position(s.Absolute)).IgnoreInput(true).AccessHidden(true).Draw(func(p *ui.Painter, r ui.Rect) {
		k := inksOf(p).Paper
		p.FillGradient(r, ui.LinearGradient{From: k, To: k.Alpha(0), Angle: angle}, 0)
	})
}

// sideTitle is the title of a side page. At its end is the way out: a cross, or an arrow if it leads one step back.
type sideTitle struct {
	title, more, label func() string // more stands behind the title, label is what the sign does
	back, none         func() bool   // none: this page is left in another way
	leave              func()
}

func (w *Window) head(at *ui.Memo[layout], h sideTitle) {
	w.title(at, h.title).Style(s.MinWidth(0)).ContentTransition(ui.ContentTransition{Animation: travel(turning)})
	if h.more != nil {
		ui.Text(h.more).Style(little, muted, s.NoShrink(true), s.Margin(5, 0, 0, 0))
	}
	ui.Spacer()
	const size, ink = 32, 11
	e := bare(func() {
		sign := ui.Box().Style(s.Width(ink), s.Height(ink))
		sign.Draw(func(p *ui.Painter, r ui.Rect) {
			k := inksOf(p)
			if h.back != nil && ui.Untrack(h.back) {
				shape(p, backShape, ui.Rect{X: r.X + .5, Y: r.Y - 2.5}, 1.6, k.Soft)
				return
			}
			cross(p, r, k.Soft)
		})
		if h.back != nil {
			ui.Watch(h.back, func(bool, bool) { sign.Repaint() })
		}
	}).Label(h.label).Style(s.Width(size), s.Height(size), s.MinHeight(size), s.Padding(0), s.Justify(s.Center), s.Margin(0, -(size-ink)/2., 0, 0)).OnClick(h.leave)
	if h.none != nil {
		e.Hidden(h.none)
	}
}

// reveal brings something new into view that can be under the edge of a page.
func (w *Window) reveal(e ui.Element) ui.Element {
	o := ui.ScrollIntoViewOptions{Align: s.Center, NearestContainer: true}
	if !ui.Untrack(w.c.Preferences).ReduceMotion {
		a := travel(turning)
		o.Animation = &a
	}
	e.ScrollIntoView(o)
	return e
}

// grouped is for groups of rows: a clear space parts them.
func (w *Window) grouped() s.Attr {
	return s.Gap(func() float32 { return w.at.Get().apart })
}

// first lets the words of a first row of this height begin where other words would.
func first(high func() float32) s.Attr {
	return s.Margin(func() s.Edges { return s.Pad((20-high())/2, 0, 0, 0) })
}

// aside: a side page is open.
func (w *Window) aside() bool { return w.settings.Get() || w.devices.Get() }

// under is for what a side page covers. It stays in its place, but nobody can reach it there.
func (w *Window) under(e ui.Element) ui.Element { return e.IgnoreInput(w.aside).AccessHidden(w.aside) }

// fades is for what stands beside a side page and does not belong to it.
func (w *Window) fades(e ui.Element) ui.Element {
	return w.under(e).Style(s.Opacity(func() float32 { return pick[float32](w.aside(), 0, 1) }), ui.Animate(&ui.Transition{Animation: travel(turning), Opacity: true}))
}

// asides are all side pages. The settings and the devices have one ground: what stands on it changes, and it stays. The
// feedback lies over the settings, and leads back to them.
func (w *Window) asides(at *ui.Memo[layout]) {
	l := w.lang.Peek()
	set, dev, rep := sheetWords[l], deviceWords[l], reportWords[l]
	known := func() bool { return w.about.Get() != nil }
	never := func() bool { return false }
	usual := func() float32 { return footHigh }

	settings := func() {
		w.sheet(at, func() {
			leave := func() {
				// The feedback has its own way back.
				if !w.telling.Peek() {
					w.settings.Set(false)
				}
			}
			ui.Shortcut(0, ui.KeyEscape, leave)
			w.head(at, sideTitle{title: func() string { return set.settings }, label: func() string { return set.done }, leave: leave, more: func() string {
				if a := w.about.Get(); a != nil {
					return a.Version
				}
				return ""
			}})
		}, func() {
			ui.Show(known, func() {
				ui.Column().Style(w.grouped(), first(func() float32 {
					// The small heading of the headsets is no row.
					return pick(len(w.about.Get().Headsets) > 0, 20, w.at.Get().row)
				})).Children(func() { w.groups(set) })
			})
		}, func() { ui.Show(known, func() { w.support(set) }) }, usual)
	}
	devices := func() {
		w.sheet(at, func() {
			ui.Shortcut(0, ui.KeyEscape, w.back)
			one := func() *words.Device { return deviceOf(w.page.Get().Devices, w.of.Get()) }
			w.head(at, sideTitle{title: func() string {
				if d := one(); d != nil {
					return d.Name
				}
				return dev.title
			}, label: func() string { return pick(one() == nil, set.done, rep.back) }, back: func() bool { return one() != nil }, leave: w.back})
		}, func() { w.panel(dev) }, func() { w.offs(dev) }, func() float32 { return pick[float32](w.of.Get() == "", 20, footHigh) })
	}
	w.side(at, w.aside, w.telling.Get, func() {
		now := w.devices.Peek()
		ui.DynamicOn(func() bool {
			if w.aside() { // on its way out it keeps what it had
				now = w.devices.Get()
			}
			return now
		}, func(of bool) { pick(of, devices, settings)() })
	})

	w.side(at, w.telling.Get, never, func() {
		w.sheet(at, func() {
			x := w.letter
			w.follow()
			ui.OnCleanup(func() { x.stop() })
			ui.Shortcut(0, ui.KeyEscape, w.untell)
			w.head(at, sideTitle{title: func() string {
				return map[string]string{"form": rep.title, "sends": rep.sending, "done": rep.sent}[x.page()]
			},
				label: func() string { return rep.back }, back: func() bool { return x.settings }, none: func() bool { return x.page() != "form" }, leave: w.untell})
		}, func() { w.report(rep) }, w.seal, usual)
	})
}
