package engine

import (
	"context"
	"io"
	"log/slog"
	"sync/atomic"
	"testing"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/clock"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
)

func TestForgetEndsTheActiveLinkUntilExplicitRetry(t *testing.T) {
	dir := t.TempDir()
	e := New(Options{Data: dir, Log: slog.New(slog.NewTextHandler(io.Discard, nil))})
	ctx, stop := context.WithCancel(t.Context())
	defer stop()
	var asks atomic.Int32
	gone := make(chan struct{}, 2)
	h := link.Host{Hello: link.Hello{ID: "one"}, Keys: map[string]string{}, Clock: clock.Now,
		Allow: func(string) string { asks.Add(1); return "" },
		Serve: func(ctx context.Context, send func(any) error, _ <-chan link.Line) {
			<-ctx.Done()
			gone <- struct{}{}
		},
	}
	if err := h.Listen("127.0.0.1:0"); err != nil {
		t.Fatal(err)
	}
	go h.Run(ctx)
	e.client.Address = h.Address()
	go e.client.Run(ctx)
	connected := func() {
		t.Helper()
		for end := time.Now().Add(4 * time.Second); time.Now().Before(end); {
			v := e.Status().View
			if v.Linked {
				return
			}
			time.Sleep(10 * time.Millisecond)
		}
		t.Fatal("no connection")
	}
	connected()
	e.Store.KeepRoom("one", "test-room")
	if err := e.Forget("other"); err != nil || !e.Status().View.Linked {
		t.Fatal("forgot the wrong connection")
	}
	for prompt := int32(1); prompt <= 2; prompt++ {
		if err := e.Forget("one"); err != nil {
			t.Fatal(err)
		}
		select {
		case <-gone:
		case <-time.After(time.Second):
			t.Fatal("headset still connected")
		}
		s := store.Open(dir + "/state.json")
		if len(s.Headsets()) != 0 || s.Room("one") != "" || e.Status().View.Linked {
			t.Fatal("revocation did not take effect")
		}
		time.Sleep(1250 * time.Millisecond)
		if asks.Load() != prompt || e.Status().View.Linked {
			t.Fatal("paired again automatically")
		}
		e.AskAgain()
		connected()
		if asks.Load() != prompt+1 {
			t.Fatal("permission missing")
		}
	}
}
