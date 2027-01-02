package power

import (
	"context"
	"testing"
	"testing/synctest"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/power/ble"
)

func TestAdapterReturnsWhenPageOpens(t *testing.T) {
	for _, fault := range []error{ble.NoAdapter, ble.Disabled, ble.Denied} {
		t.Run(fault.Error(), func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				h := newHome(t)
				h.save(map[string]int{second: 2})
				h.stop()
				synctest.Wait()
				h.f.adapter = fault
				h.launch()
				if h.c.Status().Failure != fault.Error() {
					t.Fatal("missing startup fault")
				}
				before := h.f.opens.Load()
				h.f.adapter = nil
				advance(120)
				if h.f.opens.Load() != before {
					t.Fatal("polled without a request")
				}
				h.c.CheckStations()
				synctest.Wait()
				if s := h.c.Status(); !s.Manual || s.Failure != "" || s.Stations[0].Failure != "" ||
					h.f.opens.Load() != before+1 || h.f.scans.Load() != 0 || h.f.open.Load() {
					t.Fatalf("page: manual=%t failure=%q scans=%d", s.Manual, s.Failure, h.f.scans.Load())
				}
				if err := h.c.SwitchStations(true, second); err != nil || len(h.f.writes) != 1 {
					t.Fatalf("manual wake after recovery: %v", err)
				}
			})
		})
	}
}

func TestSteamVRStartChecksAdapterWithoutDiscovery(t *testing.T) {
	for _, follow := range []bool{false, true} {
		synctest.Test(t, func(t *testing.T) {
			h := newHome(t)
			h.save(map[string]int{second: 2})
			h.show(map[string]int{second: 2})
			h.f.adapter = ble.NoAdapter
			h.enable(follow)
			before := h.f.opens.Load()
			h.f.adapter = nil
			h.up.Store(true)
			advance(180)
			s := h.c.Status()
			if !s.Manual || s.Failure != "" || h.f.opens.Load() != before+1 || h.f.scans.Load() != 0 {
				t.Fatalf("follow=%t: manual=%t fault=%q opens=%d", follow, s.Manual, s.Failure, h.f.opens.Load()-before)
			}
		})
	}
}

func TestAdapterLostWhileWaitingForMotor(t *testing.T) {
	for _, readable := range []bool{true, false} {
		synctest.Test(t, func(t *testing.T) {
			h := newHome(t)
			h.save(map[string]int{second: 2})
			if !readable {
				h.f.reading = nil
			}
			h.f.afterWrite = func() { h.f.adapter = ble.NoAdapter }
			done := h.press(true, second)
			advance(25)
			select {
			case err := <-done:
				if err != noAdapter || h.c.Status().Manual || h.c.Status().Stations[0].Busy || h.f.open.Load() {
					t.Fatalf("lost adapter after write, readable=%t: %v", readable, err)
				}
			default:
				t.Fatal("job did not finish after adapter loss")
			}
		})
	}
}

// The menu must use the previous result even if Windows takes time to reply.
type slowAdapter struct{ ble.Radio }

func (r slowAdapter) Adapter(ctx context.Context) error {
	if !wait(ctx, 2*time.Second) {
		return ctx.Err()
	}
	return r.Radio.Adapter(ctx)
}

func TestTrayProbeKeepsReadingsAndDoesNotWait(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{first: 1, second: 2})
		h.f.ads = h.f.ads[1:]
		h.c.CheckStations()
		advance(10)
		old := h.c.Status().Stations
		scans := h.f.scans.Load()
		open := h.c.open
		h.c.open = func() (ble.Radio, error) {
			r, err := open()
			return slowAdapter{r}, err
		}
		for _, fault := range []error{ble.NoAdapter, nil} {
			h.f.adapter = fault
			before := h.c.Status()
			start := time.Now()
			h.c.CheckAdapter()
			synctest.Wait()
			if time.Since(start) != 0 || h.c.Status().Manual != before.Manual || !h.f.open.Load() {
				t.Fatal("tray blocked or advertised a change before Windows answered")
			}
			advance(3)
			s := h.c.Status()
			if s.Manual != (fault == nil) || (s.State == "no-bluetooth") != (fault == ble.NoAdapter) ||
				s.Stations[0] != old[0] || s.Stations[1] != old[1] || h.f.scans.Load() != scans || h.f.open.Load() {
				t.Fatal("tray missed the adapter change or affected a station reading")
			}
		}
	})
}

func TestLostAdapterDuringRead(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{second: 2})
		h.f.readError = func(uint64, int) error {
			h.f.adapter = ble.NoAdapter
			return context.DeadlineExceeded
		}
		h.c.CheckStations()
		advance(10)
		if s := h.c.Status(); s.State != "no-bluetooth" || s.Manual || h.f.open.Load() {
			t.Fatalf("a lost adapter appeared as a station error: %q", s.Failure)
		}
	})
}

func TestResumeDuringConnection(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{second: 2})
		h.f.afterConnect = func() {
			// A Windows call resumes after the device deadline has expired.
			time.Sleep(10 * time.Minute)
			h.f.adapter = ble.Disabled
		}
		done := h.press(true, second)
		advance(610)
		select {
		case err := <-done:
			if err != bluetoothOff || len(h.f.writes) != 0 || h.f.open.Load() || h.c.Status().Stations[0].Busy {
				t.Fatalf("expired connection at resume: %v", err)
			}
		default:
			t.Fatal("expired connection still holds the radio")
		}
		h.f.adapter, h.f.afterConnect = nil, nil
		h.c.CheckAdapter()
		synctest.Wait()
		if err := h.c.SwitchStations(true, second); err != nil || len(h.f.writes) != 1 {
			t.Fatalf("first switch after resume: %v", err)
		}
	})
}
