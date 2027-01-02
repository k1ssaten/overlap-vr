package look

import (
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"
)

// The switches of the window. The one of a setting is on or off. The one of the stations can also stand in the middle: nobody
// can read the state of some of them, and of several some can be on. Then the side that is pressed counts, and the knob
// leans to it under the pointer.

const flipWide, flipHigh = 38, 22

// flipLook is how a switch looks now, on its way from one state to another.
type flipLook struct {
	at     float32 // where the knob is: 0 off, 1 on
	known  float32 // 0: only its outline is there
	alarm  float32 // 1: the next press switches off
	breath float32 // how much of the knob there is
}

func (l flipLook) draw(p *ui.Painter, r ui.Rect, k *Inks) {
	const in = 4
	size := r.H - 2*in
	if l.known > 0 {
		p.Fill(r, k.Off.Mix(k.Ink, clamp32(l.at)).Mix(k.Alarm, l.alarm).Alpha(l.known), r.H/2)
	}
	if l.known < 1 {
		p.Border(r, k.Faint.Alpha(1-l.known), 1.5, r.H/2)
	}
	knob := k.Faint.Mix(k.Paper, l.known).Alpha(l.breath)
	dot(p, float64(r.X+in+size/2+l.at*(r.W-2*in-size)), float64(r.Y+r.H/2), float64(size/2), knob)
}

// breathes is for something that works: it gets paler and comes back, as long as that takes.
var breathes = []ui.Keyframe{{Value: .4}, {At: 800 * time.Millisecond, Value: 1, Ease: ui.EaseInOut}}

// flip is a switch that can stand in the middle.
type flip struct {
	name    func() string   // of what it switches, for a screen reader
	at      func() float32  // 0: off, 1: on, between them: nobody knows, or some are on
	busy    func() bool     // it goes to at, and that takes a while
	armed   func() bool     // the next press switches off, wherever it is
	on, off string          // what a press does, for a screen reader and beside it
	asks    func() string   // what stands beside it while it is armed
	side    *ui.Signal[int] // under the pointer while it stands in the middle: -1 off, 1 on
	press   func(on bool)
	arm     func(bool)
}

// says is what stands beside the switch instead of the state: what the next press does, or nothing.
func (f *flip) says() string {
	switch {
	case f.armed():
		return f.asks()
	case f.busy() || f.settled():
		return ""
	}
	return []string{f.off, "", f.on}[f.side.Get()+1]
}

func (f *flip) settled() bool { at := f.at(); return at == 0 || at == 1 }

func (w *Window) flip(f *flip) {
	// Beside the switch is some room that belongs to it.
	const more, wide, half = 16, 16 + flipWide, 16 + flipWide/2
	spring := ui.Animation{Spring: feel.circle}
	goal := func() float32 {
		switch {
		case f.armed():
			return 0
		case !f.settled():
			return f.at() + .2*float32(f.side.Get())
		}
		return f.at()
	}
	part := func(on func() bool) *ui.Animated {
		return ui.AnimateTo(func() float32 { return pick[float32](on(), 1, 0) }, travel(turning/2))
	}
	at, known, alarm, breath := ui.AnimateTo(goal, spring), part(func() bool { return f.settled() || f.armed() }), part(f.armed), ui.NewAnimated(1, travel(soon))
	works := func(on bool) {
		if on {
			breath.Play(breathes, ui.KeyframeOptions{Repeat: ui.RepeatForever, Alternate: true})
		} else {
			breath.Stop()
			breath.Animate(1, travel(soon))
		}
	}
	if ui.Untrack(f.busy) {
		works(true)
	}
	ui.Watch(f.busy, func(on, _ bool) { works(on) })

	e := ui.Box().Style(s.Width(wide), s.Height(28), s.NoShrink(true)).Draw(func(p *ui.Painter, r ui.Rect) {
		flipLook{at.Peek(), known.Peek(), alarm.Peek(), breath.Peek()}.draw(p, ui.Rect{X: r.X + more, Y: r.Y + (r.H-flipHigh)/2, W: flipWide, H: flipHigh}, inksOf(p))
	})
	ui.Effect(func() {
		for _, a := range []*ui.Animated{at, known, alarm, breath} {
			a.Get()
		}
		e.Repaint()
	})
	var right ui.Element
	press := func(on bool) {
		switch {
		case ui.Untrack(f.busy):
		case ui.Untrack(f.armed):
			f.arm(false)
			f.press(false)
			right.Focus() // the other half can be gone then
		case on:
			f.press(true)
			right.Focus()
		default:
			f.arm(true)
		}
	}
	// button is one half, or all of it.
	button := func(to int, label func() string, from, end func() float32, there func() bool, do func()) ui.Element {
		b := near(ui.ButtonBase(), pill).Label(label).Hidden(func() bool { return !there() })
		b.Style(s.Position(s.Absolute), s.Top(0), s.Bottom(0), s.HitSlop(0, pick[float32](to > 0, 12, 0), 0, 0), s.Left(func() s.Length { return s.Px(from()) }), s.Width(func() s.Length { return s.Px(end() - from()) }))
		b.OnClick(do)
		once(b, func() { f.arm(false) }, func(in bool) {
			if in {
				f.side.Set(to)
			} else if f.side.Peek() == to {
				f.side.Set(0)
			}
		})
		return b
	}
	middle := func() bool { return !f.settled() }
	says := func(what string) func() string {
		return func() string {
			if f.armed() {
				return f.name() + " " + f.asks()
			}
			return f.name() + " " + what
		}
	}
	e.Children(func() {
		zero, all := func() float32 { return 0 }, func() float32 { return wide }
		// In the middle the left half switches off. While it waits for the second press it is all of the switch.
		button(-1, says(f.off), zero, func() float32 { return pick[float32](f.armed(), wide, half) }, middle, func() { press(false) })
		right = button(1, func() string {
			switch {
			case f.armed() || middle():
				return says(f.on)()
			}
			return f.name()
		}, func() float32 { return pick[float32](middle(), half, 0) }, all, func() bool { return !(middle() && f.armed()) }, func() {
			press(ui.Untrack(func() bool { return middle() || f.at() == 0 }))
		})
		right.Role(ui.RoleSwitch).Checked(func() bool { return f.at() == 1 }).AccessMixed(middle)
	})
}
