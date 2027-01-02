package align

import (
	"errors"
	"maps"
	"slices"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// Local tracker assignments. Only the waist and feet can be detected.
const (
	PartAuto       = ""
	PartWaist      = "waist"
	PartLeftFoot   = "leftFoot"
	PartRightFoot  = "rightFoot"
	PartChest      = "chest"
	PartLeftElbow  = "leftElbow"
	PartRightElbow = "rightElbow"
	PartLeftKnee   = "leftKnee"
	PartRightKnee  = "rightKnee"
)

func (p *trackerParts) load(s Store) {
	if p.known == nil {
		p.known, p.chosen = s.Parts()
		if p.known == nil {
			p.known = map[string]string{}
		}
	}
	if p.chosen == nil {
		p.chosen = map[string]string{}
	}
}

func owner(parts map[string]string, part string) string {
	for key, name := range parts {
		if name == part {
			return key
		}
	}
	return ""
}

// SetPart assigns the tracker identified by Thing.ID. PartAuto releases a
// choice and shows the SteamVR role or waits for fresh observations.
func (a *Aligner) SetPart(id, part string) error {
	switch part {
	case PartAuto, PartWaist, PartLeftFoot, PartRightFoot, PartChest, PartLeftElbow, PartRightElbow, PartLeftKnee, PartRightKnee:
	default:
		return errors.New("unknown body part")
	}
	a.mu.Lock()
	if id == "" || !slices.ContainsFunc(a.frame.Devices, func(d vr.Device) bool {
		return d.Kind == vr.Tracker && d.Serial == id
	}) {
		a.mu.Unlock()
		return errors.New("tracker is unavailable")
	}

	// Queue the edit behind earlier saves. Keep the last complete result
	// visible and leave the frame lock free while the file is written.
	p := &a.parts
	p.load(a.Store)
	p.edits++
	key := hashed(id)
	var err error
	a.saves.pending = append(a.saves.pending, func() {
		a.mu.Lock()
		if p.chosen[key] == part {
			p.edits--
			a.mu.Unlock()
			return
		}
		automatic, chosen := p.assign(key, part)
		a.mu.Unlock()

		err = a.Store.KeepParts(automatic, chosen)

		a.mu.Lock()
		if err == nil {
			p.known, p.chosen = automatic, chosen
			if role, ok := p.roles[key]; ok {
				role.corrected = false
				p.roles[key] = role
			}
			p.reset()
			p.stance = stance{}
		}
		p.edits--
		a.mu.Unlock()
	})
	a.finish()
	return err
}

func (p *trackerParts) assign(key, part string) (map[string]string, map[string]string) {
	automatic, chosen := maps.Clone(p.known), maps.Clone(p.chosen)
	visible := p.automatic()
	before := chosen[key]
	if before == "" {
		before = visible[key]
	}
	delete(automatic, key)
	delete(chosen, key)
	if part == PartAuto {
		return automatic, chosen
	}

	// A single correction can swap both feet. Pin both sides so the next
	// walk cannot reverse it. An unnamed tracker has no part to give back.
	other := owner(chosen, part)
	if other == "" {
		other = owner(visible, part)
	}
	if other != "" && other != key {
		delete(automatic, other)
		delete(chosen, other)
		if before != "" {
			delete(automatic, owner(automatic, before))
			chosen[other] = before
		}
	}
	delete(automatic, owner(automatic, part))
	chosen[key] = part
	return automatic, chosen
}
