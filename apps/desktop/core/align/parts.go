package align

import (
	"fmt"
	"maps"
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

const (
	noPart = iota
	waist
	leftFoot
	rightFoot

	partSamples = 40 // four seconds at 10 Hz
	partQuorum  = partSamples * 4 / 5
	partFresh   = .12 // s between the head, a device and the PC clock
)

var partNames = [...]string{PartAuto, PartWaist, PartLeftFoot, PartRightFoot}

type trackerParts struct {
	known, chosen   map[string]string // automatic and manual, replaced on each change
	edits           int               // pending user choices in save order
	last            float64
	samples, paired int
	tracks          map[string]*partTrack
	belt            belt
	heading         heading
	stance          stance
	pair            footPair
	roles           map[string]trackerRole
	reportAt        map[int]float64
}

type partTrack struct {
	partWindow
	pos       geo.V3
	sampled   float64
	candidate string
	wins      int
}

type partWindow struct {
	start, head               geo.V3
	seen, nearFloor, followed int
	votes                     [len(partNames)]int
	swung, still, away        bool
	low, high                 float64
	raised                    bool
	steps                     int
}

// Only observe an established fit. A streamer can reset its floor while the
// headset is worn, so the floor inferred for the picture is not enough.
func (a *Aligner) identifyTrackers() {
	p := &a.parts
	p.load(a.Store)
	if p.edits != 0 {
		return
	}
	if a.say != Aligned || a.state.Floor == nil || a.mover.early || a.pending || a.recovery.since != 0 ||
		a.picker.doubtful(a.margin()) || a.frame.TapFailed {
		p.reset()
		return
	}
	if a.now-p.last < .095 {
		return
	}
	head, hasHead := a.match.Headset.Last()
	stream, hasStream := a.match.SteamVR.Last()
	if !hasHead || !hasStream || math.Abs(a.now-head.T) > partFresh || math.Abs(a.now-stream.T) > partFresh ||
		head.Q.Tilt() > geo.Rad(35) {
		p.reset()
		return
	}
	// Use the same four seconds as the body observations. A brief lift must
	// not set the scale, and a seated wearer can stay low for the whole window.
	floor := *a.state.Floor
	height := a.match.Headset.MedianY(head.T-partSamples*stride) - floor
	if !(height >= 1.2 && head.P[1]-floor >= .9*height) {
		p.reset()
		return
	}
	full := p.observe(a.now, head, floor, height, a.place, a.frame.Devices)
	changed := p.nameFeet(height)
	seen, moves := p.pair.seen, p.pair.moves
	if full {
		changed = p.decide() || changed
	}
	if !full && !changed {
		return
	}
	visible := p.automatic()
	if changed {
		next, chosen := p.known, p.chosen
		a.log("tracker auto parts waist=%t leftFoot=%t rightFoot=%t", owner(visible, PartWaist) != "",
			owner(visible, PartLeftFoot) != "", owner(visible, PartRightFoot) != "")
		a.saves.pending = append(a.saves.pending, func() { a.Store.KeepParts(next, chosen) })
	}
	if !full {
		return
	}
	a.reportUnnamed(visible, seen, moves)
	p.samples, p.paired = 0, 0
	for _, t := range p.tracks {
		t.partWindow = partWindow{}
	}
}

func (p *trackerParts) reset() {
	p.samples, p.paired = 0, 0
	clear(p.tracks)
	p.pair = footPair{}
}

func recentDevice(d vr.Device, now, headTime float64) bool {
	return d.Valid && d.T > 0 && math.Abs(now-d.T) <= partFresh && math.Abs(headTime-d.T) <= partFresh
}

// heading gives the axis of the body from the way that it goes. The eyes must look the same way: somebody
// can also step to the side, go backwards or turn the head. Swinging arms are worse for this: they turn
// their line with each stride, together with the feet, and that does not cancel.
type heading struct {
	at [10]match.Pose // one second, a whole stride
	n  int
}

func (h *heading) right(head match.Pose, height float64) geo.V3 {
	old := h.at[h.n%len(h.at)]
	h.at[h.n%len(h.at)] = head
	h.n++
	if h.n <= len(h.at) || head.T-old.T > 1.3 {
		return geo.V3{}
	}
	way, eyes := head.P.Sub(old.P), head.Q.Rot(geo.V3{0, 0, -1})
	way[1], eyes[1] = 0, 0
	if way.Len() < .15*height || eyes.Len() < .5 || way.Dot(eyes) < .85*way.Len()*eyes.Len() {
		return geo.V3{}
	}
	return geo.V3{-way[2], 0, way[0]}.Mul(1 / way.Len())
}

// A player seldom keeps both hands beside the body for four seconds. The tracker on the
// waist turns with the hips, so a few steps, or moments with a clear pair of hands, teach how it sits.
type belt struct {
	id    string
	right geo.V3 // to the right of the body in the axes of the tracker, not normalised
	n     float64
}

const (
	beltSamples = 10 // one second
	beltMemory  = 40 // a belt that was turned round is learned anew in some seconds
)

// The tracker that is known to be on the waist, by estimate, role or choice of the user.
func (p *trackerParts) worn(now, headTime float64, devices []vr.Device) *vr.Device {
	key := owner(p.chosen, PartWaist)
	if key == "" {
		key = owner(p.automatic(), PartWaist)
	}
	if key == "" {
		return nil
	}
	for i, d := range devices {
		if d.Kind == vr.Tracker && hashed(d.Serial) == key && recentDevice(d, now, headTime) {
			return &devices[i]
		}
	}
	return nil
}

func (b *belt) learn(waist vr.Device, place geo.Move, right geo.V3) {
	if b.id != waist.Serial {
		*b = belt{id: waist.Serial}
	}
	b.n = min(b.n+1, beltMemory)
	local := place.Of(waist.Pose).Q.Inv().Rot(right)
	b.right = b.right.Add(local.Sub(b.right).Mul(1 / b.n))
}

// Swinging hands cancel out. A tracker that slipped does not agree with itself, and tells nothing.
func (b *belt) side(waist vr.Device, place geo.Move) geo.V3 {
	if b.id != waist.Serial || b.n < beltSamples || b.right.Len() < .85 {
		return geo.V3{}
	}
	right := place.Of(waist.Pose).Q.Rot(b.right)
	right[1] = 0
	if right.Len() < .7 {
		return geo.V3{}
	}
	return right.Mul(1 / right.Len())
}

// The hands give the body axis only when they are apart, in reach,
// and on the same sides as the eyes. Never use a turned head alone.
func bodyRight(now float64, head match.Pose, height float64, place geo.Move, devices []vr.Device) geo.V3 {
	var hands [2]geo.V3
	var have [2]bool
	for _, d := range devices {
		if d.Kind != vr.Controller || d.Role < 1 || d.Role > 2 || !recentDevice(d, now, head.T) {
			continue
		}
		i := d.Role - 1
		v := place.At(d.Pose.P).Sub(head.P).Mul(1 / height)
		// The grips of hanging arms are .54 to .57 of the eye height below the eyes.
		if have[i] || v.Len() > .60 {
			return geo.V3{}
		}
		v[1] = 0
		hands[i], have[i] = v, true
	}
	right := hands[1].Sub(hands[0])
	span := right.Len()
	if !have[0] || !have[1] || span < .19 || span > .56 {
		return geo.V3{}
	}
	right = right.Mul(1 / span)
	if right.Dot(head.Q.Rot(geo.V3{1, 0, 0})) < .55 || hands[0].Dot(right) > -.05 || hands[1].Dot(right) < .05 {
		return geo.V3{}
	}
	return right
}

func (p *trackerParts) observe(now float64, head match.Pose, floor, height float64, place geo.Move, devices []vr.Device) bool {
	if now-p.last > .25 {
		p.reset()
	}
	p.last = now
	// The way of the body is better than the hands, and the belt better than both.
	right := p.heading.right(head, height)
	if right == (geo.V3{}) {
		right = bodyRight(now, head, height, place, devices)
	}
	if worn := p.worn(now, head.T, devices); worn != nil {
		if right != (geo.V3{}) {
			p.belt.learn(*worn, place, right)
		}
		if side := p.belt.side(*worn, place); side != (geo.V3{}) {
			right = side
		}
	}
	waistRadius := .14
	if right != (geo.V3{}) {
		p.paired++
		waistRadius = .19
	}
	var counts [len(partNames)]int
	var choices [len(partNames)]*partTrack
	var low []string // the devices near the floor
	var feet [2]geo.V3
	for _, d := range devices {
		if d.Kind != vr.Tracker || d.Serial == "" || !recentDevice(d, now, head.T) {
			continue
		}
		if p.tracks == nil {
			p.tracks = map[string]*partTrack{}
		}
		t := p.tracks[d.Serial]
		if t == nil {
			t = &partTrack{}
			p.tracks[d.Serial] = t
		}
		pos := place.At(d.Pose.P)
		t.pos, t.sampled = pos, now
		t.add(head.P, pos, height)
		offset := pos.Sub(head.P).Mul(1 / height)
		y, side := (pos[1]-floor)/height, offset.Dot(right)
		part := noPart
		switch {
		case y >= .45 && y <= .68 && math.Abs(side) <= .11 && flat(offset) <= waistRadius*waistRadius:
			part = waist
		case y >= 0 && y <= .20 && flat(offset) <= .32*.32:
			t.nearFloor++
			if low = append(low, d.Serial); len(low) <= len(feet) {
				feet[len(low)-1] = pos
			}
			if side <= -.045 {
				part = leftFoot
			} else if side >= .045 {
				part = rightFoot
			}
		}
		counts[part]++
		choices[part] = t
	}
	// Two trackers in the same band cannot vote for each other.
	for part := waist; part <= rightFoot; part++ {
		if counts[part] == 1 {
			choices[part].votes[part]++
		} else {
			choices[part] = nil
		}
	}
	if len(low) == 2 && right != (geo.V3{}) {
		p.stance.add([2]string{low[0], low[1]}, feet, head.P, right, now, height)
	}
	p.pair.add(choices[leftFoot], choices[rightFoot], right != (geo.V3{}), now, floor, height)
	p.samples++
	return p.samples == partSamples
}

func (w *partWindow) add(head, pos geo.V3, height float64) {
	w.seen++
	if w.seen == 1 {
		w.start, w.head, w.still = pos, head, true
		return
	}
	travel, device := head.Sub(w.head).Mul(1/height), pos.Sub(w.start).Mul(1/height)
	w.still = w.still && device.Len() < .015
	w.away = w.away || flat(travel) > .20*.20
	// A nearby desk can be at waist height. It cannot follow the wearer.
	delta := flat(travel.Sub(device))
	if flat(travel) > .09*.09 && flat(device) > .055*.055 && delta < .5*flat(travel) {
		w.followed++
	}
	// Crossing the legs can reverse the sides with one lift. Look for
	// repeated lifts off the floor and a swing relative to the head.
	w.swung = w.swung || delta > .075*.075
	y := device[1]
	if !w.raised {
		w.low = min(w.low, y)
		if y-w.low > .03 {
			w.raised, w.high = true, y
		}
	} else {
		w.high = max(w.high, y)
		if w.high-y > .025 {
			w.raised, w.low = false, y
			w.steps++
		}
	}
}

func (w *partWindow) stepped() bool {
	return w.nearFloor >= partQuorum && w.followed >= 3 && w.swung && w.steps >= 2
}

func (w *partWindow) result(standing bool) (string, bool) {
	if w.seen < partQuorum || !standing {
		return "", false
	}
	if w.still && w.away {
		return "", true // repeated walks away from a device retire its old label
	}
	if w.followed >= 3 && w.votes[waist] >= partQuorum {
		return partNames[waist], true
	}
	if w.stepped() {
		for i := leftFoot; i <= rightFoot; i++ {
			if w.votes[i] >= partQuorum {
				return partNames[i], true
			}
		}
	}
	return "", false
}

// Change an existing assignment only after three independent windows.
// Decide against the old set so that swapping two devices is order independent.
func (p *trackerParts) decide() bool {
	// With no pair of hands a step can still establish a standing
	// reference for the waist, but cannot tell left from right.
	standing := p.paired >= partQuorum
	for _, t := range p.tracks {
		standing = standing || t.stepped()
	}
	pair := p.pair.finish()
	current := p.automatic()
	var next map[string]string
	for id, t := range p.tracks {
		if t.seen == 0 {
			delete(p.tracks, id)
			continue
		}
		part, ok := t.result(standing)
		if !ok || part != t.candidate {
			t.candidate, t.wins = part, 0
		}
		if ok {
			t.wins++
		} else if t == pair[0] {
			part = PartLeftFoot
		} else if t == pair[1] {
			part = PartRightFoot
		} else {
			continue
		}
		key := hashed(id)
		role, hasRole := p.roles[key]
		if hasRole && role.part == "" {
			continue
		}
		if p.chosen[key] != "" || owner(p.chosen, part) != "" || current[key] == part {
			continue
		}
		other := owner(current, part)
		// A live role can hide a previous estimate. Protect both.
		change := current[key] != "" || other != "" || hasRole && !role.corrected
		if t.wins < 3 && (change || p.known[key] != "" || owner(p.known, part) != "") {
			continue
		}
		if next == nil {
			next = maps.Clone(p.known)
		}
		for _, id := range []string{key, other} {
			if role, ok := p.roles[id]; ok {
				role.corrected = true
				p.roles[id] = role
			}
		}
		delete(next, key)
		if part != "" {
			maps.DeleteFunc(next, func(_ string, v string) bool { return v == part })
			next[key] = part
		}
	}
	if next == nil {
		return false
	}
	p.known = next
	return true
}

// Use the same one-based numbers as the device list, including lost trackers.
func (a *Aligner) reportUnnamed(visible map[string]string, seen, moves int) {
	p := &a.parts
	number := 0
	for _, d := range a.frame.Devices {
		if d.Kind != vr.Tracker || d.T == 0 {
			continue
		}
		number++
		key := hashed(d.Serial)
		if visible[key] != "" || p.chosen[key] != "" {
			continue
		}
		if p.reportAt == nil {
			p.reportAt = map[int]float64{}
		}
		if _, ok := p.reportAt[number]; !ok {
			p.reportAt[number] = a.now + 8 // allow two more windows
		}
		if a.now < p.reportAt[number] {
			continue
		}
		p.reportAt[number] = a.now + 30
		t := p.tracks[d.Serial]
		role, hasRole := p.roles[key]
		reason := "part already taken"
		switch {
		case hasRole && role.part == "":
			reason = "duplicate or unsupported SteamVR role"
		case t == nil || t.seen < partQuorum:
			reason = "too few fresh poses"
		case t.votes[waist] >= partQuorum && t.followed < 3:
			reason = "waist did not follow head"
		case t.nearFloor < partQuorum && t.votes[waist] < partQuorum:
			reason = "outside waist and foot bands"
		case p.paired < partQuorum:
			reason = "no reliable hand pair"
		case t.nearFloor >= partQuorum && max(t.votes[leftFoot], t.votes[rightFoot]) < partQuorum:
			reason = "unclear foot side"
		case t.nearFloor >= partQuorum && !t.stepped():
			reason = fmt.Sprintf("insufficient steps (lifts=%d/2 swing=%t follow=%d/3 pair=%d/%d alternating=%d/4)",
				t.steps, t.swung, t.followed, seen, partQuorum, moves)
		}
		a.log("tracker %d unnamed: %s", number, reason)
	}
}
