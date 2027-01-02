package align

import (
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
)

type tracking struct {
	match    *match.Matcher
	recovery recovery
	solveAt  float64
	world    geo.Move // headset -> SteamVR
	near     float64
	sure     bool // world is known
	learnAt  float64
	silent   silent
	doubt    bool    // the headset may have slept while its app was silent
	heldNear float64 // the last expected error, m
}

func (t *tracking) forget() {
	t.match.Forget()
	t.recovery = recovery{}
	t.sure, t.near, t.heldNear = false, 0, 0
}

func (t *tracking) due(now float64) bool {
	if t.recovery.since == 0 && t.recovery.interrupted == 0 && now-t.solveAt >= solveEvery {
		t.solveAt = now
		return true
	}
	return false
}

func (t *tracking) fitHeads() (match.Result, bool) {
	before := t.match.Jumps
	r := t.match.Step()
	jumped := t.match.Jumps != before
	if jumped {
		t.sure, t.near = false, 0
	}
	switch {
	case r.State == match.Good:
		t.doubt = false
		t.world, t.near, t.sure = r.World, r.Near, true
	case r.State == match.NeedMove && r.Near < coarseNear && t.match.Jumps > 0 && !t.sure:
		// The old move is wrong for certain, and this one is nearly right. A better one follows.
		t.world, t.near = r.World, r.Near
	case r.State == match.Rough:
		t.sure, t.near = false, 0
	}
	return r, jumped
}

func freshPose(track *match.Track, now float64) bool {
	h, ok := track.Last()
	return ok && math.Abs(now-h.T) < fresh
}

// follow keeps the way to SteamVR's world while the headset app is silent.
func (t *tracking) follow(p match.Pose, now float64, linked bool, log func(string, ...any)) (shift *geo.Move, stop bool) {
	last := t.silent.c.T
	m, moved, lost := t.silent.add(p)
	// A short gap can hide a recenter at a plausible walking speed.
	if !lost && last != 0 && t.silent.c.T-last > match.PairGap && t.sure &&
		linked && freshPose(t.match.Headset, now) && t.match.Result().State == match.Good {
		if t.recovery.since == 0 {
			t.recovery.since = p.T
		}
		t.recovery.gap = p.T
	}
	if !lost && !moved || t.doubt || t.recovery.next != nil {
		return
	}
	// TCP may remain open for seconds after the last headset pose.
	if h, ok := t.match.Headset.Last(); ok && linked && p.T-h.T < fresh && (lost || h.T >= t.silent.at) {
		// Both heads cover the change. A fit dominated by pre-jump poses
		// can still look good for seconds after the new origin is clear.
		if !t.sure && moved {
			// A recenter during startup splits the tracks before the first fit.
			t.match.SteamVR.After(t.silent.at - .001)
		} else if t.sure {
			t.sure, t.near, t.heldNear = false, 0, 0
			stop = true
			t.match.Forget()
			t.match.Headset.Add(h)
			log("SteamVR tracking changed; matching fresh poses")
		}
		return
	}
	// SteamVR can step seconds before the first valid pair comes back.
	// Keep the pre-loss fit separate from the provisional silent correction.
	if linked && t.recovery.local != nil && t.match.Result().State == match.Good {
		t.recovery.interrupted = p.T
	} else if lost || t.sure {
		t.match.Forget()
	}
	switch {
	case lost:
		if t.silent.tilt > 0 {
			log("SteamVR's vertical changed while the headset app was silent")
		} else {
			log("SteamVR's head was away while the headset app was silent")
		}
		t.doubt, t.sure, t.heldNear = true, false, 0
		stop = true
	case moved && t.sure:
		log("SteamVR's world has moved while the headset app was silent: %s mm, yaw %.2f deg", mm(m.P), deg(m.Q.YawOf()))
		t.world = m.Of(t.world)
	case moved && !linked:
		// After an app restart only the driver's transform is known.
		shift = new(m)
	}
	return
}

// learned starts the match with the offset of earlier sessions.
func (t *tracking) learned(offset *match.Offset) {
	t.recovery = recovery{}
	old := t.match
	t.match = match.New(offset)
	t.match.SteamVR, t.match.Headset = old.SteamVR, old.Headset
	t.sure, t.near = false, 0
}
