package main

import (
	"bytes"
	"encoding/json"
	"log/slog"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"slices"
	"testing"
	"testing/fstest"
	"time"

	"github.com/egoist/mygo"
	"github.com/egoist/mygo/apptest"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

func TestMain(m *testing.M) {
	dir, err := os.MkdirTemp("", "desktop-test-")
	if err != nil {
		panic(err)
	}
	mygo.App.SetPath(mygo.PathUserData, dir)
	code := apptest.Run(m)
	os.RemoveAll(dir)
	os.Exit(code)
}

// The installer and the running app must agree about the name of the data folders.
func TestAppAndInstallerUseTheSameName(t *testing.T) {
	raw, err := os.ReadFile("mygo.json")
	if err != nil {
		t.Fatal(err)
	}
	var config struct {
		Name    string
		Windows struct{ InstallDirName string }
	}
	if err := json.Unmarshal(raw, &config); err != nil {
		t.Fatal(err)
	}
	if config.Name != "Overlap" || config.Windows.InstallDirName != product {
		t.Fatal("unexpected executable or install directory")
	}

}

func TestUnfocusedDesktop(t *testing.T) {
	film, err := stories.Film(t.TempDir(), 5, "ceiling")
	if err != nil {
		t.Fatal(err)
	}
	mygo.RunOnMain(func() {
		lang := words.Of(mygo.App.Locale())
		w := &windows{model: look.NewWindow(nil, lang)}
		start := cardStatus(0)
		start.View.Say = align.NoStations
		w.present(start)
		tt := ui.NewTester(w.model.View, 980, 660)
		defer tt.Close()
		tt.SetFocused(false)
		tt.SetWindowActive(false)
		tt.Advance(2 * time.Second)
		check := func(s engine.Status) {
			want := words.For(lang, s)
			before := tt.Stats().Frames
			if w.unfocused(s) || !reflect.DeepEqual(w.model.Page(), want) || !reflect.DeepEqual(w.feed.last, s) {
				t.Errorf("missed page or room for %s", s.View.Say)
			}
			if !tt.FrameRequested() {
				t.Errorf("no repaint requested for %s", s.View.Say)
			}
			tt.Frame()
			if _, ok := tt.Find(want.Title); !ok || tt.Stats().Frames == before {
				t.Errorf("did not draw %q while unfocused", want.Title)
			}
			tt.Advance(2 * time.Second)
		}
		for _, f := range film {
			if f.Name == "ceiling/fit" || f.Name == "ceiling/settled" {
				check(f.Status)
			}
		}
		s := cardStatus(.1)
		check(s)
		s.View.CanLook = false
		check(s)
		s.View.Pauses = true
		check(s)
		s = cardStatus(.2)
		check(s)
		before := tt.Stats().Frames
		for i := range 10 * 60 * 4 {
			s = cardStatus(float64(i%10) / 10)
			s.View.Hold.Age = float64(i) / 4
			w.unfocused(s)
			tt.Advance(234 * time.Millisecond) // Advance ends with a 16 ms frame.
		}
		if n := tt.Stats().Frames - before; n != 0 {
			t.Errorf("%d frames for motion alone in ten minutes", n)
		}
		s.View.Say = align.Asleep
		old := covered
		defer func() { covered = old }()
		covered = func(*mygo.Window) bool { return true }
		check(s)
		s.View.Me = nil
		covered = func(*mygo.Window) bool { return false }
		if !w.unfocused(s) || w.away || !reflect.DeepEqual(w.feed.last, s) {
			t.Error("the room did not resume with current poses")
		}
	})
}

// The pages come in the order of what is known. Nobody reads that SteamVR is missing while the first look at it still runs.
func TestFirstPagesFollowTheFirstLook(t *testing.T) {
	for name, x := range map[string]struct {
		here  bool          // SteamVR is on this PC, without our driver
		takes time.Duration // the first look
		want  []string
	}{
		"as on a PC":        {true, 80 * time.Millisecond, []string{"driver_missing"}},
		"a disk that slept": {true, 700 * time.Millisecond, []string{"starting", "driver_missing"}},
		"no SteamVR":        {false, 80 * time.Millisecond, []string{"steam_missing"}},
	} {
		dir := t.TempDir()
		paths := filepath.Join(dir, "paths.json")
		if x.here {
			text, _ := json.Marshal(map[string][]string{"runtime": {dir}, "config": {dir}})
			if err := os.WriteFile(paths, text, 0600); err != nil {
				t.Fatal(err)
			}
		}
		var out bytes.Buffer
		log := slog.New(slog.NewTextHandler(&out, nil))
		e := engine.New(engine.Options{Data: dir, Paths: paths, Log: slog.New(slog.DiscardHandler), Driver: fstest.MapFS{}})
		done := make(chan struct{})
		go func() { time.Sleep(x.takes); e.Look(); close(done) }()
		mygo.RunOnMain(func() {
			w := &windows{engine: e, log: log, model: look.NewWindow(nil, words.English)}
			w.show()
			<-done
			// As the timer of the app does it.
			w.present(e.Status())
			w.present(e.Status())
			w.win.Destroy()
		})
		var got []string
		for _, m := range regexp.MustCompile(`shown page=pc\.(\w+)`).FindAllStringSubmatch(out.String(), -1) {
			got = append(got, m[1])
		}
		if !slices.Equal(got, x.want) {
			t.Errorf("%s: the pages are %q, not %q", name, got, x.want)
		}
	}
}

func TestDesktopLifetime(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	e := engine.New(engine.Options{Data: t.TempDir(), Log: log})
	mygo.RunOnMain(func() {
		w := &windows{engine: e, log: log, model: look.NewWindow(nil, words.English)}
		old := covered
		defer func() {
			covered = old
			if w.win != nil {
				w.win.Destroy()
			}
		}()
		now := time.Now()
		if w.update(now) || w.feed.ready {
			t.Error("tray-only app built a room")
		}
		w.show()
		win := w.win
		if win == nil || win.Page() != nil || !w.feed.ready {
			t.Error("first view is not a populated native window")
			return
		}
		w.show()
		if w.win != win {
			t.Error("second launch created another window")
		}
		win.Minimize()
		if w.update(now) {
			t.Error("minimized window requested poses")
		}
		win.Restore()
		win.Blur()
		// A capture can still show the window behind another app.
		w.present(cardStatus(0))
		covered = func(*mygo.Window) bool { return true }
		if w.update(now.Add(time.Second)) {
			t.Error("covered window requested animation")
		}
		if w.model.Page().Synced {
			t.Error("covered window still shows a previous sync")
		}
		covered = func(*mygo.Window) bool { return false }
		if !w.update(now.Add(1250*time.Millisecond)) || w.away {
			t.Error("exposing part of the window did not resume the room on the next idle tick")
		}
		win.Focus()
		if !w.update(now.Add(1250 * time.Millisecond)) {
			t.Error("focus did not resume the window")
		}
		win.Close()
		if w.win != nil || w.feed.ready || w.update(now) {
			t.Error("closed window still receives poses")
		}
		w.show()
		if w.win == nil || w.win == win || !w.feed.ready {
			t.Error("did not reopen with a fresh status")
		}
	})
}

func TestUnchangedDesktop(t *testing.T) {
	mygo.RunOnMain(func() {
		w := &windows{model: look.NewWindow(nil, words.English)}
		state := engine.Status{View: align.View{Say: align.NoSteamVR}, Setup: engine.Setup{Found: true, Driver: true}}
		w.present(state)
		tt := ui.NewTester(w.model.View, 980, 660)
		defer tt.Close()
		tt.SetReduceMotion(true) // or the picture explains the step, and has a new one from time to time
		tt.Advance(2 * time.Second)
		before := tt.Stats()
		allocs := testing.AllocsPerRun(100, func() { w.present(state) })
		tt.Frame()
		after := tt.Stats()
		if allocs != 0 || before.Frames != after.Frames || before.Bindings != after.Bindings || tt.FrameRequested() {
			t.Errorf("unchanged status: %.1f allocations, %+v -> %+v", allocs, before, after)
		}
		state.View.Say = align.Turn
		w.present(state)
		tt.Frame()
		if tt.Stats().Frames == after.Frames {
			t.Error("new status did not draw")
		}
	})
}

func TestHeadsetUse(t *testing.T) {
	v := align.View{SteamVR: true, Head: true, Say: align.Holding}
	if !inHeadset(v) {
		t.Fatal("active game without a foreground headset app")
	}
	v.Say = align.Asleep
	if inHeadset(v) {
		t.Fatal("a sleeping headset should not hide the desktop")
	}
	v.Say = align.Aligned
	v.Head = false
	if inHeadset(v) {
		t.Fatal("SteamVR alone should not hide an uncovered window")
	}
}

func TestWindowFitsWorkArea(t *testing.T) {
	mygo.RunOnMain(func() {
		win := mygo.NewWindow(mygo.WindowOptions{Width: 980, Height: 660, UseContentSize: true, TitleBarStyle: mygo.TitleBarHidden})
		defer win.Destroy()
		room := mygo.Screen.DisplayMatching(win.Bounds()).WorkArea
		win.SetBounds(mygo.Rectangle{X: room.X - 30, Y: room.Y + 10, Width: room.Width + 120, Height: room.Height + 200})
		keepSize(win)
		if got := win.Bounds(); got != room {
			t.Errorf("oversized window %v, work area %v", got, room)
		}
	})
}

func TestRefusedTrayRemainsVisibleInSettings(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	e := engine.New(engine.Options{Data: t.TempDir(), Log: log})
	w := &windows{engine: e, log: log}
	w.addTray(nil, os.ErrPermission)
	e.Look()
	if !e.Status().Setup.TrayUnavailable || !e.Store.Settings().KeepRunning || w.win != nil {
		t.Fatal("a tray failure must reach settings without opening a window or changing the preference")
	}
}
