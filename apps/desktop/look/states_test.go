package look

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"image"
	"math"
	"os"
	"regexp"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

var tongues = words.All

// metric is a number with a unit. There is none while the place is only a rough one.
var metric = regexp.MustCompile(`\d\s*(?:mm|cm|m\b|°|毫米|厘米|米|度|センチ|メートル)`)

// problems are what is wrong, each once.
type problems []string

func (p *problems) add(ok bool, what string, a ...any) {
	if ok {
		return
	}
	if text := fmt.Sprintf(what, a...); !slices.Contains(*p, text) {
		*p = append(*p, text)
	}
}

func boxOf(r ui.Rect) box {
	return box{float64(r.X), float64(r.Y), float64(r.X + r.W), float64(r.Y + r.H)}
}

func (b box) in(o box) bool {
	return b.left >= o.left-.5 && b.top >= o.top-.5 && b.right <= o.right+.5 && b.bottom <= o.bottom+.5
}

// leaves are the words and the controls of the page, without the boxes around them.
func (p *player) leaves() (out []ui.AccessInfo) {
	for _, a := range p.AccessAll() {
		switch a.Role {
		case ui.RoleText, ui.RoleButton, ui.RoleHeading, ui.RoleImage, ui.RoleAlert, ui.RoleSwitch:
			out = append(out, a)
		}
	}
	return
}

// layoutProblems looks for words outside the window or on top of each other.
func (p *player) layoutProblems(w, h float64) (bad problems) {
	window := box{0, 0, w, h}
	all := p.leaves()
	for i, a := range all {
		b := boxOf(a.UnclippedBounds)
		if layoutOf(ui.Size{Width: float32(w), Height: float32(h)}).narrow || p.win.settings.Peek() {
			// A part of the page can be under the edge: it scrolls.
			bad.add(b.left >= -.5 && b.right <= w+.5, "%q is outside the window", a.Name)
		} else {
			bad.add(b.in(window), "%q is outside the window", a.Name)
			bad.add(b.in(boxOf(a.Bounds)), "%q is cut", a.Name)
		}
		for _, o := range all[i+1:] {
			// A side page lies over the room.
			c, d := b, boxOf(o.UnclippedBounds)
			if p.win.settings.Peek() {
				c, d = boxOf(a.Bounds), boxOf(o.Bounds)
			}
			bad.add(p.overRoom(a, o) || c.bottom <= c.top || d.bottom <= d.top || !c.hits(d, -.5), "%q is on %q", o.Name, a.Name)
		}
	}
	return
}

func (p *player) overRoom(a, b ui.AccessInfo) bool {
	room := roomWords[p.win.lang.Peek()].label
	return (p.win.settings.Peek() || p.win.devices.Peek() || p.calm()) && (a.Name == room || b.Name == room)
}

// calm: the room has the window, and the state is one line below it.
func (p *player) calm() bool { return p.win.desk != nil && p.win.desk.was }

// title is the heading of the page. In the line of the state it has no line break.
func (p *player) title() (ui.AccessInfo, bool) {
	t := p.win.page.Peek().Title
	if p.calm() {
		t = oneLine(p.win.lang.Peek(), t)
	}
	return p.AccessByRole(ui.RoleHeading, t)
}

// roomProblems compares the picture with the state it shows.
func roomProblems(m *Room, v align.View) (bad problems) {
	inside, t := m.cam.sides(), m.trace
	certain := v.Placement >= 0 && v.Say != align.Moved
	near := func(d traced, p *align.Pose, by float64) bool { return p != nil && d.at.Dist(p.P) < by }
	// A movement of less than a quarter of a pixel is not drawn.
	step := .001 + still/m.cam.scale(max(1, m.cam.far))
	names, things := 0, v.Things
	if v.Open != nil {
		things, _ = guesses(v.Open)
	}
	for _, x := range things {
		// A guess has no name: the key under the picture tells what it is.
		if v.Open == nil && (x.Headset != nil || x.SteamVR != nil) {
			names++
		}
		_, lost := m.lost[x.ID]
		if lost {
			continue
		}
		has := func(ok func(traced) bool) bool {
			return slices.ContainsFunc(t.points, func(d traced) bool { return d.kind == x.Kind && ok(d) })
		}
		if x.Headset != nil && (certain || x.SteamVR == nil) {
			bad.add(has(func(d traced) bool { return !d.orange && near(d, x.Headset, step) }), "no point for the headset's %s", x.Kind)
		}
		if x.SteamVR != nil {
			bad.add(has(func(d traced) bool { return near(d, x.SteamVR, pick(d.orange, step, .05)) }), "no point for SteamVR's %s", x.Kind)
		}
	}
	if v.Me != nil {
		names++
		bad.add(slices.ContainsFunc(t.points, func(d traced) bool { return d.kind == "head" && near(d, v.Me, step) }), "no head")
	}
	// The name and the note of a station are two texts.
	bad.add(len(t.names) >= names, "%d names for %d things", len(t.names), names)
	for i, a := range t.names {
		bad.add(a.in(inside), "the name %q is cut", t.texts[i])
		for j, b := range t.names[i+1:] {
			bad.add(!a.hits(b, 0), "the name %q is on %q", t.texts[i+1+j], t.texts[i])
		}
	}
	for _, d := range t.points {
		bad.add(d.box.in(inside), "a %s is cut", d.kind)
		if d.kind != "head" && !d.orange {
			bad.add(slices.ContainsFunc(things, func(x align.Thing) bool {
				return x.Kind == d.kind && (certain || x.SteamVR == nil) && near(d, x.Headset, step)
			}), "a %s that the headset does not have", d.kind)
		}
		if d.tick {
			bad.add(slices.ContainsFunc(things, func(x align.Thing) bool { return x.Seen && near(d, x.Headset, step) }), "a tick without a measurement")
		}
		for i, a := range t.names {
			bad.add(!a.hits(d.box, 0), "the name %q is on a %s", t.texts[i], d.kind)
		}
	}
	if !m.Empty() && v.Floor {
		bad.add(slices.ContainsFunc(m.floors.screens, func(s screen) bool { return s.move == geo.Still }), "no floor")
	}
	return
}

func unjoined(s string) string { return strings.ReplaceAll(s, "\u2060", "") }

var saved = regexp.MustCompile("已保存|is saved|保存済み|저장되었")

// wordProblems: nothing promises more than the state knows.
func wordProblems(p words.Page, v align.View, all []string) (bad problems) {
	bad.add(p.Synced == (v.Say == align.Aligned), "a sync that is none")
	// Only the headset knows if a measurement is on its disk.
	for _, t := range all {
		bad.add(!saved.MatchString(t), "it cannot know that: %q", t)
	}
	if v.Rough || v.Placement < 0 || v.Say == align.Moved {
		for _, t := range all {
			bad.add(!metric.MatchString(t) || p.Note != nil && unjoined(t) == unjoined(p.Note.Text), "a number for a rough place: %q", t)
		}
	}
	return
}

// variants are what the stories do not reach: every state of the source with each note and each choice, in a room that is
// known and in one that is not.
func variants(t testing.TB) (out []stories.Frame) {
	source, err := os.ReadFile("../core/align/decision.go")
	if err != nil {
		t.Fatal(err)
	}
	// All controllers and trackers are without a position.
	absent := func(connected bool, stale int) func(*engine.Status) {
		return func(s *engine.Status) {
			s.View.Devices, s.View.StaleDevices, s.View.Things = 0, stale, slices.Clone(s.View.Things)
			for i := range s.View.Things {
				if t := &s.View.Things[i]; t.Kind != "station" {
					t.Valid, t.Connected = false, &connected
				}
			}
		}
	}
	// One station is asked for.
	asks := func(n int) func(*engine.Status) {
		return func(s *engine.Status) {
			s.View.CanLook = true
			s.View.Things = slices.Clone(s.View.Things)
			left := n
			for i := range s.View.Things {
				if t := &s.View.Things[i]; t.Kind == "station" {
					t.Wanted = left == 0
					left--
				}
			}
		}
	}
	changes := map[string]func(*engine.Status){
		"lost":     absent(true, 0),
		"stale":    absent(true, 5),
		"unlinked": absent(false, 0),
		"":         func(*engine.Status) {},
		"old":      func(s *engine.Status) { s.Setup.Old = "lhsync" },
		"waiting": func(s *engine.Status) {
			s.Setup.Old, s.Setup.Waiting = "lhsync", "lhsync, 01spacecalibrator"
			s.View.Rival = "01spacecalibrator"
		},
		"pauses":    func(s *engine.Status) { s.View.Pauses = true },
		"sees-none": func(s *engine.Status) { s.RecallSight = "none" },
		"sees-one":  func(s *engine.Status) { s.RecallSight = "seen" },
		"hold":      func(s *engine.Status) { s.View.Hold.On, s.View.Recalls = true, true },
		"wrong": func(s *engine.Status) {
			s.View.Doubtful, s.View.Refused, s.View.CanLook, s.View.FloorChangeCM = true, true, true, -12
			s.View.FloorComparedToHeadset = true
		},
		"none": func(s *engine.Status) {
			s.View.Look.Ended, s.View.CanLook, s.View.Doubtful, s.View.FloorChangeCM = "none", true, true, 12
		},
		"off": func(s *engine.Status) {
			s.View.Look.Ended, s.View.Devices, s.View.Rival = "off", 0, "01spacecalibrator, vrto3d, OpenVR-SpaceCalibratorEx"
		},
		"one":     func(s *engine.Status) { s.View.Stations = 1 },
		"zero":    func(s *engine.Status) { s.View.Stations = 0 },
		"one-new": func(s *engine.Status) { s.View.Stations, s.View.Found, s.View.Locked = 1, 0, 0 },
		"looks":   func(s *engine.Status) { s.View.Look.On, s.View.CanLook = true, true },
		"kept":    func(s *engine.Status) { s.View.Kept, s.View.CanLook = true, true },
		"wanted": func(s *engine.Status) {
			s.View.CanLook, s.View.Rough = true, true
			s.View.Things = slices.Clone(s.View.Things)
			if i := slices.IndexFunc(s.View.Things, func(t align.Thing) bool { return t.Kind == "station" }); i >= 0 {
				s.View.Things[i].Wanted = true
			}
		},
		"way":       asks(0),
		"way-other": asks(1),
	}
	for _, name := range []string{"ceiling/settled", "ceiling/stream"} {
		base := frame(t, name).Status
		for _, say := range regexp.MustCompile(`Say = "(\w+)"`).FindAllSubmatch(source, -1) {
			for what, change := range changes {
				s := base
				change(&s)
				s.View.Say = align.Say(say[1])
				s.LookWay = new(engine.Compass).Step(s.View, 0)
				if s.View.Say == align.Allow {
					s.View.Pairing = &link.Pairing{Code: "507316"}
				}
				out = append(out, stories.Frame{Name: name + " " + string(say[1]) + " " + what, Status: s})
			}
		}
	}
	if len(out) < 400 {
		t.Fatalf("only %d", len(out))
	}
	slices.SortFunc(out, func(a, b stories.Frame) int { return strings.Compare(a.Name, b.Name) })
	return out
}

func report(t *testing.T, bad problems, where string, a ...any) {
	if len(bad) > 0 {
		t.Errorf("%s: %s", fmt.Sprintf(where, a...), strings.Join(bad, "; "))
	}
}

// The last one is the lowest window that has the words beside the room: a display with a high zoom leaves no more.
var sizes = [][2]float32{{820, 580}, {900, 640}, {980, 660}, {1440, 900}, {683, 427}, {512, 320}, {787, 540}}

// TestStates draws the window in every story, language, theme and size.
func TestStates(t *testing.T) {
	all := append(frames(t), variants(t)...)
	n := 0
	for _, l := range tongues {
		for _, dark := range []bool{false, true} {
			p := play(l, 820, 580, dark)
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			for _, size := range sizes {
				p.Resize(size[0], size[1])
				for _, f := range all {
					n++
					report(t, p.check(f, size), "%v %v %v %s", l, dark, size, f.Name)
				}
			}
			for what, reads := range map[string][]string{
				"reads without following": p.Untracked(), "effects that never run again": p.StaticEffects(),
				"writes of owned signals": p.OwnedWrites(), "reads of old memos": p.DisposedMemos(),
			} {
				if len(reads) > 0 {
					t.Errorf("%s: %v", what, reads)
				}
			}
			p.Close()
		}
	}
	t.Log(n, "pictures of the window")
}

func (p *player) check(f stories.Frame, size [2]float32) (bad problems) {
	m, v := p.win.room, f.Status.View
	if m.trace == nil {
		m.trace = &trace{}
	}
	p.show(f)
	bad = p.layoutProblems(float64(size[0]), float64(size[1]))
	page := p.win.page.Peek()
	texts := append(p.Texts(), m.trace.texts...)
	stage, _ := p.AccessNamed(roomWords[p.win.lang.Peek()].label)
	if page.Code == "" && stage.Bounds.H > 0 {
		seen := v
		if m.Empty() {
			seen = align.View{} // the picture has no thing of the state
		}
		bad = append(bad, roomProblems(m, seen)...)
	}
	bad = append(bad, wordProblems(page, v, texts)...)
	bad.add(p.win.mark.one == (v.Say == align.Aligned) && p.win.mark.t == p.win.mark.goal(), "the wrong sign")
	if p.calm() {
		// What stands over the room hides none of its names.
		for _, a := range p.leaves() {
			if a.Name != stage.Name {
				for i, n := range m.trace.names {
					bad.add(!n.hits(boxOf(a.UnclippedBounds), -.5), "%q is over the name %q", a.Name, m.trace.texts[i])
				}
			}
		}
	}
	if title, ok := p.title(); ok {
		row := pick(layoutOf(ui.Size{Width: size[0], Height: size[1]}).low, 32., 36.)
		bad.add(float64(title.UnclippedBounds.H) <= row*float64(max(2, 1+strings.Count(page.Title, "\n")))+.5, "a title of three lines")
		// These languages have no spaces. A title that is too long for one line has to say where it may break.
		if p.win.lang.Peek().Dense() {
			bad.add(float64(title.UnclippedBounds.H) <= row*float64(1+strings.Count(page.Title, "\n"))+.5, "a phrase is broken: %q", page.Title)
		}
	} else {
		bad.add(false, "no title")
	}
	// The same state again changes nothing, and nothing is drawn. Reading the page above can ask for one frame, and a view
	// that has come closer can show a movement that was too small before.
	p.show(f)
	cam, was := m.cam, p.Stats().Frames
	for range 3 {
		p.show(f)
	}
	bad.add(p.Stats().Frames == was, "%d frames at rest", p.Stats().Frames-was)
	bad.add(m.cam == cam, "the view moves at rest")
	return
}

// TestMotion plays the stories with all movements. Nothing leaves the picture on the way, and all comes to rest.
func TestMotion(t *testing.T) {
	p := play(words.English, 980, 660, true)
	defer p.Close()
	m := p.win.room
	m.trace = &trace{}
	for _, f := range frames(t) {
		var bad problems
		p.win.Show(f.Status)
		for range 240 {
			p.Frame()
			if p.win.page.Peek().Code != "" || m.Empty() {
				continue
			}
			for _, d := range m.trace.points {
				bad.add(d.box.in(m.cam.sides()), "a %s is cut on its way", d.kind)
			}
		}
		// What explains a step goes on for longer. TestSteps sees it end.
		m.before.t = 2 * plays
		p.Frame()
		p.Advance(time.Second / 2) // its color leaves the key
		was := p.Stats().Frames
		p.Advance(time.Second)
		bad.add(p.Stats().Frames == was, "it does not come to rest")
		report(t, bad, "%s", f.Name)
	}
}

// TestStray: SteamVR goes on to report a controller that it does not see, and that place can run away.
func TestStray(t *testing.T) {
	for _, l := range tongues {
		for _, size := range sizes[:3] {
			p := play(l, size[0], size[1], true)
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			m, st := p.win.room, frame(t, "ceiling/settled").Status
			m.trace = &trace{}
			var bad problems
			move := func(up float64, valid bool, to float64, kinds ...string) float64 {
				s := st
				s.View.Things = slices.Clone(st.View.Things)
				for i, x := range s.View.Things {
					if !slices.Contains(kinds, x.Kind) {
						continue
					}
					for _, at := range []**align.Pose{&x.Headset, &x.SteamVR} {
						if *at != nil {
							moved := **at
							moved.P[1] = pick(to != 0, to, moved.P[1]+up)
							*at = &moved
						}
					}
					x.Valid = valid
					s.View.Things[i] = x
				}
				p.show(stories.Frame{Status: s})
				return m.cam.far
			}
			count := func(kind string) (n int) {
				for _, d := range m.trace.points {
					if d.kind == kind {
						n++
					}
				}
				return
			}
			start := move(0, true, 0)
			named := len(m.trace.names)
			for _, hands := range [][]string{{"right"}, {"right", "left"}} {
				far := move(0, true, 6, hands...)
				bad.add(math.Abs(far-start) < .01 && count("right") == 0 && len(m.trace.names) == named, "six metres up")
			}
			m.Turn(80, 50)
			p.win.moved()
			p.Frame()
			bad.add(p.win.turned.Peek(), "no way back to the first view")
			bad.add(math.Abs(move(0, true, 0)-start) < .01 && !p.win.turned.Peek(), "the view does not come back by itself")
			for up := .5; up < 60; up *= 1.3 {
				move(up, up < 20, 0, "right")
			}
			bad.add(math.Abs(m.cam.far-start) < .3, "the view follows a stray controller")
			bad.add(count("right") == 0, "a stray controller is drawn")
			bad.add(len(m.trace.names) == named, "a stray controller has no name")
			for i, b := range m.trace.names {
				bad.add(b.in(m.cam.sides()), "%q is cut", m.trace.texts[i])
			}
			bad.add(math.Abs(move(0, true, 0)-start) < .3 && count("right") == 1, "the view does not come back")
			bad.add(move(3.8, true, 0, "right") > start+.5, "a controller in reach is cut off")
			bad.add(math.Abs(move(0, true, 0)-start) < .3, "the view stays far away")
			report(t, bad, "%v %v", l, size)
			p.Close()
		}
	}
}

// failures are those of the PC that have words of their own.
var failures = []string{"SteamVR is in use", "access is denied", "SteamVR was not found", "nobody knows"}

// inPlace: the ways to the devices and the settings stand at the lower right, what belongs to the line of the state before
// them, and all else in the column of the words.
func (t Target) inPlace() bool {
	left, right, low := t.Rect.X, t.Rect.X+t.Rect.W, t.Rect.Y+t.Rect.H
	if t.id == "settings" || t.id == "devices" {
		return left > CardWidth/2 && right <= CardWidth-cardLeft+10 && low == cornerY+28
	}
	return left >= cardLeft-10 && low <= CardHeight && (right <= CardRoom.X || low == cornerY+28 && right < CardWidth-cardLeft)
}

// TestCardStates draws the card in every story and language.
func TestCardStates(t *testing.T) {
	all := append(frames(t), variants(t)...)
	for _, l := range tongues {
		c, now := NewCard(l), time.Unix(1_000_000, 0)
		c.room.trace, c.room.Calm, c.Calm = &trace{}, true, true
		for _, f := range all {
			var bad problems
			c.Show(f.Status)
			steps := 0
			for c.Step(now) != Same && steps < 400 {
				ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw)
				now = now.Add(33 * time.Millisecond)
				steps++
			}
			bad.add(steps < 400, "it does not come to rest")
			c.Show(f.Status)
			bad.add(c.Step(now) == Same, "it is drawn at rest")
			if c.page.Code == "" && c.room.Empty() {
				bad = append(bad, roomProblems(c.room, align.View{})...)
			} else if c.page.Code == "" {
				bad = append(bad, roomProblems(c.room, f.Status.View)...)
			}
			bad = append(bad, wordProblems(c.page, f.Status.View, c.room.trace.texts)...)
			bad.add(c.foot <= c.low, "the words need %.0f px more", c.foot-c.low)
			if rows := 1 + strings.Count(c.page.Title, "\n"); l.Dense() {
				bad.add(c.head <= cardTitle*float32(rows)+.5, "a phrase is broken: %q", c.page.Title)
			}
			for i, b := range c.targets {
				bad.add(b.inPlace(), "the button %q is outside", b.Text)
				for _, o := range c.targets[:i] {
					bad.add(b.Rect.X >= o.Rect.X+o.Rect.W || o.Rect.X >= b.Rect.X+b.Rect.W || b.Rect.Y >= o.Rect.Y+o.Rect.H || o.Rect.Y >= b.Rect.Y+b.Rect.H,
						"%q is on %q", b.Text, o.Text)
				}
			}
			// These need files on the PC. The others cannot fail on the card.
			if slices.ContainsFunc(c.targets, func(t Target) bool { return t.Deed == words.StopRival || t.Deed == words.StopOld }) {
				for _, why := range failures {
					c.failed = words.Failure(l, errors.New(why))
					ui.RenderDraw(CardWidth, CardHeight, .2, c.Draw)
					bad.add(c.foot <= c.low, "the words need %.0f px more over %q", c.foot-c.low, c.failed)
				}
				c.failed = ""
			}
			report(t, bad, "%v %s", l, f.Name)
		}
	}
}

// TestOpenOrder: the ring fills with the way in front of a station, what does not go with the head fades, and the view stays
// when it is told which station is which.
func TestOpenOrder(t *testing.T) {
	for _, scene := range []string{"ambiguous", "corner", "alike"} {
		all, err := stories.Film(t.TempDir(), 7, scene)
		if err != nil {
			t.Fatal(err)
		}
		m, now := NewRoom(), time.Unix(1_000_000, 0)
		m.Size(570, 526)
		draw := func() {
			ui.RenderDraw(570, 526, .5, func(p *ui.Painter, r ui.Rect) { m.Draw(p, r, &dark, face(words.English)) })
		}
		var bad problems
		full, ring := 0., ""
		for i, f := range all {
			v := f.Status.View
			was, view := m.view, m.goal
			m.Show(v, words.For(words.English, f.Status), "Headset")
			for range 3 {
				now = now.Add(time.Second / 60)
				m.Step(now)
			}
			draw()
			if v.Open == nil {
				if was.Open != nil && v.Placement >= 0 {
					bad.add(m.goal.yaw == view.yaw && full >= 1, "%d: the view turns, or the ring was at %.2f", i, full)
					break
				}
				continue
			}
			if ring != "" {
				bad.add(m.sway.station == ring, "%d: the ring jumps", i)
			}
			ring, full = m.sway.station, (m.sway.top-m.sway.low)/sweep
			switch f.Name {
			case scene + "/fit":
				bad.add(full < .1, "the ring begins at %.2f", full)
			case scene + "/aside":
				bad.add(full > .4 && full < .7, "one side fills %.2f of the ring", full)
			case scene + "/told-apart":
				left := 0
				for _, x := range m.items {
					bad.add(x.out == (x.left < 1), "%s is out: %v, and has %.2f", x.ID, x.out, x.left)
					if x.guess && !x.station() && !x.out {
						left++
					}
				}
				bad.add(left == 1, "%d places of the device are left", left)
			}
		}
		bad.add(ring != "", "no ring")
		report(t, bad, "%s", scene)
	}
}

func TestOpenOrderAfterIdle(t *testing.T) {
	m := NewRoom()
	m.Size(570, 526)
	now := time.Unix(1_000_000, 0)
	v := align.View{Placement: -1, Me: &align.Pose{Q: geo.One}, Open: &align.Open{
		Stations: []align.Guess{{Thing: align.Thing{
			ID: "a", Kind: "station", Seen: true, Headset: &align.Pose{P: geo.V3{0, 0, -2}, Q: geo.One},
		}}},
	}}
	m.Show(v, words.Page{}, "Headset")
	m.Step(now)
	// Age updates still arrive while an idle window has no new frames.
	for i := range 200 {
		v.CheckedS = float64(i) / 30
		m.Show(v, words.Page{}, "Headset")
	}
	v.Me = &align.Pose{P: geo.V3{.4, 0, 0}, Q: geo.One}
	m.Show(v, words.Page{}, "Headset")
	m.Step(now.Add(7 * time.Second))
	if m.sway.station == "" || m.sway.top != m.sway.low {
		t.Fatalf("the ring counted movement from before the pause: %v", m.sway.top-m.sway.low)
	}
}

// TestSettings: what is changed there is kept, and what fails says so at its place.
func TestSettings(t *testing.T) {
	refused := errors.New("SteamVR is running. Quit it first.")
	for _, l := range tongues {
		for _, size := range sizes {
			p := play(l, size[0], size[1], false)
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			x := sheetWords[l]
			var bad problems
			p.show(frame(t, "ceiling/settled"))
			must := func(err error) { bad.add(err == nil, "%v", err) }
			on := func() bool {
				a, _ := p.AccessByRole(ui.RoleSwitch, x.together)
				return a.Checked
			}
			// A small window has to scroll there first.
			reach := func(name string) {
				for range 40 {
					at, _ := p.Find(name)
					// The title and the foot of the page keep their place.
					if up := at.Y - BarHeight - 60; at.Y+at.H+90 > size[1] && up > 0 || up < 0 {
						p.Scroll(ui.Point{X: 60, Y: size[1] / 2}, 0, pick(up < 0, float32(-20), 20))
						continue
					}
					return
				}
			}
			must(p.Click(x.settings))
			bad.add(p.HasText(x.together) && p.HasText(x.export), "the settings are not open")
			bad.add(p.HasText(x.updates), "no switch for the updates")
			// In a small window the side page takes all of it.
			_, room := p.AccessNamed(roomWords[l].label)
			narrow := layoutOf(ui.Size{Width: size[0], Height: size[1]}).narrow
			bad.add(room != narrow, "the room is gone")
			_, body := p.AccessNamed(roomWords[l].body)
			bad.add((p.win.room.shade == 1 || narrow && p.win.room.behind) && !body, "the room is not behind the settings")
			for i, a := range p.leaves() {
				b := boxOf(a.UnclippedBounds)
				bad.add(b.left >= 0 && b.right <= float64(size[0]), "%q is outside the window", a.Name)
				for _, o := range p.leaves()[i+1:] {
					// A page that scrolls ends at the title bar and at the foot.
					if a.Bounds.H > 0 && o.Bounds.H > 0 && !p.overRoom(a, o) {
						bad.add(!boxOf(a.Bounds).hits(boxOf(o.Bounds), -.5), "%q is on %q", o.Name, a.Name)
					}
				}
			}
			// A switch goes back if it did not work, and its row says why.
			bad.add(on(), "the switch is off")
			p.app.fail = refused
			reach(x.together)
			must(p.Click(x.together))
			p.Advance(time.Second)
			bad.add(on() && p.app.about.Settings.Together, "a switch shows what did not happen")
			said, ok := p.AccessByRole(ui.RoleAlert, "")
			bad.add(ok && said.Bounds.H > 0, "the failure cannot be seen")
			if at, has := p.Find(x.together); ok && has {
				bad.add(said.Bounds.Y >= at.Y && said.Bounds.Y < at.Y+90, "the failure stands elsewhere")
			}
			p.app.fail = nil
			must(p.Click(x.together))
			p.Advance(time.Second)
			bad.add(!on() && !p.app.about.Settings.Together, "a switch does nothing")
			_, ok = p.AccessByRole(ui.RoleAlert, "")
			bad.add(!ok, "an old failure stays")
			reach(x.language + " 日本語")
			must(p.Click(x.language + " 日本語"))
			p.Advance(time.Second)
			bad.add(p.app.about.Language == "ja", "the language stays")
			p.Key(0, ui.KeyEscape)
			p.Advance(time.Second)
			bad.add(!p.HasText(x.together) && p.HasText(p.win.page.Peek().Title), "the settings do not close")
			bad.add(!p.win.room.behind && (p.win.room.shade == 0 || size[0] < 820), "the room stays behind")
			if size[0] >= 820 {
				must(p.Click(x.settings))
				p.Advance(time.Second)
				yaw := p.win.room.orbit.yaw
				must(p.Click(roomWords[l].label))
				p.Advance(time.Second)
				bad.add(!p.win.settings.Peek() && p.win.room.orbit.yaw == yaw, "a click on the room does not lead back")
			}
			report(t, bad, "%v %v", l, size)
			p.Close()
		}
	}
}

// TestCardSettings: the settings of the card fit in every language, do what they say, and leave the others alone.
func TestCardSettings(t *testing.T) {
	st := frame(t, "ceiling/settled").Status
	for _, l := range tongues {
		var bad problems
		a, x := newApp(), sheetWords[l]
		c, now := NewCard(l), time.Unix(1_000_000, 0)
		c.Show(st)
		draw := func() {
			for c.Step(now) != Same {
				ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw)
				now = now.Add(33 * time.Millisecond)
			}
			bad.add(c.foot+4 <= c.low, "the last words are %.0f px too low", c.foot+4-c.low)
			last := c.targets[0].Rect
			for _, on := range c.targets[1:] {
				bad.add(!boxOf(on.Rect).hits(boxOf(last), 0), "%q is on another one", on.Text)
				bad.add(on.inPlace(), "%q is outside", on.Text)
				bad.add(on.Rect.H >= 54, "%q is hard to hit", on.Text)
				last = on.Rect
			}
		}
		press := func(text string) {
			draw()
			at := slices.IndexFunc(c.targets, func(t Target) bool { return t.Text == text })
			if at < 0 {
				bad.add(false, "no %q", text)
				return
			}
			r := c.targets[at].Rect
			u, v := float64(r.X+r.W/2), float64(r.Y+r.H/2)
			c.Point("down", u, v)
			if on, ok := c.Point("up", u, v); ok {
				bad.add(c.busy, "it does not wait")
				c.Done(on.Act(a))
			}
			draw()
		}
		press(x.settings)
		bad.add(c.sheet == settingsSheet && c.about != nil, "the settings are not open")
		bad.add(c.room.shade == 1, "the room is not behind the settings")
		// Somebody has changed another one at the desk.
		a.about.Settings.KeepRunning = false
		press(x.together)
		bad.add(!a.about.Settings.Together && !a.about.Settings.KeepRunning && a.about.Settings.WithSteamVR, "%+v", a.about.Settings)
		a.fail = errors.New("no")
		press(x.with)
		bad.add(a.about.Settings.WithSteamVR && c.about.Settings.WithSteamVR && c.failed == "no", "a switch shows what did not happen")
		for _, why := range failures {
			c.failed, c.changed = words.Failure(l, errors.New(why)), true
			draw()
		}
		a.fail = nil
		press("日本語")
		bad.add(a.about.Language == "ja" && c.sheet == settingsSheet && c.failed == "", "the language stays: %q", a.about.Language)
		press(x.done)
		bad.add(c.sheet == noSheet && len(c.targets) > 0 && c.room.shade == 0, "no way back")
		report(t, bad, "%v", l)
	}
}

// TestSteps: before the first measurement each step has a movement, which ends by itself. What is there gets its color, and
// what the user does not want to see moving stands at once.
func TestSteps(t *testing.T) {
	all := frames(t)
	of := func(name string) engine.Status {
		return all[slices.IndexFunc(all, func(f stories.Frame) bool { return f.Name == "ceiling/"+name })].Status
	}
	for _, calm := range []bool{false, true} {
		var bad problems
		m, now := NewRoom(), time.Unix(1_000_000, 0)
		m.Size(650, 540)
		m.Calm, m.trace = calm, &trace{}
		draw := func() {
			ui.RenderDraw(650, 540, .5, func(p *ui.Painter, r ui.Rect) { m.Draw(p, r, &light, face(words.English)) })
		}
		for i, x := range []struct {
			name string
			step int
			lit  [2]float64
		}{{"install", 0, [2]float64{}}, {"search", 1, [2]float64{1, 0}}, {"denied", 1, [2]float64{1, 0}}, {"no-floor", 2, [2]float64{1, 1}}, {"stopped", 3, [2]float64{1, 1}}, {"settled", 4, [2]float64{1, 1}}} {
			st := of(x.name)
			m.Show(st.View, words.For(words.English, st), "Headset")
			bad.add(m.before.step == x.step, "%s: step %d", x.name, m.before.step)
			// Nothing jumps: the color comes after the step.
			if x.name == "search" && !calm {
				bad.add(m.before.color[0] == 0, "%s: the color is there at once", x.name)
			}
			pictures, played := 0, false
			for m.Step(now) && pictures < 60*70 {
				if pictures%40 == 0 {
					draw()
				}
				played = played || m.plays
				now = now.Add(time.Second / 60)
				pictures++
			}
			bad.add(pictures < 60*70, "%s: it never ends", x.name)
			bad.add(played == (!calm && x.step < 4 && x.name != "denied"), "%s: movement %v", x.name, played)
			bad.add(!calm || pictures < 60, "%s: %d pictures although nothing may move", x.name, pictures)
			if i < 4 {
				bad.add(m.before.color == x.lit, "%s: colors %v", x.name, m.before.color)
				blue, orange := m.Inks()
				bad.add(blue == (x.lit[1] == 1) && orange == (x.lit[0] == 1), "%s: the key is wrong", x.name)
				draw()
				bad = append(bad, roomProblems(m, align.View{})...)
			}
			// The next state of the same step does not begin it again.
			m.Show(st.View, words.For(words.English, st), "Headset")
			bad.add(!m.Step(now), "%s: it begins again", x.name)
		}
		report(t, bad, "calm %v", calm)
	}
}

// updates are all that can happen with a newer version.
var updates = map[string]engine.Update{
	"ready":       {PC: "0.12.6", Stage: "ready"},
	"news":        {PC: "0.12.6", Stage: "ready", News: news},
	"driver":      {PC: "0.12.6", Stage: "ready", DriverChanged: true},
	"downloading": {PC: "0.12.6", Stage: "downloading", Downloaded: 5_300_000, Total: 12_900_000},
	"begins":      {PC: "0.12.6", Stage: "downloading"},
	"installing":  {PC: "0.12.6", Stage: "installing", Downloaded: 12_900_000, Total: 12_900_000},
	"restarting":  {PC: "0.12.6", Stage: "restarting"},
	"download":    {PC: "0.12.6", Stage: "failed", Failure: "download"},
	"signature":   {PC: "0.12.6", Stage: "failed", Failure: "signature"},
	"files":       {PC: "0.12.6", Stage: "failed", Failure: "files"},
	"manual":      {PC: "0.12.6", Stage: "ready", News: news, Manual: true},
	"manual-lost": {PC: "0.12.6", Stage: "failed", Failure: "files", Manual: true},
	"rolled":      {Stage: "rolled-back"},
	"rolled-new":  {PC: "0.12.6", Stage: "rolled-back"},
	"headset":     {Headset: "0.12.6", HeadsetApp: "0.12.4", HeadsetOld: true},
	"both":        {PC: "0.12.6", Stage: "ready", DriverChanged: true, Headset: "0.12.6", HeadsetApp: "0.12.4", HeadsetOld: true},
}

// news are in four languages, as in the file apps/news.json.
var news = map[string][]string{
	"zh": {"更新前可以查看更新内容。", "可以随时导出日志。", "只检测到部分基站时，会说明原因。"},
	"en": {"See what is new before you update.", "Export the logs at any time.", "If only some base stations are found, the app says why."},
	"ja": {"更新前に更新内容を確認できます。", "ログをいつでも書き出せます。", "一部のベースステーションだけを検出した場合、理由を表示します。"},
	"ko": {"업데이트 전에 변경 내용을 볼 수 있습니다.", "언제든지 로그를 내보낼 수 있습니다.", "일부 베이스 스테이션만 감지되면 이유를 표시합니다."},
}

// TestOffers: an update has its place at the lower edge of the window, in every language and size. It is never the main
// button, changes nothing else, and the card does not have it.
func TestOffers(t *testing.T) {
	all := frames(t)
	of := func(name string) stories.Frame {
		return all[slices.IndexFunc(all, func(f stories.Frame) bool { return f.Name == name })]
	}
	for _, l := range tongues {
		for _, size := range sizes {
			var bad problems
			p := play(l, size[0], size[1], false)
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			for _, name := range []string{"ceiling/settled", "ceiling/search", "ceiling/resume", "ceiling/legacy"} {
				f := of(name)
				p.show(f)
				plain := p.win.page.Peek()
				plain.Check = words.Check{}
				for what, u := range updates {
					f.Status.Update = u
					p.show(f)
					page := p.win.page.Peek()
					if o := page.Offer; o == nil {
						bad.add(false, "%s: no offer", what)
					} else {
						bad.add(p.HasText(o.Text) && (o.More == "" || p.HasText(o.More)), "%s: %q cannot be read", what, o.Text)
						bad.add((o.Button != nil) == (u.PC != "" && (u.Stage == "ready" || u.Stage == "failed" || u.Stage == "rolled-back")), "%s: %+v", what, o.Button)
						bad.add(o.Button == nil || !o.Button.Main && o.Button.Deed == words.UpdatePC, "%s: %+v", what, o.Button)
					}
					for _, x := range p.layoutProblems(float64(size[0]), float64(size[1])) {
						bad.add(false, "%s %s: %s", name, what, x)
					}
					page.Offer, page.Check = nil, words.Check{}
					bad.add(same(page, plain), "%s changes the page", what)
				}
				f.Status.Update = engine.Update{}
			}
			report(t, bad, "%v %v", l, size)
			p.Close()
		}
		// A click begins it, and the page that asks for a newer headset app does not ask twice.
		p := play(l, 980, 660, false)
		f := of("ceiling/settled")
		f.Status.Update = updates["ready"]
		p.show(f)
		if err := p.Click(p.win.page.Peek().Offer.Button.Text); err != nil || !slices.Contains(p.app.did, words.UpdatePC) {
			t.Errorf("%v: a click does nothing: %v %v", l, err, p.app.did)
		}
		f.Status.Update, f.Status.View.Say = updates["headset"], align.UpdateHeadset
		p.show(f)
		page := p.win.page.Peek()
		if page.Offer != nil || len(page.Do) != 1 || len(page.Buttons) != 1 || page.Buttons[0].Deed != words.GetHeadset || !page.Buttons[0].Main {
			t.Errorf("%v: %+v", l, page)
		}
		// This app is the old one. Its page has one button: that of the version it has found, or the release page.
		for name, found := range map[string]bool{"": false, "ready": true, "manual": true, "signature": true} {
			g := f
			g.Status.Update, g.Status.View.Say = updates[name], align.UpdatePC
			p.show(g)
			page := p.win.page.Peek()
			if (page.Offer != nil && page.Offer.Button != nil) != found || (len(page.Buttons) == 1) == found || page.Note != nil || page.Idle {
				t.Errorf("%v, %q: %+v", l, name, page)
			}
		}
		p.Close()
		c := NewCard(l)
		c.Show(f.Status)
		f.Status.Update = updates["both"]
		if c.Show(f.Status); c.page.Offer != nil {
			t.Errorf("%v: the card shows an update", l)
		}
	}
}

// TestStationPower: without Bluetooth nobody can press the switch, and its row says why. While the stations wake, nobody is told to look for a fault.
func TestStationPower(t *testing.T) {
	synced, none := frame(t, "ceiling/settled"), frame(t, "none/stream")
	for _, l := range tongues {
		var bad problems
		p, x := play(l, 980, 660, false), sheetWords[l]
		for what, able := range map[string]bool{"": true, "no-bluetooth": false, "bluetooth-off": true, "denied": true, "unknown": true, "no-answer": true, "refused": true} {
			p.app.about.Settings.StationPower = false
			synced.Status.StationPower = powers[what]
			p.show(synced)
			p.Key(ui.Cmd, ui.KeyComma)
			p.Advance(time.Second)
			said := p.win.page.Peek().Power
			at, ok := p.AccessByRole(ui.RoleSwitch, x.power)
			bad.add(ok && at.Disabled == !able && said.Able == able && said.Trouble == (what != "") && p.HasText(said.Text), "%q: %+v %+v", what, said, at)
			p.Click(x.power)
			p.Advance(time.Second)
			bad.add(p.app.about.Settings.StationPower == able, "%q: pressed %v", what, p.app.about.Settings.StationPower)
			// What is on can always be switched off.
			p.app.about.Settings.StationPower = true
			p.win.reload()
			p.Advance(time.Second)
			p.Click(x.power)
			p.Advance(time.Second)
			bad.add(!p.app.about.Settings.StationPower, "%q: it cannot be switched off", what)
			for _, y := range p.layoutProblems(980, 660) {
				bad.add(false, "%q: %s", what, y)
			}
			p.Key(0, ui.KeyEscape)
			p.Advance(time.Second)
		}
		p.Close()

		none.Status.StationPower = engine.StationPower{}
		before := words.For(l, none.Status)
		none.Status.StationPower = powers["waking"]
		waking := words.For(l, none.Status)
		bad.add(len(before.Do) > 0 && len(waking.Do)+len(waking.Buttons) == 0 && waking.Title != before.Title && waking.Lead != "", "waking: %q %q", waking.Title, waking.Do)
		// SteamVR gets the light of a station that Bluetooth does not reach. It is on.
		synced.Status.StationPower = powers["no-answer"]
		for _, d := range words.For(l, synced.Status).Devices {
			bad.add(d.Kind != "station" || d.Tracked && d.Note == "", "a station in use is called off: %+v", d)
		}
		report(t, bad, "%v", l)
	}
}

// TestHelp: the question opens its answer in the window and on the card, in every language, and closes with the sync.
func TestHelp(t *testing.T) {
	st := frame(t, "ceiling/settled").Status
	st.View.CanLook = true
	for _, l := range tongues {
		var bad problems
		h := words.For(l, st).Help
		c, now := NewCard(l), time.Unix(1_000_000, 0)
		c.room.Calm = true
		draw := func() {
			for c.Step(now) != Same {
				ui.RenderDraw(CardWidth, CardHeight, .5, c.Draw)
				now = now.Add(33 * time.Millisecond)
			}
		}
		c.Show(st)
		draw()
		closed := c.foot
		on := c.targets[slices.IndexFunc(c.targets, func(t Target) bool { return t.id == "help" })].Rect
		x, y := float64(on.X+on.W/2), float64(on.Y+on.H/2)
		c.Point("down", x, y)
		_, waits := c.Point("up", x, y)
		draw()
		bad.add(!waits && c.asks && c.foot < closed-40, "the card does not answer") // it opens upwards
		bad.add(c.foot <= c.low, "the answer needs %.0f px more", c.foot-c.low)
		c.Show(frame(t, "ceiling/recenter").Status)
		c.Show(st)
		bad.add(!c.asks, "the answer is still open after the next sync")
		for _, size := range sizes {
			p := play(l, size[0], size[1], false)
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			p.show(stories.Frame{Status: st})
			bad.add(!p.HasText(h.Do[1]), "%v: the answer is open", size)
			if err := p.Click(h.Text); err != nil {
				t.Fatal(err)
			}
			p.Advance(time.Second)
			bad.add(p.HasText(h.Do[0]) && p.HasText(h.Do[1]), "%v: the window does not answer", size)
			bad = append(bad, p.layoutProblems(float64(size[0]), float64(size[1]))...)
			p.show(frame(t, "ceiling/recenter"))
			p.show(stories.Frame{Status: st})
			bad.add(!p.HasText(h.Do[1]), "%v: the answer is still open after the next sync", size)
			p.Close()
		}
		report(t, bad, "%v", l)
	}
}

// TestCardTouch: the way into the settings looks like a button, and like another one under the laser and while it is
// pressed. All of what can be seen can be hit.
func TestCardTouch(t *testing.T) {
	st := frame(t, "ceiling/settled").Status
	for _, l := range tongues {
		var bad problems
		c, now := NewCard(l), time.Unix(1_000_000, 0)
		c.Show(st)
		var img image.Image
		draw := func() {
			for c.Step(now) != Same {
				img = ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw)
				now = now.Add(33 * time.Millisecond)
			}
		}
		draw()
		paper := img.At(2, 2)
		for _, open := range []bool{false, true} {
			r := c.targets[0].Rect
			x, y := int(r.X+r.W/2), int(r.Y+r.H/2)
			for i := int(r.X) - 1; i <= int(r.X+r.W); i++ {
				bad.add(img.At(i, int(r.Y)-1) == paper && img.At(i, int(r.Y+r.H)) == paper, "open %v: the button is higher than its target", open)
			}
			for i := int(r.Y) - 1; i <= int(r.Y+r.H); i++ {
				bad.add(img.At(int(r.X)-1, i) == paper && img.At(int(r.X+r.W), i) == paper, "open %v: the button is wider than its target", open)
			}
			// All that can be seen of it.
			at := func() (sum [32]byte) {
				h := sha256.New()
				for j := int(r.Y); j < int(r.Y+r.H); j++ {
					for i := int(r.X); i < int(r.X+r.W); i++ {
						r, g, b, _ := img.At(i, j).RGBA()
						h.Write([]byte{byte(r), byte(g), byte(b)})
					}
				}
				return [32]byte(h.Sum(nil))
			}
			none := at()
			c.Point("move", float64(x), float64(y))
			draw()
			over := at()
			c.Point("down", float64(x), float64(y))
			draw()
			down := at()
			bad.add(over != none && down != over && down != none, "open %v: it does not answer the hand", open)
			c.Point("move", 2, 2)
			draw()
			bad.add(at() == none, "open %v: it stays pressed", open)
			c.Point("move", float64(x), float64(y))
			if on, ok := c.Point("up", float64(x), float64(y)); ok {
				c.Done(on.Act(newApp()))
			}
			c.Point("leave", 0, 0)
			draw()
			bad.add((c.sheet == settingsSheet) != open, "open %v: nothing happens", open)
		}
		report(t, bad, "%v", l)
	}
}

// TestAddress: it is asked for only while there is no headset, a wrong one says so, and the page leaves by itself.
func TestAddress(t *testing.T) {
	for _, l := range tongues {
		for _, size := range sizes {
			p := play(l, size[0], size[1], false)
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			x := sheetWords[l]
			var bad problems
			search := frame(t, "ceiling/search")
			p.show(search)
			p.win.run(words.Address)
			p.Advance(100 * time.Millisecond)
			bad = append(bad, p.layoutProblems(float64(size[0]), float64(size[1]))...)
			enter := func(text string) {
				p.Type(text)
				p.Key(0, ui.KeyEnter)
				p.Advance(time.Second)
			}
			enter("192.168.1")
			said, ok := p.AccessByRole(ui.RoleAlert, "")
			bad.add(ok && unjoined(said.Name) == unjoined(x.noAddress) && len(p.app.did) == 0, "it takes what is no address: %+v %v", said, p.app.did)
			enter(".20 ")
			_, ok = p.AccessByRole(ui.RoleAlert, "")
			bad.add(!ok && p.app.about.Settings.Address == "192.168.1.20", "the address was not saved")
			bad.add(!slices.Contains(p.app.did, words.Again), "setting an address clears earlier refusals")
			bad.add(p.HasText(fmt.Sprintf(x.connecting, "192.168.1.20")), "it does not say what it does")
			p.show(search)
			p.Advance(patience)
			bad.add(p.HasText(fmt.Sprintf(x.notFound, "192.168.1.20")), "it does not say that nobody answers")
			p.show(frame(t, "ceiling/allow"))
			bad.add(!p.win.typing.Peek() && p.win.page.Peek().Code != "", "the page stays")
			p.show(search)
			p.win.run(words.Address)
			p.Key(0, ui.KeyEscape)
			p.Advance(time.Second)
			bad.add(p.HasText(p.win.page.Peek().Title), "no way back")
			report(t, bad, "%v %v", l, size)
			p.Close()
		}
	}
}

// TestReopen: a window that opens again begins at the first page, and one that is closed keeps no picture.
func TestReopen(t *testing.T) {
	p := play(words.English, 980, 660, true)
	w := p.win
	settled := frame(t, "ceiling/settled")
	p.show(settled)
	w.run(words.Look)
	p.Key(ui.Cmd, ui.KeyComma)
	p.app.fail = errors.New("no")
	p.Advance(time.Second)
	p.Close()
	if w.floors() || w.c != nil {
		t.Error("a closed window keeps its picture")
	}
	w.SetLanguage(words.Japanese)
	w.Show(settled.Status)
	p.Tester = ui.NewTesterWith(w.View, 980, 660, ui.TesterOptions{Now: p.now})
	defer p.Close()
	w.Show(frame(t, "ceiling/conflict").Status)
	p.Frame()
	if w.settings.Peek() || w.busy.Peek() != "" || w.failed.Peek() != "" {
		t.Error("something is left of the last visit")
	}
	if w.mark.t != 0 || w.room.Moving() {
		t.Error("the first picture is not that of now")
	}
	if !p.HasText(words.For(words.Japanese, frame(t, "ceiling/conflict").Status).Title) {
		t.Errorf("%q", p.Texts())
	}
}

func (w *Window) floors() bool { return w.room.floors.pic != nil || w.room.floors.pix != nil }

// TestDeeds: a button works once at a time, and its failure stands beside it until the state is another one.
func TestDeeds(t *testing.T) {
	p := play(words.English, 820, 580, true)
	defer p.Close()
	p.show(frame(t, "ceiling/conflict"))
	button := p.win.page.Peek().Buttons[0]
	p.app.fail = errors.New("Space Calibrator could not be disabled.")
	if err := p.Click(button.Text); err != nil {
		t.Fatal(err)
	}
	p.Advance(time.Second)
	said, ok := p.AccessByRole(ui.RoleAlert, "")
	at, _ := p.Find(button.Text)
	if !ok || said.Bounds.Y < at.Y+at.H || said.Bounds.Y > at.Y+at.H+40 || !slices.Equal(p.app.did, []words.Deed{button.Deed}) {
		t.Error(said, at, p.app.did)
	}
	p.show(frame(t, "ceiling/settled"))
	if _, ok := p.AccessByRole(ui.RoleAlert, ""); ok {
		t.Error("an old failure stays")
	}

	c := NewCard(words.English)
	st := frame(t, "ceiling/conflict").Status
	c.Show(st)
	ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw)
	b := c.Buttons()[slices.IndexFunc(c.Buttons(), func(t Target) bool { return t.Deed == words.StopRival })]
	x, y := float64(b.Rect.X+b.Rect.W/2), float64(b.Rect.Y+b.Rect.H/2)
	c.Point("down", x, y)
	if on, ok := c.Point("up", x, y); !ok || on.Deed != words.StopRival {
		t.Error(on.Deed, ok)
	}
	c.Point("down", x, y)
	if _, ok := c.Point("up", x, y); ok {
		t.Error("the button works twice")
	}
	c.Done(nil, errors.New("no"))
	// Another button at the same place between down and up is not what the user meant.
	c.Point("down", x, y)
	c.Show(engine.Status{View: frame(t, "ambiguous/doubtful").Status.View, Setup: st.Setup})
	ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw)
	if on, ok := c.Point("up", x, y); ok {
		t.Error("pressed another button:", on.Deed)
	}
}

// TestKeys walks through the page with the keyboard alone.
func TestKeys(t *testing.T) {
	p := play(words.English, 980, 660, true)
	defer p.Close()
	p.show(frame(t, "ambiguous/refused"))
	walk := func() (names []string) {
		for range 40 {
			p.Key(0, ui.KeyTab)
			for _, a := range p.AccessAll() {
				if a.Focused {
					if slices.Contains(names, a.Name) {
						return
					}
					names = append(names, a.Name)
				}
			}
		}
		return
	}
	if got := walk(); len(got) != 7 {
		t.Errorf("%q", got)
	}
	if err := p.Focus("Settings"); err != nil {
		t.Fatal(err)
	}
	p.Key(0, ui.KeyEnter)
	p.Advance(time.Second)
	if got := walk(); len(got) != 17 || !slices.Contains(got, "Open log folder") {
		t.Errorf("%d %q", len(got), got)
	}
	p.Key(0, ui.KeyEscape)
	p.Frame()
	if err := p.Focus(roomWords[words.English].label); err != nil {
		t.Fatal(err)
	}
	p.Key(0, ui.KeyLeft)
	p.Advance(time.Second)
	if !p.HasText("Reset view") {
		t.Error("the arrow keys do not turn the room")
	}
	p.Key(0, ui.KeyHome)
	p.Advance(time.Second)
	if p.HasText("Reset view") {
		t.Error("Home does not reset the view")
	}
}

// A build that never looks for a newer version must not say that it does.
func TestNoUpdatesInThisBuild(t *testing.T) {
	for _, l := range tongues {
		p := play(l, 820, 580, false)
		p.app.about.Updates = false
		p.win.reload() // as at the start of the app
		p.show(frame(t, "ceiling/settled"))
		x := sheetWords[l]
		if err := p.Click(x.settings); err != nil {
			t.Fatal(err)
		}
		p.Advance(time.Second)
		if !p.HasText(x.together) {
			t.Errorf("language %v: the settings are not open", l)
		}
		if p.HasText(x.updates) {
			t.Errorf("language %v: the settings speak of updates", l)
		}
		p.Close()
	}
}

// TestLinesEndBeforeTheNames: a line behind a name ends so far from it that it does not look like a stroke of the signs.
func TestLinesEndBeforeTheNames(t *testing.T) {
	for _, l := range tongues {
		var bad problems
		n := 0
		for _, name := range []string{"ceiling/drift", "ceiling/fit", "ceiling/first", "four/settled", "ceiling/many"} {
			p := play(l, 900, 640, false)
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			m := p.win.room
			m.trace = &trace{}
			p.show(frame(t, name))
			img, paper := p.Image(), light.Paper
			clear := func(x, y int) bool {
				c := img.RGBAAt(x, y)
				return max(int(c.R)-int(paper.R), int(paper.R)-int(c.R)) < 8 && max(int(c.B)-int(paper.B), int(paper.B)-int(c.B)) < 8
			}
			for i, b := range m.trace.names {
				top, end := int(b.top+.06*m.Type), int(b.bottom-.06*m.Type)
				for x := int(b.left) + 1; x < int(b.right)-1; x++ {
					for _, y := range []int{top - 2, end + 2} {
						at := spot{x: float64(x), y: float64(y)}
						if slices.ContainsFunc(m.trace.points, func(d traced) bool { return d.box.hits(box{at.x, at.y, at.x, at.y}, 4) }) {
							continue // a point may be so near
						}
						if y > int(b.bottom)-4 && strings.ContainsAny(m.trace.texts[i], "gjpqy") {
							continue // a part of the sign
						}
						n++
						bad.add(clear(x, y), "%s: a line touches %q", name, m.trace.texts[i])
					}
				}
			}
			p.Close()
		}
		bad.add(n > 2000, "only %d places", n)
		report(t, bad, "%v", l)
	}
}

// TestTheKeyFollowsTheMovement: while SteamVR is not running, its floor comes to the room for a while. The key has its color
// as long as the picture.
func TestTheKeyFollowsTheMovement(t *testing.T) {
	for _, calm := range []bool{false, true} {
		p := play(words.English, 968, 643, false)
		p.SetPreferences(ui.Preferences{ReduceMotion: calm, TextScale: 1})
		p.show(frame(t, "ceiling/stopped"))
		if there := p.HasText("From SteamVR"); there == calm || !p.HasText("From the headset") {
			t.Errorf("calm %v: the key has the color of SteamVR: %v", calm, there)
		}
		p.Advance(2 * time.Minute)
		if p.HasText("From SteamVR") || !p.HasText("From the headset") {
			t.Errorf("calm %v: the movement has ended, and the key is %q", calm, p.Texts())
		}
		p.Close()
	}
}

// TestAPressThatFailsAtOnceSaysWhy: a press takes away the reason why the driver was not renewed after an update. That is no
// new state, so the reason why the press failed stays.
func TestAPressThatFailsAtOnceSaysWhy(t *testing.T) {
	for _, l := range tongues {
		p := play(l, 900, 640, false)
		f := frame(t, "ceiling/install")
		why := words.Failure(l, setup.ErrExitToReplace)
		f.Status.Setup.DriverFailure = setup.ErrExitToReplace
		p.show(f)
		red := func() bool { _, ok := p.AccessByRole(ui.RoleAlert, ""); return ok }
		if !p.HasText(why) || red() {
			t.Errorf("%v: the page does not tell why the driver is missing", l)
		}
		p.app.fail = errors.New(why)
		if err := p.Click(p.win.page.Peek().Buttons[0].Text); err != nil {
			t.Fatal(err)
		}
		f.Status.Setup.DriverFailure = nil
		p.show(f)
		if !p.HasText(why) || !red() {
			t.Errorf("%v: nobody tells why the press did nothing", l)
		}
		f.Status.Setup.Driver = true
		p.show(f)
		if red() {
			t.Errorf("%v: the driver is there, and the failure stays", l)
		}
		p.Close()
	}
}
