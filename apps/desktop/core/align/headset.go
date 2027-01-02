package align

import (
	"errors"
	"math"
	"net"
	"slices"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

// Revisions belong to a link. Measurements and the user's choice belong to a room.
type headsetInput struct {
	linked     bool
	asking     bool
	denied     bool
	headset    link.Hello
	state      link.State
	room       string
	lastRoom   string
	answer     *link.Answer
	revision   uint64
	recheck    bool    // the head match cannot confirm the places of the stations
	unsaid     bool    // the headset has not told yet how large the error is since then
	top        float64 // the highest that the head has been in this world of the headset
	measuredAt float64 // when the stations were measured
	checkedAt  float64 // when the headset has last seen one of them where it should be
	measured   []link.Placed
	lookedAt   float64 // when a search in the background has ended

	awaitingState bool    // a returning headset has not reported its measurements yet
	failedChecks  int     // completed searches that contradicted this list
	failedSweep   *uint64 // first contradictory look, including before the first numbered sweep
	measuredAgain bool
}

func (h *headsetInput) resetChecks() {
	h.failedChecks, h.failedSweep, h.measuredAgain = 0, nil, false
	h.state.RejectedList = 0
}

func (h *headsetInput) connect(hello link.Hello) {
	h.linked, h.asking, h.denied, h.headset = true, false, false, hello
	h.state, h.revision, h.lookedAt = link.State{Awake: true}, 0, math.Inf(-1)
	h.resetChecks()
}

// The guide can finish a pair before reporting the locked count.
func measured(m link.State) int {
	n := 0
	for _, s := range m.Stations {
		if s.Part >= 1 {
			n++
		}
	}
	return max(n, m.Locked, len(m.Places))
}

// recalls: the headset looks for the room that it remembers and has not found it yet. This does not change between two
// looks, so it can carry the words of a window.
func (h *headsetInput) recalls() bool {
	return h.linked && h.state.Awake && h.state.Known && h.state.Locked == 0 && h.answer == nil
}

// canLook: the headset can look for the stations now without its window.
func (h *headsetInput) canLook() bool {
	step := h.state.Step
	return h.linked && h.state.Awake && (step == "" || step == link.StepIdle || step == link.StepDone || step == link.StepQuiet)
}

// look is what a window shows of a search. Its end is news for a short time only.
func (h *headsetInput) look(now float64) link.Look {
	l := h.state.Look
	if !h.linked || l == nil {
		return link.Look{}
	}
	if !l.On && now-h.lookedAt > lookShown {
		return link.Look{}
	}
	return *l
}

func (h *headsetInput) changeRoom(name string) {
	h.resetChecks()
	h.clearPlaces()
	h.state.RecallSight = ""
	h.room, h.top, h.state.Floor, h.state.SD = name, math.Inf(-1), nil, 0
	h.state.StationError, h.state.HandError, h.state.PlacementSD = 0, 0, nil
	h.measured, h.checkedAt, h.recheck = nil, math.Inf(-1), false
	h.unsaid = false
}

// A new head batch or a withdrawal can precede the next guide update.
func (h *headsetInput) clearPlaces() {
	h.state.Places, h.state.Stations, h.state.Locked = nil, nil, 0
}

func (h *headsetInput) acceptRevision(m link.Answer) bool {
	// A withdrawal must also retire all earlier answers on this link.
	if m.Revision != 0 {
		if m.Revision <= h.revision || m.Revision < h.state.Revision {
			return false
		}
		h.revision = m.Revision
	} else if h.revision != 0 && len(m.Stations) != 0 {
		return false
	}
	return true
}

func (h *headsetInput) measure(m link.Answer, now float64) {
	h.state.RecallSight = ""
	// A state for this revision can arrive first. It has the later estimate.
	if m.Revision != 0 && m.TrackingSD > 0 && m.Revision != h.state.Revision {
		h.state.SD, h.state.PlacementSD, h.state.Revision = m.TrackingSD, m.PlacementSD, m.Revision
		h.state.StationError, h.state.HandError = m.StationError, m.HandError
	}
	h.answer = &m
	h.resetChecks()
	if !slices.Equal(h.measured, m.Stations) {
		h.measured, h.measuredAt = m.Stations, now-m.Age
	}
}

// The exclusion belongs to one answer, not to the device or its channel.
func (h *headsetInput) misplaced() string {
	if h.answer == nil {
		return ""
	}
	return h.answer.Misplaced
}

// lookError is how far the places of the stations can be off by now, m; 0 when the headset does not tell.
func (h *headsetInput) lookError() float64 {
	if h.answer == nil {
		return 0
	}
	return max(h.answer.SD, h.answer.SurveySD, h.state.SD)
}

// Only a placement from this answer can exclude the survey. Older peers send
// one estimate for both. Retain the full check until a new answer arrives.
func (h *headsetInput) placementError() float64 {
	if h.answer == nil || h.answer.PlacementSD == nil || h.state.PlacementSD == nil || h.answer.Revision != h.state.Revision {
		return h.state.SD
	}
	return *h.state.PlacementSD
}

func (h *headsetInput) needsMeasurement() bool {
	return h.answer != nil && h.answer.SurveySD >= lostSD
}

// lost: the headset has told that the stations are not where the answer says, or that it cannot tell any more. What the
// devices have now is better than anything that comes from it. Its estimate grows while it sees no station. A fixed age
// is no reason: in a game nobody looks at the stations for minutes.
func (h *headsetInput) lost() bool {
	return h.state.Revision > h.revision || h.answer != nil && h.answer.Rollback ||
		h.state.SD >= roughSD || h.placementError() >= lostSD
}

// Look asks the headset to look for the stations now.
func (a *Aligner) Look() error {
	a.mu.Lock()
	defer a.finish()
	if !a.canLook() {
		return errors.New("the headset cannot look for the stations now")
	}
	a.log("the user asks for a look at the stations")
	a.Send(link.Find{T: "look"})
	return nil
}

// Hear takes what the link tells.
func (a *Aligner) Hear(v any) {
	a.mu.Lock()
	// The caller erases the pairing after Forgotten returns. Finish earlier
	// saves first so they cannot recreate any of the erased history.
	if _, forget := v.(link.Forgotten); forget && a.saves.previous != nil {
		defer func(done chan struct{}) { <-done }(a.saves.previous)
	}
	defer a.finish()
	switch m := v.(type) {
	case link.Forgotten:
		if a.headset.ID == m.ID {
			a.linked, a.asking, a.denied = false, false, false
			a.headset, a.state = link.Hello{}, link.State{}
			a.lastRoom = ""
			a.newRoom("")
			// Leave the last complete driver command in place, but never
			// refine or recenter it from a revoked headset.
			a.mover, a.silent, a.doubt = mover{}, silent{}, false
			a.say = NoHeadset
		}
	case link.Asking:
		a.asking, a.denied = true, false
	case link.Connected:
		a.log("headset connected: protocol %d, app %.64q", m.V, m.App)
		if a.headset.ID != m.ID {
			a.newRoom("")
		}
		a.connect(m.Hello)
		a.mover.revision = 0
		a.lastRoom = a.Store.Room(m.ID)
		a.awaitingState = a.lastRoom != ""
		// The window can read the new link before the next driver frame.
		if a.awaitingState && a.say == NoHeadset {
			a.say, a.stateAt = Joining, a.now
		}
		if a.mover.inherited && a.mover.room == "" {
			a.mover.room = a.lastRoom
		}
		a.sent, a.told, a.sentDevices = nil, link.PCState{}, false
		// A new link needs fresh poses, but the user's choice belongs to the room.
		a.withdraw()
		a.match.Headset.Clear()
		a.walk.Clear()
		a.learned(a.Store.Offset(a.key()))
	case link.Closed:
		a.asking = false
		if no := (link.Refused{}); errors.As(m.Err, &no) {
			a.denied = no.Why == link.ByUser
		}
		if a.linked {
			var op *net.OpError
			if errors.As(m.Err, &op) {
				a.log("headset gone: %s: %v", op.Op, op.Err)
			} else {
				a.log("headset gone: %v", m.Err)
			}
		}
		// The last packet can report sleep before it names the new
		// world. A pending comparison also leaves the origin unknown.
		if a.recovery.since != 0 || a.linked && !a.state.Awake {
			a.tracking.forget()
			a.mover.going = false
		} else {
			a.recovery = recovery{}
		}
		a.linked = false
	case link.Heads:
		if m.Room != a.room {
			a.newRoom(m.Room)
		}
		if len(m.Poses) == 0 {
			return
		}
		if a.frameOf(m) {
			a.mover.going = false
		}
		a.unsaid = m.Recheck && (a.unsaid || !a.recheck)
		a.recheck = m.Recheck
		for _, p := range m.Poses {
			a.match.Headset.Add(p)
			a.walk.Add(p)
			a.top = max(a.top, p.P[1])
		}
	case link.State:
		if m.Revision != 0 && m.Revision < max(a.revision, a.state.Revision) {
			return
		}
		a.awaitingState = false
		if m.Room != "" && m.Room != a.room {
			a.newRoom(m.Room)
		}
		// Idle is also the step during a camera-free fit. Repeated status packets
		// and pauses in the automatic search do not extend the wait.
		wasLooking := a.state.Look != nil && a.state.Look.On
		newSearch := !wasLooking && m.Look != nil && m.Look.On
		newSurvey := a.prompt() == Looking && m.Step == link.StepIdle
		if a.failedSweep != nil && m.Sweep > *a.failedSweep && measured(m) >= 2 {
			a.measuredAgain = true
		}
		if n := measured(m); n >= 2 && (n > measured(a.state) || newSurvey || newSearch) {
			a.solvingAt = a.now
			if newSurvey || n > measured(a.state) {
				a.failedChecks = 0
			}
		}
		// The end of a search from before this link is no news.
		if wasLooking && m.Look != nil && !m.Look.On {
			a.lookedAt = a.now
			switch m.Look.Ended {
			case link.LookOff:
				a.failedChecks++
			case link.LookDone:
				a.resetChecks()
			}
		}
		if m.PlacementSD != nil && !(*m.PlacementSD >= 0 && *m.PlacementSD <= m.SD) {
			m.PlacementSD = nil
		}
		// A sweep completed without a list replaces the measurement even if the
		// headset missed the withdrawal. A cancelled sweep keeps its number.
		offlineSweep := a.sent == nil && m.Sweep > a.state.Sweep
		a.state, a.unsaid = m, false
		// Compare a correction with what the headset now knows about the
		// driver's goal. A state for the next answer cannot discredit it.
		if a.mover.rough && a.mover.room == a.room && a.answer != nil &&
			m.Revision != 0 && m.Revision == a.mover.revision && m.SD > 0 {
			a.mover.sd = a.lookError()
		}
		if a.answer != nil && (offlineSweep || a.rejectedList()) {
			a.retireAnswer()
		}
		if a.failedSweep == nil && a.stationChecksFailed() {
			a.failedSweep = new(m.Sweep)
		}
		if m.Checked != nil {
			a.checkedAt = a.now - *m.Checked
		}
	case link.Note:
		a.log("headset: %.400s", strings.Join(strings.Fields(m.Text), " ")) // always one line
	case link.Answer:
		if !a.acceptRevision(m) {
			return
		}
		a.awaitingState = false
		// A rigid shift can leave a perfect fit even when the measurement is poor.
		if !(m.SD >= 0 && m.SD < movedLimit && m.TrackingSD >= 0 && m.SurveySD >= 0 && m.SurveySD <= m.TrackingSD) ||
			m.PlacementSD != nil && !(*m.PlacementSD >= 0 && *m.PlacementSD <= m.TrackingSD) {
			a.log("rejected station uncertainty %.1f mm", m.SD*1000)
			a.withdraw()
			return
		}
		if m.Rollback && (m.Room == "" || m.Room != a.room || m.Revision == 0 ||
			m.TrackingSD < lostSD || !a.placed || !a.mover.on || a.answer.Revision == 0) {
			a.withdraw()
			return
		}
		if m.Room != "" && m.Room != a.room {
			a.newRoom(m.Room)
		}
		if len(m.Stations) == 0 {
			// A state for this revision can already show the surviving stations.
			if m.Revision == 0 || m.Revision != a.state.Revision {
				a.clearPlaces()
			}
			a.retireAnswer()
			return
		}
		a.measure(m, a.now)
		a.pending = true
		if !a.waiting {
			a.fitStations(a.answer, a.layout)
		}
		a.lastRoom = m.Room
		id, name := a.headset.ID, m.Room
		a.saves.pending = append(a.saves.pending, func() { a.Store.KeepRoom(id, name) })
	}
}

// The headset no longer stands by these places. Any next answer is better.
func (a *Aligner) retireAnswer() {
	a.withdraw()
	a.mover.sd = math.Inf(1)
}

func (a *Aligner) withdraw() {
	a.answer, a.placed, a.pending = nil, false, false
	a.picker.ways, a.picker.at = nil, 0
	a.mover.going = false
}

// newRoom: the headset has another world now. The last move stays until the new one is known: it is the best guess.
func (a *Aligner) newRoom(name string) {
	if a.room != "" && name != "" {
		a.log("the headset has a new world")
	}
	a.headsetInput.changeRoom(name)
	a.floor = floorCheck{}
	a.withdraw()
	a.picker.forget()
	a.tracking.forget()
	a.walk.Clear()
}
