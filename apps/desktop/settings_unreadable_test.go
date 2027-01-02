package main

import (
	"context"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// A directory stands in for a profile that the OS refuses to read.
func TestPersistentSettingsError(t *testing.T) {
	for _, recovery := range []string{"restored", "removed"} {
		t.Run(recovery, func(t *testing.T) {
			dir := filepath.Join(t.TempDir(), "private-profile")
			path := filepath.Join(dir, "state.json")
			if err := os.MkdirAll(path, 0700); err != nil {
				t.Fatal(err)
			}
			var log strings.Builder
			logger := slog.New(slog.NewTextHandler(&log, nil))
			e := engine.NewPending(engine.Options{Data: dir, Log: logger})
			w := windows{engine: e, log: logger}
			synctest.Test(t, func(t *testing.T) {
				ctx, stop := context.WithCancel(t.Context())
				var workers sync.WaitGroup
				defer workers.Wait()
				defer stop()
				w.loadSettings(ctx, &workers)
				time.Sleep(5*time.Second - time.Millisecond)
				synctest.Wait()
				if s := e.Status(); s.SettingsUnreadable || s.PageCode() != "starting" {
					t.Fatal("warning appeared too early")
				}
				time.Sleep(time.Millisecond)
				synctest.Wait()
				if s := e.Status(); !s.SettingsUnreadable || s.PageCode() != "settings_unreadable" {
					t.Fatal("no explanation after five seconds")
				}
				time.Sleep(295 * time.Second)
				synctest.Wait()
				if !e.Status().SettingsUnreadable || e.Store.Loaded() {
					t.Fatal("started with an unread profile")
				}
				got := log.String()
				if strings.Count(got, "fault pc.settings_unreadable") != 1 || !strings.Contains(got, "kind=") ||
					strings.Contains(got, "state.json") || strings.Contains(got, filepath.Base(dir)) {
					t.Fatalf("missing, duplicate or identifying diagnostic: %s", got)
				}
				if err := os.Remove(path); err != nil {
					t.Fatal(err)
				}
				if recovery == "restored" {
					if err := os.WriteFile(path, []byte(`{"id":"saved","settings":{"checkUpdates":false}}`), 0600); err != nil {
						t.Fatal(err)
					}
				}
				select {
				case <-w.loading:
				case <-time.After(4 * time.Second):
					t.Fatal("retry did not resume startup")
				}
				if s := e.Status(); s.SettingsUnreadable || s.PageCode() == "settings_unreadable" || !e.Store.Loaded() {
					t.Fatal("warning outlived recovery")
				}
				if recovery == "restored" {
					if e.Store.ID() != "saved" || e.Store.Settings().CheckUpdates {
						t.Fatal("did not recover previous state")
					}
				} else if e.Store.ID() == "" || !e.Store.Settings().CheckUpdates {
					t.Fatal("missing file did not give a new profile")
				}
			})
		})
	}
}

func TestSettingsFolderDoesNotNeedALogOrAProfile(t *testing.T) {
	dir := t.TempDir()
	e := engine.NewPending(engine.Options{Data: dir, Log: slog.New(slog.DiscardHandler)})
	service := Service{engine: e}
	if err := service.Do(words.SettingsFolder); err != nil {
		t.Fatal(err)
	}
	if e.Store.Folder() != dir || e.Store.Loaded() {
		t.Fatal("wrong directory or unexpected read")
	}
}
