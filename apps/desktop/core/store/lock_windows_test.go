package store

import (
	"os"
	"path/filepath"
	"testing"
	"time"

	"golang.org/x/sys/windows"
)

func TestHeldState(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	original := Open(path)
	if err := original.SetSettings(original.Settings()); err != nil {
		t.Fatal(err)
	}
	name, err := windows.UTF16PtrFromString(path)
	if err != nil {
		t.Fatal(err)
	}
	h, err := windows.CreateFile(name, windows.GENERIC_READ, 0, nil, windows.OPEN_EXISTING, 0, 0)
	if err != nil {
		t.Fatal(err)
	}
	released := make(chan error, 1)
	time.AfterFunc(250*time.Millisecond, func() { released <- windows.CloseHandle(h) })
	s := Open(path)
	if err := <-released; err != nil {
		t.Fatal(err)
	}
	if s.ID() != original.ID() {
		t.Error("started with a new identity")
	}

	f, err := os.Open(path) // Shares reads but prevents replacement.
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	result := make(chan error, 1)
	started := make(chan struct{})
	go func() {
		_, _, err := s.UpdateSettings(func(v *Settings) { v.Appearance = Dark; close(started) })
		result <- err
	}()
	<-started
	time.AfterFunc(600*time.Millisecond, func() { f.Close() })
	start := time.Now()
	if s.Settings().Appearance != "" || time.Since(start) > 300*time.Millisecond {
		t.Error("a pending save blocked readers or published an uncommitted setting")
	}
	if err := <-result; err != nil {
		t.Fatal(err)
	}
	if saved := Open(path); saved.Settings().Appearance != Dark || saved.ID() != original.ID() {
		t.Fatal("save lost")
	}
}
