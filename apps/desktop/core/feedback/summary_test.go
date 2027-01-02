package feedback

import (
	"strings"
	"testing"
)

func TestUpdateRestrictionSurvivesSuccessfulCheck(t *testing.T) {
	const log = "time=2026-01-01T00:00:00Z level=WARN msg=\"fault pc.update.no-write\"\n" +
		"time=2026-01-01T00:00:01Z level=INFO msg=\"update pc.ready\" from=1.0.0 to=1.0.1\n"
	var s Summary
	s.events(map[string][]byte{"pc/log.txt": newFilter(nil).text("log.txt", []byte(log))})
	if s.Failures["pc.update.no-write"] != 1 || s.Update != "pc.ready" {
		t.Fatalf("missing folder restriction or release: %+v", s)
	}
}

func TestHistoryAfterRestartAndCopies(t *testing.T) {
	const prefix = "time=2026-12-27T12:00:00Z level=INFO msg="
	logs := map[string][]byte{
		"pc/log.txt.old": []byte(prefix + "\"steam_session start driver_active=true OpenHouse_active=true OpenHouse_layout_ready=true stations_in_layout=2 stations_v1=0 stations_v2=2 streamer=pico driver_config=enabled\"\n" +
			prefix + "\"page pc.conflict\" stations=2\n" + prefix + "\"headset: 12 s ago: measurement accepted\"\n" + prefix + "\"headset: recovery accepted\"\n"),
		"pc/log.txt":      []byte("time=2026-12-27T14:00:00Z level=INFO msg=\"update pc.failed\" from=0.1 to=0.2\ntime=2026-12-27T14:00:01Z level=WARN msg=\"fault pc.update.files\"\n"),
		"headset/log.txt": []byte("2026-12-25 10:10:10.010 Overlap: measurement begins button=resume\n2026-12-25 10:10:12.020 Overlap: measurement accepted\n2026-12-25 10:10:12.200 Overlap: page hs.window_restore\n"),
	}
	for k, v := range logs {
		logs[k] = newFilter(nil).text("log.txt", v)
	}
	distinctLogs(logs)
	if strings.Contains(string(logs["pc/log.txt.old"]), "measurement accepted") {
		t.Fatal("forwarded duplicate")
	}
	var s Summary
	rows := s.events(logs)
	if s.HeadsetCounts == nil || *s.HeadsetCounts != (headsetCounts{MeasurementStarts: 1, MeasurementsAccepted: 1}) {
		t.Fatalf("forwarded notes must not count as headset records: %+v", s.HeadsetCounts)
	}
	if len(rows) != 1 || !rows[0].Driver || s.LastSession == nil || !s.LastSession.House || s.LastSession.Streamer != "pico" || s.LastSession.Gen2 != 2 || s.LastSession.SteamVRElevated != "unknown" || s.Failure != "pc.update.files" || s.Failures["pc.conflict"] != 1 || s.HeadsetState != "hs.window_restore" || s.Update != "pc.failed" || s.Recent[0].At != "2026-12-27T14:00:01.000Z" {
		t.Fatalf("history %+v, summary %+v", rows, s)
	}
}

func TestHeadsetClockAndSource(t *testing.T) {
	f := newFilter(nil)
	logs := map[string][]byte{"pc/log.txt": []byte("time=2026-12-27T00:00:05Z level=WARN msg=\"fault pc.update.files\"\ntime=2026-12-27T00:00:06Z level=INFO msg=\"headset: measurement accepted\"\n")}
	var onlyPC Summary
	onlyPC.events(logs)
	if onlyPC.HeadsetCounts != nil {
		t.Fatal("forwarded note produced counters without a headset log")
	}
	logs["headset/log.txt"] = f.text("log.txt", []byte("2026-12-27 05:30:01.000+05:30 Overlap: fault hs.guide\n"+
		"2026-12-26 16:00:07.000-08:00 Overlap: fault hs.room_draw\n"+
		"2026-12-27 00:00:08.000Z Overlap: recovery accepted\n"))
	var s Summary
	s.events(logs)
	if len(s.Recent) != 3 || s.Recent[0] != (issue{"2026-12-27T00:00:07.000Z", "hs.room_draw"}) ||
		s.Recent[1].Code != "pc.update.files" || s.Recent[2].At != "2026-12-27T00:00:01.000Z" ||
		s.HeadsetCounts == nil || *s.HeadsetCounts != (headsetCounts{RecoveriesAccepted: 1}) {
		t.Fatalf("%+v, %+v", s.Recent, s.HeadsetCounts)
	}

}

func TestFinishedMeasurements(t *testing.T) {
	const prefix = "2026-06-01 00:00:00.000Z Overlap: "
	log := func(events ...string) []byte { return []byte(prefix + strings.Join(events, "\n"+prefix)) }
	var s Summary
	s.events(map[string][]byte{
		"headset/log.txt.old": log("measurement begins button=start", "measurement ends (finished by user) button=start",
			"measurement begins button=again", "measurement accepted"),
		"headset/log.txt": log("measurement ends (finished automatically) button=again",
			"measurement begins button=again", "measurement ends (finished after pause) button=again", "measurement accepted",
			"measurement begins button=again", "measurement ends (given up (FAR)) button=again"),
	})
	if s.HeadsetCounts == nil || *s.HeadsetCounts != (headsetCounts{MeasurementStarts: 4, MeasurementsAccepted: 3}) {
		t.Fatalf("count each completed visit once: %+v", s.HeadsetCounts)
	}
}

func TestReconnectDuringUpdate(t *testing.T) {
	for _, test := range []struct {
		after string
		want  int
	}{
		{"2026-06-01 00:00:02.100Z Overlap: page hs.window_check_pc", 0},
		{"2026-06-01 00:00:21.000Z Overlap: page hs.window_stream", 1},
		{"", 1},
	} {
		var s Summary
		s.events(map[string][]byte{
			"pc/log.txt":          []byte("time=2026-06-01T00:00:00Z level=INFO msg=\"update pc.restarting\"\n"),
			"headset/log.txt.old": []byte("2026-06-01 00:00:01.000Z Overlap: page hs.window_reconnect detail=window_reconnect_more\n"),
			"headset/log.txt":     []byte(test.after),
		})
		if s.Failures["hs.window_reconnect"] != test.want || len(s.Recent) != test.want || (s.Failure == "") != (test.want == 0) {
			t.Fatalf("after %q: %+v", test.after, s)
		}
	}
}
