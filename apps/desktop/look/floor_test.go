package look

import (
	"bytes"
	"image"
	"math/rand/v2"
	"slices"
	"testing"

	"github.com/egoist/mygo/ui"
)

// TestFloorInParts: while names wander over the floor, only parts of its picture are drawn again. It is the same picture as one
// that is drawn as a whole, to the last bit, with one floor and with two, and at each scale.
func TestFloorInParts(t *testing.T) {
	r := rand.New(rand.NewPCG(3, 0))
	for _, name := range []string{"ceiling/settled", "four/settled", "ceiling/stream", "ceiling/conflict", "ceiling/start"} {
		p := play(tongues[0], 968, 643, false)
		p.show(frame(t, name))
		for _, scale := range []float32{1, 1.5, 2} {
			draw := func(f *floors, now floors) *image.RGBA {
				ui.RenderDraw(968, 600, scale, func(p *ui.Painter, _ ui.Rect) { f.paint(p, &now) })
				return f.pix
			}
			parts := p.win.room.floors.kept()
			now := parts
			drawn, lines := 0, 0
			for range 40 {
				// Names and their lines go a little way, some come and some go.
				on := script{size: 13, part: 1}
				for _, b := range now.script.boxes {
					x, y := 6*r.Float64()-3, 6*r.Float64()-3
					if r.IntN(12) > 0 {
						on.boxes = append(on.boxes, box{b.left + x, b.top + y, b.right + x, b.bottom + y})
					}
				}
				for len(on.boxes) < 5 {
					x, y := 900*r.Float64(), 550*r.Float64()
					on.boxes = append(on.boxes, box{x, y, x + 20 + 80*r.Float64(), y + 12})
				}
				for _, b := range on.boxes[:3] {
					on.ways = append(on.ways, []spot{{x: b.right, y: b.top}, {x: b.right + 60, y: b.top + 30*r.Float64()}})
				}
				for i := range 1 + r.IntN(2) {
					on.gaps = append(on.gaps, gap{box{float64(30 * i), 400, 250, 520}, r.Float64()})
				}
				now.script = on
				now.pix, now.pic, now.row, now.all, now.due = nil, nil, nil, nil, nil
				var whole floors
				a, b := draw(&parts, now), draw(&whole, now)
				if !bytes.Equal(a.Pix, b.Pix) {
					t.Fatalf("%s, scale %.1f: the picture in parts is another one", name, scale)
				}
				for _, s := range parts.due {
					drawn, lines = drawn+max(0, s.to-s.from), lines+a.Rect.Dx()
				}
			}
			t.Logf("%s, scale %.1f: %d of 100 pixels are drawn", name, scale, 100*drawn/lines)
		}
		p.Close()
	}
}

// TestFloorFollowsASlowWalk: steps that are too small to see add up. In the view of the body the floor stays around the
// person, and the light on it stays under the stations.
func TestFloorFollowsASlowWalk(t *testing.T) {
	p := play(tongues[0], 968, 643, false)
	defer p.Close()
	p.show(frame(t, "ceiling/settled"))
	f := p.win.room.floors.kept()
	now := f
	now.near = 1
	for i := range 60 {
		now.under[0] += .004
		now.screens = slices.Clone(now.screens)
		now.screens[0].lamps = slices.Clone(now.screens[0].lamps)
		now.screens[0].lamps[0].p[0] += .004
		now.script.boxes = []box{{float64(300 + i), 300, float64(400 + i), 312}}
		next := now
		ui.RenderDraw(968, 600, 1, func(p *ui.Painter, _ ui.Rect) { f.paint(p, &next) })
		if off, light := f.under.Dist(now.under), f.screens[0].lamps[0].p.Dist(now.screens[0].lamps[0].p); off >= .01 || light >= .02 {
			t.Fatalf("after %d steps the floor is %.3f m behind the person, and its light %.3f m", i+1, off, light)
		}
	}
	var whole floors
	last := f.kept()
	ui.RenderDraw(968, 600, 1, func(p *ui.Painter, _ ui.Rect) { whole.paint(p, &last) })
	if !bytes.Equal(f.pix.Pix, whole.pix.Pix) {
		t.Error("the picture is not the one of what the floor stands for")
	}
}
