package look

import (
	"image"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// tone is how much more blue than red a part of the picture of the floor has, for a point of it that is not empty.
func tone(img *image.RGBA, from, to float64) float64 {
	w, sum, n := img.Rect.Dx(), 0., 0.
	for y := range img.Rect.Dy() {
		for x := int(from * float64(w)); x < int(to*float64(w)); x++ {
			if c := img.RGBAAt(x, y); c.A > 0 {
				sum, n = sum+float64(int(c.B)-int(c.R))/float64(c.A), n+1
			}
		}
	}
	return sum / max(1, n)
}

// TestWash: during a sync the floor is blue at the left and orange at the right in the view that nobody has turned, with two,
// three or four stations, and has no color in the middle. The colors turn with the room. Without a sync, or for those who want
// more contrast, it has none.
func TestWash(t *testing.T) {
	p := play(words.English, 968, 643, false)
	defer p.Close()
	sides := func() (left, middle, right float64) {
		img := p.win.room.floors.pix
		return tone(img, .1, .3), tone(img, .48, .52), tone(img, .7, .9)
	}
	for _, name := range []string{"ceiling/settled", "three/settled", "four/settled", "seated/settled"} {
		p.show(frame(t, name))
		if a, b, c := sides(); a < .15 || b > .1 || b < -.1 || c > -.15 {
			t.Errorf("%s: %.2f at the left, %.2f in the middle, %.2f at the right", name, a, b, c)
		}
		for _, d := range p.win.room.items {
			if c := inkAt(p, d); int(c[2])-int(c[0]) > 12 || int(c[0])-int(c[2]) > 12 {
				t.Errorf("%s: %s has a color: %v", name, d.ID, c)
			}
		}
	}
	p.win.scope(true)
	p.Advance(2 * time.Second)
	if a, _, c := sides(); a < .1 || c > -.1 {
		t.Errorf("body: %.2f at the left, %.2f at the right", a, c)
	}
	p.win.scope(false)
	p.Advance(2 * time.Second)
	p.win.room.orbit.yaw = 3.1416
	p.win.room.look()
	p.win.moved()
	p.Advance(2 * time.Second)
	if a, _, c := sides(); a > -.15 || c < .15 {
		t.Errorf("from the other side: %.2f at the left, %.2f at the right", a, c)
	}
	for _, name := range []string{"paused/passthrough", "ceiling/silent"} {
		p.show(frame(t, name))
		if a, b, c := sides(); max(a, b, c) > .1 || min(a, b, c) < -.1 {
			t.Errorf("%s: %.2f, %.2f, %.2f, and nothing holds the two together", name, a, b, c)
		}
	}
	p.SetPreferences(ui.Preferences{HighContrast: true, TextScale: 1})
	p.show(frame(t, "ceiling/settled"))
	if a, b, c := sides(); max(a, b, c) > .1 || min(a, b, c) < -.1 {
		t.Errorf("more contrast: %.2f, %.2f, %.2f", a, b, c)
	}
}

// inkAt is the color of a thing in the picture, beside its tick.
func inkAt(p *player, i *item) (c [3]uint8) {
	m := p.win.room
	view := m.cam.view()
	at := view(i.blue.P)
	x := p.Image().RGBAAt(int(at.x), int(at.y-.75*m.radius(i.Kind, at)))
	return [3]uint8{x.R, x.G, x.B}
}

// TestWashComes: the color comes with the two floors. The middle has its ink before the sides have theirs, and nothing of the
// color is left when a sync ends or pauses.
func TestWashComes(t *testing.T) {
	p := play(words.English, 968, 643, false)
	defer p.Close()
	m := p.win.room
	p.show(frame(t, "ceiling/recenter"))
	p.win.Show(frame(t, "ceiling/settled").Status)
	early := false
	for range 90 {
		p.Frame()
		if w, ok := m.wash(&light); ok && w.turn > 0 && w.turn < 1 {
			middle, _ := w.on(w.at, light.Ink)
			side, _ := w.on(w.at.Add(w.way.Mul(.95*w.reach)), light.Ink)
			early = early || middle == light.Ink && side != light.Orange
		}
	}
	if w, ok := m.wash(&light); !ok || w.turn != 1 || w.part != 1 || !early {
		t.Errorf("%+v, middle first: %t", w, early)
	}
	p.win.Show(frame(t, "paused/passthrough").Status)
	p.Frame()
	if m.tint == 0 || m.tint == 1 {
		t.Error("the color goes at once")
	}
	p.Advance(time.Second)
	if _, ok := m.wash(&light); ok || m.Moving() {
		t.Error("a pause keeps the color")
	}
}
