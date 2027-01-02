package store

import (
	"encoding/json"
	"errors"
	"maps"
	"os"
	"path/filepath"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

func TestSettingsSurviveFailedReplacement(t *testing.T) {
	path := filepath.Join(t.TempDir(), "使用者 あ", "state.json")
	s := Open(path)
	s.SetSettings(s.Settings())
	prev := s.Settings()
	if err := os.Chmod(path, 0o400); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(path, 0o600)
	var fail error
	s.Failed = func(err error) { fail = err }
	next := prev
	next.KeepRunning = !prev.KeepRunning
	s.SetSettings(next)
	if !errors.Is(fail, os.ErrPermission) || s.Settings() != prev || Open(path).Settings() != prev {
		t.Fatalf("read-only settings changed, error %v", fail)
	}
}

func TestBrokenStateDoesNotReplaceThePreviousBackup(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	for _, b := range []string{"{", "", "null"} {
		if err := os.WriteFile(path, []byte(b), 0o600); err != nil {
			t.Fatal(err)
		}
		s := Open(path)
		if s.Settings() != fresh() {
			t.Fatal("expected defaults")
		}
	}
	if got, err := os.ReadFile(path + ".broken"); err != nil || string(got) != "{" {
		t.Fatal("first backup lost")
	}
}

func TestOnlyTheSameHeadsetAndStreamerShareFrameHistory(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	s := Open(path)
	s.KeepLocal("one", "a", true)
	s.KeepLocal("one", "b", false)
	s = Open(path)
	if yes, known := s.Local("one", "a"); !yes || !known {
		t.Fatal("lost a match")
	}
	if yes, known := s.Local("one", "b"); yes || !known {
		t.Fatal("lost a disagreement")
	}
	if _, known := s.Local("two", "a"); known {
		t.Fatal("reused another headset's result")
	}
	if err := s.Forget("one"); err != nil {
		t.Fatal(err)
	}
	if _, known := Open(path).Local("one", "a"); known {
		t.Fatal("retained a forgotten device")
	}
}

func TestHeightsFollowTheHeadsetUntilItIsForgotten(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	s := Open(path)
	first := room.Heights{ByStation: map[string]float64{"a": 2, "b": 2.2}, Distances: []float64{3}}
	next := room.Heights{ByStation: map[string]float64{"a": 1.5, "b": 1.7}, Distances: []float64{3}}
	s.ReplaceHeights("one", first)
	if prev := s.ReplaceHeights("two", next); len(prev.ByStation) != 0 {
		t.Fatal("shared floor history across headsets")
	}
	s = Open(path)
	if err := os.Chmod(path, 0o400); err != nil {
		t.Fatal(err)
	}
	if err := s.Forget("one"); !errors.Is(err, os.ErrPermission) {
		t.Fatalf("forget on read-only settings: %v", err)
	}
	if err := os.Chmod(path, 0o600); err != nil {
		t.Fatal(err)
	}
	if prev := s.ReplaceHeights("one", next); prev.ByStation["b"] != 2.2 || len(prev.Distances) != 1 || prev.Distances[0] != 3 {
		t.Fatal("lost the previous heights or spacing")
	}
	if err := s.Forget("one"); err != nil {
		t.Fatal(err)
	}
	s = Open(path)
	if len(s.ReplaceHeights("one", first).ByStation) != 0 || s.ReplaceHeights("two", first).ByStation["a"] != 1.5 {
		t.Fatal("removed the wrong floor history")
	}
}

// A file from an earlier version has no appearance, and an earlier version can read one that has it.
func TestAppearance(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	if err := os.WriteFile(path, []byte(`{"id":"one","settings":{"keepRunning":true,"address":"192.168.1.20"}}`), 0o600); err != nil {
		t.Fatal(err)
	}
	s := Open(path)
	if v := s.Settings(); v.Appearance != "" || !v.KeepRunning {
		t.Fatalf("read %+v", v)
	}
	if _, _, err := s.UpdateSettings(func(v *Settings) { v.Appearance = Dark }); err != nil {
		t.Fatal(err)
	}
	if v := Open(path).Settings(); v.Appearance != Dark || v.Address != "192.168.1.20" {
		t.Fatalf("read %+v", v)
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var earlier struct {
		Settings struct {
			KeepRunning bool   `json:"keepRunning"`
			Address     string `json:"address"`
		} `json:"settings"`
	}
	if err := json.Unmarshal(raw, &earlier); err != nil || !earlier.Settings.KeepRunning || earlier.Settings.Address != "192.168.1.20" {
		t.Fatalf("an earlier version reads %+v, %v", earlier, err)
	}
}

// An update can be taken back. The version before must still read the file, or it starts without the paired headsets.
func TestEarlierVersionsReadTheStationRoom(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	const one, two = "LHB-1234ABCD", "LHB-56789012"
	want := room.PowerRoom{one: {Generation: 1, Number: 2}, two: {Generation: 2, Number: 1, Channel: 7}}
	if err := Open(path).KeepPowerRoom(want); err != nil {
		t.Fatal(err)
	}
	var before struct{ PowerRoom map[string]int }
	b, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(b, &before); err != nil || before.PowerRoom[one] != 1 || before.PowerRoom[two] != 2 {
		t.Fatalf("%v, %v", err, before)
	}
	if got := Open(path).PowerRoom(); !maps.Equal(got, want) {
		t.Fatalf("read again: %v", got)
	}
}
