package main

import (
	"math"
	"strings"
	"time"

	"github.com/egoist/mygo"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/locales"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

// Populate the retained view before creating or restoring its native window.
func (w *windows) show() {
	if w.alert {
		return
	}
	if w.updates != nil {
		w.updates.windowOpened(time.Now())
	}
	if w.win == nil && w.loading == nil {
		// The first page is the right one, not one about a setup that nobody has looked at. That takes about 100 ms.
		w.engine.Looked(500 * time.Millisecond)
	}
	w.present(w.engine.Status())
	if win := w.win; win != nil {
		win.Restore()
		win.Show()
		win.Focus()
		return
	}
	asked := time.Now()
	stop := w.starting
	w.starting = nil
	if stop == nil {
		stop = w.watchUI(asked)
	}
	win := newWindow(ui.View(w.model.View))
	if win == nil {
		stop()
		w.log.Error("window creation failed")
		w.alert = true
		_, err := mygo.Dialog.Message(mygo.MessageOptions{Title: "Overlap", Type: mygo.MessageWarning, Message: locales.WindowFailed(), Detail: locales.InBackground()})
		w.alert = false
		if err != nil {
			w.log.Error("window warning", "error", err)
		}
		return
	}
	w.win = win
	// Before all else: on Windows a change of the size can already show the window, and the notice that the app is starting
	// would come although the window is there.
	win.OnShow(stop)
	keepSize(win)
	w.away = false
	w.nextCheck = time.Time{}
	win.OnReadyToShow(func() {
		stop()
		w.readyAt = time.Now().UnixMilli()
		w.log.Info("window ready", "ms", time.Since(asked).Milliseconds())
	})
	refresh := func() {
		if w.win == win {
			w.present(w.engine.Status())
		}
	}
	win.OnMinimize(func() { w.away = true })
	win.OnHide(func() { w.away = true })
	win.OnFocus(refresh)
	win.OnRestore(refresh)
	win.OnClosed(func() {
		stop()
		w.win = nil
		w.readyAt = 0
		w.away = false
		w.feed = statusFeed{}
		if w.loading != nil || !w.engine.Store.Settings().KeepRunning {
			mygo.App.Quit()
		}
	})
	win.SetMenu(mygo.NewMenu(nil))
}

// keepSize lets no window become smaller than its pages need, also one that was saved smaller by an earlier version. The
// limit follows the display: the window never has to be larger than what the taskbar leaves of it.
func keepSize(win *mygo.Window) {
	var set [2]int
	limit := func() mygo.Rectangle {
		at, content := win.Bounds(), win.ContentBounds()
		display := mygo.Screen.DisplayMatching(at)
		room := display.WorkArea
		// The work area, frame and content round independently at fractional DPI.
		if display.ScaleFactor != math.Trunc(display.ScaleFactor) {
			room.Width--
			room.Height--
		}
		// MyGo limits the content, but the frame also has to fit above the taskbar.
		w, h := look.Smallest(room.Width-(at.Width-content.Width), room.Height-(at.Height-content.Height))
		if set != [2]int{w, h} {
			set = [2]int{w, h}
			win.SetMinimumSize(w, h)
		}
		return room
	}
	fit := func() {
		room := limit()
		if win.IsMaximized() {
			return
		}
		at := win.Bounds()
		next := at
		next.Width, next.Height = min(at.Width, room.Width), min(at.Height, room.Height)
		next.X = max(room.X, min(at.X, room.X+room.Width-next.Width))
		next.Y = max(room.Y, min(at.Y, room.Y+room.Height-next.Height))
		if next != at {
			win.SetBounds(next)
		}
	}
	fit()
	win.OnRestore(fit)
	win.OnMove(func() { limit() })
}

// MyGo reports synchronous failures of the native constructor by panic.
// The error can contain a private path. Do not log it or catch other panics.
func newWindow(content mygo.Content) (win *mygo.Window) {
	defer func() {
		if v := recover(); v != nil {
			if s, ok := v.(string); !ok || !strings.HasPrefix(s, "mygo: cannot create window: ") {
				panic(v)
			}
		}
	}()
	return mygo.NewWindow(mygo.WindowOptions{
		Title: "Overlap", Content: content, Width: 980, Height: 660, UseContentSize: true, StateKey: "main",
		TitleBarStyle: mygo.TitleBarHidden, TitleBarHeight: look.BarHeight, BackgroundColor: look.Background,
	})
}
