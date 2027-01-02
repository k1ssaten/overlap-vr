package setup

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"testing"
)

func TestSafeModeDriverSelection(t *testing.T) {
	const blocked = "blocked_by_safe_mode"
	external := []string{"pico", "VirtualDesktop", "alvr_server", "picotrackers", "fixture"}
	for _, name := range external[:3] {
		settings := object{"driver_" + name: object{blocked: true}, "driver_picotrackers": object{blocked: true}}
		if got := recovery(settings, external, ""); got.HeadsetBlocked != name || !slices.Equal(got.StillBlocked, []string{"picotrackers"}) {
			t.Errorf("no history, %s: %+v", name, got)
		}
	}
	settings := object{
		"driver_pico":           object{blocked: true},
		"driver_alvr_server":    object{blocked: true},
		"driver_VirtualDesktop": object{blocked: true, "enable": false},
		"driver_fixture":        object{blocked: false},
		"driver_vrlink":         object{blocked: true},
		"driver_removed":        object{blocked: true},
		"unrelated":             object{blocked: true},
	}
	all := []string{"VirtualDesktop", "alvr_server", "pico", "removed", "vrlink"}
	if got := recovery(settings, external, ""); got.HeadsetBlocked != "" ||
		!slices.Equal(got.HeadsetChoices, []string{"alvr_server", "pico"}) || !slices.Equal(got.StillBlocked, all) {
		t.Fatalf("ambiguous: %+v", got)
	}
	for _, last := range []string{"fixture", "vrlink", "removed", "unknown"} {
		if got := recovery(settings, external, last); got.HeadsetBlocked != "" || !slices.Equal(got.StillBlocked, all) {
			t.Errorf("last driver %q does not need recovery: %+v", last, got)
		}
	}
	if got := recovery(settings, external, "PICO"); got.HeadsetBlocked != "pico" || len(got.HeadsetChoices) != 0 {
		t.Fatalf("last driver: %+v", got)
	}
}

func TestSafeModeRequiresStoppedServer(t *testing.T) {
	dir := t.TempDir()
	s := SteamVR{Paths: filepath.Join(dir, "paths.json"), Home: filepath.Join(dir, "home")}
	pico := filepath.Join(dir, "streamer")
	write(t, filepath.Join(pico, manifest), `{"name":"pico"}`)
	write(t, s.Paths, `{"runtime":[`+quoted(dir)+`],"config":[`+quoted(dir)+`],"external_drivers":[`+quoted(pico)+`]}`)
	if err := s.install(files, "1", false); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "steamvr.vrsettings")
	for _, settings := range []string{
		`{"driver_pico":{"blocked_by_safe_mode":true}}`,
		`{"driver_overlap":{"blocked_by_safe_mode":true},"driver_pico":{"blocked_by_safe_mode":true}}`,
	} {
		write(t, path, settings)
		if err := s.install(files, "1", true); !errors.Is(err, errExitToEnable) {
			t.Fatalf("server live: %v", err)
		}
		if b, err := os.ReadFile(path); err != nil || string(b) != settings {
			t.Fatalf("server live: %s, %v", b, err)
		}
	}
	// Switched off by hand and blocked after a crash: one press brings Overlap back, with the headset if that is blocked too.
	// The headset driver keeps the user's own switch.
	for _, x := range []struct{ before, after string }{
		{`{"driver_overlap":{"blocked_by_safe_mode":true,"enable":false}}`, `{"driver_overlap":{"enable":true}}`},
		{`{"driver_overlap":{"blocked_by_safe_mode":true,"enable":false},"driver_pico":{"blocked_by_safe_mode":true}}`,
			`{"driver_overlap":{"enable":true},"driver_pico":{}}`},
		{`{"driver_overlap":{"enable":false},"driver_pico":{"blocked_by_safe_mode":true}}`, `{"driver_overlap":{"enable":true},"driver_pico":{}}`},
		{`{"driver_overlap":{"blocked_by_safe_mode":true,"enable":false},"driver_pico":{"blocked_by_safe_mode":true,"enable":false}}`,
			`{"driver_overlap":{"enable":true},"driver_pico":{"blocked_by_safe_mode":true,"enable":false}}`},
	} {
		write(t, path, x.before)
		if err := s.install(files, "1", false); err != nil {
			t.Fatalf("%s: %v", x.before, err)
		}
		var got, want map[string]map[string]any
		b, err := os.ReadFile(path)
		if err = errors.Join(err, json.Unmarshal(b, &got), json.Unmarshal([]byte(x.after), &want)); err != nil {
			t.Fatal(err)
		}
		if !reflect.DeepEqual(got, want) {
			t.Errorf("%s: got %s", x.before, b)
		}
	}
}
