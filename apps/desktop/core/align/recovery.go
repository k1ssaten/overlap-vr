package align

import (
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
)

type recovery struct {
	local, next *geo.Move // world -> local at the last fit and in the newest batch
	since       float64   // first pose in next, or first unresolved pause
	gap         float64   // first SteamVR pose after the latest pause
	interrupted float64   // SteamVR jumped or went away during a gap
}

func (t *tracking) frameOf(m link.Heads) bool {
	r := &t.recovery
	// Keep the reference fixed so small changes can add up. The same
	// noise must not restart a pending comparison on every packet.
	closeTo := func(frame *geo.Move) bool {
		h := m.Poses[0].P
		return frame.At(h).Dist(m.Local.At(h))+.6*frame.Q.Angle(m.Local.Q) < .004
	}
	if r.next != nil {
		if m.Local != nil && closeTo(r.next) {
			return false
		}
		// More than one change in a burst. Compare the newest with the
		// last fit, never with the intermediate one.
		t.match.Headset.Before(r.since)
		r.next, r.since = nil, 0
	}
	if r.local != nil && m.Local != nil && *r.local != *m.Local && t.match.Result().State == match.Good {
		if r.interrupted == 0 && closeTo(r.local) {
			return false
		}
		r.next, r.since = m.Local, m.Poses[0].T
		t.sure = false
		return true
	}
	if r.interrupted != 0 && m.Poses[len(m.Poses)-1].T >= r.interrupted {
		t.match.Forget()
		r.interrupted = 0
	}
	r.local = m.Local
	return false
}

// recover runs after polling SteamVR and before either fitting or moving.
// A stored success changes how much evidence to ask for, never the answer.
func (t *tracking) recover(now float64, ready bool, need int, log func(string, ...any)) (snap, record bool) {
	r := &t.recovery
	if !ready {
		// A short pause can keep the status only while both heads are fresh.
		t.sure = false
		if now-r.since > fresh {
			t.forget()
		}
		return false, false
	}
	old := t.match.Result()
	if r.next == nil {
		// Use only predictions made after the stream came back. The fit
		// includes the streamer's lead, so the matching batch may arrive later.
		// Later gaps invalidate the votes, but never extend the deadline.
		since := r.gap
		expired := now-r.since >= .24
		if expired && t.silent.sparse() {
			// A single match during this wait can preserve the history for
			// the next fit. A sparse stream still cannot confirm it.
			since, need = r.since, 1
		}
		_, world, _ := t.match.CheckFrame(since+old.Offset.Lead, nil)
		if world < need {
			if !expired {
				return false, false
			}
			t.match.Restart(r.gap - .001)
			t.sure, t.near, t.heldNear = false, 0, 0
		}
		r.since, r.gap = 0, 0
		return false, false
	}
	by := r.local.Inv().Of(*r.next)
	next := old.World.Of(by)
	local, world, at := t.match.CheckFrame(r.since, &next)
	h, _ := t.match.Headset.Last()
	v, _ := t.match.SteamVR.Last()
	// A streamer can be behind the headset. Do not count queued network
	// packets as elapsed time on the slower of the two tracks.
	until := math.Min(h.T, v.T+old.Offset.Lead)
	ok := local >= need && until-at < .06
	if !ok && until-r.since < .24 {
		return false, false
	}
	record = at != 0
	if at == 0 {
		log("no paired head poses to compare after the local frame changed")
	} else {
		log("local frame: %.1f mm %.2f deg, SteamVR head follows local %t, paired for %.0f ms",
			1e3*by.At(h.P).Dist(h.P), deg(by.Q.Angle(geo.One)), ok, (until-r.since)*1e3)
	}
	// A queued silent leap for the same event must not fire after this.
	t.silent = silent{}
	since := r.since
	*r = recovery{local: r.next}
	if !ok && (world < 2 || until-at > .06) {
		t.match.Restart(since - .001)
		t.near, t.heldNear = 0, 0
		t.solveAt = math.Inf(-1)
		return false, record
	}
	t.match.Skip(since, at)
	if ok {
		t.match.Reframe(since, by)
	}
	// Always start from the fit, never from the move that silent may have
	// already corrected. This is an absolute target, even after two leaps.
	t.world, t.near = t.match.Result().World, old.Near
	t.sure, t.doubt = true, false
	return ok, record
}
