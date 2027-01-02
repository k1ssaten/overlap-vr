package look

import (
	"math"
	"strings"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// TestSideSlides: a side page comes from the left edge and goes there. What it covers stays, and nobody can reach it.
func TestSideSlides(t *testing.T) {
	p := play(words.Chinese, 980, 660, false)
	defer p.Close()
	p.app.mail = newMail()
	p.show(frame(t, "ceiling/settled"))
	title := func(name string) float32 {
		for _, a := range p.leaves() {
			// The button in the title bar has the same name.
			if a.Name == name && a.UnclippedBounds.Y > BarHeight {
				return a.UnclippedBounds.X
			}
		}
		return float32(math.NaN())
	}
	home, _ := p.AccessNamed("已同步")
	edge := p.win.at.Peek().edge
	help := p.win.page.Peek().Help.Text
	for _, x := range []struct {
		name        string
		open, leave func()
	}{
		{"设置", func() { p.Click("设置") }, func() { p.Click("完成") }},
		{"设备", func() { p.Click("设备") }, func() { p.Key(0, ui.KeyEscape) }},
		{"反馈", func() { p.win.run(words.Feedback) }, func() { p.Click("返回") }},
	} {
		x.open()
		p.Advance(turning / 4)
		early := title(x.name)
		p.Advance(turning / 4)
		later := title(x.name)
		p.Advance(turning)
		at := title(x.name)
		if !(early < later && later < at) || at != edge {
			t.Errorf("%s: %.1f, %.1f and then %.1f, not at %.1f", x.name, early, later, at, edge)
		}
		if _, ok := p.AccessNamed(help); ok {
			t.Errorf("%s: what is under it can still be reached", x.name)
		}
		p.Advance(time.Second)
		was := p.Stats().Frames
		p.Advance(time.Second)
		// The cursor in the field for the feedback blinks.
		if now := p.Stats().Frames; now != was && x.name != "反馈" {
			t.Errorf("%s: %d frames at rest", x.name, now-was)
		}
		was = p.Stats().Frames
		x.leave()
		p.Advance(turning / 2)
		if now := p.Stats().Frames; now < was+5 {
			t.Errorf("%s goes without a movement: %d frames", x.name, now-was)
		}
		p.Advance(time.Second)
		if again, ok := p.AccessNamed("已同步"); !ok || again.Bounds != home.Bounds || !math.IsNaN(float64(title(x.name))) {
			t.Errorf("%s: the page is not as before", x.name)
		}
	}
	// The button that opens a page closes it too.
	p.Click("设置")
	p.Advance(time.Second)
	if at, _ := p.AccessByRole(ui.RoleButton, "设置"); !at.Selected || !p.win.settings.Peek() {
		t.Errorf("the button does not show that its page is open: %+v", at)
	}
	p.Click("设置")
	p.Advance(time.Second)
	if p.win.settings.Peek() {
		t.Error("a second press does not close the settings")
	}
	// With less motion nothing moves.
	p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
	p.Click("设置")
	p.Advance(30 * time.Millisecond)
	if at := title("设置"); at != edge {
		t.Errorf("the page moves: %.1f", at)
	}
	// From one side page to the other, with the buttons of the title bar: only one is open.
	p.win.settings.Set(false)
	p.Advance(time.Second)
	for _, x := range []struct{ press, open, shut string }{{"设置", "语言", "全部关闭"}, {"设备", "左手柄", "语言"}, {"设置", "语言", "左手柄"}, {"反馈", "提交", "左手柄"}, {"设备", "左手柄", "提交"}} {
		p.Click(x.press)
		p.Advance(time.Second)
		if _, ok := p.AccessNamed(x.shut); ok || !p.HasText(x.open) && !p.win.devices.Peek() {
			t.Errorf("%s: %q is still there, or %q is missing", x.press, x.shut, x.open)
		}
		if p.win.devices.Peek() == p.win.settings.Peek() {
			t.Errorf("%s: two side pages at the same time", x.press)
		}
	}
}

// TestOneLine: all that can be pressed in the settings ends at one line, and stands beside the first line of its name.
func TestOneLine(t *testing.T) {
	for _, l := range tongues {
		for _, size := range [][2]float32{{900, 640}, {980, 660}, {1440, 900}} {
			var bad problems
			p, x := play(l, size[0], size[1], false), sheetWords[l]
			p.app.about.Headsets = []Paired{{"x-69a5", "B3110"}, {"x-a787", "B3110"}}
			f := frame(t, "ceiling/search")
			f.Status.StationPower = engine.StationPower{State: "idle"}
			p.show(f)
			p.Key(ui.Cmd, ui.KeyComma)
			p.Advance(time.Second)
			at := layoutOf(ui.Size{Width: size[0], Height: size[1]})
			end := at.edge + at.side
			near := func(a, b float32) bool { return math.Abs(float64(a-b)) < .6 }
			rows := map[string]float32{} // the middle of the first line of each name
			switches := 0
			for _, a := range p.AccessAll() {
				b := a.UnclippedBounds
				if a.Role == ui.RoleSwitch {
					switches++
					rows[a.Name] = b.Y + b.H/2
					bad.add(near(b.X+b.W, end), "the switch %q ends at %.1f, not at %.1f", a.Name, b.X+b.W, end)
				}
			}
			for _, a := range p.leaves() {
				b := a.UnclippedBounds
				if a.Name == x.remove || a.Name == x.uninstall {
					bad.add(near(b.X+b.W, end), "%q ends at %.1f, not at %.1f", a.Name, b.X+b.W, end)
				}
				if mid, ok := rows[a.Name]; ok && a.Role != ui.RoleSwitch {
					bad.add(near(b.Y+10, mid), "%q stands at %.1f, its switch at %.1f", a.Name, b.Y+10, mid)
					bad.add(near(b.X, at.edge) && b.H < 21, "%q begins at %.1f and is %.0f high", a.Name, b.X, b.H)
				}
			}
			bad.add(switches == 6, "%d switches", switches)
			report(t, bad, "%v %v", l, size)
			p.Close()
		}
	}
}

// TestSettingsFit: with two headsets and all switches, the whole list is in sight in the smallest window and in each that is
// higher, also with a line that tells what is missing. The feedback stands below it.
func TestSettingsFit(t *testing.T) {
	for _, l := range tongues {
		for _, high := range []float32{640, 660, 690, 720, 760, 1000} {
			p := play(l, 900, high, false)
			p.app.mail = newMail()
			p.app.about.Headsets = []Paired{{"x-69a5", "B3110"}, {"x-a787", "B3110"}}
			p.app.about.Settings.StationPower = true
			f := frame(t, "ceiling/settled")
			f.Status.StationPower = powers["unknown"]
			p.show(f)
			p.Key(ui.Cmd, ui.KeyComma)
			p.Advance(time.Second)
			driver := "SteamVR " + strings.ToLower(p.win.page.Peek().Links[0].Name)
			for _, name := range []string{driver + " " + sheetWords[l].uninstall, reportWords[l].title, sheetWords[l].log} {
				a, ok := p.AccessByRole(ui.RoleButton, name)
				if b := a.UnclippedBounds; !ok || !boxOf(b).in(boxOf(a.Bounds)) || b.Y+b.H > high-10 {
					t.Errorf("%v: %q ends at %.1f of %.0f, seen %+v of %+v", l, name, b.Y+b.H, high, a.Bounds, b)
				}
			}
			p.Close()
		}
	}
}

// TestLimits: what the app cannot repair stands beside the setting or the list that it limits, and nowhere else.
func TestLimits(t *testing.T) {
	for _, l := range tongues {
		var bad problems
		p, x, d := play(l, 900, 640, false), sheetWords[l], deviceWords[l]
		says := func(when string, on bool, texts ...string) {
			for _, text := range texts {
				bad.add(p.HasText(whole(l, text)) == on, "%s: %q is there: %v", when, text, !on)
			}
		}
		f := frame(t, "ceiling/settled")
		f.Status.Setup.Follows = true
		p.app.about.Settings.WithSteamVR, p.app.about.Settings.KeepRunning = true, true
		p.show(f)
		p.Key(ui.Cmd, ui.KeyComma)
		p.Advance(time.Second)
		says("all is well", false, x.withNot, x.noTray)
		f.Status.Setup.Follows, f.Status.Setup.TrayUnavailable = false, true
		p.show(f)
		p.Advance(time.Second)
		says("limited", true, x.withNot, x.noTray)
		p.app.about.Settings.WithSteamVR, p.app.about.Settings.KeepRunning = false, false
		p.win.reload()
		p.Advance(time.Second)
		says("switched off", false, x.withNot, x.noTray)
		p.Click(x.done)
		p.Advance(time.Second)
		p.Click(d.title)
		p.Advance(time.Second)
		says("the card works", false, d.noCard)
		f.Status.Setup.PanelUnavailable = true
		p.show(f)
		p.Advance(time.Second)
		says("no card", true, d.noCard)
		says("no card", false, d.refusedOnce, d.refused)
		f.Status.Setup.CardRefused = engine.RestartHelps
		p.show(f)
		says("refused once", true, d.refusedOnce)
		says("refused once", false, d.noCard, d.refused)
		f.Status.Setup.CardRefused = engine.StartAsUsual
		p.show(f)
		says("refused", true, d.refused)
		says("refused", false, d.noCard, d.refusedOnce)
		report(t, bad, "%v", l)
		p.Close()
	}
}

// TestRoomStaysWhole: beside a side page the whole room is in sight. No name ends under the page.
func TestRoomStaysWhole(t *testing.T) {
	for _, l := range tongues {
		for _, size := range [][2]float32{{900, 640}, {965, 640}, {1440, 900}} {
			for _, name := range []string{"ceiling/settled", "ceiling/many", "four/settled", "ceiling/search"} {
				var bad problems
				p := play(l, size[0], size[1], false)
				p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
				p.win.room.trace = &trace{}
				f := frame(t, name)
				p.show(f)
				at := layoutOf(ui.Size{Width: size[0], Height: size[1]})
				for _, x := range []struct {
					open func()
					wide float32
					room bool // the other page looks at the body, without the stations
				}{{p.win.open, at.side, true}, {p.win.showDevices, at.side, false}} {
					if !x.room && len(p.win.page.Peek().Devices) == 0 {
						continue
					}
					x.open()
					p.Advance(time.Second / 3)
					edge := float64(at.edge + x.wide + gutter + melts)
					for i, n := range p.win.room.trace.names {
						bad.add(n.left >= edge-1 && n.right <= float64(size[0]), "%s: %q stands at %.0f to %.0f, the page ends at %.0f", name, p.win.room.trace.texts[i], n.left, n.right, edge)
					}
					if x.room {
						bad = append(bad, roomProblems(p.win.room, f.Status.View)...)
					}
				}
				report(t, bad, "%v %v", l, size)
				p.Close()
			}
		}
	}
}

// TestSettingRows: the words of a switch turn it too, and what cannot be taken back needs a second press.
func TestSettingRows(t *testing.T) {
	p, x := play(words.Chinese, 980, 700, false), sheetWords[words.Chinese]
	defer p.Close()
	p.app.about.Headsets = []Paired{{"x-69a5", "B3110"}, {"x-a787", "B3110"}}
	f := frame(t, "ceiling/settled")
	f.Status.StationPower = powers["no-answer"]
	p.app.about.Settings.StationPower = true
	p.show(f)
	p.Key(ui.Cmd, ui.KeyComma)
	p.Advance(time.Second)
	click := func(name string) {
		t.Helper()
		if err := p.Click(name); err != nil {
			t.Error(err)
		}
		p.Advance(time.Second / 2)
	}
	click(x.keep)
	if p.app.about.Settings.KeepRunning {
		t.Error("the name of a switch does not turn it")
	}
	click(whole(words.Chinese, p.win.page.Peek().Power.Text))
	if p.app.about.Settings.StationPower {
		t.Error("the second line of a switch does not turn it")
	}
	// The headset that is connected stands beside the one that is not. Each has its own way out.
	gone, forget := x.offline, "头显 A787 "
	if !p.HasText("已连接") || !p.HasText(gone) {
		t.Error("it does not tell which headset is connected")
	}
	ends := func(name string) float32 {
		a, _ := p.AccessNamed(name)
		return a.Bounds.X + a.Bounds.W
	}
	edge := ends(forget + x.remove)
	click(forget + x.remove)
	if len(p.app.forgot) != 0 || !p.HasText(x.removes) || !p.HasText(gone) {
		t.Errorf("one press removes a headset: %q", p.app.forgot)
	}
	if at := ends(forget + x.removes); edge == 0 || at != edge {
		t.Errorf("the words of the second press end at %.1f, those of the first at %.1f", at, edge)
	}
	p.MoveTo(ui.Point{X: 700, Y: 600})
	p.Advance(time.Second / 2)
	if p.HasText(x.removes) {
		t.Error("it still waits although the pointer has gone")
	}
	click(forget + x.remove)
	click(forget + x.removes)
	if len(p.app.forgot) != 1 || p.app.forgot[0] != "x-a787" {
		t.Errorf("removed: %q", p.app.forgot)
	}
	// Every language and every look is one press away.
	click(x.language + " 日本語")
	if p.app.about.Language != "ja" {
		t.Errorf("chosen: %q", p.app.about.Language)
	}
	click(x.look + " " + x.dark)
	if p.app.about.Settings.Appearance != store.Dark {
		t.Errorf("chosen: %q", p.app.about.Settings.Appearance)
	}
	click(x.look + " " + x.system)
	if p.app.about.Settings.Appearance != "" {
		t.Errorf("chosen: %q", p.app.about.Settings.Appearance)
	}
}

// TestSmallest: the window never has to be larger than its display.
func TestSmallest(t *testing.T) {
	for _, x := range [][4]int{{2560, 1392, 900, 640}, {1280, 672, 900, 640}, {1097, 569, 900, 569}, {960, 492, 900, 492}, {800, 552, 800, 552}} {
		if w, h := Smallest(x[0], x[1]); w != x[2] || h != x[3] {
			t.Errorf("%v: %d, %d", x, w, h)
		}
	}
}

// TestStepsOnOneLine: the four things that a sync needs stand on the last line of the room, in every language, also in the
// smallest window.
// Once the worlds are one, the title tells what is missing. Four ticks beside "Stream paused" would say the opposite.
func TestNoStepsAfterTheSync(t *testing.T) {
	p := play(words.English, 900, 640, false)
	defer p.Close()
	for name, there := range map[string]bool{"ceiling/search": true, "paused/passthrough": false, "paused/off": false} {
		p.show(frame(t, name))
		p.Advance(time.Second)
		x := p.win.page.Peek().Links[0]
		if _, got := p.AccessNamed(x.Name + ": " + x.Text); got != there {
			t.Errorf("%s: steps %v", name, got)
		}
	}
}

func TestStepsOnOneLine(t *testing.T) {
	for _, l := range tongues {
		for _, size := range [][2]float32{{900, 640}, {980, 660}} {
			p := play(l, size[0], size[1], false)
			p.show(frame(t, "ceiling/search"))
			p.Advance(time.Second)
			for i, x := range p.win.page.Peek().Links {
				at, ok := p.AccessNamed(x.Name + ": " + x.Text)
				if mid := at.Bounds.Y + at.Bounds.H/2; !ok || mid < size[1]-lastLine-1 || mid > size[1]-lastLine+1 {
					t.Errorf("%v %v: step %d stands at %v", l, size, i, at.Bounds)
				}
			}
			p.Close()
		}
	}
}
