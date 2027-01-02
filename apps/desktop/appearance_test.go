package main

import (
	"bytes"
	"image/png"
	"log/slog"
	"testing"
	"time"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

// The open window changes with the choice, and the next start begins with it.
func TestAppearance(t *testing.T) {
	log, data := slog.New(slog.DiscardHandler), t.TempDir()
	e := engine.New(engine.Options{Data: data, Log: log})
	service := &Service{engine: e}
	w := &windows{engine: e, log: log}
	mygo.RunOnMain(func() {
		w.model = look.NewWindow(service, words.English)
		w.show()
	})
	defer mygo.RunOnMain(func() {
		mygo.Theme.SetSource(mygo.ThemeSystem)
		if w.win != nil {
			w.win.Destroy()
		}
	})
	dark := func() bool {
		var raw []byte
		var err error
		mygo.RunOnMain(func() { raw, err = w.win.CapturePage() })
		if err != nil {
			t.Fatal(err)
		}
		picture, err := png.Decode(bytes.NewReader(raw))
		if err != nil {
			t.Fatal(err)
		}
		b := picture.Bounds()
		r, _, _, _ := picture.At(b.Max.X-4, b.Max.Y-4).RGBA()
		return r < 0x8000
	}
	for _, x := range []struct {
		choice string
		source mygo.ThemeSource
	}{{store.Dark, mygo.ThemeDark}, {store.Light, mygo.ThemeLight}, {store.Dark, mygo.ThemeDark}} {
		if err := service.UpdateSettings(func(v *store.Settings) { v.Appearance = x.choice }); err != nil {
			t.Fatal(err)
		}
		if mygo.Theme.Source() != x.source || mygo.Theme.IsDark() != (x.choice == store.Dark) {
			t.Fatalf("%s: the app is %s", x.choice, mygo.Theme.Source())
		}
		until := time.Now().Add(2 * time.Second)
		for dark() != (x.choice == store.Dark) {
			if time.Now().After(until) {
				t.Fatalf("the open window is not %s", x.choice)
			}
			time.Sleep(5 * time.Millisecond)
		}
	}
	if next := engine.New(engine.Options{Data: data, Log: log}); themeOf(next.Store.Settings()) != mygo.ThemeDark {
		t.Fatal("the next start forgets the choice")
	}
	if themeOf(store.Settings{}) != mygo.ThemeSystem || themeOf(store.Settings{Appearance: "sepia"}) != mygo.ThemeSystem {
		t.Fatal("without a choice that the app knows, it does not follow the system")
	}
}
