package look

import (
	"bytes"
	"fmt"
	"image"
	"image/draw"
	"maps"
	"math"
	"math/rand/v2"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// block is what can be seen of the sign and the words beside the room, measured from the words themselves.
func (p *player) block(size [2]float32) (b box, ok bool) {
	title, ok := p.title()
	if !ok {
		return
	}
	l, at := p.win.at.Peek(), boxOf(title.UnclippedBounds)
	b = box{at.left, at.top - signGap - signSize, at.right, at.bottom}
	corner := float64(size[1] - footHigh) // the last line belongs to all pages
	if d := p.win.desk; d.tail.LayoutBounds().H > 0 {
		corner = float64(d.tail.LayoutBounds().Y)
	}
	for _, a := range p.leaves() {
		x := boxOf(a.UnclippedBounds)
		if x.top >= at.top && x.bottom <= corner+.5 && x.right <= float64(l.split) && a.Role != ui.RoleImage {
			b.right, b.bottom = max(b.right, x.right), max(b.bottom, x.bottom)
		}
	}
	return b, true
}

// TestGolden: all pages with something to do begin on one line at the left, and at one of two heights, by their own height.
// Each of the two places has the proportion of the golden section for a block of the usual size, so no page is far from the
// place that its own size would give it. Nothing scrolls. Only a page with nothing to do gives the room all of the window.
func TestGolden(t *testing.T) {
	all := append(frames(t), variants(t)...)
	pages, near, longest := 0, 0, 0.
	for _, l := range tongues {
		p := play(l, 968, 643, false)
		p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
		for _, size := range [][2]float32{{968, 643}, {900, 640}, {1500, 940}} {
			p.Resize(size[0], size[1])
			w, h := float64(size[0]), float64(size[1])
			left := math.Round(golden * (golden*w - usualWide))
			for _, f := range all {
				var bad problems
				p.win.Fresh()
				p.show(f)
				at, page := p.win.at.Peek(), p.win.page.Peek()
				bad.add(math.Abs(float64(at.split)-golden*w) <= .5, "the room begins at %.0f", at.split)
				bad.add(p.calm() == page.Idle, "the room has the window: %v", p.calm())
				if p.calm() {
					title, ok := p.title()
					bad.add(ok && title.Bounds.X == at.edge+statusFrom && math.Abs(float64(title.Bounds.Y+title.Bounds.H/2-(size[1]-lastLine))) <= 1, "the line of the state stands at %v", title.Bounds)
					bad.add(p.win.desk.left.Peek() == 0, "the room begins at %.0f", p.win.desk.left.Peek())
				} else if b, ok := p.block(size); !ok {
					bad.add(false, "no words")
				} else {
					pages++
					all := b.bottom - b.top
					top := golden * (h - pick[float64](all > highFrom, highBlock, usualHigh))
					floor := h - footHigh - 6
					if tail := p.win.desk.tail.LayoutBounds(); tail.H > 0 {
						floor = float64(tail.Y) - 24
					}
					bad.add(math.Abs(b.top-top) <= 1 || b.top < top && math.Abs(b.bottom-floor) <= 1, "it begins at %.0f, not at %.0f", b.top, top)
					bad.add(math.Abs(b.left-left) <= 1 || b.left < left && b.right >= float64(at.split)-25, "it begins at %.0f from the left, not at %.0f", b.left, left)
					bad.add(b.left >= float64(at.edge) && b.top >= BarHeight && b.right <= float64(at.split)-23, "it goes from %.0f, %.0f to %.0f", b.left, b.top, b.right)
					off := math.Abs(b.top - golden*(h-all))
					bad.add(off <= 52, "it is %.0f px from the place for its size", off)
					if off <= 40 {
						near++
					}
					bad.add(p.win.desk.left.Peek() == at.split-at.edge, "the room begins at %.0f", p.win.desk.left.Peek())
					longest = max(longest, all)
				}
				report(t, bad, "%v %v %s", l, size, f.Name)
			}
		}
		p.Close()
	}
	t.Logf("%d pages, %d of 100 at most 40 px from the place for their own size, the longest has %.0f px", pages, 100*near/pages, longest)
	if near*100 < 85*pages {
		t.Errorf("only %d of %d pages are near to the place for their size", near, pages)
	}
}

// TestStandsStill: from the first start to the sync the sign and the title stay at one place, in every language, and not even
// on the way to the next page do they move. Only the sync itself takes them to another place.
func TestStandsStill(t *testing.T) {
	way := []string{"install", "search", "allow", "stream", "find", "stopped", "fit", "recenter"}
	for _, l := range tongues {
		p := play(l, 968, 643, false)
		p.show(frame(t, "ceiling/"+way[0]))
		d := p.win.desk
		at := func() ui.Rect { a, _ := p.title(); return ui.Rect{X: a.Bounds.X, Y: a.Bounds.Y} }
		sign, title := d.sat.Peek(), at()
		for _, name := range way[1:] {
			p.win.Show(frame(t, "ceiling/"+name).Status)
			for n := range 24 {
				p.Frame()
				if now := d.sat.Peek(); now != sign || at() != title || d.hop.Peek() != 1 || d.blink.Peek() != 1 {
					t.Fatalf("%v: on the way to %s, picture %d: the sign goes from %+v to %+v, and the title from %+v to %+v", l, name, n, sign, now, title, at())
				}
			}
		}
		p.win.Show(frame(t, "ceiling/settled").Status)
		p.Frame()
		p.Frame()
		if d.left.Settled() || !p.win.trail.holds.Peek() {
			t.Errorf("%v: nothing moves at the sync", l)
		}
		p.Close()
	}
}

// TestHeights tells for each story how often the words change their height. The log is for a person.
func TestHeights(t *testing.T) {
	for _, l := range tongues {
		p := play(l, 968, 643, false)
		p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
		var last string
		was, hops := float32(0), 0
		var out []string
		for _, f := range frames(t) {
			scene, name, _ := strings.Cut(f.Name, "/")
			if scene != last {
				last, was = scene, 0
			}
			if p.show(f); p.calm() {
				continue
			}
			if now := p.win.desk.sat.Peek().y; was != 0 && now != was {
				hops++
				out = append(out, scene+"/"+name)
				was = now
			} else {
				was = now
			}
		}
		t.Logf("%v: %d changes: %v", l, hops, out)
		p.Close()
	}
}

// TestInk: the block ends where its longest line is seen to end, not where its column does. The points of the picture tell.
func TestInk(t *testing.T) {
	for i := range 2 * len(tongues) {
		l, size := tongues[i/2], [][2]float32{{968, 643}, {1500, 940}}[i%2]
		p := play(l, size[0], size[1], false)
		p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
		seen := map[string]bool{}
		for _, f := range frames(t) {
			p.win.Fresh()
			p.show(f)
			b, _ := p.block(size)
			if words := fmt.Sprint(b, p.win.page.Peek().Title); p.calm() || seen[words] {
				continue
			} else {
				seen[words] = true
			}
			img, split := p.Image(), int(p.win.at.Peek().split)
			paper, last := img.RGBAAt(2, 300), 0
			for y := int(b.top); y < int(b.bottom); y++ {
				for x := split - 1; x > last; x-- {
					if img.RGBAAt(x, y) != paper {
						last = x
						break
					}
				}
			}
			if gap := b.right - float64(last+1); gap > 12 || gap < -1 { // a full stop of Chinese leaves half a letter free
				t.Errorf("%v %v %s: the words are seen up to %d, and their block ends at %.1f", l, size, f.Name, last+1, b.right)
			}
		}
		p.Close()
	}
}

// TestEvenLines: a text of two lines has two lines of about the same length, not a word alone in the second one.
func TestEvenLines(t *testing.T) {
	p := play(words.English, 968, 643, false)
	defer p.Close()
	p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
	p.show(frame(t, "ceiling/stopped"))
	for _, a := range p.leaves() {
		if one := float64(len(a.Name)) * 5.9; strings.HasPrefix(a.Name, "Stream to SteamVR") && (a.Bounds.H != 48 || float64(a.Bounds.W) > .75*one) {
			t.Errorf("%q has %.0f by %.0f px, and would have about %.0f in one line", a.Name, a.Bounds.W, a.Bounds.H, one)
		}
	}
}

// TestEvenParagraphs: a paragraph that is shorter than the next one has even lines too.
func TestEvenParagraphs(t *testing.T) {
	p := play(words.Chinese, 968, 643, false)
	defer p.Close()
	p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
	p.show(frame(t, "driver/headset"))
	b, _ := p.block([2]float32{968, 643})
	img, title := p.Image(), boxOf(func() ui.Rect { a, _ := p.title(); return a.Bounds }())
	var ends []int
	for y := title.bottom + lead; len(ends) < 3; y += 24 {
		last := 0
		for v := int(y); v < int(y)+24; v++ {
			for x := int(b.right); x > last; x-- {
				if img.RGBAAt(x, v) != img.RGBAAt(2, 300) {
					last = x
				}
			}
		}
		ends = append(ends, last-int(b.left))
	}
	if min(ends[0], ends[1]) < max(ends[0], ends[1])/2 {
		t.Errorf("the lines end at %v", ends)
	}
}

// TestNamesAfterTheWay: a name stands at the side that is best where the view comes to rest. What it passes on the way there
// does not matter.
func TestNamesAfterTheWay(t *testing.T) {
	names := []string{"ceiling/fit", "ceiling/settled", "ceiling/many", "four/settled", "ambiguous/fit", "ceiling/stream"}
	moves, stands := play(words.English, 968, 643, false), play(words.English, 968, 643, false)
	defer moves.Close()
	defer stands.Close()
	stands.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
	for i, from := range names {
		for _, to := range []string{names[(i+1)%len(names)], names[(i+3)%len(names)]} {
			for _, p := range []*player{moves, stands} {
				p.show(frame(t, from))
				p.show(frame(t, to))
			}
			for id, c := range moves.win.room.captions {
				if o := stands.win.room.captions[id]; o == nil || o.side != c.side || math.Abs(o.x-c.x) > 1 {
					t.Errorf("%s to %s: %q stands at %+v, and without a movement at %+v", from, to, c.texts[0], c.x, o.x)
				}
			}
			for id, l := range moves.win.room.labels {
				if o := stands.win.room.labels[id]; o == nil || *o != *l {
					t.Errorf("%s to %s: the name of %s stands at %+v from it, and without a movement at %+v", from, to, id, l, o)
				}
			}
		}
	}
}

// TestNothingPops: while the window changes, the name of a station keeps its place beside it or goes softly to another. No
// point and no name comes or goes from one picture to the next.
func TestNothingPops(t *testing.T) {
	names := []string{"ceiling/stream", "ceiling/settled", "four/settled", "ceiling/pushed", "ceiling/fit", "ceiling/start"}
	p := play(words.English, 968, 643, false)
	defer p.Close()
	for i, from := range names {
		p.show(frame(t, from))
		was := map[string]spot{}
		for id, l := range p.win.room.labels {
			was[id] = *l
		}
		before := maps.Clone(p.win.room.prints)
		p.win.Show(frame(t, names[(i+1)%len(names)]).Status)
		for n := range 90 {
			p.Advance(time.Second / 60)
			p.Image()
			if now := p.win.room.prints; n == 0 {
				for id, x := range now {
					if before[id] == nil && x.part > .5 {
						t.Errorf("after %s: %s is there at once", from, id)
					}
				}
				for id := range before {
					if now[id] == nil {
						t.Errorf("after %s: %s is gone at once", from, id)
					}
				}
			}
			for id, l := range p.win.room.labels {
				if o, ok := was[id]; ok && math.Hypot(l.x-o.x, l.y-o.y) > 24 {
					t.Errorf("after %s, picture %d: the name of %s jumps from %+v to %+v", from, n, id, o, *l)
				}
				was[id] = *l
			}
		}
	}
}

// TestTitleFades: when the room takes the window or gives a part back, one title goes and the other comes, at one height. Where
// the next page has another place, the last title goes where it stood, and nothing slides.
func TestTitleFades(t *testing.T) {
	p := play(words.English, 968, 643, false)
	defer p.Close()
	ink := func(img *image.RGBA, a ui.Rect) (n int) {
		for y := int(a.Y); y < int(a.Y+a.H); y++ {
			for x := int(a.X); x < int(a.X+a.W); x++ {
				if c := img.RGBAAt(x, y); int(c.R)+int(c.G)+int(c.B) < 300 {
					n++
				}
			}
		}
		return
	}
	p.show(frame(t, "ceiling/recenter"))
	p.still() // the circles come out of the sign and pass over the words
	for _, to := range []string{"ceiling/settled", "ceiling/pushed", "ceiling/settled", "ceiling/pushed", "driver/blocked-both-running", "ceiling/stream"} {
		p.Frame()
		from, _ := p.title()
		p.win.Show(frame(t, to).Status)
		was := p.Image()
		p.Frame()
		p.Frame()
		if now, full := ink(p.Image(), from.Bounds), ink(was, from.Bounds); full < 40 || now < full/2 || now > full*11/10 {
			t.Errorf("to %s: of %d dark points of the title there are %d after two pictures", to, full, now)
		}
		p.Advance(100 * time.Millisecond)
		if now, full := ink(p.Image(), from.Bounds), ink(was, from.Bounds); full < 40 || now > full/2 {
			t.Errorf("to %s: of %d dark points of the title there are %d after 130 ms", to, full, now)
		}
		p.Advance(3 * time.Second)
	}
}

// TestSignFades: where a page has another height, the sign goes where it stood and comes at its new place.
func TestSignFades(t *testing.T) {
	p := play(words.English, 968, 643, false)
	defer p.Close()
	seen := func(at seat) (n int) {
		img := p.Image()
		at.y += p.win.desk.root.LayoutBounds().Y
		for y := int(at.y); y < int(at.y+at.size); y++ {
			for x := int(at.x); x < int(at.x+at.size); x++ {
				if img.RGBAAt(x, y) != img.RGBAAt(2, 300) {
					n++
				}
			}
		}
		return
	}
	p.show(frame(t, "ceiling/stream"))
	was := p.win.desk.sat.Peek()
	p.win.Show(frame(t, "driver/blocked-both-running").Status)
	p.Frame()
	p.Frame()
	now := p.win.desk.sat.Peek()
	if a, b := seen(was), seen(now); now.y > was.y-was.size || a < 200 || b > 0 {
		t.Errorf("after two pictures there are %d points of the sign at %v, and %d at %v", a, was, b, now)
	}
	p.Advance(time.Second)
	if b := seen(now); b < 200 {
		t.Errorf("then there are %d at %v", b, now)
	}
}

// TestIdle: a page gives its place to the room only if nobody has to do anything. What the user decides, or what is wrong,
// keeps its words beside the room.
func TestIdle(t *testing.T) {
	idle := map[align.Say]bool{}
	for _, f := range append(frames(t), variants(t)...) {
		p, v := words.For(words.English, f.Status), f.Status.View
		main := slices.ContainsFunc(p.Buttons, func(b words.Button) bool { return b.Main })
		steps := len(p.Do) > 0 && !v.Look.On
		if (p.Idle || p.Keeps) && (main || steps) {
			t.Errorf("%s: %q asks for something, and gives its place away", f.Name, p.Title)
		}
		if p.Synced && v.Say == align.Aligned && !main && (p.Note == nil || !p.Note.Soon) && !p.Idle {
			t.Errorf("%s: a sync that goes on keeps the room small", f.Name)
		}
		if p.Idle {
			idle[v.Say] = true
		}
	}
	for _, say := range []align.Say{align.Aligned, align.Paused, align.Holding, align.Relook, align.Asleep} {
		if !idle[say] {
			t.Errorf("no page of %s is idle", say)
		}
	}
	if len(idle) != 5 {
		t.Errorf("idle: %v", idle)
	}
}

// TestEdges: whatever stands at the left edge of the window begins on one line, and whatever stands at the right edge ends on
// one. The last line has one height, also for the colors, which go up where the steps are too long. The points of the picture
// tell.
func TestEdges(t *testing.T) {
	up := 0
	for i := range 2 * len(tongues) {
		l, size := tongues[i/2], [][2]float32{{968, 643}, {900, 640}}[i%2]
		p := play(l, size[0], size[1], false)
		p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
		for _, name := range []string{"ceiling/search", "ceiling/stream", "ceiling/recenter", "ceiling/pushed", "ceiling/settled", "trouble/stale", "paused/passthrough", "empty/settled"} {
			f := frame(t, name)
			f.Status.Update = updates["ready"]
			p.win.Fresh()
			p.show(f)
			img, edge := p.Image(), int(p.win.at.Peek().edge)
			paper, mid := img.RGBAAt(2, 300), int(size[1]-lastLine)
			// ink gives the first and the last column with something in it, and the middle of its lines.
			ink := func(from, to, top, bottom int) (left, right, high int) {
				left, right = to, from
				first, last := bottom, top
				for y := top; y < bottom; y++ {
					for x := from; x < to; x++ {
						if img.RGBAAt(x, y) != paper {
							left, right, first, last = min(left, x), max(right, x), min(first, y), max(last, y)
						}
					}
				}
				return left, right, (first + last) / 2
			}
			bar, _, _ := ink(0, 200, 10, 36)
			foot, _, low := ink(0, 200, mid-14, mid+14)
			told, _, _ := ink(0, 200, mid-80, mid-24)
			for what, x := range map[string]int{"the sign of the app": bar, "the last line": foot, "what stands over it": told} {
				if x < edge-1 || x > edge+2 {
					t.Errorf("%v %v %s: %s begins at %d, the edge is at %d", l, size, name, what, x, edge)
				}
			}
			half := int(size[0]) * 2 / 3
			_, end, right := ink(half, int(size[0]), mid-12, mid+5)
			d := p.win.desk
			key, has := d.legend.LayoutBounds(), p.win.inks.Peek()
			key.Y += d.raised.Peek()
			_, key.H = d.legend.MeasureWithin(key.W, unbounded)
			if inks := p.win.page.Peek().Inks; !(has.blue && inks.Headset != "" || has.orange && inks.SteamVR != "" || inks.Hint != "" && !has.empty) {
				key.H = 0
			}
			_, over, _ := ink(half, int(size[0]), int(key.Y), int(key.Y+key.H))
			if at := int(key.Y+key.H/2) - mid; key.H > 0 && at < -8 {
				up++
				right = low
			}
			// The last letter has some paper of its own at its side, in Korean on Windows 4 px.
			off := func(x int) bool { return x > half && (x < int(size[0])-edge-4 || x > int(size[0])-edge+1) }
			if off(end) || key.H > 0 && off(over) {
				t.Errorf("%v %v %s: the last line ends at %d, the colors at %d, the edge is at %d", l, size, name, end, over, int(size[0])-edge)
			}
			if end > half && (right-low > 2 || low-right > 2) {
				t.Errorf("%v %v %s: the last line stands at %d at the left and at %d at the right", l, size, name, low, right)
			}
		}
		p.Close()
	}
	if up == 0 {
		t.Error("nowhere the colors have to go up")
	}
}

// TestTold: what a running sync has to say stands over the line of the state, at its left edge, and the room keeps its size.
func TestTold(t *testing.T) {
	for _, l := range []words.Lang{words.Chinese, words.Japanese} {
		p := play(l, 968, 643, false)
		p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
		p.show(frame(t, "ceiling/settled"))
		wide := p.win.room.cam.w
		for _, name := range []string{"empty/settled", "ambiguous/refused", "trouble/stale", "openhouse"} {
			f := frame(t, "ceiling/settled")
			if name == "openhouse" {
				f.Status.View.From, f.Status.View.Stations = "openhouse", 3
			} else {
				f = frame(t, name)
			}
			p.show(f)
			page := p.win.page.Peek()
			said := pick(page.Lead != "", page.Lead, page.Then)
			at, ok := p.AccessByRole(ui.RoleStatus, whole(l, said))
			title, _ := p.title()
			if !ok || said == "" || at.Bounds.X != p.win.at.Peek().edge || at.Bounds.Y+at.Bounds.H > title.Bounds.Y || p.win.room.cam.w != wide {
				t.Errorf("%v %s: %q stands at %v, the title at %v, and the room is %.0f wide", l, name, said, at.Bounds, title.Bounds, p.win.room.cam.w)
			}
		}
		p.Close()
	}
}

// TestSameTitle: more words below the same title do not move it, and a number in it is no other page. Without room for them
// the block gives way by as much as they need.
func TestSameTitle(t *testing.T) {
	p := play(words.English, 968, 643, false)
	defer p.Close()
	f := frame(t, "ceiling/search")
	p.show(f)
	first, _ := p.title()
	p.win.failed.Set("It did not work")
	p.Advance(time.Second)
	if now, _ := p.title(); now.Bounds != first.Bounds {
		t.Errorf("an error below moves the title from %v to %v", first.Bounds, now.Bounds)
	}
	p.win.failed.Set(strings.Repeat("It did not work, and there is much to say about it. ", 9))
	p.Advance(time.Second)
	b, _ := p.block([2]float32{968, 643})
	if now, _ := p.title(); now.Bounds.Y >= first.Bounds.Y || b.bottom > 643-18+.5 {
		t.Errorf("a long text ends at %.0f, and the title stands at %v", b.bottom, now.Bounds)
	}
	if a, b := keyOf(words.Page{Title: "3 of 4 stations"}), keyOf(words.Page{Title: "4 of 4 stations"}); a != b {
		t.Errorf("%q and %q are two pages", a, b)
	}
}

// TestRoomKeepsItsSize: passthrough opens and closes again and again, and a comparison comes after a sync for some seconds.
// The room does not change its size for that, neither with nor without the window to itself.
func TestRoomKeepsItsSize(t *testing.T) {
	for name, calm := range map[string]bool{"ceiling/settled": true, "ceiling/pushed": false} {
		p := play(words.English, 968, 643, false)
		base := frame(t, name)
		p.show(base)
		wide := p.win.room.cam.w
		if p.calm() != calm {
			t.Fatalf("%s: the room has the window: %v", name, p.calm())
		}
		for _, say := range []align.Say{align.Paused, base.Status.View.Say, align.Joining, align.Paused, align.Joining, base.Status.View.Say} {
			f := base
			f.Status.View.Say = say
			p.win.Show(f.Status)
			for range 20 {
				p.Advance(30 * time.Millisecond)
				if p.calm() != calm || p.win.room.cam.w != wide {
					t.Errorf("%s, %s: the room is %.0f wide and was %.0f", name, say, p.win.room.cam.w, wide)
					break
				}
			}
		}
		p.Close()
	}
}

// arrivals is how many walks through the window TestArrives takes.
var arrivals = 12

// TestArrives: pages, side pages, sizes, languages and themes follow each other faster than any movement ends. When all has
// come to rest, the picture is the same, point by point, as in a window where nothing ever moved.
func TestArrives(t *testing.T) {
	all := append(frames(t), variants(t)...)
	// Pages that a user can see after each other. The rest of the variants differs in a word or two.
	all = slices.DeleteFunc(all, func(f stories.Frame) bool { return f.Status.View.Open != nil })
	for seed := range uint64(arrivals) {
		t.Run(fmt.Sprint(seed), func(t *testing.T) {
			dice := rand.New(rand.NewPCG(seed, 9))
			l := tongues[int(seed)%len(tongues)]
			moves, stands := play(l, 968, 643, seed%2 == 1), play(l, 968, 643, seed%2 == 1)
			defer moves.Close()
			defer stands.Close()
			stands.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			both := func(do func(p *player)) { do(moves); do(stands) }
			for round := range 8 {
				var did []string
				for range 4 + dice.IntN(8) {
					var what string
					var do func(p *player)
					switch x := dice.IntN(25); {
					case x < 13:
						f := all[dice.IntN(len(all))]
						if x < 4 { // the way that is taken most
							f = frame(t, []string{"ceiling/fit", "ceiling/settled", "paused/passthrough", "ceiling/pushed"}[x])
						}
						what, do = f.Name, func(p *player) { p.win.Show(f.Status) }
					case x < 15:
						size := [][2]float32{{968, 643}, {900, 640}, {1200, 760}, {600, 500}}[dice.IntN(4)]
						what, do = fmt.Sprint(size), func(p *player) { p.Resize(size[0], size[1]) }
					case x == 15:
						what, do = "settings", func(p *player) { p.win.open() }
					case x == 16:
						what, do = "devices", func(p *player) {
							if len(p.win.page.Peek().Devices) > 0 {
								p.win.showDevices()
							}
						}
					case x == 17:
						what, do = "back", func(p *player) { p.win.settings.Set(false); p.win.closeDevices(); p.win.typing.Set(false) }
					case x == 19:
						dark := dice.IntN(2) == 0
						what, do = fmt.Sprint("dark ", dark), func(p *player) { p.SetDark(dark) }
					case x > 20:
						step := dice.IntN(6) - 1
						what, do = fmt.Sprint("pointer ", step), func(p *player) { p.onSteps(min(step, 3)) }
					case x == 18:
						what, do = "address", func(p *player) { p.win.run(words.Address) }
					default:
						l := tongues[dice.IntN(len(tongues))]
						what, do = fmt.Sprint("language ", l), func(p *player) { p.win.SetLanguage(l) }
					}
					did = append(did, what)
					both(do)
					wait := time.Duration(dice.IntN(400)) * time.Millisecond
					both(func(p *player) { p.Advance(wait) })
				}
				both(func(p *player) {
					p.onSteps(-1)
					p.win.settings.Set(false)
					p.win.closeDevices()
					p.win.typing.Set(false)
				})
				both(func(p *player) { p.Advance(5 * time.Second / 2) })
				// A name keeps its side while somebody walks, and the view its middle, so both remember where people were when the
				// room had its last size. Here both choose anew.
				both(func(p *player) {
					clear(p.win.room.captions)
					p.win.room.look()
					p.win.moved()
					p.Advance(time.Second)
				})
				a, b := moves.Image(), stands.Image()
				if moves.win.room.Empty() {
					// The picture of the two floors explains the next step for as long as it is there.
					blank(a, moves)
					blank(b, moves)
				}
				if n, at := differ(a, b); n > 0 {
					t.Errorf("round %d: %d points differ, the first at %v, after %s", round, n, at, strings.Join(did, ", "))
					return
				}
			}
		})
	}
}

// TestQuiet: a window that shows the same draws nothing, a hidden one draws nothing whatever happens, and when somebody looks
// at it again, the newest page stands there at once. After that pages move again.
func TestQuiet(t *testing.T) {
	p := play(words.English, 968, 643, false)
	defer p.Close()
	p.show(frame(t, "ceiling/fit"))
	for _, name := range []string{"ceiling/settled", "paused/passthrough", "ceiling/pushed", "ceiling/denied", "ceiling/settled"} {
		p.win.Show(frame(t, name).Status)
		p.Advance(2 * time.Second)
		was := p.Stats().Frames
		p.Advance(10 * time.Second)
		if n := p.Stats().Frames - was; n > 0 {
			t.Errorf("%s: %d frames in ten seconds", name, n)
		}
	}
	// It is hidden in the middle of a movement.
	p.win.Show(frame(t, "ceiling/pushed").Status)
	p.Advance(200 * time.Millisecond)
	p.SetWindowHidden(true)
	was := p.Stats().Frames
	p.Advance(5 * time.Second)
	if n := p.Stats().Frames - was; n > 2 {
		t.Errorf("%d frames while it is hidden", n)
	}
	p.SetWindowHidden(false)
	p.win.Fresh() // as windows.fresh
	p.win.Show(frame(t, "ceiling/settled").Status)
	p.Frame()
	at := p.Image()
	p.Advance(3 * time.Second)
	if n, _ := differ(at, p.Image()); n > 0 {
		t.Errorf("%d points still change after the window has come back", n)
	}
	// The same page once more: that is no reason for the next one to jump.
	p.win.Fresh()
	p.win.Show(frame(t, "ceiling/settled").Status)
	p.Advance(time.Second)
	p.win.Show(frame(t, "ceiling/pushed").Status)
	p.Advance(100 * time.Millisecond)
	if left := p.win.desk.left; left.Settled() || left.Peek() == left.Target() {
		t.Error("the next page does not move")
	}
}

// blank takes the room out of a picture of the window.
func blank(img *image.RGBA, p *player) {
	r := p.win.canvas.LayoutBounds()
	draw.Draw(img, image.Rect(int(r.X)-1, int(r.Y)-1, int(r.X+r.W)+2, int(r.Y+r.H)+2), image.Black, image.Point{}, draw.Src)
}

// differ counts the points of two pictures that somebody could tell apart.
func differ(a, b image.Image) (n int, first image.Point) {
	x, y := a.(*image.RGBA), b.(*image.RGBA)
	if x.Rect != y.Rect {
		return x.Rect.Dx() * x.Rect.Dy(), image.Point{}
	}
	if bytes.Equal(x.Pix, y.Pix) {
		return
	}
	for i := 0; i < len(x.Pix); i += 4 {
		for k := range 3 {
			if d := int(x.Pix[i+k]) - int(y.Pix[i+k]); d > 3 || d < -3 {
				if n == 0 {
					first = image.Pt(i/4%x.Rect.Dx(), i/4/x.Rect.Dx())
				}
				n++
				break
			}
		}
	}
	return
}

func TestPageButtonWaitsForItsWords(t *testing.T) {
	p := play(words.English, 900, 640, false)
	defer p.Close()
	conflict := frame(t, "ceiling/conflict")
	p.show(conflict)
	var label string
	for _, b := range p.win.Page().Buttons {
		if b.Deed == words.StopRival {
			label = b.Text
		}
	}
	a, ok := p.AccessByRole(ui.RoleButton, label)
	if label == "" || !ok {
		t.Fatal("missing conflict button")
	}
	r := a.Bounds
	click := func() { p.ClickAt(ui.Point{X: r.X + r.W/2, Y: r.Y + r.H/2}) }
	for _, from := range []string{"ceiling/settled", "ceiling/stream"} {
		p.app.did = nil
		p.win.Show(frame(t, from).Status)
		p.Frame()
		click()
		if len(p.app.did) != 0 {
			t.Fatalf("going to %s: the fading button still takes a press", from)
		}
		p.Advance(time.Second)
		p.win.Show(conflict.Status)
		p.Frame()
		if from == "ceiling/settled" {
			p.Advance(120 * time.Millisecond) // the room is still in the way
		}
		click()
		if len(p.app.did) != 0 {
			t.Fatalf("from %s: the invisible button took a press", from)
		}
		p.Advance(time.Second)
		click()
		if !slices.Equal(p.app.did, []words.Deed{words.StopRival}) {
			t.Fatalf("from %s: the visible button did not take one press", from)
		}
		p.Advance(time.Second)
	}
}
