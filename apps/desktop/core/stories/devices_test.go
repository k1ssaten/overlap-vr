package stories

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

func TestDevicesAcrossRestart(t *testing.T) {
	dir := t.TempDir()
	play := func() []Frame {
		frames, err := Film(dir, 7, "devices")
		if err != nil {
			t.Fatal(err)
		}
		return frames
	}
	first := play()
	v := first[len(first)-1].Status.View
	data, err := os.ReadFile(filepath.Join(dir, "devices.json"))
	if err != nil {
		t.Fatal(err)
	}
	parts := map[string]string{}
	for _, d := range v.Things {
		if d.Kind == "station" {
			continue
		}
		if d.Battery == nil || d.Charging == nil || *d.Charging != (d.Kind == "right") {
			t.Fatal("missing or incorrect battery properties")
		}
		if d.Kind == "tracker" {
			if bytes.Contains(data, []byte(d.ID)) {
				t.Fatal("saved a tracker serial number")
			}
			parts[d.Part] = d.ID
		}
	}
	if parts["waist"] == "" || parts["leftFoot"] == "" || parts["rightFoot"] == "" {
		t.Fatalf("incomplete device story (%s)", v.Say)
	}
	restart := play()[0].Status.View
	restored := 0
	for _, d := range restart.Things {
		if d.Kind == "tracker" && parts[d.Part] == d.ID && d.Battery == nil {
			restored++
		}
	}
	if restored != 3 {
		t.Fatalf("restored %d tracker labels before alignment", restored)
	}
}

func TestStationsWhileSteamVRIsClosed(t *testing.T) {
	frames, err := Film(t.TempDir(), 7, "stations")
	if err != nil {
		t.Fatal(err)
	}
	s := frames[len(frames)-1].Status
	if s.Setup.Running || s.View.SteamVR || s.View.Linked || !s.StationPower.Manual {
		t.Fatal("expected the saved room with SteamVR and the headset off")
	}
	devices := words.For(words.English, s).Devices
	if len(devices) != 4 {
		t.Fatalf("devices: %+v, power: %+v", devices, s.StationPower)
	}
	for i, action := range []string{"off", "off", "on", "both"} { // The last one is silent and can be tried again.
		d := devices[i]
		if d.Switch != action || d.Kind != "station" || d.Note == "" || d.Channel == "" || d.Serial == "" {
			t.Fatalf("device %d: %+v", i, d)
		}
	}
}
