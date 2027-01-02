// Package steamvr makes the app a part of SteamVR: it is in the list of apps that start with SteamVR, and it has a panel
// in the dashboard. It uses the openvr_api.dll of the installed SteamVR, so nothing is shipped with the app.
package steamvr

import (
	"encoding/json"
	"errors"
	"image"
	"log/slog"
	"math"
	"os"
	"path/filepath"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// ErrNone: this PC has no SteamVR that could show a panel.
var ErrNone = errors.New("there is no openvr_api.dll of SteamVR")

// Refused says why this app leaves a SteamVR alone. A try to join would fail, and then no other program could join either.
type Refused setup.Refusal

func (r Refused) Error() string { return "this app must not join SteamVR: " + string(r) }

// Tests have no SteamVR.
var joinable, viaPart = setup.Joinable, openPart

// Open connects to a running SteamVR. It would start SteamVR if it does not run, so ask before. Where Windows refuses this
// app, the part with the rights of SteamVR has the session.
func Open(o Options) (Session, error) {
	s, err := openDirect(o)
	if err == nil {
		return s, nil
	}
	if err != Refused(setup.AccessDenied) {
		return nil, err
	}
	switch s, other := viaPart(o); {
	case other == nil:
		return s, nil
	case errors.Is(other, errNoPart):
		return nil, err
	default:
		return nil, other
	}
}

func openDirect(o Options) (direct, error) {
	// Ask each time: another SteamVR, with other rights, may run since the last call.
	if why := joinable(); why != "" {
		return nil, Refused(why)
	}
	return open(o)
}

// Pointer is what the laser of a controller does on the panel, in the units of Options.Width and Height from the upper
// left corner.
type Pointer struct {
	Kind string  `json:"kind"` // move, down, up, leave
	X    float64 `json:"x"`
	Y    float64 `json:"y"`
}

// Options of the panel.
type Options struct {
	// Log receives graphics timings and release counts, if set.
	Log *slog.Logger
	// Runtime is the folder of SteamVR, or empty.
	Runtime string
	// Version of this app. The part must have the same one.
	Version string
	// Key names the app in SteamVR, Name is what the user reads.
	Key, Name string
	// Icon is a PNG file for the bar of the dashboard, Manifest the file from WriteManifest.
	Icon, Manifest string
	// Width and Height of the panel for Pointer, Meters its width in the room.
	Width, Height, Meters float32
}

// Battery holds the properties that SteamVR could read. Zero and false are valid readings.
type Battery struct {
	Percent  *int
	Charging *bool
}

func battery(level float32, levelError int32, charging bool, chargingError int32) Battery {
	var b Battery
	if levelError == 0 && level >= 0 && level <= 1 {
		b.Percent = new(int(math.Round(float64(level) * 100)))
	}
	if chargingError == 0 {
		b.Charging = &charging
	}
	return b
}

// Session is a connection to a running SteamVR. All calls must come from one goroutine that is locked to its thread.
type Session interface {
	PowerSession
	// Events since the last call. quit is true when SteamVR ends: then Close must follow at once.
	Events() (pointer []Pointer, quit bool)
	// TrackerRole returns a SteamVR setting or an input profile type.
	TrackerRole(vr.Device) string
	// Batteries returns a new snapshot of connected controllers and trackers, by serial number.
	Batteries() map[string]Battery
	// Visible: the user looks at the panel now.
	Visible() bool
	// Show puts a picture on the panel.
	Show(*image.RGBA) error
	// Picture tells how the last Show went on. Events brings the news.
	Picture() Picture
	// Hide releases the picture and its graphics device while the session stays open.
	Hide() error
	// Starts tells if SteamVR starts the app, SetStarts changes it.
	Starts() bool
	SetStarts(bool) error
	Close()
}

// PartFlag tells a process that SteamVR has started it. Only one with the rights of an administrator becomes the part.
const PartFlag = "-card"

// WriteManifest writes the file that tells SteamVR about the app.
func WriteManifest(path, key, app, icon string) error {
	type text struct {
		Name        string `json:"name"`
		Description string `json:"description"`
	}
	b, err := json.MarshalIndent(map[string]any{
		"source": "builtin",
		"applications": []any{map[string]any{
			"app_key": key, "launch_type": "binary", "binary_path_windows": app, "arguments": "-quiet " + PartFlag,
			"is_dashboard_overlay": true, "image_path": icon,
			"strings": map[string]text{
				"en_us": {"Overlap VR", "Align headset and Lighthouse coordinate systems in SteamVR"},
				"zh_cn": {"Overlap VR", "在 SteamVR 中对齐头显与灯塔（Lighthouse）的坐标系"},
				"ja_jp": {"Overlap VR", "SteamVR でヘッドセットと Lighthouse の座標系を合わせます"},
				"ko_kr": {"Overlap VR", "SteamVR에서 헤드셋과 Lighthouse의 좌표계를 맞춥니다"},
			},
		}},
	}, "", "\t")
	if err != nil {
		return err
	}
	if old, err := os.ReadFile(path); err == nil && string(old) == string(b) {
		return nil
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	return os.WriteFile(path, b, 0o600)
}
