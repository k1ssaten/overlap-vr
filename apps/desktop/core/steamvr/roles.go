package steamvr

import (
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

const controllerType = 7000 // Prop_ControllerType_String

type roleReader interface {
	slot(i uintptr) (uint32, bool)
	stringProp(i, prop uintptr) string
	trackerSetting(key string) string
}

// SteamVR stores roles under /devices/<registered type>. Drivers without
// a custom type use <driver>/<serial>. A tracker profile is optional.
func trackerRole(r roleReader, d vr.Device) string {
	if d.Kind != vr.Tracker || d.Serial == "" || d.Index <= 0 || d.Index >= 64 {
		return ""
	}
	i := uintptr(d.Index)
	if class, online := r.slot(i); !online || class != 3 || r.stringProp(i, serialNumber) != d.Serial {
		return ""
	}
	var role string
	registered := r.stringProp(i, registeredType)
	if strings.HasSuffix(registered, d.Serial) {
		role = r.trackerSetting("/devices/" + registered)
	}
	if role == "" {
		if driver := r.stringProp(i, actualSystem); driver != "" && registered != driver+"/"+d.Serial {
			role = r.trackerSetting("/devices/" + driver + "/" + d.Serial)
		}
	}
	if role == "" {
		role = r.stringProp(i, controllerType)
	}
	if r.stringProp(i, serialNumber) != d.Serial {
		return ""
	}
	return role
}
