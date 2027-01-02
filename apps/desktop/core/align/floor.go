package align

import (
	"crypto/sha256"
	"fmt"
	"math"
	"slices"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

const (
	floorLimit = .08 // m, all mounts must exceed this when the headset has no floor
	floorClear = .05 // m, leave room for noise when the floors nearly agree
)

type floorNote struct {
	changeCM  int
	byHeadset bool
}

type floorCheck struct {
	floorNote
	next      float64
	lastWrite room.Heights
}

// hashed stands for a device in the files of this app, which do not have its serial number.
func hashed(id string) string { return fmt.Sprintf("%x", sha256.Sum256([]byte(id))) }

// Compare the planes under the head. The picture can use an estimated floor, this check cannot.
func (a *Aligner) floorGap() (float64, bool) {
	h, ok := a.match.SteamVR.Last()
	if !ok || !a.sure || a.state.Floor == nil || !(math.Abs(*a.state.Floor) < 10000) {
		return 0, false
	}
	y := a.world.Inv().At(geo.V3{h.P[0], 0, h.P[2]})[1]
	return y - *a.state.Floor, true
}

func (a *Aligner) floorWarning(cm int, byHeadset bool) {
	f := &a.floor
	// Keep one warning through a dropped frame or a rounding change.
	if f.changeCM != 0 && (cm > 0) == (f.changeCM > 0) && f.byHeadset == byHeadset {
		if math.Abs(float64(cm-f.changeCM)) >= 100*movedLimit {
			f.changeCM = cm
		}
		return
	}
	f.floorNote = floorNote{cm, byHeadset}
	direction := "higher"
	if cm < 0 {
		direction = "lower"
	}
	if byHeadset {
		a.log("SteamVR floor change relative to the headset: %+d cm (SteamVR floor %s than the headset floor)", cm, direction)
	} else {
		a.log("SteamVR floor change since last alignment: %+d cm (SteamVR floor %s than at the last alignment)", cm, direction)
	}
}

// A stream can resume with a different floor in the same room and driver session.
// Only the comparison with a saved layout needs precise station positions.
func (a *Aligner) checkFloor() {
	if a.say != Aligned || a.headset.ID == "" || a.near >= learnedNear || a.recovery.since != 0 {
		return
	}
	gap, measured := a.floorGap()
	if measured && (math.Abs(gap) <= floorClear || !a.floor.byHeadset && math.Abs(gap) <= floorLimit) {
		a.floor.floorNote = floorNote{}
	}
	if a.now-a.stateAt < 3 || a.now < a.floor.next {
		return
	}
	a.floor.next = a.now + 1
	prev := a.Store.Heights(a.headset.ID)
	if measured && math.Abs(gap) > floorClear {
		if math.Abs(gap) > floorLimit {
			a.floorWarning(int(math.Round(100*gap)), true)
			// The headset can report its floor after the first station check.
			if prev.PendingCM != 0 {
				prev.PendingCM, prev.PendingSession = 0, 0
				a.saveHeights(prev)
			}
		}
		return
	}
	if a.mover.going || a.lookError() >= movedLimit || a.survey.pending() {
		return
	}
	current, ok := a.stationHeights()
	if !ok {
		return
	}
	if !measured {
		if change := floorChange(prev, current); change != 0 && !a.confirmFloor(prev, change) {
			a.floorWarning(change, false)
			return
		}
		a.floor.floorNote = floorNote{}
	}
	if prev.PendingCM != 0 || !sameHeights(prev, current) {
		a.saveHeights(current)
	}
}

// A reconnect or a restart of this app can still see the same wrong floor.
func (a *Aligner) confirmFloor(prev room.Heights, change int) bool {
	session := a.frame.Session
	if session == 0 {
		return false
	}
	if prev.PendingSession != 0 && math.Abs(float64(change-prev.PendingCM)) <= 100*floorClear {
		return session != prev.PendingSession
	}
	prev.PendingCM, prev.PendingSession = change, session
	a.saveHeights(prev)
	return false
}

func (a *Aligner) saveHeights(next room.Heights) {
	// A failed write is reported by the store. Do not try it again every second.
	last := a.floor.lastWrite
	if last.PendingSession == next.PendingSession && last.PendingCM == next.PendingCM && sameHeights(last, next) {
		return
	}
	a.floor.lastWrite = next
	id := a.headset.ID
	a.saves.pending = append(a.saves.pending, func() { a.Store.ReplaceHeights(id, next) })
}

func (a *Aligner) stationHeights() (room.Heights, bool) {
	stations := a.layout.Stations
	w := a.picker.ways[a.picker.at]
	if len(stations) < 2 || len(stations) != len(w.list) || w.pairs != len(stations) {
		return room.Heights{}, false
	}
	current := room.Heights{ByStation: make(map[string]float64, len(stations))}
	for i, s := range stations {
		if s.Sigma >= movedLimit {
			return room.Heights{}, false
		}
		// The serial identifies the same mount across sessions. Keep only its digest.
		key := hashed(s.ID)
		current.ByStation[key] = a.mover.now.At(s.Pose.P)[1]
		// Layout is sorted by station ID, independent of the order of discovery.
		for _, other := range stations[:i] {
			current.Distances = append(current.Distances, s.Pose.P.Dist(other.Pose.P))
		}
	}
	return current, true
}

func sameHeights(prev, current room.Heights) bool {
	if !sameSpacing(prev, current) {
		return false
	}
	for key, y := range current.ByStation {
		if before, ok := prev.ByStation[key]; !ok || math.Abs(before-y) >= movedLimit {
			return false
		}
	}
	return true
}

func sameSpacing(prev, current room.Heights) bool {
	return len(prev.ByStation) == len(current.ByStation) &&
		slices.EqualFunc(prev.Distances, current.Distances, func(a, b float64) bool {
			return math.Abs(a-b) < movedLimit
		})
}

func floorChange(prev, current room.Heights) int {
	if len(current.ByStation) < 2 || !sameSpacing(prev, current) {
		return 0
	}
	low, high, sum := math.Inf(1), math.Inf(-1), 0.
	for key, y := range current.ByStation {
		before, ok := prev.ByStation[key]
		if !ok {
			return 0
		}
		// A stationary mount is lower in SteamVR when the floor rises.
		d := before - y
		if math.Abs(d) <= floorLimit {
			return 0
		}
		low, high, sum = min(low, d), max(high, d), sum+d
	}
	if high-low > movedLimit {
		return 0
	}
	return int(math.Round(100 * sum / float64(len(current.ByStation))))
}
