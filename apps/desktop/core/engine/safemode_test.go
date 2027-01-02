package engine

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/sim"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

type headsetSource struct {
	vr.Runtime
	source string
}

func (h *headsetSource) Poll() (vr.Frame, error) {
	f, err := h.Runtime.Poll()
	f.Streamer = h.source
	return f, err
}

func safeModePC(t *testing.T, names ...string) (*Engine, string) {
	t.Helper()
	o := installOptions(t)
	var external []string
	for _, name := range names {
		dir := filepath.Join(o.Data, name)
		if err := os.Mkdir(dir, 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, "driver.vrdrivermanifest"), []byte(`{"name":"`+name+`"}`), 0600); err != nil {
			t.Fatal(err)
		}
		external = append(external, dir)
	}
	data, err := json.Marshal(map[string][]string{"runtime": {o.Data}, "config": {o.Data}, "external_drivers": external})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(o.Paths, data, 0600); err != nil {
		t.Fatal(err)
	}
	e := New(o)
	if err := e.InstallDriver(); err != nil {
		t.Fatal(err)
	}
	return e, filepath.Join(o.Data, "steamvr.vrsettings")
}

func TestSafeModeAfterAppRestart(t *testing.T) {
	e, path := safeModePC(t, "pico", "fixture", "spacecalibrator")
	now := 100.
	r, _ := sim.New(1, func() float64 { return now }).SteamVR()
	head := &headsetSource{Runtime: r}
	e.aligner.Open = func() (vr.Runtime, error) { return head, nil }
	for _, source := range []string{"pico PICO 4S", "fixture PICO 4S", ""} {
		head.source = source
		now += .1
		e.aligner.Step(now)
	}
	const blocked = `{
		"driver_overlap":{"blocked_by_safe_mode":true},
		"driver_fixture":{"blocked_by_safe_mode":true,"loadPriority":1000},
		"driver_pico":{"blocked_by_safe_mode":true},
		"driver_spacecalibrator":{"enable":true,"blocked_by_safe_mode":true},
		"steamvr":{"id":9876543210123456789}
	}`
	if err := os.WriteFile(path, []byte(blocked), 0600); err != nil {
		t.Fatal(err)
	}
	e = New(e.o)
	e.Look()
	const others = "pico, spacecalibrator"
	if s := e.Status().Setup; !s.Blocked || s.HeadsetBlocked != "fixture" || s.StillBlocked != others {
		t.Fatalf("before: %+v", s)
	}
	if err := e.InstallDriver(); err != nil {
		t.Fatal(err)
	}
	var got map[string]map[string]json.RawMessage
	raw, err := os.ReadFile(path)
	if err != nil || json.Unmarshal(raw, &got) != nil {
		t.Fatalf("settings %s: %v", raw, err)
	}
	for name, want := range map[string]bool{"overlap": false, "fixture": false, "pico": true, "spacecalibrator": true} {
		if (string(got["driver_"+name]["blocked_by_safe_mode"]) == "true") != want {
			t.Errorf("%s: expected blocked=%t after the press, got %s", name, want, raw)
		}
	}
	if s := e.Status().Setup; !s.Driver || s.Blocked || s.HeadsetBlocked != "" || s.StillBlocked != others {
		t.Fatalf("after: %+v", s)
	}
	if string(got["steamvr"]["id"]) != "9876543210123456789" || string(got["driver_fixture"]["loadPriority"]) != "1000" || got["driver_fixture"]["enable"] != nil {
		t.Fatalf("lost settings or changed a default: %s", raw)
	}
	if b, err := os.ReadFile(path + ".before-overlap"); err != nil || string(b) != blocked {
		t.Fatalf("original snapshot %q: %v", b, err)
	}
}

func TestSafeModeOnlyHeadsetStillBlocked(t *testing.T) {
	e, path := safeModePC(t, "pico", "other")
	write := func(text string) {
		t.Helper()
		if err := os.WriteFile(path, []byte(text), 0600); err != nil {
			t.Fatal(err)
		}
		e.Look()
	}
	const blocked = `{"driver_pico":{"blocked_by_safe_mode":true},"driver_other":{"blocked_by_safe_mode":true}}`
	write(blocked)
	e.setup.Running = true
	if s := e.status(100); !s.Setup.Driver || s.Setup.Off || s.Setup.HeadsetBlocked != "pico" ||
		s.Setup.StillBlocked != "other" || s.PageCode() != "headset_blocked" {
		t.Fatalf("running: %+v, page %s", s.Setup, s.PageCode())
	}
	write("{")
	if err := e.InstallDriver(); err == nil || e.Status().Setup.HeadsetBlocked != "pico" {
		t.Fatal("an incomplete settings file hid the block or allowed a write")
	}
	write(blocked)
	if err := e.InstallDriver(); err != nil {
		t.Fatal(err)
	}
	if s := e.Status(); !s.Setup.Driver || s.Setup.HeadsetBlocked != "" || s.Setup.StillBlocked != "other" || s.PageCode() == "headset_blocked" {
		t.Fatalf("after: %+v", s.Setup)
	}
}

func TestSafeModeKeepsManualChoices(t *testing.T) {
	e, path := safeModePC(t, "VirtualDesktop", "pico")
	e.Store.KeepStreamer("VirtualDesktop")
	const settings = `{
		"driver_overlap":{"enable":true,"blocked_by_safe_mode":true},
		"driver_VirtualDesktop":{"enable":false,"blocked_by_safe_mode":true},
		"driver_pico":{"blocked_by_safe_mode":true}
	}`
	if err := os.WriteFile(path, []byte(settings), 0600); err != nil {
		t.Fatal(err)
	}
	if err := e.InstallDriver(); err != nil {
		t.Fatal(err)
	}
	if s := e.Status().Setup; !s.Driver || s.HeadsetBlocked != "" || s.HeadsetDisabled != "VirtualDesktop" ||
		s.StillBlocked != "VirtualDesktop, pico" {
		t.Fatalf("changed a manual choice or picked another headset: %+v", s)
	}
}
