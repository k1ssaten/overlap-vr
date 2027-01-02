package align

import (
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
)

// Say is the one thing to tell the user now; the window has the words for it.
type Say string

const (
	NoHeadset   Say = "no_headset"   // no headset app in the network
	Allow       Say = "allow"        // the headset asks for permission
	Denied      Say = "denied"       // the user has said no there
	NoSteamVR   Say = "no_steamvr"   // SteamVR does not run
	OldDriver   Say = "old_driver"   // the driver belongs to another version
	NoHead      Say = "no_head"      // SteamVR shows no headset
	Paused      Say = "paused"       // SteamVR receives a steady low rate
	NoStations  Say = "no_stations"  // SteamVR has not placed a base station
	StationWait Say = "station_wait" // the PC list alone exceeds the error limit
	Second      Say = "second"       // the first station has a provisional position
	Early       Say = "early"        // approximate positions while the stations settle
	Glance      Say = "glance"       // another station can constrain this placement
	Remeasure   Say = "remeasure"    // the original measurement limits the accuracy
	Look        Say = "look"         // the user must look at the stations
	Looking     Say = "looking"      // they do
	Relook      Say = "relook"       // the headset finds them again by itself after a sleep
	Slept       Say = "slept"        // the headset has slept: its world is another one
	Asleep      Say = "asleep"       // it sleeps now
	Moved       Say = "moved"        // the stations stand differently now
	Which       Say = "which"        // two placements look the same: the user must walk a step with a device
	StepFarther Say = "step_farther" // not enough horizontal motion to distinguish the stations
	CarryDevice Say = "carry_device" // no tracked device followed the head
	Joining     Say = "joining"      // both sides show the head since a moment: nothing to do but wait
	Turn        Say = "turn"         // the user must look left and right
	Rough       Say = "rough"        // the two sides do not show the same head
	Aligned     Say = "aligned"
	Holding     Say = "holding"  // the headset app is silent, but the devices are still in their places
	Other       Say = "other"    // another program does the alignment
	Conflict    Say = "conflict" // another program moves the devices too

	UpdateHeadset Say = "update_headset"
	UpdatePC      Say = "update_pc"
)

// One reading of both sources, the fit and the command actually in effect.
// The previous publication supplies hysteresis, never a new placement.
type decision struct {
	previous, guide Say
	walk            walkEvidence
	old             bool
	rival           Rival

	linked, anonymous, recheck bool
	// kept: the headset has not seen a station again, but it stands by the places from before.
	kept                             bool
	running, freshHead, freshHeadset bool
	stale, recovering                bool
	stream                           Say
	on, early, inherited, roughly    bool
	checked                          bool
	provisional                      bool

	stations, placement                           int
	answered, placed, moved, solving, changedRoom bool
	measured, matching, failedChecks              bool
	fitting                                       bool // saved pictures need no new look
	recalls                                       bool // the headset looks for the room that it remembers
	located                                       bool // it stands by the places of the stations, also without SteamVR

	sure, doubt, pending bool
	match                match.State
	seconds              float64
	surveying            bool
	surveyAge            float64
	quality
}

// Pairing and measurement take precedence over the stream and the station list. A search in the background is no prompt:
// it opens the cameras for a second at a time, and a state must not change with them. See recalls.
func (a *headsetInput) prompt() Say {
	step := a.state.Step
	switch {
	case a.asking:
		return Allow
	case !a.linked && a.denied:
		return Denied
	case a.linked && !a.state.Awake:
		return Asleep
	case a.linked && a.awaitingState && (a.room == "" || a.room == a.lastRoom):
		return Joining
	case a.linked && (step == link.StepFind || step == link.StepHold || step == link.StepWalk || step == link.StepOther || step == link.StepMore):
		return Looking
	}
	return ""
}

func (a *Aligner) decision() decision {
	r := a.match.Result()
	enough := measured(a.state) >= 2
	failed := a.stationChecksFailed()
	matching := a.answer == nil && enough && !failed
	d := decision{
		previous: a.say, guide: a.prompt(), old: a.old, rival: a.rival,
		linked: a.linked, anonymous: a.headset.ID == "", recheck: a.recheck,
		running: a.runtime != nil, freshHead: a.headNow(), freshHeadset: a.headsetNow(),
		stale: a.frame.Stalled || a.silent.stale(a.now), stream: a.silent.stream(a.now), recovering: a.recovery.since != 0,
		on: a.mover.on, early: a.mover.early, inherited: a.mover.inherited, provisional: a.provisional,
		// A fresh sighting already answered "look at any station". A missing
		// answer or a withdrawal must still take the ordinary recovery path.
		checked: a.state.Checked != nil && a.now-a.checkedAt <= lookShown && a.state.Revision == a.revision &&
			a.answer != nil && !a.answer.Rollback && a.state.SD < roughSD,
		roughly:  a.mover.roughly() && a.mover.room == a.room,
		stations: len(a.layout.Stations), placement: a.picker.at,
		answered: a.answer != nil, placed: a.placed, moved: a.miss >= movedLimit, recalls: a.headsetInput.recalls(),
		measured: enough, matching: matching, failedChecks: failed, solving: matching && a.now-a.solvingAt < solvingTime,
		sure: a.sure, doubt: a.doubt, pending: a.pending, match: r.State, seconds: r.Seconds,
		surveying: a.survey.pending(), surveyAge: a.now - a.survey.start,
		quality: a.quality(),
	}
	d.fitting = a.lateList && d.solving && a.outsideMeasurement()
	if a.unsure() {
		d.placement = -1
		// Wait for a full window after asking. A stationary interval after
		// a clear step must not replace the result of that step.
		ready := a.say == Which && a.now-a.stateAt >= watch || a.say == StepFarther || a.say == CarryDevice
		if ready && a.picker.missingAt == 0 {
			d.walk = a.picker.worn.evidence
		}
	}
	// A headset that tells no error can have lost its world.
	d.kept = d.recheck && !a.unsaid && a.state.Awake && a.placementError() > 0 && d.linked && d.running && d.on &&
		d.placed && d.placement >= 0 && !d.moved && !d.needsLook && !d.remeasure
	d.changedRoom = a.lastRoom != "" && a.lastRoom != a.room
	// An error of zero means that the headset does not tell it. Before the first list it has none: it answers that list with
	// the pictures of the measurement. After a return in another world the stations have the names of SteamVR, and the
	// headset answers the next list with its places. Neither needs a look at a station.
	sd := a.placementError()
	first := a.pictures() && sd == 0
	returned := a.pictures() && a.state.Known && sd > 0 && sd < lostSD
	d.located = d.linked && a.state.Awake && !d.recheck && !d.moved && !d.needsLook && !d.remeasure &&
		(d.answered && !d.changedRoom && d.placement >= 0 && sd > 0 || returned || first)
	return d
}

func (d decision) waiting() Say {
	if d.surveying && d.surveyAge >= surveyTime+solveEvery {
		return Early
	}
	return Joining
}

func decide(d decision) Say {
	stream := d.stream
	if d.stale || !d.freshHead {
		stream = NoHead
	}
	switch {
	case d.old:
		return OldDriver
	case d.rival.Moves != "":
		return Conflict
	case d.rival.Aligns != "":
		return Other
	case d.guide != "":
		return d.guide
	// Waiting for another head pose cannot change a completed station check.
	case d.linked && !d.placed && d.failedChecks:
		return Look
	// The fit needs neither a head match nor a check at waist height. Once it ends
	// or times out, the usual instructions for this room apply.
	case d.linked && d.running && d.stations >= 2 && d.fitting && stream != Paused:
		return Joining
	case d.recheck && d.placed && d.running:
		if !d.linked {
			return NoHeadset
		}
		if d.kept && stream != "" {
			// Nothing has to be found again. What is missing is the stream.
			return stream
		}
		return Relook
	case d.running && d.on && !d.freshHeadset:
		switch {
		case d.doubt || d.changedRoom:
			return Slept
		case d.stale || d.stream != "":
			return stream
		case d.placed && d.moved:
			return Moved
		case d.inherited && d.stations < 2:
			// The driver stores the move, not whether it came from one station.
			return NoStations
		case !d.settled:
			return d.waiting()
		case d.sure && d.placed && d.placement >= 0 && !d.needsLook && !d.remeasure, !d.linked && d.anonymous && !d.provisional:
			// A restarted app can inherit a move before it has a headset.
			return Holding
		}
		return NoHeadset
	case !d.linked:
		return NoHeadset
	case !d.running:
		return NoSteamVR
	case stream != "":
		return stream
	case (d.previous == NoHead || d.previous == Paused) && d.recovering:
		return d.previous
	case d.stations < 2:
		if d.early && d.answered {
			return Second
		}
		return NoStations
	// The survey needs a placement. Keep the way to obtain one visible.
	case !d.placed && (d.changedRoom || d.recalls):
		return Slept
	case d.surveying && (d.measured || d.answered) && (!d.placed || d.moved || d.remeasure):
		return Early
	case !d.placed:
		if d.solving {
			return Joining
		}
		if d.matching {
			return StationWait
		}
		return Look
	case d.moved:
		return Moved
	case d.placement < 0:
		switch d.walk {
		case unmatchedWalk:
			return CarryDevice
		case shortWalk:
			if d.previous == CarryDevice {
				return CarryDevice
			}
			return StepFarther
		}
		return Which
	case d.stationWait:
		return StationWait
	case d.needsLook && (d.roughly || d.checked || d.previous == Glance):
		return Glance
	case d.needsLook:
		return Relook
	case d.remeasure:
		// This tells the user to keep the present places. They must stand in this world.
		return Remeasure
	// The survey cannot use a controller at the waist until the heads match.
	// Keep the turn or headset prompt visible until then.
	case !d.settled && (!d.surveying || d.sure || d.recovering):
		return d.waiting()
	case d.sure && d.on && d.freshHeadset && d.match == match.Good:
		return Aligned
	case d.match == match.Rough:
		return Rough
	case d.seconds < 4:
		// Give normal movement time to qualify before asking for a turn.
		return Joining
	}
	return Turn
}

// Hear can revoke confirmation between steps. Only Step can grant it.
func currentSay(d decision) Say {
	if d.previous == Aligned || d.previous == Holding {
		if d.pending {
			return Joining
		}
		if s := decide(d); s != Aligned {
			return s
		}
	}
	return d.previous
}
