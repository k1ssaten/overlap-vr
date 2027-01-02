package engine

import (
	"archive/zip"
	"encoding/json"
	"io/fs"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/feedback"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
)

func TestReportSeparatesStoppedSessionFromNextRun(t *testing.T) {
	dir := t.TempDir()
	f, err := os.Create(filepath.Join(dir, "log.txt"))
	if err != nil {
		t.Fatal(err)
	}
	log := slog.New(slog.NewTextHandler(f, nil))
	e := &Engine{o: Options{Log: log}}
	e.recordSession("server_off", steamSample{active: true, house: true, ready: true, total: 2, one: 1, two: 1, streamer: "pico", driverConfig: "enabled", elevated: setup.Elevated})
	log.Info("start")
	log.Info("shown page=pc.driver_disabled")
	if err := f.Close(); err != nil {
		t.Fatal(err)
	}
	pc := feedback.PC{Page: "driver_disabled", DriverConfig: "blocked_by_safe_mode", SteamVRElevated: "no"}
	path, err := feedback.Export(t.Context(), dir, dir, pc, &link.Client{})
	if err != nil {
		t.Fatal(err)
	}
	z, err := zip.OpenReader(path)
	if err != nil {
		t.Fatal(err)
	}
	defer z.Close()
	read := func(name string) []byte {
		b, err := fs.ReadFile(z, name)
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	var s feedback.Summary
	if err := json.Unmarshal(read("summary.json"), &s); err != nil {
		t.Fatal(err)
	}
	if s.LastSession == nil || s.LastSession.Stations != 2 || s.LastSession.Gen1 != 1 || !s.LastSession.House || !s.LastSession.Driver ||
		s.AtExport.Driver || s.AtExport.Stations != 0 || s.AtExport.Streamer != "" || s.AtExport.House || s.ThisRun.Seen ||
		s.AtExport.Config != "blocked_by_safe_mode" || s.Failure != "pc.driver_disabled" {
		t.Fatalf("history leaked across sessions: %s", read("summary.json"))
	}
	system := string(read("system.txt"))
	for _, field := range []string{"atExport.driverActive = false", "atExport.driverConfig = blocked_by_safe_mode", "thisPCRun.OpenHouseSeen = false", "lastSession.driverActive = true", "lastSession.OpenHouseActive = true", "lastSession.stationsV1 = 1",
		"atExport.steamVRElevated = no", "lastSession.steamVRElevated = yes", "lastSession.appElevated = " + feedback.AppElevated()} {
		if !strings.Contains(system, field) {
			t.Fatalf("missing %q in system.txt:\n%s", field, system)
		}
	}
}

func TestConflictIdentifiesOnlyTheDriverCategory(t *testing.T) {
	s := Status{Setup: Setup{Found: true, Driver: true}, View: align.View{Say: align.Conflict, Rival: "01SpaceCalibrator"}}
	if got := s.PageEvent(); got != "conflict driver_category=spacecalibrator" {
		t.Fatal(got)
	}
	s.View.Rival = "private-calibration-name"
	if got := s.PageEvent(); got != "conflict driver_category=other" || s.PageCode() != "conflict" {
		t.Fatal(got)
	}
}
