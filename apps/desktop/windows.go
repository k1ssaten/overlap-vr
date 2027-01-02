package main

import (
	_ "embed"
	"log/slog"
	"maps"
	"reflect"
	"strings"
	"time"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
	"github.com/k1ssaten/overlap-vr/apps/desktop/locales"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

var (
	//go:embed tray/aligned-light.png
	alignedLight []byte
	//go:embed tray/aligned-dark.png
	alignedDark []byte
	//go:embed tray/apart-light.png
	apartLight []byte
	//go:embed tray/apart-dark.png
	apartDark []byte
)

// The UI thread owns the window, its signals and the tray.
type windows struct {
	loading   <-chan struct{} // nil after startup settings have been applied
	shownCode string
	engine    *engine.Engine
	updates   *updates
	log       *slog.Logger
	do        look.Actions
	model     *look.Window
	feed      statusFeed
	win       *mygo.Window
	readyAt   int64
	starting  func()
	alert     bool
	tray      *mygo.Tray
	shown     align.Say
	shownKept bool
	turning   string // on or off: the stations that the menu of the tray switches
	nextCheck time.Time
	away      bool
}

// On Windows a covered window is still visible to MyGo.
var covered = func(*mygo.Window) bool { return false }

func (w *windows) start(quiet bool) {
	mygo.App.OnWindowAllClosed(func() {})
	mygo.App.OnLocaleChanged(func(tag string) { w.model.SetLanguage(words.Of(tag)) })
	w.addTray(mygo.NewTray(mygo.TrayOptions{ID: "main", Icon: apartLight, ToolTip: "Overlap", Menu: w.menu()}))
	if !quiet {
		w.show()
	}
	done := make(chan struct{})
	mygo.App.OnQuit(func() { close(done) })
	go func() {
		const idle = 250 * time.Millisecond
		delay := idle
		tick := time.NewTicker(delay)
		defer tick.Stop()
		for {
			select {
			case <-done:
				return
			case <-tick.C:
				next := idle
				mygo.RunOnMain(func() {
					if w.update(time.Now()) {
						next = time.Second / 30
					}
				})
				if next != delay {
					delay = next
					tick.Reset(delay)
				}
			}
		}
	}()
}

// Window.Update would request another frame even if nothing changed.
func (w *windows) update(now time.Time) bool {
	win := w.win
	seen := win != nil && win.IsVisible() && !win.IsMinimized()
	w.model.Front(seen && win.IsFocused())
	if seen {
		if win.IsFocused() {
			w.present(w.engine.Status())
			return true
		}
		if !now.Before(w.nextCheck) {
			w.nextCheck = now.Add(200 * time.Millisecond)
			return w.unfocused(w.engine.Status())
		}
		if !w.away {
			w.present(w.engine.Status())
			return true
		}
	}
	w.away = win != nil
	w.paintTray(w.engine.Tray())
	return false
}

// Even a fully covered window can be captured. Pause only the motion.
func (w *windows) unfocused(s engine.Status) bool {
	if !inHeadset(s.View) && !covered(w.win) {
		w.present(s)
		return true
	}
	last := w.feed.last
	w.paintTray(s.View.Say, s.View.Kept)
	w.away = true
	if w.feed.ready && s.Setup == last.Setup && s.View.Say == last.View.Say &&
		(s.View.Me == nil) == (last.View.Me == nil) && inHeadset(s.View) == inHeadset(last.View) &&
		samePage(w.model.Page(), words.For(words.Of(mygo.App.Locale()), s)) {
		return false
	}
	w.fresh(s)
	return false
}

func samePage(a, b words.Page) bool {
	// Off-screen distances belong to the frozen poses. Names and warnings do not.
	if !maps.EqualFunc(a.Names, b.Names, func(x, y words.Name) bool {
		x.Away, y.Away = "", ""
		return x == y
	}) {
		return false
	}
	a.Names, b.Names = nil, nil
	return reflect.DeepEqual(a, b)
}

func inHeadset(v align.View) bool {
	return v.SteamVR && v.Head && v.Say != align.Asleep
}

// Keep both snapshots in place so equality checks do not box two copies
// of the entire room on every idle tick.
type statusFeed struct {
	last, next engine.Status
	ready      bool
}

func (f *statusFeed) changed(s engine.Status) bool {
	f.next = s
	if f.ready && reflect.DeepEqual(&f.last, &f.next) {
		return false
	}
	f.last, f.ready = s, true
	return true
}

func (w *windows) pageEvent(s engine.Status) {
	if code := s.PageEvent(); code != w.shownCode && w.log != nil {
		w.shownCode = code
		w.log.Info("shown page=pc."+code, "stations_in_layout", s.View.Stations, "stations_observed", s.View.Found, "stations_locked", s.View.Locked, "head_tracked", s.View.Head, "stream_lost", s.View.Away, "devices", s.View.Devices)
	}
}
func (w *windows) present(s engine.Status) {
	w.paintTray(s.View.Say, s.View.Kept)
	if w.away {
		w.away = false
		w.fresh(s)
	} else if w.feed.changed(s) {
		w.pageEvent(s)
		w.model.Show(s)
	}
}

// Put the room and the mark in their new places without replaying a missed transition.
func (w *windows) fresh(s engine.Status) {
	w.pageEvent(s)
	w.model.Fresh()
	w.feed.last, w.feed.ready = s, true
	w.model.Show(s)
}

func (w *windows) menu() *mygo.Menu {
	items := []*mygo.MenuItem{{Label: locales.TrayOpen(), Click: func(*mygo.MenuItem, *mygo.Window) { w.show() }}, mygo.Separator()}
	items = append(items, w.stations().items(func(on bool) { w.switchStations(on, w.stations()) })...)
	return mygo.NewMenu(append(items, &mygo.MenuItem{Label: locales.TrayQuit(), Click: func(*mygo.MenuItem, *mygo.Window) { mygo.App.Quit() }}))
}

func (w *windows) addTray(t *mygo.Tray, err error) {
	if err != nil {
		w.engine.TrayFailed()
		w.log.Error("tray", "error", err)
		return
	}
	w.tray = t
	// On Windows the menu opens only with the right button. The left one brings the window.
	t.OnClick(w.show)
	t.OnMenuWillOpen(func() {
		t.SetMenu(w.menu())
		w.engine.CheckStationAdapter()
	})
	again := func() { w.shown = "" }
	t.OnAppearanceChange(again)
	mygo.App.OnLocaleChanged(func(string) { t.SetMenu(w.menu()); again() })
}

// paintTray shows one ink when the worlds are one, and two when they are not.
func (w *windows) paintTray(s align.Say, kept bool) {
	if w.tray == nil || s == w.shown && kept == w.shownKept {
		return
	}
	w.shown, w.shownKept = s, kept
	tip := trayTip(s, kept)
	switch w.turning {
	case "on":
		tip = locales.TrayStationsWaking()
	case "off":
		tip = locales.TrayStationsSleeping()
	}
	dark := w.tray.Dark()
	icon := apartLight
	switch {
	case s == align.Aligned && dark:
		icon = alignedDark
	case s == align.Aligned:
		icon = alignedLight
	case dark:
		icon = apartDark
	}
	w.tray.SetIcon(icon, false)
	w.tray.SetToolTip("Overlap: " + tip)
}

func trayTip(s align.Say, kept bool) string {
	switch {
	case s == align.Aligned:
		return locales.TrayAligned()
	case s == align.Paused:
		return strings.ReplaceAll(words.StreamPaused(words.Of(mygo.App.Locale())), "\n", " ")
	case s == align.Holding, kept:
		return locales.TrayHolding()
	case s == align.Slept, s == align.Relook:
		return locales.TrayLook()
	case s == align.Asleep:
		return locales.TrayAsleep()
	}
	return locales.TrayApart()
}
