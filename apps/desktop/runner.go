package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"slices"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// The packaged-app checks have only the two pipes inherited from their
// launcher. No socket, command interpreter, or file to discover or poll.
func testPipes(in, out *os.File) bool {
	if os.Getenv("OVERLAP_DESKTOP_TEST") != "1" {
		return false
	}
	root, home := os.Getenv("RUNNER_TEMP"), os.Getenv("LOCALAPPDATA")
	if !filepath.IsAbs(root) || filepath.Clean(home) != home || filepath.Clean(root) == home ||
		filepath.Dir(home) != filepath.Clean(root) || os.Getenv("APPDATA") != filepath.Join(home, "roaming") {
		return false
	}
	for _, f := range []*os.File{in, out} {
		info, err := f.Stat()
		if err != nil || info.Mode()&os.ModeNamedPipe == 0 {
			return false
		}
	}
	return true
}

type windowReading struct {
	Title, Code, Language, Version string
	ReadyMS                        int64
	Install                        bool
	Found, Driver, Running, Hidden bool
	Dark                           bool
	SteamVR, Head, Linked          bool
	Devices                        int
	Error                          string
}

func (w *windows) reading() (r windowReading) {
	mygo.RunOnMain(func() {
		if w.win == nil || !w.win.IsVisible() || w.win.IsMinimized() || w.readyAt == 0 {
			return
		}
		page := w.model.Page()
		v, s := w.feed.last.View, w.feed.last.Setup
		r = windowReading{
			Title: page.Title, Code: page.Code, Language: mygo.App.Locale(), Version: mygo.App.Version(), ReadyMS: w.readyAt,
			Install: slices.ContainsFunc(page.Buttons, func(b words.Button) bool { return b.Deed == words.Install }),
			Dark:    mygo.Theme.IsDark(),
			Found:   s.Found, Driver: s.Driver, Running: s.Running, Hidden: s.Hidden,
			SteamVR: v.SteamVR, Head: v.Head, Linked: v.Linked, Devices: v.Devices,
		}
	})
	return r
}

func (w *windows) runChecks(service *Service, in, out *os.File) {
	requests := bufio.NewScanner(in)
	replies := json.NewEncoder(out)
	for requests.Scan() {
		var err error
		switch cmd := requests.Text(); cmd {
		case "status":
		case "install":
			if w.reading().Install {
				err = service.Do(words.Install)
			} else {
				err = errors.New("install button is absent")
			}
		case "end":
			err = service.engine.EndSteamVR()
		case "ja", "ko", "en":
			err = service.SetLanguage(cmd)
		case store.Light, store.Dark:
			err = service.UpdateSettings(func(v *store.Settings) { v.Appearance = cmd })
		case "exit-on-close":
			err = service.UpdateSettings(func(v *store.Settings) { v.KeepRunning = false })
		default:
			err = errors.New("unknown check")
		}
		r := w.reading()
		if err != nil {
			r.Error = err.Error()
		}
		if replies.Encode(r) != nil {
			return
		}
	}
}
