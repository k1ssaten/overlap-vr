package align

import (
	"math"
	"slices"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

const surveyTime = 20 // s of still raw poses when OpenHouse cannot finish levelling

type survey struct {
	start, last  float64 // first and latest unsettled reports
	bases        []room.Station
	before       []room.Station // fixed for the entire survey, even when the still interval restarts
	still, waist float64
	checked      bool
	aligned      bool // confirmed on the last live frame
}

func (s *survey) pending() bool { return len(s.bases) != 0 && !s.checked }

// Any one station can supply a controller pose. Compare the same body point
// in each station's old and new coordinates. As in mover.remaining, include
// the turn at one metre from the body, where a hand or foot can be.
func (s *survey) shift(list []room.Station, m *mover, excluded string) float64 {
	if len(s.before) < 2 || len(s.before) != len(list) {
		return math.Inf(1)
	}
	body := m.goal.Inv().At(m.body)
	worst := 0.
	for i, old := range s.before {
		if old.ID != list[i].ID {
			return math.Inf(1)
		}
		if old.ID == excluded {
			continue
		}
		a, b := old.Pose, list[i].Pose
		p := a.Inv().At(body).Dist(b.Inv().At(body))
		worst = max(worst, p+a.Q.Angle(b.Q))
	}
	return worst
}

// OpenHouse can throw a controller metres away before the list changes.
// Do not extend a previous sync across such a jump between adjacent poses.
func deviceJumped(previous, current []vr.Device) bool {
	for _, d := range current {
		if !d.Valid || d.Kind != vr.Controller && d.Kind != vr.Tracker {
			continue
		}
		for _, p := range previous {
			if !p.Valid || d.Kind != p.Kind || d.Index != p.Index || d.Serial != p.Serial {
				continue
			}
			if dt := d.T - p.T; dt >= 0 && dt <= match.PairGap && d.Pose.P.Dist(p.Pose.P) > 1 {
				return true
			}
		}
	}
	return false
}

func (s *survey) observe(now float64, ready bool, raw []room.Station, excluded string) {
	if ready {
		// A single heartbeat (or missing read) is not a stable transition.
		if now-s.last >= solveEvery {
			*s = survey{}
		}
		return
	}
	if now-s.last > fresh || !slices.EqualFunc(s.bases, raw, func(a, b room.Station) bool { return a.ID == b.ID }) {
		*s = survey{start: now, bases: raw, still: now}
	}
	s.last = now
	// Compare with a fixed raw reference, including a drift of all stations together.
	for i, b := range s.bases {
		if b.ID == excluded {
			continue
		}
		p := raw[i].Pose
		if b.Pose.P.Dist(p.P) > .005 || b.Pose.Q.Angle(p.Q) > geo.Rad(.15) {
			s.bases, s.still, s.waist, s.checked = raw, now, 0, false
			break
		}
	}
}

// Three observed stations that fit after a fourth was excluded give us an
// independent check of the raw layout. Never shorten the device height check.
func (a *Aligner) surveyedSubset() bool {
	id := a.misplaced()
	if id == "" || !a.placed || a.miss >= movedLimit || a.unsure() || a.lost() || a.needsMeasurement() {
		return false
	}
	excluded, seen := false, 0
	for _, base := range a.layout.Stations {
		if base.ID == id {
			excluded = true
			continue
		}
		for _, p := range a.answer.Stations {
			if base.ID == p.ID && p.Seen > 0 {
				seen++
				break
			}
		}
	}
	return excluded && seen >= 3
}

// OpenHouse can wait indefinitely for tilt samples. A still room alone cannot
// rule out flying controllers. Check their height once, without using the floor
// or changing any poses. With trackers alone the user can hold one at the waist.
func (s *survey) check(now float64, devices []vr.Device, move geo.Move, height float64, ready, surveyed bool) {
	minimum := float64(surveyTime)
	if surveyed {
		minimum = solveEvery
	}
	if !s.pending() || now-s.still < minimum || !ready {
		s.waist = 0
		return
	}
	seen := false
	for _, d := range devices {
		if !d.Valid || d.Kind != vr.Controller && d.Kind != vr.Tracker || now-d.T > deviceFresh {
			continue
		}
		below := height - move.At(d.Pose.P)[1]
		atWaist := below > .2 && below < 1.1
		if d.Kind == vr.Controller && !atWaist {
			seen = false
			break
		}
		seen = seen || atWaist
	}
	if !seen {
		s.waist = 0
	} else if s.waist == 0 {
		s.waist = now
	} else if now-s.waist >= solveEvery {
		s.checked = true
	}
}
