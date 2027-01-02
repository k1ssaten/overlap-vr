package look

import (
	"image"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// picture of a sign in a square of 144 px.
func signOf(m mark, k *Inks) image.Image {
	return ui.RenderDraw(144, 144, 1, func(p *ui.Painter, r ui.Rect) {
		p.Fill(r, k.Paper, 0)
		m.draw(p, 0, 0, 144, k)
	})
}

// TestSignEndsAsADisc: a sync has a clean edge. No point is left outside of the disc, on the way there neither once the
// disc has its size.
func TestSignEndsAsADisc(t *testing.T) {
	for _, k := range []*Inks{&light, &dark, lightSharp, darkSharp} {
		disc := ui.RenderDraw(144, 144, 1, func(p *ui.Painter, r ui.Rect) {
			p.Fill(r, k.Paper, 0)
			circle(p, 72, 72, 72, k.Ink)
		})
		for _, at := range []float64{.7, .8, 1} {
			img := signOf(mark{t: at}, k)
			for y := range 144 {
				for x := range 144 {
					if dx, dy := float64(x)-71.5, float64(y)-71.5; dx*dx+dy*dy > 71*71 && img.At(x, y) != disc.At(x, y) {
						t.Fatalf("at %.1f something stands out at %d, %d", at, x, y)
					}
				}
			}
		}
	}
}

// TestSignSwings: the circles come closer only while somebody can look, never meet, and stop as those of the icon.
func TestSignSwings(t *testing.T) {
	now := time.Unix(1_000_000, 0)
	run := func(m *mark, long time.Duration) (steps int) {
		for end := now.Add(long); now.Before(end); {
			next := m.step(now)
			if next == 0 {
				return
			}
			if next != swingStep {
				t.Fatal("a state that lasts is painted too often")
			}
			steps++
			now = now.Add(next)
		}
		return
	}
	m := &mark{}
	m.set(false, false, "a")
	if run(m, time.Second) != 0 {
		t.Error("it swings in a window that nobody looks at")
	}
	m.front = true
	if n := run(m, time.Minute); n < 240 || n > 260 {
		t.Errorf("%d pictures", n)
	}
	if off := m.swung / swing; off != swings {
		t.Errorf("it does not end where it began: %v", off)
	}
	m.set(false, false, "a")
	if m.step(now) != 0 {
		t.Error("the same state starts it again")
	}
	m.set(false, false, "b")
	if m.step(now) != swingStep {
		t.Error("another state does not")
	}
	m.set(false, true, "c")
	for m.changing() {
		now = now.Add(16 * time.Millisecond)
		m.step(now)
	}
	if m.step(now) != 0 {
		t.Error("a fault moves")
	}
	m.calm = true
	m.set(true, false, "d")
	if m.step(now) != 0 || m.t != 1 {
		t.Error("it moves for somebody who wants no motion")
	}
}

// TestSignOnTheCard: each step paints the whole card, so only the way to a sync is shown.
func TestSignOnTheCard(t *testing.T) {
	c, now := NewCard(words.English), time.Unix(1_000_000, 0)
	c.Show(frame(t, "ceiling/fit").Status)
	now = c.rest(now)
	c.Show(frame(t, "ceiling/settled").Status)
	if !c.mark.changing() {
		t.Error("the sync comes at once")
	}
	now = c.rest(now)
	c.Show(frame(t, "ceiling/conflict").Status)
	if c.mark.changing() || c.mark.t != 0 {
		t.Error("the way back moves")
	}
	c.rest(now)
}

// TestSignInTheWindow: the sign is painted alone and not more often than it says, and the window comes to rest.
func TestSignInTheWindow(t *testing.T) {
	p := play(words.English, 980, 660, false)
	defer p.Close()
	p.show(frame(t, "ceiling/stream"))
	frames := func(long time.Duration) int {
		was := p.Stats().Frames
		p.Advance(long)
		return p.Stats().Frames - was
	}
	if n := frames(5 * time.Second); n != 0 {
		t.Errorf("%d pictures in a window that nobody looks at", n)
	}
	p.win.Front(true)
	if n := frames(4 * time.Second); n < 44 || n > 52 {
		t.Errorf("%d pictures in 4 s", n)
	}
	p.win.Front(false)
	p.Advance(200 * time.Millisecond)
	if n := frames(4 * time.Second); n != 0 {
		t.Errorf("%d pictures after the user has turned away", n)
	}
	p.win.Front(true)
	p.Advance(20 * time.Second)
	if n := frames(4 * time.Second); n != 0 {
		t.Errorf("%d pictures of a state that has lasted long", n)
	}
	p.SetReduceMotion(true)
	p.show(frame(t, "ceiling/fit"))
	if n := frames(4 * time.Second); n != 0 {
		t.Errorf("%d pictures for somebody who wants no motion", n)
	}
}
