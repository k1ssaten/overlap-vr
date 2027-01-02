package align

import (
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

// Keep the total estimate for the user. A new look can only reduce the placement error.
type quality struct {
	look, hand, expected          float64
	needsLook, remeasure, settled bool
	stationWait                   bool
}

func (a *Aligner) quality() quality {
	sd := a.lookError()
	left := a.mover.remaining()
	q := quality{look: sd, hand: a.placementError(), remeasure: a.needsMeasurement()}
	if a.sure && sd > 0 {
		sigma := a.stationSigma(a.layout)
		// No headset observation can improve the PC's station list.
		list := sigma*sigma + a.miss*a.miss/4
		q.stationWait = list >= lostSD*lostSD
		pc := a.near*a.near + list
		q.expected = math.Sqrt(sd*sd+pc) + left
		// Without a split estimate the original station fit also bounds the hand.
		if a.answer.PlacementSD == nil {
			q.hand = sd
		}
		q.hand = math.Sqrt(q.hand*q.hand + pc)
	}
	// A temporary prompt such as NoHead cannot settle a borderline estimate.
	borderline := a.lostAt != 0 && q.hand >= foundSD && a.now-a.lostAt < foundTime
	q.needsLook = a.lost() || q.hand >= lostSD || borderline
	if a.say == StationWait && borderline && q.hand < lostSD {
		q.stationWait = true
	}
	// A short pause with the same origin must not make the status blink.
	checking := a.recovery.since != 0 && !(a.say == Aligned && a.sure && a.recovery.next == nil)
	pending := a.survey.pending()
	if pending {
		if (a.say != Aligned && !a.survey.aligned) || !a.sure || !a.placed || !a.mover.on {
			return q
		}
		// A glide can finish or a large correction can snap in one frame.
		// The change since the last confirmed list must fit the same limits.
		left = max(left, a.survey.shift(a.layout.Stations, &a.mover, a.misplaced()))
	}
	q.settled = !checking && closeEnough(a.say, a.mover.going || pending, left, a.near, q.hand)
	return q
}

func closeEnough(previous Say, going bool, left, near, measurement float64) bool {
	if !going {
		return true
	}
	if previous == Aligned || previous == Holding {
		// While nobody looks at the stations their places become less certain. With that in the first sum each small
		// move would take the status away and give it back.
		return left+near < coarseNear && left+measurement < lostSD
	}
	// Leave a solve interval of headroom when entering. The next fit
	// can shift the target a little while the correction is in flight.
	return left+max(near, measurement) < coarseNear-(slowP+slowR)*solveEvery
}

func (h *headsetInput) stationSigma(l room.Layout) float64 {
	sigma, excluded := 0.0, h.misplaced()
	for _, s := range l.Stations {
		if excluded != "" && s.ID == excluded {
			continue
		}
		sigma = max(sigma, s.Sigma)
	}
	return sigma
}

// accuracyShown is the one switch for the two errors on the page, in the panel and on the headset, which shows
// only what the PC returns. In the exam of 2026-12-28 a third of the errors were inside the told radius, also with
// perfect lenses. Turn it on when, in each class of headset, the radius covers at least 80 percent of the errors and its
// median is at most twice the 80th percentile of the real error. A radius that is always large says nothing either.
var accuracyShown = false

// shownAccuracy is what the user may see. The log keeps the numbers of accuracy, see numbers.go.
func (a *Aligner) shownAccuracy(s Say) (station, hand float64) {
	if !accuracyShown {
		return 0, 0
	}
	return a.accuracy(s)
}

// accuracy is for display only. A zero value is absent on the wire.
func (a *Aligner) accuracy(s Say) (station, hand float64) {
	if s != Aligned && s != Glance || a.answer == nil || a.answer.Rollback || a.state.Revision != a.answer.Revision {
		return 0, 0
	}
	const tracking = .005
	const p80 = 1.25 // RMS to a typical radius, as on the headset
	sigma := a.stationSigma(a.layout)
	if sigma <= 0 {
		// SteamVR gives no spread. Allow 1 cm RMS on each of the three axes.
		sigma = .010 * math.Sqrt(3)
	}
	if a.state.StationError > 0 {
		station = math.Hypot(a.state.StationError, p80*sigma)
	}
	if a.state.HandError > 0 && a.sure {
		// The list affects the room fit and the pose from a single visible station.
		variance := 2*sigma*sigma + tracking*tracking + a.near*a.near + a.miss*a.miss/4
		hand = math.Hypot(a.state.HandError, p80*math.Sqrt(variance))
		if a.mover.going {
			p, r := a.mover.left()
			hand = math.Hypot(hand, math.Hypot(p, .6*r))
		}
	}
	return station, hand
}
