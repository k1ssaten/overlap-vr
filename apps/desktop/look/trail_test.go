package look

import (
	"math/rand/v2"
	"slices"
	"testing"
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// onSteps puts the pointer on a step, from 0. -1 takes it away.
func (p *player) onSteps(i int) {
	t := p.win.trail
	if i < 0 || t == nil || t.mode.Peek() != rowSteps {
		p.MoveTo(ui.Point{X: 300, Y: 60})
		return
	}
	at := t.grip.LayoutBounds()
	p.MoveTo(ui.Point{X: at.X + t.plan[i].X + 4, Y: at.Y + at.H/2})
}

// menu tells if three dots of one size stand at one distance from each other now, as the sign of a menu.
func (t *trail) menu() bool {
	type spot struct{ at, size float32 }
	var dots []spot
	for i := range t.steps {
		if x := &t.steps[i]; x.looks[aDot].Peek() > .5 {
			dots = append(dots, spot{x.x.Peek() + x.size.Peek()/2, x.size.Peek()})
		}
	}
	for i := 2; i < len(dots); i++ {
		a, b, c := dots[i-2], dots[i-1], dots[i]
		if near := func(x, y float32) bool { return abs(x-y) < .5 }; near(a.size, b.size) && near(b.size, c.size) && near(b.at-a.at, c.at-b.at) {
			return true
		}
	}
	return false
}

// TestTrail: the step that is missing is the largest and the only one with a name, a fault goes before it, and what comes
// later is smaller the later it comes. With the pointer there all names show, and none stands on another or on the colors.
func TestTrail(t *testing.T) {
	all, crowded := append(frames(t), variants(t)...), 0
	for _, l := range tongues {
		p := play(l, 968, 643, false)
		p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
		// The names have no room beside the colors at 700 px, with the narrow letters of Windows too.
		for _, size := range [][2]float32{{968, 643}, {700, 560}, {1500, 940}} {
			p.Resize(size[0], size[1])
			for _, f := range all {
				var bad problems
				p.onSteps(-1)
				p.show(f)
				p.Advance(time.Second / 2)
				row, d := p.win.trail, p.win.desk
				links := ui.Untrack(func() []words.Link { return p.win.links(d.calm) })
				if (row.mode.Peek() == rowSteps) != (links != nil) {
					t.Errorf("%v %v %s: the row is there: %v", l, size, f.Name, links == nil)
				}
				if links == nil {
					continue
				}
				for _, open := range []bool{false, true} {
					if open {
						p.onSteps(0)
						p.Advance(time.Second / 2)
					}
					end := float32(0)
					for i, x := range links {
						c := &row.steps[i]
						now, says := c.size.Peek(), slices.ContainsFunc(c.names[:], func(n stepWord) bool { return n.part.Peek() == 1 })
						wants := x.State == words.Bad || x.State == words.Now
						bad.add(says == (open || wants), "open %v: %s has a name: %v", open, x.Name, says)
						bad.add(c.x.Peek() >= end+afterDone || i == 0, "open %v: %s begins at %.1f, and the last one ends at %.1f", open, x.Name, c.x.Peek(), end)
						end = row.plan[i].X + row.plan[i].W
						switch {
						case open:
							bad.add(now == stepNamed, "open: %s has %.1f px", x.Name, now)
						case x.State == words.Bad || x.State == words.Now:
							bad.add(now == stepNow, "%s has %.1f px", x.Name, now)
						case x.State == words.Done:
							bad.add(now == stepDone, "%s has %.1f px", x.Name, now)
						default:
							bad.add(now >= 3.5 && now < stepDone, "%s has %.1f px", x.Name, now)
							if i > 0 && links[i-1].State != words.Done && links[i-1].State != words.Open {
								bad.add(now == stepsLater[0], "%s is the next one and has %.1f px", x.Name, now)
							}
						}
					}
					bad.add(!row.menu(), "open %v: it looks like a menu", open)
					grip := row.grip.LayoutBounds()
					bad.add(abs(grip.W-end) < .5 && grip.X+end <= size[0]-p.win.at.Peek().edge, "open %v: it takes %v and ends at %.1f", open, grip, end)
					key := d.legend.LayoutBounds()
					key.Y += d.raised.Peek() // without room for both the colors stand over the last line
					_, key.H = d.legend.MeasureWithin(key.W, unbounded)
					if key.H > 1 && key.Y+key.H > grip.Y && !(open && d.crowds.Peek()) {
						keyed, _ := d.legend.MeasureWithin(unbounded, unbounded)
						bad.add(grip.X+end+16 < key.X+key.W-keyed, "open %v: it ends at %.1f, on the colors", open, grip.X+end)
					}
					crowded += pick(open && d.crowds.Peek(), 1, 0)
				}
				report(t, bad, "%v %v %s", l, size, f.Name)
			}
		}
		p.Close()
	}
	if crowded == 0 {
		t.Error("the colors have room everywhere, so nothing has to give way")
	}
}

// TestTrailMoves: a circle goes a little too far and comes back, starts from where it is, and rests. No picture on the way
// looks like a menu, and at rest nothing is drawn.
func TestTrailMoves(t *testing.T) {
	way := []string{"ceiling/install", "ceiling/search", "ceiling/no-floor", "ceiling/stopped", "ceiling/fit", "ceiling/search", "ceiling/denied", "ceiling/install", "ceiling/fit"}
	dice := rand.New(rand.NewPCG(3, 9))
	for _, l := range tongues {
		p := play(l, 968, 643, false)
		p.show(frame(t, way[0]))
		row, beyond := p.win.trail, false
		places := func() (all []float32) {
			for i := range row.steps {
				all = append(all, row.steps[i].x.Peek(), row.steps[i].size.Peek())
			}
			return append(all, row.pop.Peek())
		}
		for _, name := range way[1:] {
			for n := range 4 {
				was := places()
				if n > 0 {
					row.opens(n < 3 && dice.IntN(3) > 0, false)
				} else {
					p.win.Show(frame(t, name).Status)
				}
				if now := places(); !slices.Equal(was, now) {
					t.Errorf("%v %s: the circles jump from %v to %v", l, name, was, now)
				}
				for range 1 + dice.IntN(12) {
					p.Frame()
					for i := range row.steps {
						x := row.steps[i].x
						beyond = beyond || !x.Settled() && x.Peek() > x.Target()+1 && x.Velocity() < 0
					}
					if row.menu() {
						t.Errorf("%v %s: on the way it looks like a menu", l, name)
					}
				}
			}
		}
		p.win.room.before.t = 2 * plays
		p.Advance(2 * time.Second)
		was := p.Stats().Frames
		p.Advance(5 * time.Second)
		if n := p.Stats().Frames - was; n > 0 || !beyond {
			t.Errorf("%v: %d pictures at rest, and a circle has come back: %v", l, n, beyond)
		}
		p.Close()
	}
}

// TestTrailFast: a step is over in less than half a second, and all names can be read 200 ms after the pointer has come. No
// circle goes so far that it covers its name.
func TestTrailFast(t *testing.T) {
	for _, l := range tongues {
		p := play(l, 968, 643, false)
		p.show(frame(t, "ceiling/search"))
		row := p.win.trail
		p.onSteps(1)
		for n := range 12 {
			p.Frame()
			for i := range row.steps {
				// Its circle stays before it.
				if x := &row.steps[i]; x.x.Peek()-row.plan[i].X > beforeName-1 && x.x.Target() == row.plan[i].X && x.names[0].part.Target()+x.names[1].part.Target()+x.names[2].part.Target() == 1 {
					t.Errorf("%v, picture %d: step %d goes %.1f px too far", l, n, i, x.x.Peek()-row.plan[i].X)
				}
			}
		}
		for i := range row.steps {
			x, seen := &row.steps[i], float32(0)
			for _, n := range x.names {
				if n.part.Target() == 1 {
					seen = n.part.Peek()
					if i+1 < len(row.steps) && row.steps[i+1].x.Peek()-beforeName/2 < n.at+n.line.Width-1 {
						t.Errorf("%v: the name of step %d is still covered", l, i)
					}
				}
			}
			if seen < .7 {
				t.Errorf("%v: step %d has %.0f %% of its name", l, i, 100*seen)
			}
		}
		p.onSteps(-1)
		p.Advance(2 * time.Second)
		p.win.Show(frame(t, "ceiling/no-floor").Status)
		p.Advance(480 * time.Millisecond)
		for i := range row.steps {
			if x := row.steps[i].x; abs(x.Peek()-x.Target()) > .5 {
				t.Errorf("%v: step %d is %.1f px away from its place", l, i, x.Peek()-x.Target())
			}
		}
		p.Close()
	}
}

// TestTrailBecomesTheSign: at the sync the circles come together into the tick of the state, then its words come, and in no
// picture there are two signs or none. After the sync they come out of it again.
func TestTrailBecomesTheSign(t *testing.T) {
	p := play(words.English, 968, 643, false)
	defer p.Close()
	p.show(frame(t, "ceiling/fit"))
	row, edge := p.win.trail, int(p.win.at.Peek().edge)
	const mid = 643 - lastLine
	// ink counts the dark points of the last line between two columns.
	ink := func(from, to int) (n int) {
		img := p.Image()
		for y := mid - 14; y < mid+14; y++ {
			for x := from; x < to; x++ {
				if c := img.RGBAAt(x, y); int(c.R)+int(c.G)+int(c.B) < 240 {
					n++
				}
			}
		}
		return
	}
	full, few := 190, 60 // a disc of 20 px has 314, and a tick
	p.win.Show(frame(t, "ceiling/settled").Status)
	most, taken := float32(0), false
	for n := range 60 {
		p.Frame()
		sign, said := ink(edge-3, edge+26), ink(edge+statusFrom, edge+140)
		at := time.Duration(n+1) * time.Second / 60
		most = max(most, row.pop.Peek()+row.steps[0].size.Peek())
		if at < feel.pops && row.steps[3].x.Peek() < edge2(row) && said > 0 {
			t.Errorf("%v: the words are there before the tick", at)
		}
		if at < feel.pops-20*time.Millisecond {
			if c := p.Image(); c.RGBAAt(edge+statusSign/2, mid-9) != c.RGBAAt(2, 300) {
				t.Errorf("%v: the sign is there before the circles", at)
			}
		}
		if at > feel.pops+50*time.Millisecond && sign < full || sign < few {
			t.Errorf("%v: the sign has only %d dark points", at, sign)
		}
		taken = taken || !row.holds.Peek()
	}
	if most < 1.05*statusSign || most > 1.15*statusSign || !taken {
		t.Errorf("the tick grows to %.1f px, and the sign has taken its place: %v", most, taken)
	}
	if n := ink(edge+statusFrom, edge+140); n < 100 {
		t.Errorf("the words have %d dark points", n)
	}
	p.win.Show(frame(t, "ceiling/drift").Status)
	for n := range 40 {
		p.Frame()
		if sign := ink(edge-3, edge+26); sign < few {
			t.Errorf("back, picture %d: the first circle has %d dark points", n, sign)
		}
	}
	if x := row.steps[3].x; x.Peek() < 40 {
		t.Errorf("the last circle is still at %.1f", x.Peek())
	}
}

// edge2 is where a circle does not cover the words of the state any more.
func edge2(t *trail) float32 { return statusFrom - t.steps[3].size.Peek() }

// TestTrailLights: a step under the pointer keeps the color of its part of the room, and all else steps back. A part that is
// not there changes nothing, and without the pointer all of it comes back.
func TestTrailLights(t *testing.T) {
	p := play(words.English, 968, 643, false)
	defer p.Close()
	glows := func() glow { p.Advance(time.Second); return p.win.room.glow }
	want := func(all ...int) glow {
		g := glow{dimmed, dimmed, dimmed, dimmed, dimmed, dimmed}
		for _, i := range all {
			g[i] = 1
		}
		return g
	}
	for name, parts := range map[string][4]glow{
		"ceiling/fit":      {want(ofSteamVR), want(ofHeadset, ofPerson), want(ofStations), want(ofSteamVR, ofHeadset, ofBoth)},
		"ceiling/no-floor": {want(ofSteamVR), want(ofHeadset, ofPerson), bright, want(ofSteamVR, ofHeadset, ofBoth)},
		"ceiling/search":   {want(ofSteamVR), bright, bright, bright},
		"ceiling/install":  {bright, bright, bright, bright},
		"ceiling/stopped":  {bright, want(ofHeadset, ofPerson), want(ofStations), bright},
	} {
		p.onSteps(-1)
		p.show(frame(t, name))
		p.onSteps(0)
		p.Advance(time.Second / 2)
		for i, x := range parts {
			p.onSteps(i)
			if now := glows(); now != x {
				t.Errorf("%s, step %d: %v, not %v", name, i, now, x)
			}
		}
		p.onSteps(-1)
		if now := glows(); now != bright {
			t.Errorf("%s: %v stays", name, now)
		}
	}
	// The page goes away under the pointer.
	p.show(frame(t, "ceiling/fit"))
	p.onSteps(2)
	p.Advance(time.Second)
	p.win.Show(frame(t, "ceiling/settled").Status)
	if now := glows(); now != bright || p.win.trail.open.Peek() {
		t.Errorf("after the sync: %v, open: %v", now, p.win.trail.open.Peek())
	}
}

// TestTrailIsNoButton: the pointer keeps its shape, the keyboard opens the names, and a screen reader hears all four steps
// with their states, also while their names do not show.
func TestTrailIsNoButton(t *testing.T) {
	for _, l := range tongues {
		p := play(l, 968, 643, false)
		p.UseScreenReader()
		p.show(frame(t, "ceiling/search"))
		p.Advance(time.Second)
		for _, x := range p.win.page.Peek().Links {
			if _, ok := p.AccessByRole(ui.RoleListItem, x.Name+": "+x.Text); !ok {
				t.Errorf("%v: nobody hears %q", l, x.Name)
			}
		}
		p.onSteps(1)
		p.Frame()
		if c := p.Cursor(); c != s.CursorDefault {
			t.Errorf("%v: the pointer is a %v", l, c)
		}
		p.Advance(time.Second)
		if p.onSteps(-1); !p.win.trail.open.Peek() {
			t.Errorf("%v: the names go as soon as the pointer slips off", l)
		}
		if p.Advance(time.Second); p.win.trail.open.Peek() {
			t.Errorf("%v: the names stay without the pointer", l)
		}
		for range 20 {
			if p.Key(0, ui.KeyTab); p.win.trail.grip.Focused() {
				break
			}
		}
		if p.Advance(time.Second); !p.win.trail.open.Peek() {
			t.Errorf("%v: the keyboard does not open the names", l)
		}
		p.Close()
	}
}

// TestTrailAtAHighZoom: where all names have no room, the row stays as it is, and it never goes over the edge.
func TestTrailAtAHighZoom(t *testing.T) {
	closed := 0
	for _, l := range tongues {
		for _, size := range [][2]float32{{600, 500}, {420, 500}, {360, 300}} {
			p := play(l, size[0], size[1], false)
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			p.show(frame(t, "ceiling/no-floor"))
			for i := range 3 {
				if i > 0 {
					p.win.trail.opens(i == 1, i == 2)
				}
				p.Advance(time.Second)
				if at := p.win.trail.grip.LayoutBounds(); at.X+at.W > size[0]-p.win.at.Peek().edge+.5 {
					t.Errorf("%v %v: the row takes %v", l, size, at)
				}
			}
			closed += pick(p.win.trail.steps[0].size.Peek() != stepNamed, 1, 0)
			p.Close()
		}
	}
	if closed == 0 {
		t.Error("all names have room everywhere")
	}
}
