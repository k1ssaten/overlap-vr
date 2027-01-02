package steamvr

import (
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

type roleSlots struct {
	testSlots
	settings map[string]string
}

func (r roleSlots) trackerSetting(key string) string { return r.settings[key] }

func TestTrackerRole(t *testing.T) {
	d := vr.Device{Index: 4, Kind: vr.Tracker, Serial: "test"}
	props := map[uintptr]string{serialNumber: d.Serial, registeredType: "htc/vive_trackertest", actualSystem: "lighthouse", controllerType: "vive_tracker_left_foot"}
	r := roleSlots{testSlots{4: {class: 3, online: true, text: props}}, map[string]string{}}
	check := func(want string) {
		t.Helper()
		if got := trackerRole(r, d); got != want {
			t.Fatalf("role %q, want %q", got, want)
		}
	}
	check("vive_tracker_left_foot")
	r.settings["/devices/htc/vive_trackertest"] = "TrackerRole_RightFoot"
	check("TrackerRole_RightFoot")
	r.settings["/devices/htc/vive_trackertest"] = "TrackerRole_None"
	check("TrackerRole_None")
	delete(props, registeredType)
	r.settings["/devices/lighthouse/test"] = "TrackerRole_Waist"
	check("TrackerRole_Waist")
	props[serialNumber] = "another"
	check("")
}
