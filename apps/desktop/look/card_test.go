package look

import (
	"fmt"
	"image"
	"math"
	"math/rand/v2"
	"os"
	"slices"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// TestCardGolden: the card follows the rule of the window. A page with something to do has its words beside the room, on one
// line at the left and at one of two heights. For the others the room has the card. The pages are of the same kind as in the
// window. The points of the picture tell where the words end.
func TestCardGolden(t *testing.T) {
	var highs []int
	low := math.Round(golden * (CardHeight - cardUsual))
	for _, l := range tongues {
		c, now := NewCard(l), time.Unix(1_000_000, 0)
		c.room.Calm, c.Calm, c.room.trace = true, true, &trace{}
		seen := map[string]bool{}
		for _, f := range append(frames(t), variants(t)...) {
			var bad problems
			c.Show(f.Status)
			now = c.rest(now)
			bad.add(c.shown.calm == words.For(l, f.Status).Idle, "the window and the card do not agree")
			at := c.at
			if c.shown.calm {
				bad.add(at == stand{seat{cardLeft, cornerY - lineSign/2, lineSign}, calmRoom}, "the state stands at %+v", at)
				bad = append(bad, c.hidden()...)
				if c.page.Help != nil {
					c.press("help")
					now = c.rest(now)
					bad.add(c.asks && len(c.taken) > 0, "no answer")
					bad = append(bad, c.hidden()...)
					c.press("help")
				}
				report(t, bad, "%v %s", l, f.Name)
				continue
			}
			top, bottom := at.sign.y, c.foot
			all := bottom - top
			highs = append(highs, int(all))
			own := golden * (CardHeight - float64(all))
			switch {
			case bottom >= cardFloor-1:
				bad.add(float64(top) <= low && top >= 16, "it fills the card from %.0f to %.0f", top, bottom)
			case all > cardFrom:
				bad.add(float64(top) == math.Round(golden*(CardHeight-cardBlock)), "%.0f px high, it begins at %.0f", all, top)
			default:
				bad.add(float64(top) == low, "%.0f px high, it begins at %.0f", all, top)
			}
			bad.add(math.Abs(float64(top)-own) <= 75, "it begins at %.0f, and by its own size at %.0f", top, own)
			bad.add(at.sign.x == cardLeft && bottom <= cardFloor && cardLeft+c.broad <= CardRoom.X, "it goes to %.0f, and at the right to %.0f", bottom, cardLeft+c.broad)
			if key := c.page.Title + c.page.Lead; !seen[key] && len(seen) < 12 {
				seen[key] = true
				img := ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw)
				last := 0
				for y := int(top); y < int(bottom); y++ {
					for x := int(CardRoom.X) - 1; x > last; x-- {
						if img.RGBAAt(x, y) != img.RGBAAt(2, 2) {
							last = x
							break
						}
					}
				}
				gap := int(cardLeft+c.broad) - last
				bad.add(gap > -3 && gap <= 16, "the words are seen up to %d, and end at %.0f", last, cardLeft+c.broad)
			}
			report(t, bad, "%v %s", l, f.Name)
		}
	}
	slices.Sort(highs)
	at := func(part float64) int { return highs[int(part*float64(len(highs)-1))] }
	t.Logf("%d pages, their heights: %d %d %d %d %d %d %d", len(highs), highs[0], at(.1), at(.25), at(.5), at(.75), at(.95), highs[len(highs)-1])
}

// TestCardLook: after a press on Calibrate the card tells where to look, also while the sync goes on.
func TestCardLook(t *testing.T) {
	for _, l := range tongues {
		for seen := range 2 {
			c, st := NewCard(l), frame(t, "ceiling/settled").Status
			c.Calm, c.room.Calm = true, true
			st.View.CanLook, st.View.Look.On, st.View.Look.Seen = true, true, seen
			c.Show(st)
			c.rest(time.Unix(1_000_000, 0))
			if !c.page.Synced || !c.shown.calm || len(c.page.Do) != 1 {
				t.Fatalf("%v: the page is %+v", l, c.page)
			}
			img, ink := ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw), 0
			for x := int(cardLeft+c.broad) + 12; x < int(c.ways(nil, ui.Rect{W: CardWidth, H: CardHeight}))-8; x++ {
				for y := cornerY - 14; y < cornerY+14; y++ {
					if img.RGBAAt(x, y) != img.RGBAAt(2, 2) {
						ink++
					}
				}
			}
			if ink < 200 && len(c.taken) == 0 {
				t.Errorf("%v: nothing tells %q", l, c.page.Do[0])
			}
		}
	}
}

// TestNoBoxOnTheRoom: words over the last line have nothing behind them that cuts the floor. Beside their own lines the room
// looks as it does without them, also while an answer opens, closes or turns back. The room goes beside an open answer.
func TestNoBoxOnTheRoom(t *testing.T) {
	check := func(c *Card) (bad problems) {
		all := ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw)
		room := ui.RenderDraw(CardWidth, CardHeight, 1, func(p *ui.Painter, r ui.Rect) {
			p.Fill(r, dark.Paper, 0)
			at := c.frame()
			c.picture(p, ui.Rect{X: r.X + at.X, Y: r.Y + at.Y, W: at.W, H: at.H})
		})
		n, at := 0, image.Rectangle{}
		for y := range cardFloor - 4 {
			for x := range CardWidth {
				if a, b := all.RGBAAt(x, y), room.RGBAAt(x, y); max(int(a.G)-int(b.G), int(b.G)-int(a.G)) > 6 &&
					!slices.ContainsFunc(c.taken, func(o box) bool { return o.hits(box{float64(x), float64(y), float64(x + 1), float64(y + 1)}, 1) }) {
					n, at = n+1, at.Union(image.Rect(x, y, x+1, y+1))
				}
			}
		}
		bad.add(n == 0, "%d points of the room are not as without the words, in %v", n, at)
		return
	}
	for _, l := range tongues {
		for _, name := range []string{"ceiling/settled", "three/settled", "four/settled", "ceiling/many", "ceiling/legacy", "empty/settled", "four/one-out"} {
			for _, floor := range []bool{false, true} {
				st := frame(t, name).Status
				if st.View.CanLook = true; floor {
					st.View.FloorChangeCM, st.View.FloorComparedToHeadset = -44, true
				}
				c := NewCard(l)
				c.Show(st)
				now := c.rest(time.Unix(1_000_000, 0))
				where := fmt.Sprintf("%v %s, floor %v", l, name, floor)
				report(t, check(c), "%s", where)
				if c.page.Help == nil {
					continue
				}
				c.press("help")
				for step := range 60 {
					if step == 8 || step == 13 {
						c.press("help") // a change of mind, and another one
					}
					now = now.Add(time.Second / 30)
					if c.Step(now) == Same {
						break
					}
					if l == words.Chinese && step%3 == 0 {
						report(t, check(c), "%s, picture %d", where, step)
					} else {
						ui.RenderDraw(CardWidth, CardHeight, .2, c.Draw)
					}
				}
				bad := check(c)
				bad.add(c.asks && len(c.taken) > len(c.page.Help.Do), "the answer is not there: %v", c.taken)
				for _, b := range c.taken {
					bad.add(b.right < float64(c.frame().X) && b.bottom-b.top <= 25, "the room begins at %.0f, and a line of words is %v", c.frame().X, b)
				}
				report(t, bad, "%s, open", where)
				c.press("help")
				c.rest(now)
				bad = check(c)
				bad.add(c.frame() == calmRoom, "closed, the room is at %v", c.frame())
				report(t, bad, "%s, closed", where)
			}
		}
	}
}

// hidden are the names in the room that lie under words of the card.
func (c *Card) hidden() (bad problems) {
	for i, n := range c.room.trace.names {
		for _, b := range c.taken {
			bad.add(!n.hits(b, -1), "%q is under the words", c.room.trace.texts[i])
		}
	}
	return
}

// TestCardArrives: whatever happens on the way, the card comes to the same picture as one on which nothing moves, and rests.
func TestCardArrives(t *testing.T) {
	var all []stories.Frame
	for _, name := range []string{"ceiling/settled", "ceiling/stream", "paused/passthrough", "ceiling/conflict", "ceiling/pushed", "four/settled", "ambiguous/refused", "ceiling/start", "ceiling/allow", "ceiling/recenter", "driver/blocked-both-running"} {
		all = append(all, frame(t, name))
	}
	for seed := range uint64(10) {
		t.Run(fmt.Sprint(seed), func(t *testing.T) {
			t.Parallel()
			r := rand.New(rand.NewPCG(seed, 1))
			l := tongues[seed%uint64(len(tongues))]
			moves, stands := NewCard(l), NewCard(l)
			stands.Calm, stands.room.Calm = true, true
			now := time.Unix(1_000_000, 0)
			for range 14 {
				for hops := 1 + r.IntN(3); hops > 0; hops-- {
					f, press := all[r.IntN(len(all))], []string{"", "", "", "settings", "devices", "help", "back"}[r.IntN(7)]
					moves.Show(f.Status)
					stands.Show(f.Status)
					for range r.IntN(12) {
						now = now.Add(time.Second / 30)
						if moves.Step(now) != Same {
							ui.RenderDraw(CardWidth, CardHeight, .2, moves.Draw)
						}
					}
					if press != "" {
						// It is pressed on the way to this page, as soon as something of it can be seen.
						for range 4 {
							now = now.Add(time.Second / 30)
							moves.Step(now)
							ui.RenderDraw(CardWidth, CardHeight, .2, moves.Draw)
						}
						moves.press(press)
						stands.rest(now)
						stands.press(press)
						if moves.asks != stands.asks || moves.sheet != stands.sheet {
							t.Errorf("%q: %s does not do the same on the way", moves.page.Title, press)
						}
					}
				}
				for _, c := range []*Card{moves, stands} {
					c.room.before.t = 2 * plays // what explains a step on the empty floors has its own end
					start := now
					if now = c.rest(now); now.Sub(start) > 4*time.Second {
						t.Errorf("%q: it needs %v to come to rest", c.page.Title, now.Sub(start))
					}
					clear(c.room.captions) // the better side of a name has a memory
					c.room.look()
					now = c.rest(now)
				}
				a, b := ui.RenderDraw(CardWidth, CardHeight, 1, moves.Draw), ui.RenderDraw(CardWidth, CardHeight, 1, stands.Draw)
				if n, at := differ(a, b); n > 0 {
					t.Errorf("%q: %d points are not as without a movement, the first at %v", moves.page.Title, n, at)
					if f := os.Getenv("DIFFERENT"); f != "" {
						save(t, f+"-a.png", a)
						save(t, f+"-b.png", b)
					}
				}
			}
		})
	}
}

// TestCardTargetsMove: on the way to another page a button is pressed where it is seen.
func TestCardTargetsMove(t *testing.T) {
	c, now := NewCard(words.English), time.Unix(1_000_000, 0)
	c.Show(frame(t, "ceiling/stream").Status)
	now = c.rest(now)
	c.Show(frame(t, "ceiling/conflict").Status)
	seen, pictures := 0, 0
	for c.Step(now) != Same {
		now = now.Add(time.Second / 30)
		img := ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw)
		pictures++
		for _, b := range c.targets {
			if b.Deed != words.StopRival {
				continue
			}
			seen++
			paper, y := img.RGBAAt(2, 2), int(b.Rect.Y+b.Rect.H/2)
			in, out := img.RGBAAt(int(b.Rect.X)+4, y), img.RGBAAt(int(b.Rect.X)-3, y)
			if c.words.comes() > .1 && in == paper || out != paper {
				t.Errorf("picture %d: the button is not at %v", pictures, b.Rect)
			}
		}
	}
	if seen < 4 || pictures > 40 {
		t.Errorf("%d pictures, %d with the button", pictures, seen)
	}
	// Nobody can press what goes.
	c.Show(frame(t, "ceiling/stream").Status)
	for c.Step(now) != Same {
		now = now.Add(time.Second / 30)
		ui.RenderDraw(CardWidth, CardHeight, .2, c.Draw)
		if slices.ContainsFunc(c.targets, func(b Target) bool { return b.Deed == words.StopRival }) {
			t.Fatal("a button of the last page can be pressed")
		}
	}
}

// TestCardFades: no picture of the card shows something at once that was not there before, neither another page nor an answer
// that opens or closes.
func TestCardFades(t *testing.T) {
	c, now := NewCard(words.Japanese), time.Unix(1_000_000, 0)
	st := frame(t, "ceiling/settled").Status
	c.Show(st)
	now = c.rest(now)
	press := func(id string) func() { return func() { c.press(id) } }
	say := func(x align.Say) func() { return func() { st := st; st.View.Say = x; c.Show(st) } } // nobody moves
	for i, do := range []func(){press("help"), press("help"), press("help"), say(align.Paused), say(align.Aligned), say(align.Joining), press("settings"), press("back"), say(align.Conflict), say(align.Aligned), press("settings"), press("back")} {
		was, sign, stood := ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw), c.at.sign, c.frame()
		middle := func(img *image.RGBA) int {
			return int(img.RGBAAt(int(sign.x+sign.size*.35), int(sign.y+sign.size*.35)).B)
		}
		do()
		c.Point("leave", 0, 0) // a button may answer at once
		start := now
		for c.Step(now) != Same {
			now = now.Add(time.Second / 30)
			grows := c.mark.changing()
			img, jumps := ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw), 0
			for y := 0; y < CardHeight; y += 2 {
				for x := 0; x < CardWidth; x += 2 {
					if x < cardLeft+lineSign+2 && y > cornerY-lineSign/2-2 && c.shown.calm && c.last.calm {
						continue // the sign grows
					}
					if a, b := int(img.RGBAAt(x, y).G), int(was.RGBAAt(x, y).G); a-b > 130 || b-a > 130 {
						jumps++
					}
				}
			}
			frame := c.frame()
			if jumps > 25 && frame == stood { // the room does not move
				t.Errorf("step %d, after %v: %d points come or go in one picture", i, now.Sub(start), jumps)
			}
			stood = frame
			if a, b := middle(was), middle(img); (a-b > 130 || b-a > 130) && !grows {
				t.Errorf("step %d, after %v: the sign goes from %d to %d in one picture", i, now.Sub(start), a, b)
			}
			was = img
		}
		if long := now.Sub(start); long < 100*time.Millisecond || long > 2*time.Second {
			t.Errorf("step %d takes %v", i, long)
		}
	}
}
