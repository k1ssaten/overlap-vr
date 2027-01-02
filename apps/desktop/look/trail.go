package look

import (
	"math"
	"slices"
	"strings"
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// The four things that a sync needs are four circles in the lower left corner, and each is as large as it is near. The one
// that is missing next is the largest, and its name stands beside it. Those that are there are smaller ticks. Those that come
// later are dots, each smaller than the one before it, so that they never look like the three equal dots of a menu. After a
// step all of them grow by one size. When nothing is missing, they come together into the tick of the state that takes their
// place: it is the same thing.
//
// Under the pointer all names show, and the room tells which part of it a step is. Nothing here can be pressed.

// How large the circles are, px.
const (
	stepNow, stepDone, stepNamed = 16, 12, 14 // the next one, one that is there, and all of them while all names show
	stepsHigh                    = 20
)

var stepsLater = [...]float32{8, 6, 4}

// How far they are from each other, px.
const (
	afterDone, afterDot  = 6, 7
	beforeName           = 7
	afterName, afterEach = 10, 14 // after the only name, and after each of all names
)

// feel is how the row moves. Its circles have springs: they go a little too far and come back once. The words only fade.
var feel = struct {
	circle, tick ui.SpringOptions
	beyond       float64       // a circle that comes from far away goes at most so much too far, px, and does not reach its name
	late         time.Duration // each circle begins so much after its neighbour
	name, named  time.Duration // a name waits until the circles make room for it: after a step, and under the pointer
	comes, goes  time.Duration // how long it fades
	gather       time.Duration // the way of a circle to the first one
	pops         time.Duration // then the tick grows from this part of its size, and sets off with this speed, per second
	from, speed  float32
}{
	circle: ui.SpringOptions{Duration: 270 * time.Millisecond, Bounce: 1 - .56, Precision: .05},
	tick:   ui.SpringOptions{Duration: 180 * time.Millisecond, Bounce: 1 - .46, Precision: .05},
	beyond: 5,
	late:   20 * time.Millisecond,
	name:   140 * time.Millisecond, named: 60 * time.Millisecond,
	comes: 160 * time.Millisecond, goes: 90 * time.Millisecond,
	gather: 210 * time.Millisecond,
	pops:   270 * time.Millisecond, from: .78, speed: 11,
}

// springs is the spring of a circle for its way, px.
func springs(way float32) ui.SpringOptions {
	o := feel.circle
	if far := math.Log(float64(abs(way)) / feel.beyond); far > 0 {
		o.Bounce = min(o.Bounce, 1-far/math.Hypot(math.Pi, far))
	}
	return o
}

// gathers begins slowly, a little the other way, and gets faster until the circle is there.
func gathers(t float32) float32 { return t * t * (1.35*t - .35) }

// What a circle looks like.
const (
	aDot = iota
	aRing
	aCore
	aTick
	aFault
	looks
)

// step is one circle, and the names that it has had last: one that goes stays where it was.
type step struct {
	x, size *ui.Animated // its left edge and its width
	looks   [looks]*ui.Animated
	names   [3]stepWord
}

type stepWord struct {
	text   string
	strong bool
	at     float32
	line   *ui.TextLayout
	part   *ui.Animated
}

// Where the row is.
const (
	rowGone  = iota
	rowSteps // it tells the steps
	rowOne   // its circles have come together, or are on their way
)

// trail is the row of the steps.
type trail struct {
	w    *Window
	at   *ui.Memo[layout]
	calm func() bool
	row  ui.Element // paints it
	grip ui.Element // takes the pointer and the keyboard

	mode  *ui.Signal[int]
	holds *ui.Memo[bool] // the circles are on their way into one, so the sign of the state waits
	begun bool
	parts bool // they have come out of the sign
	links []words.Link
	steps [4]step
	here  *ui.Animated // 1: it can be seen
	pop   *ui.Animated // how much larger the first circle is as the tick of the state, px
	focus int          // the step that is missing

	open       *ui.Signal[bool] // all names show
	over, keys bool
	stop       func()
	wide       *ui.Signal[float32] // how wide it is now
	most, all  float32             // the same with the longest name, and with all of them
	plan       [4]ui.Rect          // where each step comes to
}

// links are the steps of a page that has them. A page about how well the two worlds fit has none.
func (w *Window) links(calm func() bool) []words.Link {
	i, p := w.inks.Get(), w.page.Get()
	if p.Synced || !i.empty && i.person && i.one || calm() || len(p.Links) != len(trail{}.steps) {
		return nil
	}
	return p.Links
}

func (w *Window) newTrail(at *ui.Memo[layout], calm func() bool) *trail {
	still := func(v float32) *ui.Animated { return ui.NewAnimated(v, ui.Animation{}) }
	t := &trail{w: w, at: at, calm: calm, here: still(0), pop: still(0), mode: ui.NewSignal(rowGone).OwnedWrite(), open: ui.NewSignal(false).OwnedWrite(), wide: ui.NewSignal[float32](0).OwnedWrite(), stop: func() {}}
	all := []*ui.Animated{t.here, t.pop}
	for i := range t.steps {
		x := &t.steps[i]
		x.x, x.size = still(0), still(0)
		for k := range x.looks {
			x.looks[k] = still(0)
			all = append(all, x.looks[k])
		}
		for k := range x.names {
			x.names[k].part = still(0)
			all = append(all, x.names[k].part)
		}
		all = append(all, x.x, x.size)
	}
	t.holds = ui.NewMemo(func() bool {
		return t.mode.Get() == rowOne && slices.ContainsFunc(all, func(a *ui.Animated) bool { return !a.Settled() })
	})
	w.trail = t

	ui.Box().Style(s.Grow(1), s.MinWidth(0), s.Height(stepsHigh)).Children(func() {
		t.row = ui.Box().Style(s.Position(s.Absolute), s.Left(0), s.Right(0), s.Top(0), s.Height(stepsHigh)).IgnoreInput(true).AccessHidden(true).Draw(t.draw)
		ui.Show(func() bool { return w.links(calm) != nil }, t.takes)
	})
	ui.Effect(func() { t.aim() })
	ui.Watch(t.holds.Get, func(on, _ bool) {
		if !on && t.mode.Peek() == rowOne {
			w.mark.t = w.mark.goal() // the steps were the way to it
			w.badge.Repaint()
		}
	})
	ui.Effect(func() {
		t.holds.Get()
		for _, a := range all {
			a.Get()
		}
		t.row.Repaint()
	})
	ui.OnCleanup(func() {
		t.stop()
		if w.trail == t {
			w.trail = nil
		}
	})
	return t
}

// takes lies over the row while it tells the steps.
func (t *trail) takes() {
	w := t.w
	t.grip = near(ui.Box(), pill).Role(ui.RoleList).Focusable().Style(s.Height(stepsHigh), s.HitSlop(6), s.Width(func() s.Length { return s.Px(t.wide.Get()) }))
	t.grip.AccessChildren(func(add func(ui.AccessChild)) {
		for i, x := range t.links {
			add(ui.AccessChild{Key: uint64(i), Role: ui.RoleListItem, Label: x.Name + ": " + x.Text, Bounds: t.plan[i]})
		}
	})
	t.grip.OnHover(func(in bool) {
		t.stop()
		if in {
			t.opens(true, t.keys)
			return
		}
		w.lit(0)
		t.stop = w.c.After(lingers, func() { t.opens(false, t.keys) })
	})
	t.grip.OnPointerMove(func(x, _ float32) {
		i := 0
		for i+1 < len(t.plan) && x >= (t.plan[i].X+t.plan[i].W+t.plan[i+1].X)/2 {
			i++
		}
		w.lit(i + 1)
	})
	ui.Watch(t.grip.FocusVisible, func(on, _ bool) { t.opens(t.over, on) })
	ui.OnCleanup(func() {
		t.stop()
		t.opens(false, false)
	})
}

// opens shows all names, for the pointer or for the keyboard.
func (t *trail) opens(over, keys bool) {
	t.over, t.keys = over, keys
	t.open.Set(over || keys)
}

// lit shows which part of the room a step is.
func (w *Window) lit(part int) {
	w.room.Lit(part)
	w.moved()
}

// aim finds out how the row has to be, and lets it go there from where it is.
func (t *trail) aim() {
	l, now := t.w.lang.Peek(), t.at.Get()
	links, calm, synced, open := t.w.links(t.calm), t.calm(), t.w.page.Get().Synced, t.open.Get()
	still, was, mode := !t.begun || t.w.stale, t.mode.Peek(), rowGone
	t.begun = true
	switch {
	case links != nil:
		mode, t.links = rowSteps, slices.Clone(links)
	case calm && synced:
		mode = rowOne
	}
	held := ui.Untrack(t.holds.Get)
	t.mode.Set(mode)

	goes := func(a *ui.Animated, to float32, by ui.Animation) {
		switch {
		case still:
			a.Jump(to)
		case a.Target() != to:
			a.Animate(to, by)
		}
	}
	if mode == rowGone {
		if was == rowOne && !held {
			t.here.Jump(0) // the sign of the state has taken its place
		}
		goes(t.here, 0, travel(turning/2))
		return // it goes as it is
	}
	// The page can change in two parts. What stood there in the last picture is what counts.
	out := mode == rowSteps && !still && t.w.desk != nil && t.w.desk.one
	if t.parts = out || t.parts && was == rowSteps && mode == rowSteps; out && was != rowSteps {
		t.w.mark.t = 0 // nobody sees the sign now
		if t.here.Peek() == 0 {
			t.gather(func(a *ui.Animated, to float32, _ ui.Animation) { a.Jump(to) })
			t.here.Jump(1)
		}
	}
	switch gone := t.here.Peek() == 0; {
	case still || gone && mode == rowOne:
		still = true
		t.here.Jump(1)
	default:
		still = gone
		if t.here.Target() != 1 {
			t.here.Animate(1, travel(turning))
		}
	}
	if mode == rowOne {
		t.gather(goes)
		return
	}
	goes(t.pop, 0, ui.Animation{Spring: feel.circle})

	last := t.focus
	bad := func(x words.Link) bool { return x.State == words.Bad }
	if t.focus = slices.IndexFunc(links, bad); t.focus < 0 {
		t.focus = slices.IndexFunc(links, func(x words.Link) bool { return x.State == words.Now })
	}
	name := func(i int, strong bool) (string, *ui.TextLayout) {
		// The stations have the short name in the picture too.
		text := strings.TrimPrefix(links[i].Name, "ベース")
		return text, t.w.c.ShapeText(text, s.Of(face(l), s.FontSize(13), s.FontWeight(pick(strong, s.Semibold, s.Regular))), 0)
	}
	// How wide the row gets decides if there is room for all names, and where the colors of the room are explained.
	each, longest := float32(0), float32(0)
	for i := range links {
		_, a := name(i, true)
		each, longest = each+stepNamed+beforeName+a.Width+afterEach, max(longest, a.Width)
	}
	t.all, t.most = each-afterEach, 3*(stepNow+afterDot)+stepNow+beforeName+longest+afterName
	open = open && t.all <= now.size.Width-2*now.edge

	at := float32(0)
	for i, x := range links {
		a, strong := &t.steps[i], x.State == words.Bad || x.State == words.Now
		size, look, after := float32(stepNow), aCore, float32(afterDot)
		switch {
		case x.State == words.Bad:
			look = aFault
		case x.State == words.Done:
			size, look, after = stepDone, aTick, afterDone
		case x.State == words.Open:
			far := max(i-t.focus, t.focus-i, 1)
			size, look = stepsLater[min(far, len(stepsLater))-1], pick(open, aRing, aDot)
		}
		if open {
			size = stepNamed
		}
		far := i - min(last, len(links)-1)
		wait := time.Duration(1+max(far, -far)) * feel.late
		goes(a.x, at, ui.Animation{Spring: springs(at - a.x.Peek()), Delay: wait})
		goes(a.size, size, ui.Animation{Spring: feel.circle, Delay: wait})
		for k, part := range a.looks {
			goes(part, pick[float32](k == look, 1, 0), fades(feel.comes, 0))
		}
		t.plan[i] = ui.Rect{X: at, W: size, H: stepsHigh}
		if named := open || strong; !named {
			a.say("", nil, false, 0, 0, goes)
		} else {
			text, line := name(i, strong)
			t.plan[i].W += beforeName + line.Width
			a.say(text, line, strong, at+size+beforeName, pick(open, feel.named, feel.name), goes)
			after = pick[float32](open, afterEach, afterName)
		}
		at += t.plan[i].W + after
	}
	end := t.plan[len(t.plan)-1]
	t.wide.Set(end.X + end.W)
}

// gather lets the circles come together, the last one first, and then the tick grows to its size.
func (t *trail) gather(goes func(*ui.Animated, float32, ui.Animation)) {
	const all = len(t.steps)
	for i := range t.steps {
		x, first := &t.steps[i], statusSign*feel.from
		goes(x.x, pick(i == 0, 0, (first-stepDone)/2), ui.Animation{Duration: feel.gather, Delay: time.Duration(all-i) * feel.late, Ease: gathers})
		goes(x.size, pick(i == 0, first, stepDone), ui.Animation{Spring: feel.circle, Delay: time.Duration(all) * feel.late})
		for k, a := range x.looks {
			goes(a, pick[float32](k == aTick, 1, 0), fades(feel.comes, 0))
		}
		for k := range x.names {
			goes(x.names[k].part, 0, fades(feel.goes, 0))
		}
	}
	by := feel.tick
	if t.pop.Settled() {
		by.Velocity = statusSign * feel.speed
	}
	goes(t.pop, statusSign*(1-feel.from), ui.Animation{Spring: by, Delay: feel.pops})
}

// fades is for what only gets lighter or darker.
func fades(d, wait time.Duration) ui.Animation {
	return ui.Animation{Duration: d, Delay: wait, Ease: ui.Linear}
}

// say gives a step its name at a place. Another one that is there goes where it stands.
func (x *step) say(text string, line *ui.TextLayout, strong bool, at float32, wait time.Duration, goes func(*ui.Animated, float32, ui.Animation)) {
	free, found := 0, false
	for i := range x.names {
		n := &x.names[i]
		if text != "" && n.text == text && n.strong == strong && abs(n.at-at) < .5 {
			free, found = i, true
			n.line = line
			continue
		}
		goes(n.part, 0, fades(feel.goes, 0))
		if !found && n.part.Peek() < x.names[free].part.Peek() {
			free = i
		}
	}
	if text == "" {
		return
	}
	n := &x.names[free]
	if !found {
		n.part.Jump(0)
		n.text, n.line, n.strong, n.at = text, line, strong, at
	}
	goes(n.part, 1, fades(feel.comes, wait))
}

func (t *trail) draw(p *ui.Painter, r ui.Rect) {
	here, mode := t.here.Peek(), t.mode.Peek()
	if here == 0 || mode == rowOne && !t.holds.Peek() {
		return
	}
	k, mid := inksOf(p), r.Y+r.H/2
	for i := len(t.steps) - 1; i >= 0; i-- { // the first one lies over the others
		x := &t.steps[i]
		left, size := x.x.Peek(), x.size.Peek()
		if i == 0 {
			size += t.pop.Peek()
		}
		size = max(0, size)
		at := left + size/2
		if i == 0 {
			at = min(at, statusSign/2)
		}
		for look, a := range x.looks {
			if part := here * a.Peek(); part > 0 {
				circleOf(p, look, float64(r.X+at), float64(mid), float64(size/2), k.at(part))
			}
		}
		// A name comes with its circle, and the next circle uncovers it, or covers it.
		from, to := r.X+left+size+beforeName/2, r.X+r.W
		if i+1 < len(t.steps) {
			to = r.X + t.steps[i+1].x.Peek() - beforeName/2
		}
		for _, n := range x.names {
			part := here * n.part.Peek()
			if part *= clamp32(1 - (n.at-left-size-beforeName)/16); part > 0 && to > from {
				p.Clip(ui.Rect{X: from, Y: r.Y, W: to - from, H: r.H}, 0, func() {
					p.Text(n.line, r.X+n.at, mid-n.line.Height/2, pick(n.strong, k.Ink, k.Soft).Alpha(part))
				})
			}
		}
	}
}

func clamp32(x float32) float32 { return max(0, min(1, x)) }

// circleOf draws a circle of the row, which has the radius r.
func circleOf(p *ui.Painter, look int, x, y, r float64, k *Inks) {
	ring := func(c s.Color) {
		p.StrokePath(new(ui.Path).Circle(float32(x), float32(y), float32(max(0, r-.75))), float32(math.Min(1.5, r)), c)
	}
	switch look {
	case aDot:
		dot(p, x, y, r, k.Faint)
	case aRing:
		ring(k.Faint)
	case aCore:
		ring(k.Blue)
		dot(p, x, y, r*.42, k.Blue)
	case aTick:
		dot(p, x, y, r, k.Ink)
		check(p, x, y, r, k.Paper)
	case aFault:
		exclaim(p, x, y, r, k)
	}
}
