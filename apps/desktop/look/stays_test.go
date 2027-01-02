package look

import (
	"fmt"
	"image"
	"math"
	"slices"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// strays counts the points of a picture that are darker than in every picture at rest, on light paper. Where words only fade
// at their places there is none. Words that fade somewhere else, on others or at the edge of the window, are such points.
func strays(now *image.RGBA, rest ...*image.RGBA) (n int, at image.Rectangle) {
	for i := 0; i < len(now.Pix); i += 4 {
		dark := uint8(255)
		for _, r := range rest {
			dark = min(dark, r.Pix[i+1])
		}
		if int(now.Pix[i+1])+24 < int(dark) {
			x, y := i%now.Stride/4, i/now.Stride
			n, at = n+1, at.Union(image.Rect(x, y, x+1, y+1))
		}
	}
	return
}

// still leaves only what fades: the room, the sign and the steps move by design.
func (p *player) still() {
	none := func(*ui.Painter, ui.Rect) {}
	p.win.canvas.DrawOver(func(p *ui.Painter, r ui.Rect) { p.Fill(r, inksOf(p).Paper, 0) }) // it still tells its colors
	p.win.badge.Draw(none)
	p.win.trail.row.Draw(none)
}

// film takes the pictures of the next frames.
func (p *player) film(n int) (out []*image.RGBA) {
	for range n {
		p.Frame()
		out = append(out, p.Image())
	}
	return
}

const fadeFrames = 20 // pictures: longer than words need to go and others to come

// TestNoGhosts: what opens and closes fades where it stands. It never lies on other words and never leaves the window, also if
// it is closed while it opens, or the other way round.
func TestNoGhosts(t *testing.T) {
	calm, search := frame(t, "ceiling/settled"), frame(t, "ceiling/search")
	for _, f := range []*stories.Frame{&calm, &search} {
		f.Status.Update = engine.Update{PC: "0.13.7", Stage: "ready", News: news}
	}
	for _, l := range tongues {
		for _, size := range [][2]float32{{980, 660}, {787, 545}, {480, 640}} {
			if size[0] < 980 && l != words.Japanese {
				continue // it is the longest
			}
			var bad problems
			p := playGray(l, size[0], size[1])
			look := func(name string, f stories.Frame, turn func(open bool)) {
				p.show(f)
				p.still()
				p.Advance(time.Second)
				shut := p.Image()
				turn(true)
				all := p.film(fadeFrames)
				p.Advance(time.Second)
				open := p.Image()
				n, _ := strays(open, shut)
				bad.add(n > 100, "%s: nothing opens", name)
				turn(false)
				all = append(all, p.film(fadeFrames)...)
				for _, wait := range []int{4, 9} { // a change of mind on the way
					turn(true)
					all = append(all, p.film(wait)...)
					turn(false)
					all = append(all, p.film(3)...)
					turn(true)
					all = append(all, p.film(wait)...)
					turn(false)
					all = append(all, p.film(fadeFrames)...)
				}
				p.Advance(time.Second)
				n, _ = strays(p.Image(), shut)
				bad.add(n == 0, "%s: it does not close", name)
				for i, now := range all {
					n, at := strays(now, shut, open)
					bad.add(n == 0, "%s: %d points of picture %d stand where nothing is, in %v", name, n, i, at)
				}
			}
			look("help", calm, func(open bool) { p.win.asks.Set(open) })
			if size[0] < 660 {
				continue // the news are opened with a press there, and the page can scroll
			}
			for name, f := range map[string]stories.Frame{"news": calm, "news of a page": search} {
				p.show(f)
				button, other := p.win.page.Peek().Offer.Button.Text, sheetWords[l].settings
				p.Focus(other)
				look(name, f, func(open bool) { p.Focus(pick(open, button, other)) })
			}
			report(t, bad, "%v %v", l, size)
			p.Close()
		}
	}
}

// TestNoGhostsBetweenPages is the same for the parts of the window that one state has and the next one has not.
func TestNoGhostsBetweenPages(t *testing.T) {
	type parts struct{ idle, told, note, offer, help, both bool }
	var kinds []stories.Frame
	var seen []parts
	p := play(words.Chinese, 980, 660, false)
	defer p.Close()
	all := frames(t)
	for _, f := range all {
		if f.Name == "" {
			continue
		}
		p.show(f)
		g, i := p.win.page.Peek(), p.win.inks.Peek()
		x := parts{p.win.idle.Peek(), told(g) != "", g.Note != nil, g.Offer != nil, g.Help != nil, i.one && i.person && !i.empty}
		if !slices.Contains(seen, x) {
			seen, kinds = append(seen, x), append(kinds, f)
		}
	}
	if len(kinds) < 6 {
		t.Fatalf("only %d kinds of pages", len(kinds))
	}
	for _, size := range [][2]float32{{980, 660}, {480, 640}} {
		var bad problems
		p := playGray(words.Japanese, size[0], size[1])
		p.show(kinds[0])
		p.still()
		for _, a := range kinds {
			for _, b := range kinds {
				p.show(a)
				was, key := p.Image(), keyOf(p.win.page.Peek())
				p.win.Show(b.Status)
				if a.Name == b.Name || size[0] < 660 && key == keyOf(p.win.page.Peek()) {
					continue // in a page that scrolls, more words push the others down at once
				}
				all := p.film(10) // all that goes has gone by then
				p.Advance(2 * time.Second)
				then := p.Image()
				for i, now := range all {
					n, at := strays(now, was, then)
					bad.add(n <= 12, "%s to %s: %d points of picture %d stand where nothing is, in %v", a.Name, b.Name, n, i, at)
				}
			}
		}
		report(t, bad, "%v", size)
		p.Close()
	}
}

// TestNoGhostsOnTheCard: the answer on the card in SteamVR fades where it stands too.
func TestNoGhostsOnTheCard(t *testing.T) {
	for _, l := range tongues {
		var bad problems
		c, now := NewCard(l), time.Unix(1_000_000, 0)
		c.Show(frame(t, "ceiling/settled").Status)
		now = c.rest(now)
		// The room moves by design, so the words are drawn once more without it.
		draw := func() *image.RGBA {
			return ui.RenderDraw(CardWidth, CardHeight, 1, func(p *ui.Painter, r ui.Rect) {
				c.Draw(p, r)
				p.Fill(ui.Rect{X: r.X, Y: r.Y, W: r.W, H: cardFloor}, dark.Paper, 0)
				(&pen{Card: c, p: p, r: r, k: &dark, a: c.shown, aside: c.aside}).over(r)
			})
		}
		rest, moves := []*image.RGBA{draw()}, []*image.RGBA{}
		for _, wait := range []int{0, 0, 3, 3, 0} {
			c.press("help")
			for range 12 {
				now = now.Add(time.Second / 60)
				c.Step(now)
				moves = append(moves, draw())
				if wait--; wait == 0 {
					break
				}
			}
			if wait < 0 {
				now = c.rest(now)
				rest = append(rest, draw())
			}
		}
		for i, x := range moves {
			n, at := strays(x, rest...)
			bad.add(n <= 12, "%d points of picture %d stand where nothing is, in %v", n, i, at)
		}
		report(t, bad, "%v", l)
	}
}

// TestStaysAfterAnAddress: a note that the page of the address takes away, at rest or on its way out, holds nothing back.
func TestStaysAfterAnAddress(t *testing.T) {
	for _, goes := range []bool{false, true} {
		p := play(words.English, 980, 660, false)
		p.show(frame(t, "ceiling/legacy"))
		note := p.win.page.Peek().Note.Text
		if goes {
			p.win.Show(frame(t, "empty/settled").Status)
			p.film(3)
		}
		p.win.typing.Set(true)
		p.Advance(time.Second)
		if p.HasText(note) {
			t.Errorf("goes %v: the note stands beside the address", goes)
		}
		p.win.typing.Set(false)
		p.show(frame(t, "empty/settled"))
		if text := told(p.win.page.Peek()); text == "" || !p.HasText(text) || p.HasText(note) {
			t.Errorf("goes %v: %q does not take the place of the note", goes, text)
		}
		p.Close()
	}
}

// TestTheRoomGoesAside: the answer in the window lies on nothing, because the room goes beside it when somebody presses the
// question. The news of an update come when the pointer only rests on the button, and nothing moves the room then. It gives way
// to each of their lines. The words below what opens are as clear as before.
func TestTheRoomGoesAside(t *testing.T) {
	f := frame(t, "four/settled")
	f.Status.Update = engine.Update{PC: "0.13.7", Stage: "ready", News: news}
	f.Status.View.CanLook = true
	f.Status.View.FloorChangeCM, f.Status.View.FloorComparedToHeadset = -44, true
	for _, l := range tongues {
		for _, size := range [][2]float32{{980, 660}, {787, 545}} {
			var bad problems
			p := play(l, size[0], size[1], false)
			p.show(f)
			d, at, page := p.win.desk, p.win.at.Peek(), p.win.page.Peek()
			note, button := whole(l, page.Note.Text), page.Offer.Button.Text
			away := func() { p.MoveTo(ui.Point{X: size[0] - 60, Y: size[1] / 2}) }
			away()
			p.Advance(time.Second)
			ink := func() (n int) {
				r, ok := p.Find(note)
				bad.add(ok, "there is no note")
				img := p.Image()
				for y := int(r.Y); y < int(r.Y+r.H); y++ {
					for x := int(r.X); x < int(r.X+r.W); x++ {
						if img.RGBAAt(x, y).G < 0x90 {
							n++
						}
					}
				}
				return
			}
			alone := ink()
			clear := func(what string) {
				now := ink()
				bad.add(now > alone*95/100 && now < alone*105/100, "%s: the note has %d points, and alone %d", what, now, alone)
			}
			// hovers rests on the button, or only passes, and looks at each picture.
			hovers := func(what string) {
				cam := p.win.room.cam
				still := func(frames int) {
					for range frames {
						p.Frame()
						p.Image()
						bad.add(p.win.room.cam == cam, "%s: the news move the room", what)
					}
				}
				for _, rests := range []int{2, 4, 14, 3, 60} {
					p.Hover(button)
					still(rests)
					if rests == 60 {
						bad.add(p.HasText(page.Offer.News[0]), "%s: there are no news", what)
						clear(what + ", with the news")
						for _, x := range append(slices.Clone(page.Offer.News), page.Offer.Then) {
							r, ok := p.Find(whole(l, x))
							o := d.picture.LayoutBounds()
							bad.add(ok && slices.ContainsFunc(p.win.room.kept, func(b box) bool {
								return b.top <= float64(r.Y-o.Y)+1 && b.bottom >= float64(r.Y-o.Y)+15 && b.right >= float64(r.X+r.W-o.X)-20 // no line fills all of its width
							}), "%s: the room does not give way to %q", what, x)
						}
					}
					away()
					still(pick(rests == 60, 60, 5))
				}
				bad.add(!p.HasText(page.Offer.News[0]), "%s: the news stay", what)
				clear(what + ", after the news")
			}
			hovers("closed")
			for _, open := range []bool{true, false} {
				p.win.asks.Set(open)
				p.Advance(2 * time.Second)
				bad.add(d.left.Peek() == pick(open, at.split-at.edge, 0), "open %v: the room begins at %.0f", open, d.left.Peek())
				bad.add(d.over.LayoutBounds().H > 0 == open && (!open || d.over.LayoutBounds().X+d.over.LayoutBounds().W-overPad < at.split), "open %v: the answer stands at %v", open, d.over.LayoutBounds())
				clear(fmt.Sprint("open ", open))
				if open {
					hovers("the answer is open")
				}
			}
			report(t, bad, "%v %v", l, size)
			p.Close()
		}
	}
}

// TestAColumnOfWords: nothing of the room is left between its lines and beside a short one among longer ones, and a pole ends
// where it comes to the first of them.
func TestAColumnOfWords(t *testing.T) {
	all := column([]box{{0, 60, 200, 80}, {0, 0, 120, 20}, {0, 30, 90, 50}, {0, 100, 70, 120}})
	for _, x := range []struct {
		x, y float64
		free bool
	}{{60, 25, false}, {60, 90, false}, {110, 40, false}, {150, 40, true}, {150, 10, true}, {150, 110, true}, {190, 70, false}} {
		if free := !slices.ContainsFunc(all, func(b box) bool { return b.hits(box{x.x, x.y, x.x, x.y}, 0) }); free != x.free {
			t.Errorf("%v, %v is free: %v, in %v", x.x, x.y, free, all)
		}
	}
	b := box{0, 100, 50, 120}
	for _, x := range []struct {
		from, to spot
		far      float64
		ok       bool
	}{{spot{x: 20}, spot{x: 20, y: 200}, .5, true}, {spot{x: 60}, spot{x: 60, y: 200}, 0, false}, {spot{x: 20}, spot{x: 20, y: 90}, 0, false}, {spot{x: 20, y: 110}, spot{x: 20, y: 200}, 0, true}, {spot{x: 100, y: 110}, spot{x: 0, y: 110}, .5, true}} {
		if far, ok := b.met(x.from, x.to); ok != x.ok || ok && math.Abs(far-x.far) > 1e-9 {
			t.Errorf("from %v to %v: %v %v", x.from, x.to, far, ok)
		}
	}
}
