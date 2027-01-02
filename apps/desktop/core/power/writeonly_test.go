package power

import (
	"bytes"
	"log/slog"
	"strings"
	"testing"
	"testing/synctest"
)

func TestWriteOnlyRoomAfterRestart(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.f.ads[0].Name, h.f.reading = first, nil
		h.save(map[string]int{first: 2, second: 2})
		check := func(state string) {
			t.Helper()
			s := h.c.Status()
			if !s.Manual || s.State != "idle" || s.Failure != "" || len(s.Stations) != 2 {
				t.Fatalf("room: manual=%t state=%q failure=%q", s.Manual, s.State, s.Failure)
			}
			for _, st := range s.Stations {
				if st.State != state || st.Assumed != (state != "") || st.Busy || st.Failure != "" || st.Time == 0 {
					t.Fatalf("station %d: state=%q assumed=%t failure=%q", st.Number, st.State, st.Assumed, st.Failure)
				}
			}
		}
		openPage := func() {
			t.Helper()
			h.stop()
			synctest.Wait()
			h.launch()
			var log bytes.Buffer
			h.c.log = slog.New(slog.NewTextHandler(&log, nil))
			h.c.CheckStations()
			advance(6)
			check("")
			if strings.Count(log.String(), "readable=false") != 2 || strings.Contains(log.String(), "fault pc.power") {
				t.Fatal("missing write-only results or misleading failure")
			}
		}
		openPage()
		if err := h.c.SwitchStations(true, first, second); err != nil {
			t.Fatal(err)
		}
		for _, st := range h.c.Status().Stations {
			if !st.Busy || st.State != "waking" || !st.Assumed || h.f.open.Load() {
				t.Fatal("the motor must still be starting with the radio free")
			}
		}
		advance(15)
		check("on")
		h.c.CheckStations()
		advance(6)
		check("on")
		openPage()
		if err := h.c.SwitchStations(false, first, second); err != nil {
			t.Fatal(err)
		}
		check("asleep")
		if len(h.f.writes) != 4 || h.f.writes[0].data[0] != 9 || h.f.writes[1].data[0] != 9 ||
			h.f.writes[2].data[0] != 0 || h.f.writes[3].data[0] != 0 {
			t.Fatal("expected two legacy wake commands and two sleep commands")
		}
	})
}
