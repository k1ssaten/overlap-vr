package engine

import (
	"log/slog"
	"sync"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/sim"
)

func TestConcurrentSetPart(t *testing.T) {
	dir := t.TempDir()
	now := 100.
	open := func() *Engine {
		e := New(Options{Data: dir, Log: slog.New(slog.DiscardHandler)})
		room := sim.New(7, func() float64 { return now })
		e.aligner.Open = room.SteamVR
		e.aligner.Step(now)
		return e
	}
	e := open()
	var ids []string
	for _, d := range e.Status().View.Things {
		if d.Kind == "tracker" {
			ids = append(ids, d.ID)
		}
	}
	if len(ids) != 3 {
		t.Fatal("missing simulated trackers")
	}
	// The desktop and the dashboard edit independent devices while frames
	// and status requests continue. Each writer must see the last commit.
	parts := []string{align.PartChest, align.PartLeftKnee, align.PartRightKnee}
	var wg sync.WaitGroup
	start := make(chan struct{})
	for i, id := range ids {
		wg.Go(func() {
			<-start
			for range 5 {
				for _, part := range []string{align.PartAuto, parts[i]} {
					if err := e.SetPart(id, part); err != nil {
						t.Error(err)
						return
					}
				}
			}
		})
	}
	wg.Go(func() {
		<-start
		for range 100 {
			now += .02
			e.aligner.Step(now)
			for _, d := range e.Status().View.Things {
				if d.Chosen != (d.Part != "") {
					t.Error("saw a partial assignment")
					return
				}
			}
		}
	})
	close(start)
	wg.Wait()
	for _, engine := range []*Engine{e, open()} {
		found := 0
		for _, d := range engine.Status().View.Things {
			for i, id := range ids {
				if d.ID == id && d.Part == parts[i] && d.Chosen {
					found++
				}
			}
		}
		if found != len(ids) {
			t.Fatalf("kept %d of %d edits", found, len(ids))
		}
	}
}
