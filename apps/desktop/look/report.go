package look

import (
	"fmt"
	"strings"
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/feedback"
)

// Reporter sends what the user has written. It keeps the draft, so a closed window loses nothing.
type Reporter interface {
	State() feedback.State
	Edit(text, contact string, files bool)
	Submit(text, contact string, files bool)
	Cancel()
	Reset()
	// Save writes the logs into a file on this PC, without the text.
	Save() error
	PickScreenshot() error
	RemoveScreenshot(i int)
}

// What the server takes.
const (
	mostText  = 2000
	mostShots = 3
)

func sends(phase string) bool { return phase == "collecting" || phase == "sending" }

// letter is the page for feedback while it is open. The form and the buttons at the foot of the window share it.
type letter struct {
	Reporter
	now          *ui.Signal[feedback.State]
	text         *ui.Signal[string]
	files, saved *ui.Signal[bool]
	settings     bool // it was opened from the settings
	stop         func()
}

func (x *letter) page() string {
	switch p := x.now.Get().Phase; {
	case sends(p):
		return "sends"
	case p == "done":
		return "done"
	}
	return "form"
}

func (x *letter) blank() bool { return strings.TrimSpace(x.text.Get()) == "" }

func (w *Window) reports() Reporter {
	if w.do == nil {
		return nil
	}
	return w.do.Reports()
}

// tell opens the page for feedback. It stands where the settings are, and leads back to where the user was.
func (w *Window) tell() {
	r := w.reports()
	if r == nil {
		return
	}
	from := w.settings.Peek()
	if !from {
		w.open()
	}
	w.wrong.Set(trouble{})
	was := r.State()
	w.letter = &letter{
		Reporter: r, now: ui.NewSignal(was), text: ui.NewSignal(was.Text), files: ui.NewSignal(was.Files),
		saved: ui.NewSignal(false), settings: from, stop: func() {},
	}
	w.telling.Set(true)
}

// follow takes the newest state, and goes on as long as something is on its way.
func (w *Window) follow() {
	x := w.letter
	x.now.Set(x.State())
	if x.stop(); sends(x.now.Peek().Phase) {
		x.stop = w.c.After(200*time.Millisecond, w.follow)
	}
}

func (w *Window) untell() {
	w.wrong.Set(trouble{})
	w.telling.Set(false)
	if !w.letter.settings {
		w.settings.Set(false)
	}
}

func (w *Window) submit() {
	if x := w.letter; strings.TrimSpace(x.text.Peek()) != "" {
		w.wrong.Set(trouble{})
		x.saved.Set(false)
		x.Submit(x.text.Peek(), "", x.files.Peek())
		w.follow()
	}
}

func (w *Window) report(l reportText) {
	x := w.letter
	ui.DynamicOn(x.page, func(page string) {
		ui.Column().Style(passes()).Children(func() {
			switch page {
			case "form":
				w.form(l)
			case "sends":
				ui.DynamicOn(func() float64 { return x.now.Get().Part }, func(part float64) { progress(part) })
			case "done":
				ui.Column().Role(ui.RoleStatus).Style(s.Margin(8, 0, 0, 0)).Children(func() {
					ui.Text(x.now.Peek().Number).Style(s.FontSize(24), s.FixedLineHeight(34), s.FontWeight(s.Semibold), s.LetterSpacing(2), s.FontFeatures("tnum")).Selectable()
					w.broad(l.number, 17, muted, s.Margin(6, 0, 0, 0))
					switch x.now.Peek().Headset {
					case "none":
						w.broad(l.onlyPC, 20, little, s.Margin(14, 0, 0, 0))
					case "partial":
						w.broad(l.someHeadset, 20, little, s.Margin(14, 0, 0, 0))
					}
				})
			}
		})
	})
}

// away is why the logs of the headset cannot go along now.
type away int

const (
	reachable away = iota
	asleep
	offline
)

func awayOf(st engine.Status) away {
	switch {
	case st.HeadsetAsleep || st.View.Say == align.Asleep:
		return asleep
	case !st.View.Linked:
		return offline
	}
	return reachable
}

// goes tells what goes along with the feedback. The logs of a headset that sleeps can still come: a user who has just taken it
// off to write must know that. Without a paired headset there is nothing to say about one.
func (w *Window) goes(l reportText) string {
	why := l.filesWhy
	if a := w.about.Get(); a != nil && len(a.Headsets) > 0 && w.letter.files.Get() {
		if more := [...]string{"", l.asleep, l.offline}[w.logs.Get()]; more != "" {
			why += "\n" + more
		}
	}
	return why
}

// form is what the user fills in. Nothing leaves this PC before the button is pressed.
func (w *Window) form(l reportText) {
	x := w.letter
	edit := func() {
		x.Edit(x.text.Peek(), "", x.files.Peek())
		x.saved.Set(false)
		w.follow()
	}
	ui.Watch(x.text.Get, func(string, string) { edit() })
	ui.Watch(x.files.Get, func(bool, bool) { edit() })
	area := ui.TextAreaBase(x.text).Placeholder(l.what).MaxLength(mostText).Lines(5, 9)
	area.Label(l.what).Style(s.Background(s.Palette.Surface), s.FontSize(14), s.FixedLineHeight(22), s.Width(s.Fill), s.Padding(10, 14), s.Radius(14))
	near(area.Element, 14)
	ui.DynamicOn(func() int { return x.now.Get().Screenshots }, func(n int) {
		ui.Row().Style(s.Wrap(true), s.Gap(0), s.Margin(6, 0, 0, -12)).Children(func() {
			for i := range n {
				name := fmt.Sprintf(l.shot, i+1)
				bare(func() {
					ui.Text(name)
					ui.Box().Style(s.Width(10), s.Height(10), s.NoShrink(true)).Draw(func(p *ui.Painter, b ui.Rect) { cross(p, b, inksOf(p).Soft) })
				}).Label(l.remove + " " + name).OnClick(func() { x.RemoveScreenshot(i); w.follow() })
			}
			if n < mostShots {
				signed(func() string { return l.add }, stroke(plusShape), w.shoot).Style(s.MinHeight(28), s.Margin(0))
			}
		})
	})
	w.trouble("shots")
	ui.Column().Style(s.Margin(12, 0, 0, 0)).Children(func() {
		w.row(row{id: "files", name: l.files, why: func() string { return w.goes(l) }, press: func() { x.files.Set(!x.files.Peek()) },
			what: func() { knobFor(l.files, x.files, nil) }})
		// The logs can also reach us in another way. This sends nothing, and the draft stays as it is.
		w.export("export", "", x.saved, x.Save)
	})
	if x.text.Peek() == "" {
		w.c.Post(func() { area.Focus() })
	}
}

// shoot lets the user choose a picture.
func (w *Window) shoot() {
	l, x, v := reportWords[w.lang.Peek()], w.letter, w.visit
	w.wrong.Set(trouble{})
	w.away(func() {
		err := x.PickScreenshot()
		v.c.Post(func() {
			w.follow()
			if err != nil {
				v.wrong.Set(trouble{"shots", l.noShot})
			}
		})
	})
}

// seal is the foot of the page. The button and what went wrong with it are always in sight.
func (w *Window) seal() {
	l, x := reportWords[w.lang.Peek()], w.letter
	failed := func() bool { return x.now.Get().Phase == "failed" }
	ui.DynamicOn(x.page, func(page string) {
		ui.Row().Style(passes(), s.Grow(1), s.MinWidth(0), s.Wrap(true), s.GapX(8), s.GapY(8)).Children(func() {
			switch page {
			case "sends":
				press(l.cancel, false, func() { x.Cancel(); w.follow() })
				return
			case "done":
				press(l.done, true, func() { x.Reset(); w.untell() })
				return
			}
			press(func() string { return pick(failed(), l.again, l.send) }, true, w.submit).Disabled(x.blank)
			ui.Show(failed, func() {
				ui.Text(func() string {
					if why, ok := l.wrong[x.now.Get().Code]; ok {
						return why
					}
					return l.wrong["server"]
				}).Role(ui.RoleAlert).Style(little, s.TextColor(s.Palette.Danger), s.Margin(0, 0, 0, 10))
			})
		})
	})
}

// knobFor is a switch. can: false while a press has no use on this PC, whatever the user wishes. nil: it always has.
func knobFor(name string, value *ui.Signal[bool], can func() bool) ui.Element {
	knob := near(ui.SwitchBase(value), pill).Label(name).Style(s.Width(flipWide), s.Height(flipHigh), s.Radius(flipHigh/2), s.NoShrink(true), s.Cursor(s.CursorPointer))
	at := ui.AnimateTo(func() float32 { return pick[float32](value.Get(), 1, 0) }, ui.Animation{Spring: feel.circle})
	knob.Draw(func(p *ui.Painter, r ui.Rect) {
		k := inksOf(p)
		if can != nil && !ui.Untrack(can) {
			// It cannot be turned on: only its outline is left.
			p.Border(r, k.Faint, 1.5, r.H/2)
			o := ui.Rect{X: r.X + 4, Y: r.Y + 4, W: r.H - 8, H: r.H - 8}
			p.Border(o, k.Faint, 1.5, o.H/2)
			return
		}
		flipLook{at: at.Peek(), known: 1, breath: 1}.draw(p, r, k)
	})
	if can != nil {
		able := ui.NewMemo(can)
		knob.Disabled(func() bool { return !able.Get() })
		ui.Watch(able.Get, func(bool, bool) { knob.Repaint() })
	}
	ui.Watch(at.Get, func(float32, float32) { knob.Repaint() })
	return knob
}

// cross takes something away.
func cross(p *ui.Painter, r ui.Rect, c s.Color) {
	p.StrokePath(new(ui.Path).MoveTo(r.X+1, r.Y+1).LineTo(r.X+r.W-1, r.Y+r.H-1).MoveTo(r.X+r.W-1, r.Y+1).LineTo(r.X+1, r.Y+r.H-1).Cap(ui.RoundCap), 1.5, c)
}

// progress is a bar that fills.
func progress(part float64) {
	ui.Box().Style(s.Height(3), s.Width(s.Fill), s.Margin(8, 0, 0, 0)).AccessHidden(true).Draw(func(p *ui.Painter, r ui.Rect) {
		k := inksOf(p)
		p.Fill(r, k.Over, r.H/2)
		if r.W *= float32(part); r.W > 0 {
			p.Fill(ui.Rect{X: r.X, Y: r.Y, W: max(r.W, r.H), H: r.H}, k.Ink, r.H/2)
		}
	})
}
