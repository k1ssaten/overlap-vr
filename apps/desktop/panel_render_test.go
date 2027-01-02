package main

import (
	"bytes"
	"context"
	"image"
	"log/slog"
	"slices"
	"testing"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

func cardStatus(x float64) engine.Status {
	pose := func(x, y, z float64) *align.Pose { return &align.Pose{P: geo.V3{x, y, z}, Q: geo.One} }
	return engine.Status{
		Setup: engine.Setup{Found: true, Driver: true, Running: true},
		View: align.View{Say: align.Aligned, SteamVR: true, Head: true, Linked: true, CanLook: true, Floor: true, Devices: 1,
			Me: pose(0, 1.6, 0), Things: []align.Thing{
				{ID: "left", Kind: "left", Headset: pose(x, 1, 0), SteamVR: pose(x, 1, 0), Valid: true},
				{ID: "a", Kind: "station", Headset: pose(-1, 2, -1), SteamVR: pose(-1, 2, -1), Valid: true, Seen: true},
				{ID: "b", Kind: "station", Headset: pose(1, 2, 1), SteamVR: pose(1, 2, 1), Valid: true, Seen: true},
			}},
	}
}

// hands has only the deeds of the card.
type hands struct {
	look.Actions
	do    func(words.Deed) error
	check func()
}

func (h hands) CheckStations() { h.check() }

func (h hands) Do(d words.Deed) error { return h.do(d) }

func TestCardFrameAndLaser(t *testing.T) {
	var c panelCard
	now := time.Now()
	s := cardStatus(-.3)
	actions := make(chan words.Deed, 2)
	do := hands{do: func(d words.Deed) error { actions <- d; return nil }}
	step := func(events ...steamvr.Pointer) *image.RGBA {
		now = now.Add(panelFrame)
		return c.frame(now, words.Chinese, s, events, do)
	}
	img := step()
	if img == nil || img.Rect != image.Rect(0, 0, 1536, 960) {
		t.Fatal("missing first frame at headset resolution")
	}
	for i := 3; i < len(img.Pix); i += 4 {
		if img.Pix[i] != 255 {
			t.Fatalf("transparent pixel %d", i/4)
		}
	}
	for range 65 {
		step()
	}
	if step() != nil {
		t.Fatal("a stationary card still uploads")
	}
	targets := slices.DeleteFunc(c.view.Buttons(), func(t look.Target) bool { return t.Deed == "" })
	if len(targets) == 0 || targets[0].Deed != words.Look {
		t.Fatalf("unexpected targets: %v", targets)
	}
	r := targets[0].Rect
	point := func(kind string) steamvr.Pointer {
		return steamvr.Pointer{Kind: kind, X: float64(r.X + r.W/2), Y: float64(r.Y + r.H/2)}
	}
	before := bytes.Clone(c.image.Pix)
	if step(point("move")) == nil || bytes.Equal(before, c.image.Pix) {
		t.Fatal("hover did not change the pixels")
	}
	step(point("down"), point("leave"), point("up"))
	step(point("down"), point("up"))
	select {
	case deed := <-actions:
		if deed != words.Look {
			t.Errorf("action = %v", deed)
		}
	case <-time.After(time.Second):
		t.Fatal("no action")
	}
	for range 3 {
		step()
	}
	if len(actions) != 0 {
		t.Fatal("the canceled press also ran")
	}
}

func TestMotionOnlyReplacesTheRoom(t *testing.T) {
	var c panelCard
	start := time.Now()
	first := cardStatus(-.3)
	for n := range 45 {
		c.frame(start.Add(time.Duration(n)*panelFrame), words.English, first, nil, nil)
	}
	before := bytes.Clone(c.image.Pix)
	moved := 0
	for i := range 30 {
		if c.frame(start.Add(time.Duration(45+i)*panelFrame), words.English, cardStatus(-.3-float64(i)*.005), nil, nil) != nil {
			moved++
		}
	}
	if moved < 25 || c.rooms < 25 || bytes.Equal(before, c.image.Pix) {
		t.Fatalf("30 moving states gave %d frames and %d room updates", moved, c.rooms)
	}
	r := c.view.RoomRect()
	box := image.Rect(int(r.X*panelSharp), int(r.Y*panelSharp), int((r.X+r.W)*panelSharp), int((r.Y+r.H)*panelSharp))
	for i, b := range c.image.Pix {
		if b != before[i] && !image.Pt(i%c.image.Stride/4, i/c.image.Stride).In(box) {
			t.Fatalf("changed byte outside the room: %d", i)
		}
	}
	changed := first
	changed.View.Say = align.Asleep
	now := start.Add(75 * panelFrame)
	if c.frame(now, words.English, changed, nil, nil) == nil {
		t.Fatal("status change did not reach the next frame")
	}
}

type scriptedPanel struct {
	hiddenPanel
	tick     int
	pictures []int
	releases []int
}

func (s *scriptedPanel) Events() ([]steamvr.Pointer, bool) { s.tick++; return nil, s.tick == 8 }
func (s *scriptedPanel) Visible() bool                     { return s.tick == 2 || s.tick == 3 || s.tick == 6 }
func (s *scriptedPanel) Show(*image.RGBA) error            { s.pictures = append(s.pictures, s.tick); return nil }
func (s *scriptedPanel) Hide() error                       { s.releases = append(s.releases, s.tick); return nil }

func TestPanelOnlyHoldsAnImageWhileVisible(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	data := t.TempDir()
	p := &panel{engine: engine.New(engine.Options{Data: data, Log: log}), data: data, log: log, up: func(bool) bool { return true }}
	s := &scriptedPanel{}
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	p.serve(ctx, s, func() {})
	if len(s.releases) != 2 || s.releases[0] != 4 || s.releases[1] != 7 {
		t.Fatalf("releases at %v", s.releases)
	}
	if len(s.pictures) < 2 || s.pictures[0] != 2 || s.pictures[len(s.pictures)-1] != 6 {
		t.Fatalf("presented at %v", s.pictures)
	}
	for _, n := range s.pictures {
		if n != 2 && n != 3 && n != 6 {
			t.Fatal("presented while hidden")
		}
	}
	if p.marker != "" {
		t.Fatal("first frame did not clear the crash marker")
	}
}

func TestLaserTurnsRoom(t *testing.T) {
	var c panelCard
	now := time.Now()
	status := cardStatus(-.3)
	step := func(events ...steamvr.Pointer) {
		now = now.Add(panelFrame)
		c.frame(now, words.English, status, events, nil)
	}
	for range 36 {
		step()
	}
	before := bytes.Clone(c.image.Pix)
	r := c.view.RoomRect()
	x, y := float64(r.X+r.W/2), float64(r.Y+r.H/2)
	step(steamvr.Pointer{Kind: "down", X: x, Y: y}, steamvr.Pointer{Kind: "move", X: x + 3, Y: y + 2})
	if !bytes.Equal(before, c.image.Pix) {
		t.Fatal("hand tremor turned the room")
	}
	step(steamvr.Pointer{Kind: "move", X: x + 125, Y: y + 25}, steamvr.Pointer{Kind: "up", X: x + 125, Y: y + 25})
	step()
	if bytes.Equal(before, c.image.Pix) {
		t.Fatal("room did not turn with the laser")
	}
}

// TestPanelOpensADevice sends the laser through the way of SteamVR's own events, with a hand that moves on and trembles. A
// device in the picture opens, and the ring around it takes only another picture of the room.
func TestPanelOpensADevice(t *testing.T) {
	var c panelCard
	now, reads := time.Now(), make(chan bool, 4)
	s, do := cardStatus(-.3), hands{check: func() { reads <- true }}
	step := func(events ...steamvr.Pointer) *image.RGBA {
		now = now.Add(panelFrame)
		return c.frame(now, words.Chinese, s, events, do)
	}
	rest := func() {
		for step() != nil {
		}
	}
	names := func() (all []string) {
		for _, b := range c.view.Buttons() {
			all = append(all, b.Text)
		}
		return
	}
	rest()
	first, rooms := names(), c.rooms
	// The laser goes over the room until something answers.
	var at steamvr.Pointer
	for y := 40.; y < 480 && at.Kind == ""; y += 12 {
		for x := 60.; x < 900; x += 12 {
			if e := (steamvr.Pointer{Kind: "move", X: x, Y: y}); step(e) != nil {
				at = e
				break
			}
		}
	}
	if at.Kind == "" || c.rooms != rooms+1 || !slices.Equal(names(), first) {
		t.Fatalf("the ring: %+v, %d pictures of the room, buttons %q", at, c.rooms-rooms, names())
	}
	rest()
	event := func(kind string, by float64) steamvr.Pointer {
		return steamvr.Pointer{Kind: kind, X: at.X + by, Y: at.Y + by}
	}
	step(event("down", 0))
	step(event("move", 5), event("move", -3))
	if len(reads) != 0 || !slices.Equal(names(), first) {
		t.Fatal("it opens before the end of the press")
	}
	step(event("up", 4))
	select {
	case <-reads:
	case <-time.After(time.Second):
		t.Fatal("the press opens nothing")
	}
	for c.result != nil {
		step()
	}
	rest()
	// The first button that is new leads back to the first page.
	open := slices.DeleteFunc(c.view.Buttons(), func(b look.Target) bool { return slices.Contains(first, b.Text) })
	if len(open) == 0 {
		t.Fatalf("the page of the device has the buttons of the first page: %q", names())
	}
	r := open[0].Rect
	x, y := float64(r.X+r.W/2), float64(r.Y+r.H/2)
	step(steamvr.Pointer{Kind: "move", X: x, Y: y}, steamvr.Pointer{Kind: "down", X: x, Y: y}, steamvr.Pointer{Kind: "up", X: x, Y: y}, steamvr.Pointer{Kind: "leave"})
	rest()
	if !slices.Equal(names(), first) || len(reads) != 0 {
		t.Errorf("back leads to a page with %q, not %q", names(), first)
	}
	// A pull that begins on the device turns the room and opens nothing.
	before := bytes.Clone(c.image.Pix)
	step(event("move", 0), event("down", 0), event("move", 30), event("move", 60), event("up", 60))
	rest()
	if len(reads) != 0 || !slices.Equal(names(), first) || bytes.Equal(before, c.image.Pix) {
		t.Errorf("a pull: pages %d, buttons %q", len(reads), names())
	}
}
