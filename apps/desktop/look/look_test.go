package look

import (
	"errors"
	"fmt"
	"image"
	"image/draw"
	"image/png"
	"math"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// app is an app that does nothing. It fails where fail says so.
type app struct {
	exports int
	about   About
	fail    error
	did     []words.Deed
	parts   [][2]string
	offs    []string
	checks  int
	turned  []string
	forgot  []string
	mail    Reporter
}

func (a *app) Do(d words.Deed) error { a.did = append(a.did, d); return a.fail }
func (a *app) About() About          { return a.about }
func (a *app) UpdateSettings(edit func(*store.Settings)) error {
	if a.fail == nil {
		edit(&a.about.Settings)
	}
	return a.fail
}
func (a *app) SetStartAtLogin(on bool) error { a.about.StartAtLogin = on; return a.fail }
func (a *app) SetLanguage(t string) error    { a.about.Language = t; return a.fail }
func (a *app) Forget(id string) error {
	a.forgot, a.about.Headsets = append(a.forgot, id), slices.DeleteFunc(slices.Clone(a.about.Headsets), func(p Paired) bool { return p.ID == id })
	return a.fail
}
func (a *app) InstallDriver() error { return a.fail }
func (a *app) RemoveDriver() error  { return a.fail }
func (a *app) ShowLog() error       { return a.fail }

func (a *app) ExportFeedback() error        { a.exports++; return a.fail }
func (a *app) Reports() Reporter            { return a.mail }
func (a *app) PowerOff(ids ...string) error { a.offs = append(a.offs, ids...); return a.fail }
func (a *app) CheckStations()               { a.checks++ }
func (a *app) SwitchStations(on bool, ids ...string) error {
	a.turned = append(a.turned, pick(on, "on ", "off ")+strings.Join(ids, " "))
	return a.fail
}
func (a *app) SetPart(id, part string) error {
	a.parts = append(a.parts, [2]string{id, part})
	return a.fail
}

func newApp() *app {
	return &app{about: About{
		Version: "0.12.3", Updates: true, Headsets: []Paired{{"demo-a1b2", "PICO Space Pro"}},
		Settings: store.Settings{CheckUpdates: true, KeepRunning: true, WithSteamVR: true, Together: true},
	}}
}

// play makes a window that shows the stories one after another.
type player struct {
	*ui.Tester
	win *Window
	app *app
	now time.Time
}

func play(l words.Lang, w, h float32, isDark bool) *player {
	return playIn(l, w, h, isDark, func(view func()) { view() })
}

// playGray has all words in a layer, as those are that fade. Windows draws them in shades of gray there, and at rest with
// ClearType, so a test that compares both point by point needs one of the two. Words on opaque paper of their own, as on a
// button, would have ClearType in a layer too: this paper lets a 255th through.
func playGray(l words.Lang, w, h float32) *player {
	return playIn(l, w, h, false, func(view func()) {
		ui.Column().Style(fill).Children(view).Cache()
		light, dark := themes(ui.Preferences{})
		light.Surface.A, light.Accent.A = 254, 254
		ui.Current().SetThemes(light, dark)
	})
}

func playIn(l words.Lang, w, h float32, isDark bool, in func(view func())) *player {
	p := &player{app: newApp(), now: time.Unix(1_000_000, 0)}
	p.win = NewWindow(p.app, l)
	p.win.away = func(f func()) { f() }
	p.Tester = ui.NewTesterWith(func() { in(p.win.View) }, w, h, ui.TesterOptions{Dark: isDark, Now: p.now})
	p.SetTitleBar(ui.TitleBar{Height: BarHeight, Right: 138, Bottom: BarHeight})
	return p
}

// HasText also finds a text whose words are kept together.
func (p *player) HasText(s string) bool {
	return p.Tester.HasText(s) || p.Tester.HasText(whole(p.win.lang.Peek(), s))
}

// show gives the window a state and waits until nothing moves.
func (p *player) show(f stories.Frame) {
	p.win.Show(f.Status)
	p.Advance(2 * time.Second)
}

func frames(t testing.TB) []stories.Frame {
	if played == nil {
		played = playAll(t)
	}
	// A test can change its own.
	all := slices.Clone(played)
	for i := range all {
		all[i].Status.View.Things = slices.Clone(all[i].Status.View.Things)
	}
	return all
}

// played are the stories. It takes a third of a second to play them.
var played []stories.Frame

func playAll(t testing.TB) []stories.Frame {
	all, err := stories.All(t.TempDir(), 7)
	if err != nil {
		t.Fatal(err)
	}
	at := slices.IndexFunc(all, func(f stories.Frame) bool { return f.Name == "ceiling/settled" })
	if at < 0 {
		t.Fatal("no settled room")
	}
	// Knees, elbows and chest, as people with full tracking wear them.
	many := all[at]
	many.Name = "ceiling/many"
	things, me := slices.Clone(many.Status.View.Things), many.Status.View.Me.P
	for i, p := range []geo.V3{{-.16, .52, .1}, {.17, .5, .12}, {-.3, 1.12, .1}, {.32, 1.1, .1}, {.02, 1.32, .08}} {
		at := align.Pose{P: geo.V3{me[0] + p[0], p[1], me[2] + p[2]}, Q: geo.One}
		things = append(things, align.Thing{ID: fmt.Sprint("more ", i), Kind: "tracker", Valid: true, Headset: &at, SteamVR: &at})
	}
	many.Status.View.Things = things
	return append(append(all, many), waits(all)...)
}

// waits are the pages between a measurement and the sync with four stations: the headset compares, it takes long, SteamVR
// or OpenHouse is not ready, two checks failed, and one station is left out.
func waits(all []stories.Frame) []stories.Frame {
	of := func(name string) stories.Frame {
		return all[slices.IndexFunc(all, func(f stories.Frame) bool { return f.Name == name })]
	}
	before, after := of("four/stream"), of("four/settled")
	hidden := of("driver/hidden")
	hidden.Name, hidden.Status.Setup.Launcher = "driver/launcher", "BaseStationUtility.exe"
	frame := func(name string, say align.Say, change func(v *align.View)) stories.Frame {
		f := before
		if say == align.Aligned {
			f = after
		}
		f.Name, f.Status.View.Say, f.Status.View.Things = "four/"+name, say, slices.Clone(f.Status.View.Things)
		change(&f.Status.View)
		return f
	}
	// The headset has measured all of them, but nobody knows yet which is which in the list.
	apart := func(v *align.View) {
		v.Found = v.Stations
		for i, t := range after.Status.View.Things {
			if t.Kind == "station" {
				v.Things = append(v.Things, align.Thing{ID: fmt.Sprint("seen ", i), Kind: t.Kind, Headset: t.Headset, Seen: true, Number: i + 1})
			}
		}
	}
	// The driver is switched off, by SteamVR itself after a crash or by the user.
	off := func(name string, change func(*engine.Setup)) stories.Frame {
		f := of("ceiling/install")
		f.Name, f.Status.Setup.Off, f.Status.Setup.Blocked = "driver/"+name, true, strings.HasPrefix(name, "blocked")
		change(&f.Status.Setup)
		return f
	}
	// Overlap is on, but SteamVR does not load the driver that brings the headset.
	dark := func(name string, change func(*engine.Setup)) stories.Frame {
		f := of("ceiling/search")
		f.Name = "driver/" + name
		change(&f.Status.Setup)
		return f
	}
	busy := frame("headset-busy", align.NoHeadset, func(v *align.View) { v.Linked, v.Head, v.Me = false, true, nil })
	busy.Status.HeadsetBusy = true
	unread := stories.Frame{Name: "start/unreadable"}
	unread.Status.SettingsUnreadable, unread.Status.Setup.Unknown = true, true
	const three = "01spacecalibrator, observer, simplehmd"
	return []stories.Frame{
		hidden, busy, unread,
		off("blocked-both", func(s *engine.Setup) { s.HeadsetBlocked, s.StillBlocked = "VirtualDesktop", three+", other" }),
		off("blocked-both-running", func(s *engine.Setup) { s.HeadsetBlocked, s.StillBlocked, s.Running = "VirtualDesktop", three, true }),
		off("off-both", func(s *engine.Setup) { s.HeadsetBlocked = "pico" }),
		dark("headset", func(s *engine.Setup) { s.HeadsetBlocked = "pico" }),
		dark("headset-running", func(s *engine.Setup) { s.HeadsetBlocked, s.Running = "VirtualDesktop", true }),
		dark("headset-hidden", func(s *engine.Setup) { s.HeadsetBlocked, s.Running, s.Hidden = "pico", true, true }),
		dark("headset-choices", func(s *engine.Setup) { s.HeadsetChoices = "VirtualDesktop, alvr_server, pico" }),
		dark("headset-disabled", func(s *engine.Setup) { s.HeadsetDisabled, s.Running = "VirtualDesktop", true }),
		off("blocked", func(*engine.Setup) {}),
		off("blocked-running", func(s *engine.Setup) { s.Running = true }),
		off("blocked-hidden", func(s *engine.Setup) { s.Running, s.Hidden = true, true }),
		off("off", func(*engine.Setup) {}),
		off("off-running", func(s *engine.Setup) { s.Running = true }),
		off("off-hidden", func(s *engine.Setup) { s.Running, s.Hidden = true, true }),
		frame("app-closed", align.NoHeadset, func(v *align.View) { v.Linked, v.Head, v.Me = false, true, nil }),
		frame("compares", align.Joining, func(v *align.View) { apart(v); v.Matching = true }),
		frame("compares-long", align.StationWait, func(v *align.View) { apart(v); v.Matching = true }),
		frame("early", align.Early, apart),
		frame("early-long", align.Early, func(v *align.View) { apart(v); v.SurveyDelayed = true }),
		frame("failed", align.Look, func(v *align.View) { apart(v); v.FailedChecks = true }),
		frame("disputed", align.Look, func(v *align.View) { apart(v); v.FailedChecks, v.FailedAgain = true, true }),
		frame("weak", align.Look, func(v *align.View) { apart(v); v.FailedChecks, v.LowAccuracy = true, true }),
		frame("weak-again", align.Look, func(v *align.View) {
			apart(v)
			v.FailedChecks, v.LowAccuracy, v.FailedAgain = true, true, true
		}),
		frame("disputed-house", align.Look, func(v *align.View) {
			apart(v)
			v.FailedChecks, v.FailedAgain, v.From = true, true, "openhouse"
		}),
		frame("one-out", align.Aligned, func(v *align.View) {
			v.Found = v.Stations - 1
			i := slices.IndexFunc(v.Things, func(t align.Thing) bool { return t.Kind == "station" })
			at := *v.Things[i].SteamVR
			at.P = at.P.Add(geo.V3{.45, -.2, .35})
			v.Things[i].Headset, v.Things[i].SteamVR, v.Things[i].Seen, v.Things[i].Misplaced = nil, &at, false, true
		}),
	}
}

// powers are the states of the switch that wakes the stations with SteamVR.
var powers = map[string]engine.StationPower{
	"no-bluetooth":  {State: "no-bluetooth"},
	"unknown":       {State: "idle"},
	"bluetooth-off": {State: "bluetooth-off"},
	"denied":        {State: "idle", Failure: "denied"},
	"no-answer":     {State: "idle", Stations: []engine.StationState{{Serial: "LHB-5A000002", State: "no-answer"}}},
	"refused":       {State: "idle", Stations: []engine.StationState{{Serial: "LHB-5A000002", State: "no-answer", Failure: "refused"}}},
	"waking":        {State: "waking", Stations: []engine.StationState{{Serial: "LHB-5A000001", State: "on"}, {Serial: "LHB-5A000002", State: "waking"}}},
	"asleep":        {State: "idle", Stations: []engine.StationState{{Serial: "LHB-5A000001", State: "asleep"}, {Serial: "LHB-5A000002", State: "asleep"}}},
}

func frame(t testing.TB, name string) stories.Frame {
	for _, f := range frames(t) {
		if f.Name == name {
			return f
		}
	}
	t.Fatalf("no story %q", name)
	return stories.Frame{}
}

// LOOK_PICTURES is a folder for pictures of the window, and LOOK the names of the stories, the languages, the themes, the
// size and the scale: "ceiling/settled ceiling/stream;zh en;light dark;980x660;2". A name can end with +settings,
// with +end for their end with all languages, with +address, with +body, and with +over or +down for the pointer on the
// button of the settings, +help for the open answer, or the name of one of the updates.
func TestPictures(t *testing.T) {
	folder := os.Getenv("LOOK_PICTURES")
	if folder == "" {
		t.Skip("set LOOK_PICTURES and LOOK to draw pictures")
	}
	of := strings.Split(os.Getenv("LOOK"), ";")
	var w, h, scale float32 = 980, 660, 2
	fmt.Sscanf(of[3], "%fx%f", &w, &h)
	fmt.Sscanf(of[4], "%f", &scale)
	all := append(frames(t), variants(t)...)
	for _, l := range strings.Fields(of[1]) {
		for _, theme := range strings.Fields(of[2]) {
			p := play(words.Of(l), w, h, theme == "dark")
			p.SetScale(scale)
			p.app.mail = newMail()
			for _, name := range strings.Fields(of[0]) {
				name, extra, _ := strings.Cut(name, "+")
				for _, f := range all {
					if strings.ReplaceAll(f.Name, " ", "_") != name {
						continue
					}
					p.win.Fresh()
					f.Status.Update = updates[extra]
					if power, ok := powers[extra]; ok {
						f.Status.StationPower = power
						name += "-" + extra
						extra = map[string]string{"waking": "", "asleep": "devices"}[extra]
						if power.State == "no-bluetooth" || power.State == "bluetooth-off" || power.Failure != "" || len(power.Stations) < 2 {
							extra = "settings"
						}
					}
					p.show(f)
					if _, ok := updates[extra]; ok {
						name += "-" + extra
					}
					switch extra {
					case "failed":
						p.win.failed.Set(words.Failure(words.Of(l), errors.New("nobody knows")))
						p.Advance(time.Second)
						name += "-failed"
					case "news":
						p.Hover(p.win.page.Peek().Offer.Button.Text)
						p.Advance(time.Second)
					case "settings", "end":
						p.win.settings.Set(false)
						p.Key(ui.Cmd, ui.KeyComma)
						p.Advance(time.Second)
						name += "-settings"
						if extra == "end" {
							p.Scroll(ui.Point{X: 60, Y: h / 2}, 0, 10000)
							p.Advance(time.Second)
							name += "-end"
						}
					case "devices":
						p.win.devices.Set(true)
						p.Advance(time.Second)
					case "address":
						p.win.run(words.Address)
						p.Advance(time.Second)
						name += "-address"
					case "help":
						f.Status.View.CanLook = true
						p.show(f)
						p.win.asks.Set(true)
						p.Advance(time.Second)
						name += "-help"
					case "body":
						if err := p.Click(roomWords[words.Of(l)].body); err != nil {
							t.Fatal(err)
						}
						p.Advance(2 * time.Second)
						name += "-body"
					case "over", "down":
						at, ok := p.Find(sheetWords[words.Of(l)].settings)
						if !ok {
							t.Fatal("no way into the settings")
						}
						on := ui.Point{X: at.X + at.W/2, Y: at.Y + at.H/2}
						p.MoveTo(on)
						if extra == "down" {
							p.Press(on, 0)
						}
						p.Advance(time.Second)
						name += "-" + extra
					}
					save(t, filepath.Join(folder, strings.ReplaceAll(name, "/", "-")+"."+l+"."+theme+".png"), p.picture(scale))
					switch extra {
					case "settings", "end", "address":
						p.Key(0, ui.KeyEscape)
					case "body":
						if err := p.Click(roomWords[words.Of(l)].room); err != nil {
							t.Fatal(err)
						}
					case "news", "over", "down":
						away := ui.Point{X: 2, Y: h - 2}
						p.MoveTo(away)
						p.Release(away)
					}
				}
			}
			p.Close()
		}
	}
}

// LOOK_FILM is a folder for 30 pictures of the window a second, and LOOK the story, the names where the film begins and ends,
// the language, the theme, the size, the scale, and how many seconds each name stands: "ceiling;stream;settled;zh;dark;980x660;1;1.5".
func TestFilm(t *testing.T) {
	folder := os.Getenv("LOOK_FILM")
	if folder == "" {
		t.Skip("set LOOK_FILM and LOOK to draw a film")
	}
	of := strings.Split(os.Getenv("LOOK"), ";")
	var w, h, scale, stand float32
	fmt.Sscanf(of[5], "%fx%f", &w, &h)
	fmt.Sscanf(of[6], "%f", &scale)
	fmt.Sscanf(of[7], "%f", &stand)
	all, err := stories.Film(t.TempDir(), 7, of[0])
	if err != nil {
		t.Fatal(err)
	}
	named := func(name string) int {
		return slices.IndexFunc(all, func(f stories.Frame) bool { return f.Name == of[0]+"/"+name })
	}
	p := play(words.Of(of[3]), w, h, of[4] == "dark")
	defer p.Close()
	p.SetScale(scale)
	first, last := named(of[1]), named(of[2])
	p.show(all[first])
	n, due := 0, 0.
	for _, f := range all[first : last+1] {
		p.win.Show(f.Status)
		for due += pick(f.Name != "", float64(stand), .05); float64(n) < due*30; n++ {
			p.Advance(time.Second/30 - 16*time.Millisecond) // it goes on by 16 ms more
			save(t, filepath.Join(folder, fmt.Sprintf("%05d.png", n)), p.picture(scale))
		}
	}
}

// picture is the window as it looks on Windows. The three buttons of the system are not ours, so they are added here.
func (p *player) picture(scale float32) image.Image {
	img := p.Image()
	size, k := img.Bounds().Size(), light
	if r, _, _, _ := img.At(size.X-1, 0).RGBA(); r < 0x8000 {
		k = dark
	}
	bar := ui.RenderDraw(138, BarHeight, scale, func(p *ui.Painter, r ui.Rect) {
		p.Fill(r, k.Paper, 0)
		p.StrokePath(new(ui.Path).MoveTo(18, 22).LineTo(28, 22), 1, k.Ink)
		p.StrokePath(new(ui.Path).MoveTo(64.5, 17.5).LineTo(73.5, 17.5).LineTo(73.5, 26.5).LineTo(64.5, 26.5).Close(), 1, k.Ink)
		p.StrokePath(new(ui.Path).MoveTo(110, 17).LineTo(120, 27).MoveTo(120, 17).LineTo(110, 27), 1, k.Ink)
	})
	draw.Draw(img, bar.Bounds().Add(image.Pt(size.X-bar.Bounds().Dx(), 0)), bar, image.Point{}, draw.Src)
	return img
}

func save(t *testing.T, name string, img image.Image) {
	out, err := os.Create(name)
	if err != nil {
		t.Fatal(err)
	}
	defer out.Close()
	if err := (&png.Encoder{CompressionLevel: png.BestSpeed}).Encode(out, img); err != nil {
		t.Fatal(err)
	}
}

// CARD_PICTURES is a folder for pictures of the card in the four languages, with LOOK as above. A name can end with +settings
// and with +languages.
func TestCardPictures(t *testing.T) {
	folder := os.Getenv("CARD_PICTURES")
	if folder == "" {
		t.Skip("set CARD_PICTURES and LOOK to draw pictures")
	}
	of := strings.Split(os.Getenv("LOOK"), ";")
	all := append(frames(t), variants(t)...)
	for _, l := range strings.Fields(of[1]) {
		for _, name := range strings.Fields(of[0]) {
			name, extra, _ := strings.Cut(name, "+")
			for _, f := range all {
				if strings.ReplaceAll(f.Name, " ", "_") != name {
					continue
				}
				c, now := NewCard(words.Of(l)), time.Unix(1_000_000, 0)
				if power, ok := powers[extra]; ok {
					f.Status.StationPower = power
					name += "-" + extra
					extra = pick(extra == "waking" || extra == "asleep", "", "settings")
				}
				rest := func() {
					for c.Step(now) != Same {
						ui.RenderDraw(CardWidth, CardHeight, .2, c.Draw) // the names find their places
						now = now.Add(16 * time.Millisecond)
					}
				}
				c.Show(f.Status)
				rest()
				if extra == "over" || extra == "down" {
					on := c.targets[slices.IndexFunc(c.targets, func(t Target) bool { return t.id == "settings" })].Rect
					c.Point("move", float64(on.X+on.W/2), float64(on.Y+on.H/2))
					if extra == "down" {
						c.Point("down", float64(on.X+on.W/2), float64(on.Y+on.H/2))
					}
					rest()
					name += "-" + extra
				} else if extra == "help" {
					f.Status.View.CanLook = true
					c.Show(f.Status)
					c.asks, c.changed = true, true
					rest()
					name += "-help"
				} else if extra != "" {
					a := newApp().about
					c.sheet, c.about, c.changed = settingsSheet, &a, true
					rest()
					name += "-" + extra
				}
				save(t, filepath.Join(folder, strings.ReplaceAll(name, "/", "-")+"."+l+".png"), ui.RenderDraw(CardWidth, CardHeight, 1, c.Draw))
			}
		}
	}
}

// BenchmarkStep is one picture of the room in the movement that explains a step.
func BenchmarkStep(b *testing.B) {
	for _, name := range []string{"ceiling/search", "ceiling/no-floor", "ceiling/stopped"} {
		b.Run(name[8:], func(b *testing.B) {
			m, now, st := NewRoom(), time.Unix(1_000_000, 0), frame(b, name).Status
			m.Show(st.View, words.For(words.Chinese, st), "头显")
			m.Size(650, 540)
			b.ReportAllocs()
			for b.Loop() {
				now = now.Add(time.Second / 30)
				if !m.Step(now) {
					m.before.t = 0
				}
				ui.RenderDraw(650, 540, 1.5, func(p *ui.Painter, r ui.Rect) { m.Draw(p, r, &light, face(words.Chinese)) })
			}
		})
	}
}

// TestTheFloorGivesWay: no dot touches a name or its line, and a little farther away the floor is as it was.
func TestTheFloorGivesWay(t *testing.T) {
	const size = 13.
	names := script{boxes: []box{{100, 100, 160, 111}, {150, 118, 200, 129}}, size: size, part: 1}
	a, b := spot{x: 206, y: 124}, spot{x: 300, y: 160}
	n := spot{x: a.y - b.y, y: b.x - a.x}
	long := math.Hypot(n.x, n.y)
	for _, r := range []float64{1, 3, 7, 14} {
		for x := 40.; x < 360; x += 1.7 {
			for y := 40.; y < 220; y += 1.7 {
				rx, ry := r, .45*r
				k := names.left(x, y, rx, ry)
				free := true
				for _, w := range names.boxes {
					dx, dy := max(w.left-x, 0, x-w.right), max(w.top-y, 0, y-w.bottom)
					if k > 0 && math.Pow(dx/(rx*k), 2)+math.Pow(dy/(ry*k), 2) < 1 {
						t.Fatalf("a dot of %.0f px at %.0f, %.0f is on a name", r, x, y)
					}
					free = free && !w.hits(box{x, y, x, y}, 3*size)
				}
				if free && k != 1 {
					t.Fatalf("a dot of %.0f px at %.0f, %.0f gives way to nothing", r, x, y)
				}
				along, off := (x-a.x)*(b.x-a.x)+(y-a.y)*(b.y-a.y), math.Abs((x-a.x)*n.x+(y-a.y)*n.y)/long
				if l := beside(a, b, x, y, rx, ry); along > 0 && along < long*long && l > 0 && l*math.Hypot(rx*n.x, ry*n.y)/long > off-1.99 {
					t.Fatalf("a dot of %.0f px at %.0f, %.0f is on a line", r, x, y)
				}
			}
		}
	}
	// Words on the card lie on the room: the dots get smaller toward their lines over a longer way, and none reaches them.
	lines := script{gaps: []gap{{box{40, 100, 200, 124}, 1}, {box{40, 124, 150, 148}, 1}}, size: size, part: 1}
	for _, r := range []float64{1, 3, 7} {
		last := 0.
		for x := 201.; x < 260; x++ {
			k := lines.left(x, 112, r, .45*r)
			if r*k > x-200 {
				t.Fatalf("a dot of %.0f px at %.0f is on the words", r, x)
			}
			if k < last || k-last > .12 {
				t.Fatalf("beside the words a dot of %.0f px goes from %.2f to %.2f at %.0f", r, last, k, x)
			}
			last = k
		}
		if last != 1 || lines.left(100, 112, r, .45*r) != 0 {
			t.Errorf("far away %.2f of a dot of %.0f px is left, under the words %.2f", last, r, lines.left(100, 112, r, .45*r))
		}
	}
	if names.part = 0; names.left(130, 105, 3, 1) != 1 {
		t.Error("the floor gives way before the name comes")
	}
}

// BenchmarkWalk is a synced player who walks. One picture of the whole window each time.
func BenchmarkWalk(b *testing.B) {
	for _, name := range []string{"ceiling/settled", "ceiling/many"} {
		b.Run(name[8:], func(b *testing.B) { walk(b, name) })
	}
}

func walk(b *testing.B, name string) {
	p := play(words.English, 980, 660, true)
	defer p.Close()
	st := frame(b, name).Status
	p.show(stories.Frame{Status: st})
	me := *st.View.Me
	b.ReportAllocs()
	for i := 0; b.Loop(); i++ {
		at := me
		at.P[0] += .004 * float64(i%50)
		st.View.Me = &at
		p.win.Show(st)
		p.Advance(33 * time.Millisecond)
		p.Image()
	}
}
