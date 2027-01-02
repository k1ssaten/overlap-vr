package align

import (
	"maps"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

type trackerRole struct {
	part      string
	corrected bool
}

// An explicit role we cannot display is different from an unassigned tracker.
func steamPart(role string) (string, bool) {
	switch role {
	case "TrackerRole_Waist", "vive_tracker_waist":
		return PartWaist, true
	case "TrackerRole_Chest", "vive_tracker_chest":
		return PartChest, true
	case "TrackerRole_LeftFoot", "vive_tracker_left_foot":
		return PartLeftFoot, true
	case "TrackerRole_RightFoot", "vive_tracker_right_foot":
		return PartRightFoot, true
	case "TrackerRole_LeftKnee", "vive_tracker_left_knee":
		return PartLeftKnee, true
	case "TrackerRole_RightKnee", "vive_tracker_right_knee":
		return PartRightKnee, true
	case "TrackerRole_LeftElbow", "vive_tracker_left_elbow":
		return PartLeftElbow, true
	case "TrackerRole_RightElbow", "vive_tracker_right_elbow":
		return PartRightElbow, true
	case "TrackerRole_None", "vive_tracker", "":
		return "", false
	}
	return "", strings.HasPrefix(role, "TrackerRole_") || strings.HasPrefix(role, "vive_tracker_")
}

// PollTrackerRoles runs on the session thread. Never hold the frame lock in OpenVR.
func (a *Aligner) PollTrackerRoles(read func(vr.Device) string) {
	a.mu.Lock()
	frame := a.frame
	a.mu.Unlock()
	roles := map[string]trackerRole{}
	counts := map[string]int{}
	if read != nil {
		for _, d := range frame.Devices {
			if d.Kind != vr.Tracker || d.Serial == "" {
				continue
			}
			if part, ok := steamPart(read(d)); ok {
				roles[hashed(d.Serial)] = trackerRole{part: part}
				counts[part]++
			}
		}
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	p := &a.parts
	if a.frame.Session != frame.Session {
		return
	}
	for key, r := range roles {
		if counts[r.part] > 1 {
			r.part = ""
		}
		if old := p.roles[key]; old.part == r.part {
			r.corrected = old.corrected
		}
		roles[key] = r
	}
	if !maps.Equal(p.roles, roles) {
		p.load(a.Store)
		p.roles = roles
		p.reset()
		p.stance = stance{}
	}
}

// Keep live hints out of the saved estimates. Each part has only one owner.
func (p *trackerParts) automatic() map[string]string {
	if len(p.roles) == 0 {
		return p.known
	}
	parts := maps.Clone(p.known)
	for key, r := range p.roles {
		if r.corrected || p.chosen[key] != "" {
			continue
		}
		delete(parts, key)
		if r.part != "" && owner(p.chosen, r.part) == "" {
			delete(parts, owner(parts, r.part))
			parts[key] = r.part
		}
	}
	return parts
}
