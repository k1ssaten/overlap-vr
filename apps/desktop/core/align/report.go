package align

import (
	"fmt"
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

type publication struct {
	sent        *room.Layout
	listID      uint64
	told        link.PCState
	toldAt      float64
	watchAt     float64
	sentDevices bool
	solvingAt   float64 // when the headset got a list for stations that it has measured already
	lateList    bool    // a pair was already measured before SteamVR supplied the list
	say         Say
	stateAt     float64 // when the state began
	lostAt      float64 // last excessive estimate until the next confirmation
	notedAt     float64 // when the numbers were last written
}

func (a *Aligner) publish(d decision) {
	now := a.now
	if d.hand >= lostSD {
		a.lostAt = now
	}
	s := decide(d)
	// A rough recovery can list both stations. The next app cannot tell
	// from that list whether the inherited command was ever confirmed.
	if d.on && !d.inherited && a.frame.Session != 0 {
		provisional := d.early || d.roughly || d.remeasure
		if provisional != a.provisional && (provisional || s == Aligned) {
			a.provisional = provisional
			var session uint64
			if provisional {
				session = a.frame.Session
			}
			a.saves.pending = append(a.saves.pending, func() { a.Store.KeepProvisionalSession(session) })
		}
	}
	changed := s != a.say
	if changed {
		a.log("%s -> %s", a.say, s)
		a.log("sync: expected %.1f mm, survey pending %t, recheck %t", d.expected*1000, d.surveying, d.recheck)
		a.say, a.stateAt = s, now
		if s == Aligned {
			a.lostAt = 0
			for _, d := range a.frame.Devices {
				if d.Kind == vr.Station {
					a.log("station %d told its place %.1f s ago", d.Index, now-d.T)
				}
			}
		}
	}
	a.note(changed)
	if !a.waiting {
		a.checkFloor()
	}
	if a.say == Aligned {
		a.heldNear = d.expected
	}
	a.tell(d.placement)
}

// Compare common IDs in the raw frame. A new station can sort before an old one.
func maxShift(previous *room.Layout, next room.Layout) string {
	if previous == nil {
		return "unknown"
	}
	largest := -1.0
	for _, old := range previous.Stations {
		for _, s := range next.Stations {
			if s.ID == old.ID {
				largest = max(largest, s.Pose.P.Dist(old.Pose.P))
				break
			}
		}
	}
	if largest < 0 {
		return "unknown"
	}
	return fmt.Sprintf("%.1f mm", largest*1000)
}

func (a *Aligner) dropLayout() {
	// A provisional fit needs confirmation even if the same stations return.
	if a.sent != nil && !a.sent.Ready && a.answer != nil {
		a.retireAnswer()
	}
	a.sent = nil
}

// pictures: a pair is measured, and the headset has not answered yet. It can answer a list with what it has saved.
func (a *Aligner) pictures() bool {
	return a.answer == nil && a.state.Locked >= 2 && a.state.Room == a.room
}

func (a *Aligner) tellLayout() {
	pictures := a.pictures()
	if !pictures {
		a.lateList = false
	}
	if len(a.layout.Stations) == 0 {
		// The next list confirms the session even if all the poses stayed the same.
		a.dropLayout()
		return
	}
	if !a.linked || a.sent != nil && a.sent.Ready == a.layout.Ready && !room.Changed(*a.sent, a.layout) {
		return
	}
	sent := a.layout
	a.log("layout: source %s, ready %t, OpenHouse active %t settled %t, %d stations, max shift %s",
		sent.From, sent.Ready, a.houseActive, a.houseReady, len(sent.Stations), maxShift(a.sent, sent))
	// A new station gets a fresh wait. Levelling the same pair must not postpone help forever.
	if len(sent.Stations) >= 2 {
		added := a.sent == nil || len(sent.Stations) > len(a.sent.Stations)
		if added {
			a.lateList = pictures
		}
		if added || !a.lateList {
			a.solvingAt = a.now
		}
	}
	a.sent = &sent
	a.resetChecks()
	a.listID++
	m := link.Layout{T: "layout", From: sent.From, Provisional: !sent.Ready, ListID: a.listID}
	for _, s := range sent.Stations {
		m.Stations = append(m.Stations, link.Placed{ID: s.ID, Kind: s.Kind, Channel: s.Channel, P: s.Pose.P, Q: s.Pose.Q})
	}
	a.Send(m)
}

func (a *Aligner) rejectedList() bool {
	return a.sent != nil && a.sent.Ready && len(a.sent.Stations) >= 2 &&
		a.listID != 0 && a.state.RejectedList == a.listID && measured(a.state) >= 2
}

// Silence and a search that is still running are not failed checks.
func (a *Aligner) stationChecksFailed() bool {
	return a.runtime != nil && a.layout.Ready && len(a.layout.Stations) >= 2 &&
		!a.survey.pending() && (a.rejectedList() || a.failedChecks >= 2) && (a.state.Look == nil || !a.state.Look.On)
}

// tell keeps the headset informed.
func (a *Aligner) tell(placement int) {
	if !a.linked {
		return
	}
	s := link.PCState{T: "s", Say: string(a.say), Revision: a.revision}
	if a.say == Paused {
		// The headset has no separate state for a low frame rate.
		s.Say = string(Joining)
	}
	// A guide can still say "looking" when SteamVR exits.
	s.NoLayout = len(a.layout.Stations) == 0
	s.FailedChecks = a.stationChecksFailed()
	s.MeasuredAgain = a.measuredAgain
	s.Power, s.Waking = a.StationPower()
	s.CheckingStations = !s.FailedChecks && len(a.layout.Stations) >= 2 && measured(a.state) >= 2 &&
		a.answer == nil && (a.say == Joining || a.say == StationWait || a.say == Look)
	if a.say == Aligned {
		s.Near = math.Round(a.heldNear*1000) / 1000
	}
	s.Placement = placement
	s.StationError, s.HandError = a.shownAccuracy(a.say)
	// A slow correction changes the raw distance on every driver step.
	previous := a.told
	previous.StationError, previous.HandError = s.StationError, s.HandError
	if s != previous || s != a.told && a.now-a.toldAt >= .25 || a.now-a.toldAt > 2 {
		a.told, a.toldAt = s, a.now
		a.Send(s)
	}
	if a.waiting || a.resuming || a.state.Step != link.StepCheck || !a.sure || a.now-a.watchAt < 1/devicesHz {
		return
	}
	a.watchAt = a.now
	off, ok := a.HeadsetTime()
	if !ok {
		return
	}
	m := link.Devices{T: "d"}
	back := a.mover.shown(a.world)
	for _, d := range a.frame.Devices {
		if kind := nameOf(d); kind != "" && d.Valid {
			p := back.Of(d.Pose)
			at := max(0, d.T-off) // a frozen slot can predate this headset boot
			m.At = max(m.At, at)
			m.D = append(m.D, link.Device{At: at, N: d.Index, Kind: kind, P: p.P, Q: p.Q})
		}
	}
	if len(m.D) == 0 {
		if !a.sentDevices {
			return
		}
		// An empty array clears the last white ring. Silence leaves it in place.
		m.D, m.At = []link.Device{}, a.now-off
	}
	a.sentDevices = len(m.D) > 0
	a.Send(m)
}

func nameOf(d vr.Device) string {
	switch {
	case d.Kind == vr.Tracker:
		return "tracker"
	case d.Kind == vr.Controller && d.Role == 1:
		return "left"
	case d.Kind == vr.Controller && d.Role == 2:
		return "right"
	case d.Kind == vr.Controller:
		return "controller"
	}
	return ""
}
