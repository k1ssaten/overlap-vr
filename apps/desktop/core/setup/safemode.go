package setup

import (
	"slices"
	"strings"
)

// Recovery describes the effect of a single press before SteamVR starts again.
type Recovery struct {
	Blocked         bool     // SteamVR blocked Overlap, even if it was also disabled by hand. The press ends both.
	HeadsetBlocked  string   // The one headset driver that can be unblocked.
	HeadsetDisabled string   // The last headset was switched off by hand.
	HeadsetChoices  []string // More than one possible driver and no history.
	StillBlocked    []string
}

func recovery(settings object, external []string, last string) Recovery {
	var r Recovery
	var candidates []string
	for key, value := range settings {
		name, driver := strings.CutPrefix(key, "driver_")
		part, ok := value.(object)
		if !driver || name == "" || !ok || part["blocked_by_safe_mode"] != true {
			continue
		}
		if name == Name {
			r.Blocked = true
			continue
		}
		r.StillBlocked = append(r.StillBlocked, name)
		if !slices.Contains(external, name) {
			continue
		}
		// Match the actual driver, never the headset model. Steam Link
		// (vrlink) is built into SteamVR and is not an external add-on.
		if last != "" {
			if !strings.EqualFold(last, name) {
				continue
			}
			if part["enable"] == false {
				r.HeadsetDisabled = name
				continue
			}
		} else {
			switch strings.ToLower(name) {
			case "pico", "virtualdesktop", "alvr_server":
			default:
				continue
			}
			if part["enable"] == false {
				continue
			}
		}
		candidates = append(candidates, name)
	}
	slices.Sort(r.StillBlocked)
	switch len(candidates) {
	case 0:
	case 1:
		r.HeadsetBlocked = candidates[0]
		r.StillBlocked = slices.DeleteFunc(r.StillBlocked, func(n string) bool { return n == r.HeadsetBlocked })
	default:
		slices.Sort(candidates)
		r.HeadsetChoices = candidates
	}
	return r
}
