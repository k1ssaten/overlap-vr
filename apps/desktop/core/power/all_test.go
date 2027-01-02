package power

import (
	"context"
	"testing"
	"testing/synctest"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/power/ble"
)

// Two write-only 2.0s. The first read succeeds and the second loses
// the connection at the instant the user asks for both to wake up.
type deskRadio struct {
	*fake
	writesAt        []time.Time
	readingPage     bool
	failFirstSwitch bool
	duplicate       bool
}

func (r *deskRadio) Scan(ctx context.Context, scan ble.Scan) ([]ble.Advertisement, error) {
	r.scans.Add(1)
	start := time.Now()
	changed := make(chan struct{}, 1)
	// Simulate one advertising interval before both packets arrive.
	time.AfterFunc(250*time.Millisecond, func() { changed <- struct{}{} })
	err := scan.Wait(ctx, changed, nil, func() []ble.Advertisement { return r.ads })
	if r.duplicate && time.Since(start) >= 550*time.Millisecond {
		// A second radio with the same name arrives 300 ms after the first.
		return append(r.ads, ble.Advertisement{Name: first, Address: 4}), err
	}
	return r.ads, err
}

func (r *deskRadio) Connect(ctx context.Context, addr uint64, gen int) (bool, error) {
	if r.readingPage {
		if addr == 1 {
			wait(ctx, 1900*time.Millisecond)
		} else {
			r.readingPage = false
			wait(ctx, 1700*time.Millisecond)
			return false, ble.NotFound
		}
	} else {
		if !wait(ctx, 2*time.Second) {
			return false, ctx.Err()
		}
		if addr == 2 && r.failFirstSwitch {
			r.failFirstSwitch = false
			return false, ble.NotFound
		}
	}
	return r.fake.Connect(ctx, addr, gen)
}

func (r *deskRadio) Write(ctx context.Context, data []byte) error {
	r.writesAt = append(r.writesAt, time.Now())
	return r.fake.Write(ctx, data)
}

func atDesk(t *testing.T) (*home, *deskRadio) {
	h := newHome(t)
	h.save(map[string]int{first: 2, second: 2})
	h.f.ads[0].Name, h.f.reading = first, nil
	r := &deskRadio{fake: h.f}
	open := h.c.open
	h.c.open = func() (ble.Radio, error) {
		_, err := open()
		return r, err
	}
	return h, r
}

func TestAllOnAfterInterruptedRead(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h, r := atDesk(t)
		r.readingPage, r.failFirstSwitch = true, true
		h.c.CheckStations()
		time.Sleep(750*time.Millisecond + 3600*time.Millisecond)
		// The read may already have begun a retry when the press arrives.
		done := h.press(true, first, second)
		for _, st := range h.c.Status().Stations {
			if !st.Busy || st.State != "waking" {
				t.Error("a read swallowed the press")
			}
		}
		if err := <-done; err != nil || r.failFirstSwitch || len(r.writes) != 2 || r.writes[0].addr != 1 || r.writes[1].addr != 2 {
			t.Fatalf("write to each station once after retry: %v", err)
		}
	})
}

func TestTimeToManualWrite(t *testing.T) {
	for n := 1; n <= 2; n++ {
		t.Run([]string{"one", "two"}[n-1], func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				h, r := atDesk(t)
				start := time.Now()
				if err := h.c.SwitchStations(true, []string{first, second}[:n]...); err != nil {
					t.Fatal(err)
				}
				if len(r.writesAt) != n {
					t.Fatal("missing write")
				}
				for i, at := range r.writesAt {
					t.Logf("%d selected, write %d after %s", n, i+1, at.Sub(start))
				}
				if r.writesAt[n-1].Sub(start) > time.Duration(2*n+1)*time.Second {
					t.Error("waited for the full scan")
				}
			})
		})
	}
}

func TestAnotherWriteOnlyMotorDoesNotWaitForSpinUp(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h, r := atDesk(t)
		a := h.press(true, first)
		advance(7)
		start := time.Now()
		b := h.press(true, second)
		if err := <-a; err != nil {
			t.Fatal(err)
		}
		if err := <-b; err != nil {
			t.Fatal(err)
		}
		if len(r.writesAt) != 2 || r.writesAt[1].Sub(start) > 6*time.Second {
			t.Fatal("the first motor held the radio")
		}
	})
}

func TestScanTailRejectsASecondRadio(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h, r := atDesk(t)
		r.duplicate = true
		if err := h.c.SwitchStations(true, first); err != ambiguousName || len(r.calls) != 0 {
			t.Fatal("a late duplicate was allowed to switch")
		}
	})
}

func TestGroupIncludesReversalsWithoutRepeatingBusyStations(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h, r := atDesk(t)
		a := h.press(true, first)
		b := h.press(true, first, second)
		off := h.press(false, first)
		for _, done := range []<-chan error{a, b, off} {
			if err := <-done; err != nil {
				t.Fatal(err)
			}
		}
		advance(20)
		s := h.c.Status()
		if len(r.writes) != 3 || s.Stations[0].State != "asleep" || s.Stations[1].State != "on" {
			t.Fatal("a duplicate wake, dropped reversal or late spin-up changed the result")
		}
	})
}
