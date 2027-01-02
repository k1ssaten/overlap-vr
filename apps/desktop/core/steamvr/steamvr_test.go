package steamvr

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
)

// One refused try would keep every other program out of SteamVR, so OpenVR must not be reached at all.
func TestOpenVRIsNotCalledWithoutTheRightToJoin(t *testing.T) {
	defer func(f func() setup.Refusal) { joinable = f }(joinable)
	for _, c := range []struct {
		why  setup.Refusal
		want error
	}{{setup.AccessDenied, Refused(setup.AccessDenied)}, {"", ErrNone}, {setup.SeveralServers, Refused(setup.SeveralServers)}} {
		joinable = func() setup.Refusal { return c.why }
		// ErrNone comes from the code that loads OpenVR: here it has no folder of SteamVR.
		if _, err := Open(Options{}); err != c.want {
			t.Errorf("refusal %q: %v, wanted %v", c.why, err, c.want)
		}
	}
}

func TestManifest(t *testing.T) {
	p := filepath.Join(t.TempDir(), "steamvr", "app.vrmanifest")
	for _, app := range []string{`C:\old\Overlap.exe`, `C:\Program Files\新\Overlap.exe`} {
		if err := WriteManifest(p, "a.key", app, `C:\icon.png`); err != nil {
			t.Fatal(err)
		}
		b, _ := os.ReadFile(p)
		var m struct {
			Applications []struct {
				Key       string `json:"app_key"`
				App       string `json:"binary_path_windows"`
				Dashboard bool   `json:"is_dashboard_overlay"`
			}
		}
		if err := json.Unmarshal(b, &m); err != nil {
			t.Fatal(err)
		}
		if a := m.Applications[0]; a.Key != "a.key" || a.App != app || !a.Dashboard {
			t.Errorf("%+v", a)
		}
	}
}
