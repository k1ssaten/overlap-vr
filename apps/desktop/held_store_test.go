package main

import (
	"context"
	"log/slog"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

type observedSettings struct {
	*Service
	about chan look.About
}

func (s *observedSettings) About() look.About {
	a := s.Service.About()
	s.about <- a
	return a
}

func TestHeldSettingsReachTheFirstWindowAndUpdateCheck(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "state.json")
	saved := store.Open(path)
	v := saved.Settings()
	v.Appearance = store.Dark
	v.CheckUpdates = false
	v.WithSteamVR = false
	if err := saved.SetSettings(v); err != nil {
		t.Fatal(err)
	}
	saved.Keep(link.Known{ID: "paired", Key: "v3:" + link.NewSecret(32)})
	if err := os.Rename(path, path+".saved"); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	log := slog.New(slog.DiscardHandler)
	e := engine.NewPending(engine.Options{Data: dir, Log: log})
	u := &updates{version: "0.13.5", log: log, wake: make(chan struct{}, 1)}
	service := &observedSettings{Service: &Service{engine: e, log: log, updates: u}, about: make(chan look.About, 2)}
	w := &windows{engine: e, log: log}
	old := checkOnlyFeed
	defer func() { checkOnlyFeed = old }()
	checkOnlyFeed = "https://example.invalid"
	ctx, cancel := context.WithCancel(t.Context())
	var workers sync.WaitGroup
	defer func() {
		cancel()
		workers.Wait()
		mygo.RunOnMain(func() {
			if w.win != nil {
				w.win.Destroy()
			}
			mygo.Theme.SetSource(mygo.ThemeSystem)
		})
	}()
	started := make(chan store.Settings, 1)
	w.loadSettings(ctx, &workers)
	mygo.RunOnMain(func() {
		w.model = look.NewWindow(service, words.English)
		w.afterLoad(ctx, &workers, func(settings store.Settings) {
			u.configure(settings.CheckUpdates)
			started <- settings
		})
		start := time.Now()
		w.show()
		t.Logf("window created in %v with state still held", time.Since(start))
		if w.win == nil || w.feed.last.PageCode() != "starting" || w.loading == nil {
			t.Error("initial screen used an unread profile")
		}
	})
	if e.Store.Loaded() || len(service.about) != 0 || len(started) != 0 {
		t.Fatal("used settings before reading the profile")
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(path+".saved", path); err != nil {
		t.Fatal(err)
	}
	select {
	case got := <-started:
		if got != v || mygo.Theme.Source() != mygo.ThemeDark || e.Store.ID() != saved.ID() {
			t.Fatal("did not apply the recovered settings")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("did not resume startup")
	}
	if err := e.Look(); err != nil {
		t.Fatal(err)
	}
	mygo.RunOnMain(func() { w.present(e.Status()) })
	select {
	case a := <-service.about:
		if a.Settings != v || len(a.Headsets) != 1 || a.Headsets[0].ID != "paired" {
			t.Fatal("settings showed the wrong profile")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("the open window did not refresh its settings")
	}
	if !mygo.IsDev() && !u.built {
		t.Fatal("the production updater was not configured")
	}
	if u.built {
		check, stop := context.WithTimeout(ctx, 100*time.Millisecond)
		defer stop()
		n := 0
		u.run(check, func(context.Context) offer { n++; stop(); return offer{} }, time.Now)
		t.Logf("automatic checks after recovering the opt-out: %d", n)
		if n != 0 {
			t.Error("an automatic check ignored the saved opt-out")
		}
	}
	if err := service.UpdateSettings(func(v *store.Settings) { v.Together = false }); err != nil {
		t.Fatal(err)
	}
	after := store.Open(path)
	v.Together = false
	if after.Settings() != v || after.ID() != saved.ID() || len(after.Headsets()) != 1 {
		t.Fatal("an edit replaced the recovered profile")
	}
}
