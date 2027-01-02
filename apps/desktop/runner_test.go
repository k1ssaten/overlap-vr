package main

import (
	"encoding/json"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

func TestChecksRequireIsolatedPipes(t *testing.T) {
	in, write, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer in.Close()
	defer write.Close()
	root := t.TempDir()
	home := filepath.Join(root, "case")
	t.Setenv("RUNNER_TEMP", root)
	t.Setenv("LOCALAPPDATA", home)
	t.Setenv("APPDATA", filepath.Join(home, "roaming"))
	t.Setenv("OVERLAP_DESKTOP_TEST", "")
	if testPipes(in, write) {
		t.Fatal("test channel enabled by default")
	}
	t.Setenv("OVERLAP_DESKTOP_TEST", "1")
	if !testPipes(in, write) {
		t.Fatal("launcher cannot reach the isolated app")
	}
	f, err := os.CreateTemp(root, "regular")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if testPipes(f, write) || testPipes(in, f) {
		t.Fatal("ordinary files enabled the channel")
	}
	t.Setenv("LOCALAPPDATA", root)
	t.Setenv("APPDATA", filepath.Join(root, "roaming"))
	if testPipes(in, write) {
		t.Fatal("the runner's own profile enabled the channel")
	}
}

func TestChecksReadTheDisplayedStatus(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	e := engine.New(engine.Options{Data: t.TempDir(), Log: log})
	service := &Service{engine: e}
	w := &windows{engine: e, log: log}
	mygo.RunOnMain(func() {
		w.model = look.NewWindow(service, words.English)
		w.show()
	})
	defer mygo.RunOnMain(func() {
		if w.win != nil {
			w.win.Destroy()
		}
	})
	in, send, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer in.Close()
	defer send.Close()
	read, out, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer out.Close()
	defer read.Close()
	done := make(chan struct{})
	go func() { w.runChecks(service, in, out); close(done) }()
	defer func() { send.Close(); <-done }()
	dec := json.NewDecoder(read)
	ask := func(cmd string) windowReading {
		t.Helper()
		if _, err := fmt.Fprintln(send, cmd); err != nil {
			t.Fatal(err)
		}
		var r windowReading
		if err := dec.Decode(&r); err != nil {
			t.Fatal(err)
		}
		return r
	}
	until := time.Now().Add(3 * time.Second)
	for ask("status").ReadyMS == 0 {
		if time.Now().After(until) {
			t.Fatal("no first native frame")
		}
		time.Sleep(time.Millisecond)
	}
	state := engine.Status{Setup: engine.Setup{Found: true}}
	mygo.RunOnMain(func() { w.model.SetLanguage(words.Japanese); w.present(state) })
	r := ask("status")
	if r.Title != words.For(words.Japanese, state).Title || !r.Install || !r.Found || r.Driver {
		t.Fatalf("wrong native status: %+v", r)
	}
	mygo.RunOnMain(func() { w.win.Minimize() })
	if ask("status").Title != "" || ask("install").Error == "" || ask("unknown").Error == "" {
		t.Fatal("accepted a hidden button or unknown action")
	}
}
