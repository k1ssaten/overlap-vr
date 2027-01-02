package power

import (
	"testing"
	"testing/synctest"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/power/ble"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

func TestManualWakeBeforeOneStationIsLate(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h, r := atDesk(t)
		h.enable(true)
		if err := h.c.SwitchStations(true, first, second); err != nil {
			t.Fatal(err)
		}
		// The page refreshes 20 and 22 seconds after the last write.
		advance(17)
		h.c.CheckStations()
		advance(26)
		for _, st := range h.c.Status().Stations {
			if st.State != "on" || !st.Assumed {
				t.Fatal("the page did not retain the manual wake")
			}
		}
		// SteamVR starts 43 seconds after the write. Its first pose
		// arrives 19 seconds later and the second only after 142 seconds.
		h.list.Store(room.PowerRoom(nil))
		h.up.Store(true)
		advance(9)
		if h.c.Status().Stations[1].State != "on" {
			t.Error("SteamVR startup lost the page's power state")
		}
		h.show(nil)
		advance(10)
		h.show(map[string]int{first: 2})
		advance(123)
		h.show(map[string]int{first: 2, second: 2})
		advance(8)
		if len(r.writes) != 2 {
			t.Fatalf("automatic start repeated %d manual wake commands", len(r.writes)-2)
		}
	})
}

func TestWakeExpiresAtSteamVRExit(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{second: 2})
		h.f.reading = nil
		h.enable(true)
		h.f.writeError = ble.GATTDenied
		if err := h.c.SwitchStations(true, second); err != refused {
			t.Fatal("expected a failed manual wake")
		}
		h.f.writeError = nil
		h.up.Store(true)
		advance(34) // Automatic wake written, motor still starting.
		if len(h.f.writes) != 1 {
			t.Fatal("a failed write suppressed the delayed wake")
		}
		h.enable(false)
		h.enable(true)
		advance(50)
		if len(h.f.writes) != 1 || h.c.Status().Stations[0].State != "on" {
			t.Fatal("repeated an automatic wake in the same session")
		}
		if err := h.c.SwitchStations(true, second); err != nil || len(h.f.writes) != 2 {
			t.Fatal("an explicit wake must remain possible")
		}
		h.up.Store(false)
		advance(20)
		h.c.CheckStations() // A connection alone cannot renew the previous estimate.
		advance(6)
		h.up.Store(true)
		advance(50)
		if len(h.f.writes) != 3 {
			t.Fatal("the last session's wake suppressed this session's wake")
		}
	})
}

func TestReadableStationIsReadAgainAtTheStart(t *testing.T) {
	for _, now := range []byte{0, 11} {
		synctest.Test(t, func(t *testing.T) {
			h := newHome(t)
			h.save(map[string]int{second: 2})
			h.f.reading[2] = []byte{11}
			h.enable(true)
			h.c.CheckStations()
			advance(6)
			if h.c.Status().Stations[0].State != "on" {
				t.Fatal("the page did not read the station")
			}
			// Another program can switch it off before SteamVR starts.
			h.f.reading[2] = []byte{now}
			h.up.Store(true)
			advance(22)
			if want := now == 0; (len(h.f.writes) == 1) != want {
				t.Errorf("state %d: %d wake commands", now, len(h.f.writes))
			}
		})
	}
}

func TestSleepWriteInvalidatesAnEarlierReading(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{second: 2})
		h.f.reading[2] = []byte{11}
		h.enable(true)
		h.c.CheckStations()
		advance(6)
		h.f.afterWrite = func() { h.f.readError = func(uint64, int) error { return ble.GATTDenied } }
		if err := h.c.SwitchStations(false, second); err == nil {
			t.Fatal("expected a failed sleep readback")
		}
		h.f.afterWrite, h.f.readError = nil, nil
		h.up.Store(true)
		advance(22)
		if len(h.f.writes) != 2 || h.f.writes[1].data[0] != 1 {
			t.Fatal("an old reading suppressed the first wake after sleep")
		}
	})
}

func TestManualWakeThenSlowSteamVRStart(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		stations := map[string]int{first: 2, second: 2}
		h.save(stations)
		h.f.ads[0].Name, h.f.reading = first, nil
		h.enable(true)
		if err := h.c.SwitchStations(true, first, second); err != nil {
			t.Fatal(err)
		}
		advance(7 * 60)
		h.up.Store(true)
		advance(24)
		h.show(stations)
		advance(60)
		if len(h.f.writes) != 2 {
			t.Errorf("SteamVR startup repeated %d wake commands", len(h.f.writes)-2)
		}
		if err := h.c.SwitchStations(true, first, second); err != nil || len(h.f.writes) != 2 {
			t.Error("all on restarted a visible motor")
		}
	})
}

func TestUnknownWriteOnlyWaitsForLighthouse(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{first: 2, second: 2})
		h.f.ads[0].Name = first
		h.list.Store(room.PowerRoom(nil))
		h.up.Store(true)
		h.enable(true)
		advance(40)
		if len(h.f.writes) != 1 || h.f.writes[0].addr != 2 || h.f.open.Load() {
			t.Fatal("only the readable sleeper should wake before the driver appears")
		}
		h.show(nil)
		advance(25)
		if h.f.scans.Load() != 1 {
			t.Fatal("started discovery before the observation window closed")
		}
		advance(70)
		if len(h.f.writes) != 2 || h.f.writes[1].addr != 1 || h.f.calls[2] != 2 {
			t.Fatal("only the unseen motor should receive one delayed wake")
		}
	})
}

func TestSleepEvidenceSurvivesRestartAndIsConsumed(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{second: 2})
		h.f.reading = nil
		h.enable(true)
		if err := h.c.SwitchStations(false, second); err != nil {
			t.Fatal(err)
		}
		restart := func() {
			h.stop()
			synctest.Wait()
			h.up.Store(true)
			h.launch()
		}
		restart()
		advance(6)
		if len(h.f.writes) != 2 || h.f.writes[1].data[0] != 9 {
			t.Fatal("did not immediately wake our sleeper")
		}
		start := time.Now()
		var sent time.Time
		h.f.afterWrite = func() { sent = time.Now() }
		restart()
		advance(50)
		if len(h.f.writes) != 3 || sent.Sub(start) < 25*time.Second {
			t.Fatal("after restart the station needs one wake after observation")
		}
	})
}

func TestManualSleepDuringObservation(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{first: 1, second: 2})
		h.f.reading = nil
		h.up.Store(true)
		h.enable(true)
		advance(7)
		if len(h.f.writes) != 0 || h.f.open.Load() {
			t.Fatal("a write-only motor was woken too early")
		}
		if err := h.c.SwitchStations(false, second); err != nil {
			t.Fatal(err)
		}
		advance(60)
		if len(h.f.writes) != 2 || h.f.writes[0].addr != 2 || h.f.writes[1].addr != 1 || h.c.Status().Stations[1].State != "asleep" {
			t.Fatal("the delayed wake must respect a manual sleep")
		}
	})
}
