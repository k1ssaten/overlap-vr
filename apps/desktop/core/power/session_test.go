package power

import (
	"testing"
	"testing/synctest"
	"time"
)

func TestShortSessionsShareOneSleep(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{second: 2})
		h.enable(true)
		for range 5 {
			h.up.Store(true)
			advance(40)
			h.up.Store(false)
			advance(60)
		}
		advance(240)
		if h.c.Status().Stations[0].State != "on" || h.f.open.Load() {
			t.Fatal("started sleeping before five minutes")
		}
		advance(7)
		if len(h.f.writes) != 2 || h.f.writes[0].data[0] != 1 || h.f.writes[1].data[0] != 0 {
			t.Fatalf("got %d writes, want just the first wake and final sleep", len(h.f.writes))
		}
	})
}

func TestLongSessionSleepsAfterFifteenSeconds(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{second: 2})
		h.up.Store(true)
		h.enable(true)
		advance(599)
		h.up.Store(false)
		advance(15)
		if h.f.scans.Load() != 1 {
			t.Fatal("started before the exit delay")
		}
		advance(1)
		if h.f.scans.Load() != 2 {
			t.Fatal("a ten-minute session must keep the short delay")
		}
		advance(5)
		if h.c.Status().Stations[0].State != "asleep" {
			t.Fatal("station still on")
		}
	})
}

func TestPressDuringSleepDelay(t *testing.T) {
	for _, on := range []bool{true, false} {
		t.Run(map[bool]string{true: "on", false: "off"}[on], func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				h := newHome(t)
				stations := map[string]int{first: 1, second: 2}
				h.save(stations)
				h.show(stations)
				h.f.reading[2] = []byte{11}
				h.up.Store(true)
				h.enable(true)
				advance(40)
				exit := time.Now()
				h.up.Store(false)
				advance(10)
				if err := h.c.SwitchStations(on, first); err != nil {
					t.Fatal(err)
				}
				if h.c.Status().Stations[1].State != "on" {
					t.Fatal("manual selection included another station")
				}
				advance(300 - int(time.Since(exit).Seconds()))
				if h.f.scans.Load() != 1 {
					t.Fatal("automatic sleep came too soon")
				}
				advance(9)
				if on {
					if h.f.scans.Load() != 1 || h.f.calls[2] != 0 {
						t.Fatal("manual on did not cancel sleep")
					}
				} else if h.f.calls[1] != 1 || h.c.Status().Stations[1].State != "asleep" {
					t.Fatal("sleep must keep its deadline and handle only the other station")
				}
			})
		})
	}
}

func TestManualOffOutlivesPoseAndListChanges(t *testing.T) {
	for _, readable := range []bool{true, false} {
		synctest.Test(t, func(t *testing.T) {
			h := newHome(t)
			stations := map[string]int{first: 1, second: 2}
			h.save(stations)
			h.show(stations)
			h.up.Store(true)
			h.f.reading[2] = []byte{11}
			if !readable {
				h.f.reading = nil
			}
			h.enable(true)
			done := h.press(false, second)
			advance(2)
			if !h.c.Status().Stations[1].Busy || h.c.Status().Stations[1].State != "sleeping" {
				t.Error("an old pose hid the switch")
			}
			if err := <-done; err != nil {
				t.Fatal(err)
			}
			check := func() {
				t.Helper()
				st := h.c.Status().Stations[1]
				if st.Busy || st.State != "asleep" || st.Assumed == readable || st.Failure != "" {
					t.Errorf("off: state=%s busy=%t assumed=%t failure=%s", st.State, st.Busy, st.Assumed, st.Failure)
				}
			}
			check()
			h.show(map[string]int{first: 1})
			advance(5)
			stations[h.f.ads[2].Name] = 2
			h.show(stations)
			advance(300)
			check()
			if h.f.scans.Load() != 1 || len(h.f.writes) != 1 {
				t.Fatal("list change or timer used Bluetooth")
			}
			h.c.CheckStations()
			advance(10)
			check()
			h.up.Store(false)
			h.show(nil)
			advance(10)
			h.up.Store(true)
			advance(25)
			if h.c.Status().Stations[1].State != "on" {
				t.Fatal("a new session did not wake the station")
			}
		})
	}
}

func TestSteamVRExitsDuringManualSwitch(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		stations := map[string]int{first: 1, second: 2}
		h.save(stations)
		h.show(stations)
		h.up.Store(true)
		h.enable(true)
		advance(30)
		done := h.press(false, first)
		h.up.Store(false)
		advance(6)
		if err := <-done; err != nil || len(h.f.writes) != 2 || h.c.Status().Stations[0].State != "asleep" {
			t.Fatalf("manual job interrupted at exit: %v", err)
		}
		advance(302)
		if h.c.Status().Stations[1].State != "asleep" || h.f.open.Load() {
			t.Fatal("automatic sleep did not follow the manual job")
		}
	})
}

func TestStartDuringLastManualWrite(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{first: 1, second: 2})
		h.enable(true)
		h.f.afterWrite = func() { h.up.Store(true) }
		if err := h.c.SwitchStations(false, first); err != nil {
			t.Fatal(err)
		}
		advance(30)
		s := h.c.Status()
		if h.f.calls[1] != 1 || s.Stations[0].State != "asleep" || s.Stations[1].State != "on" {
			t.Fatal("the new session must finish the manual job and wake only the other station")
		}
	})
}

func TestManualPressDuringAutomaticScan(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{first: 1, second: 2})
		h.up.Store(true)
		h.enable(true)
		advance(1)
		done := h.press(false, second)
		if !h.c.Status().Stations[1].Busy {
			t.Fatal("manual press not queued")
		}
		if err := <-done; err != nil {
			t.Fatal(err)
		}
		advance(45) // The other station has no readable power state.
		if len(h.f.writes) != 1 || h.f.writes[0].addr != 1 || h.c.Status().Stations[1].State != "asleep" {
			t.Fatal("automatic wake ignored a manual press during discovery")
		}
	})
}

func TestReadingDuringPlayOutranksOldPose(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.show(map[string]int{second: 2})
		h.up.Store(true)
		advance(3)
		h.c.CheckStations()
		advance(120)
		s := h.c.Status()
		if h.f.scans.Load() != 1 || len(h.f.writes) != 0 || s.Stations[0].State != "asleep" || s.Stations[0].Assumed {
			t.Fatal("the page must use one fresh reading even with the automatic switch off")
		}
	})
}

func TestManualOnDuringAutomaticSleepScan(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		stations := map[string]int{first: 1, second: 2}
		h.save(stations)
		h.show(stations)
		h.f.reading[2] = []byte{11}
		h.up.Store(true)
		h.enable(true)
		advance(600)
		h.up.Store(false)
		advance(17)
		if h.c.Status().State != "sleeping" {
			t.Fatal("not scanning for sleep")
		}
		if err := h.c.SwitchStations(true, second); err != nil {
			t.Fatal(err)
		}
		if len(h.f.writes) != 2 || h.f.calls[2] != 1 || h.c.Status().Stations[0].State != "asleep" {
			t.Fatal("automatic sleep cycled the selected motor or skipped the other station")
		}
	})
}

func TestManualOffDuringAutomaticSleepConnection(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		stations := map[string]int{first: 1, second: 2}
		h.save(stations)
		h.show(stations)
		h.f.reading[2] = []byte{11}
		// The button is still available after discovery, before the first write.
		h.f.afterConnect = func() {
			h.f.afterConnect = nil
			time.Sleep(3 * time.Second)
		}
		h.up.Store(true)
		h.enable(true)
		advance(601)
		h.up.Store(false)
		advance(21)
		if h.f.calls[1] != 1 || len(h.f.writes) > 0 || h.c.Status().Stations[0].State != "on" {
			t.Fatal("not connecting to the first station")
		}
		if err := h.c.SwitchStations(false, first); err != nil {
			t.Fatal(err)
		}
		if n := len(h.f.writes); n != 3 || h.c.Status().Stations[1].State != "asleep" {
			t.Fatalf("got %d packets, want one 1.0 pair and one 2.0 sleep", n)
		}
	})
}
