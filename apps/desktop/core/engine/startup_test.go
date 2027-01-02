package engine

import (
	"context"
	"os"
	"path/filepath"
	"testing"
	"testing/synctest"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/sim"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

func TestDriverAndFirstFrameWaitForSavedState(t *testing.T) {
	old, settings := safeModePC(t, "fixture", "other")
	o := old.o
	o.App = filepath.Join(o.Data, "app.exe")
	old.Store.KeepStreamer("fixture")
	old.Store.KeepProvisionalSession(17)
	if err := old.Store.KeepParts(nil, map[string]string{"chosen": "chest"}); err != nil {
		t.Fatal(err)
	}
	v := old.Store.Settings()
	v.WithSteamVR = false
	if err := old.Store.SetSettings(v); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(settings, []byte(`{"driver_fixture":{"blocked_by_safe_mode":true},"driver_other":{"blocked_by_safe_mode":true}}`), 0600); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(o.Data, "state.json")
	if err := os.Rename(path, path+".saved"); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	e := NewPending(o)
	synctest.Test(t, func(t *testing.T) {
		ctx, stop := context.WithCancel(t.Context())
		defer stop()
		e.aligner.Open = func() (vr.Runtime, error) {
			t.Error("started a frame before loading state")
			return nil, vr.ErrNotRunning
		}
		go e.Run(ctx)
		time.Sleep(5 * time.Second)
		synctest.Wait()
		if !e.Status().Setup.Unknown || e.Store.Loaded() {
			t.Fatal("reported setup from a temporary profile")
		}
		stop()
		synctest.Wait()
	})
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(path+".saved", path); err != nil {
		t.Fatal(err)
	}
	if !e.Store.Ready() {
		t.Fatal("could not reopen state")
	}
	if err := e.Look(); err != nil {
		t.Fatal(err)
	}
	if s := e.Status().Setup; s.HeadsetBlocked != "fixture" || s.Follows {
		t.Fatal("first scan ignored the saved streamer or startup switch")
	}
	if _, err := os.Stat(filepath.Join(o.Data, "steamvr", "app.txt")); !os.IsNotExist(err) {
		t.Fatal("created an unwanted start entry")
	}
	now := 100.0
	e.aligner.Open = sim.New(7, func() float64 { return now }).SteamVR
	e.aligner.Step(now)
	_, chosen := e.Store.Parts()
	if chosen["chosen"] != "chest" || e.Store.ProvisionalSession() != 17 {
		t.Fatal("first frame replaced saved state")
	}
}
