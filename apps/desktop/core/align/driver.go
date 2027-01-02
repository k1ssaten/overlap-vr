package align

import (
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// A target is an absolute transform. Only a refinement in the same frame may glide.
type target struct {
	goal               geo.Move
	body               geo.V3
	snap, early, rough bool
	room               string
	revision           uint64
	sd                 float64
}

// A rollback needs the previous driver command and the matching revision.
// Other corrections must wait while the headset cannot stand by its answer.
func (a *Aligner) target(snap bool) (target, bool) {
	rollback := a.pending && a.sure && a.mover.on && a.state.Revision == a.revision
	lost := a.lost()
	known := a.sure || a.linked && a.match.Jumps > 0 && a.match.Result().State == match.NeedMove && a.near > 0 && a.near < coarseNear
	head, ok := a.match.SteamVR.Last()
	if known && a.placed && a.miss < movedLimit && !a.unsure() && (!lost || rollback || a.better()) && !a.worse() {
		body := a.world.P
		if ok {
			body = head.P.Add(geo.V3{0, -0.6, 0})
		}
		to := target{
			goal: a.world.Of(a.place), body: body, snap: snap || rollback, room: a.room,
			revision: a.revision, sd: a.lookError(), rough: a.placementError() >= lostSD,
		}
		if rollback && a.answer.Rollback {
			to.sd, to.rough = a.answer.SD, false // the last agreed places, not the doubt about them
		}
		return to, true
	}
	if !lost && a.sure && !a.doubt && a.picker.at == 0 && len(a.layout.Stations) == 1 {
		live := a.outsideMeasurement() && a.headNow() && a.headsetNow() && a.match.Result().State == match.Good
		if one, ok := a.firstStation(a.layout.Stations[0]); ok && (a.mover.early || !a.mover.on && live) {
			return target{goal: a.world.Of(one), body: head.P, early: true}, true
		}
	}
	return target{}, false
}

// worse: a limited survey would replace places of this same world that an exact one has given.
func (a *Aligner) worse() bool {
	m := a.mover
	return a.needsMeasurement() && !a.answer.Rollback && m.on && !m.early && !m.rough && m.room != "" && m.room == a.room && m.sd > 0 && m.sd < lostSD
}

// better: the headset has another world since the last command, and a rough answer for it. The devices stand where the
// old world was, often more than a metre away. In the same world only a smaller error may replace a rough one.
func (a *Aligner) better() bool {
	sd := a.lookError()
	if a.answer == nil || a.answer.Rollback || a.state.Revision > a.revision || a.room == "" || sd >= roughSD {
		return false
	}
	m := a.mover
	return !m.on || m.room != "" && m.room != a.room || m.roughly() && sd <= m.sd
}

func (a *Aligner) move(snap bool) {
	before, pending := a.mover, a.pending
	// An unanswered rollback survives a frame without a usable fit.
	a.pending = a.pending && a.answer.Rollback
	if a.runtime == nil {
		return
	}
	if a.rival.Aligns != "" || a.rival.Moves != "" {
		if a.sendMove(geo.Still, false) {
			a.mover = mover{}
		}
		return
	}
	if a.silent.rate.paused() {
		// Keep the driver heartbeat without advancing a correction.
		if a.mover.on {
			a.sendMove(a.mover.now, true)
		}
		return
	}
	if to, ok := a.target(snap); ok {
		a.mover.apply(to)
		a.pending = false
	} else if a.lost() {
		a.mover.going = false
		if a.mover.room == a.room && !a.mover.rough && !a.needsMeasurement() {
			// The exact places are in doubt themselves, so a limited survey may replace them.
			a.mover.sd = max(a.mover.sd, a.lookError())
		}
	}
	// Without a placement the driver keeps its last complete command.
	if m, on := a.mover.step(a.now); on {
		if a.sendMove(m, on) {
			a.noteMove(before)
		} else if a.waiting {
			a.mover, a.pending = before, pending
		}
	}
}

func (a *Aligner) sendMove(m geo.Move, on bool) bool {
	if err := a.runtime.Move(m, on); err != nil {
		if err == vr.ErrStalled {
			a.frame.Stalled, a.waiting = true, true
		} else {
			a.closeRuntime(err)
		}
		return false
	}
	return true
}
