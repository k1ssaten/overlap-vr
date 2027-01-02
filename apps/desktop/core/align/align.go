// Package align brings everything together: it knows where the headset sees the base stations, where SteamVR has them,
// and how the two worlds lie to each other, and it moves SteamVR's devices to the right place.
package align

import (
	"fmt"
	"math"
	"sync"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

const (
	solveEvery = 0.5
	openEvery  = 2.0
	fresh      = 1.0 // s: a head pose is of now
	// A cold fit can take 14 s and the previous list may still be in flight.
	solvingTime = 30 // s without a new list or measurement before offering help
	movedLimit  = room.MaxMiss
	coarseNear  = 0.03  // m: good enough right after a jump
	pictureNear = 0.2   // m: better for a picture than two single heads
	learnedNear = 0.004 // m: the offset is worth keeping
	learnedTime = 20.0  // s
	lookShown   = 5.0   // s: how a search in the background has ended
	lostSD      = 0.05  // m: the headset's world has slipped so far that nobody can call this aligned
	foundSD     = 0.04  // m: clearly found again
	roughSD     = 0.12  // m: one station seen for a moment. Still far better than the places of a world that is gone
	foundTime   = 1.0   // s below lostSD that also count as found, since the headset ends its looks there
	devicesHz   = 45.0
	deviceFresh = 0.5 // s of tracking per controller or tracker
)

// Rival programs on this PC.
type Rival struct {
	// Aligns names a program that aligns the devices now, or is empty.
	Aligns string
	// Moves names a program that moves them for another reason.
	Moves string
}

// Store keeps what is learned between sessions.
type Store interface {
	KeepStreamer(name string)
	Offset(key string) *match.Offset
	KeepOffset(key string, o match.Offset)
	Local(headset, streamer string) (bool, bool)
	KeepLocal(headset, streamer string, follows bool)
	// Room is the headset's world in which the stations were last found.
	Room(headset string) string
	KeepRoom(headset, room string)
	ProvisionalSession() uint64
	KeepProvisionalSession(session uint64)
	Heights(headset string) room.Heights
	ReplaceHeights(headset string, next room.Heights) room.Heights
	// Numbers are what the headset has called the stations, by their hashed IDs.
	Numbers() map[string]int
	KeepNumbers(map[string]int)
	// Parts maps hashed tracker IDs to automatic and manual assignments.
	Parts() (automatic, chosen map[string]string)
	KeepParts(automatic, chosen map[string]string) error
}

// Aligner does the work. Hear and Step may be called from different goroutines.
type Aligner struct {
	Open         func() (vr.Runtime, error)
	House        room.Source
	Rivals       func() Rival
	Send         func(any)
	StationPower func() (enabled, waking bool)
	// HeadsetTime is the PC clock minus the headset's clock.
	HeadsetTime func() (float64, bool)
	Store       Store
	Log         func(string)

	mu          sync.Mutex
	logs, saves output

	numbered
	parts     trackerParts
	batteries map[string]steamvr.Battery
	power     powerState
	steamInput
	rival Rival

	headsetInput
	pending bool // an answer arrived after the last driver frame

	tracking
	stationFit

	mover mover
	floor floorCheck
	publication
	now float64
}

// New makes an aligner. The fields that are functions must be set before the first Step.
func New() *Aligner {
	return &Aligner{
		House: noSource{}, Rivals: func() Rival { return Rival{} }, Send: func(any) {}, Log: func(string) {},
		StationPower: func() (bool, bool) { return false, false },
		HeadsetTime:  func() (float64, bool) { return 0, false },
		headsetInput: headsetInput{top: math.Inf(-1), checkedAt: math.Inf(-1), lookedAt: math.Inf(-1)},
		steamInput:   steamInput{openAt: math.Inf(-1)},
		tracking:     tracking{match: match.New(nil), solveAt: math.Inf(-1)},
		stationFit:   stationFit{walk: match.NewTrack(watch + 1)},
		publication:  publication{say: NoHeadset, toldAt: math.Inf(-1)},
	}
}

type noSource struct{}

func (noSource) Layout() (room.Layout, bool) { return room.Layout{}, false }

// Order each file's writes under the frame lock. The caller does the work
// after unlocking. A log line need not wait for a settings save.
type output struct {
	pending  []func()
	previous chan struct{}
}

func (o *output) batch() func() {
	if len(o.pending) == 0 {
		return nil
	}
	writes, previous := o.pending, o.previous
	done := make(chan struct{})
	o.pending, o.previous = nil, done
	return func() {
		defer close(done)
		if previous != nil {
			<-previous
		}
		for _, write := range writes {
			write()
		}
	}
}

func (a *Aligner) log(format string, v ...any) {
	line := fmt.Sprintf(format, v...)
	a.logs.pending = append(a.logs.pending, func() { a.Log(line) })
}

func (a *Aligner) finish() {
	logs, saves := a.logs.batch(), a.saves.batch()
	a.mu.Unlock()
	if logs != nil {
		logs()
	}
	if saves != nil {
		saves()
	}
}

func (a *Aligner) key() string { return a.headset.Model + " | " + a.streamer }

// Step reports the SteamVR head poses read and whether a live source needs frequent updates.
func (a *Aligner) Step(now float64) (int, bool) {
	a.mu.Lock()
	defer a.finish()
	a.now = now
	// A restart loses the previous stream sample. Time the first pose from
	// takeover and never infer a recenter across an unobserved gap.
	late := a.mover.inherited && a.silent.n == 0 && now-a.openAt >= lostAfter
	a.rival = a.Rivals()
	poses := a.poll()
	if a.waiting {
		a.publish(a.decision())
		return 0, true
	}
	if late && a.mover.inherited && poses != 0 {
		a.doubt = true
	}
	a.silent.missing = a.mover.inherited && a.silent.n == 0
	a.tellLayout()
	snap, record := a.fit()
	if a.resuming && a.headNow() && a.recovery.since == 0 {
		a.mover.at = now
		a.resuming = false
	}
	if !a.resuming {
		a.move(snap)
	}
	// A waist check can establish a sync. It must not reset the reference
	// for drift while a confirmed sync survives the same survey.
	if !a.waiting && !a.resuming && a.survey.pending() && a.say != Aligned && !a.silent.rate.paused() {
		head, _ := a.match.SteamVR.Last()
		ready := a.placed && a.sure && a.mover.on && a.headNow() && a.recovery.since == 0
		a.survey.check(now, a.frame.Devices, a.mover.now, head.P[1], ready, a.surveyedSubset())
	}
	if record && a.headset.ID != "" && a.streamer != "" {
		id, streamer := a.headset.ID, a.streamer
		a.saves.pending = append(a.saves.pending, func() { a.Store.KeepLocal(id, streamer, snap) })
	}
	a.number()
	a.publish(a.decision())
	if !a.waiting && !a.resuming && a.survey.pending() {
		a.survey.aligned = a.say == Aligned
	}
	a.identifyTrackers()
	return poses, a.runtime != nil || a.linked
}

func (a *Aligner) fit() (snap, record bool) {
	if a.silent.rate.paused() {
		return false, false
	}
	if a.recovery.since != 0 {
		ready := a.state.Awake && a.headNow() && a.headsetNow()
		need := 2
		if ready && a.recovery.next != nil {
			if follows, known := a.Store.Local(a.headset.ID, a.streamer); known && !follows {
				need = 4
			}
		}
		snap, record = a.recover(a.now, ready, need, a.log)
		if a.resuming && a.recovery.since == 0 && a.sure {
			a.solveAt = a.now
		}
	}
	// A failed comparison can discard all poses or request an immediate solve.
	if snap || !a.due(a.now) || !a.state.Awake || !a.headNow() || !a.headsetNow() {
		return
	}
	r, jumped := a.fitHeads()
	if r.PriorRejected {
		a.log("ignored an offset that did not fit the current stream")
	}
	if jumped {
		a.log("one of the worlds has jumped")
	}
	if r.State == match.Good && r.Near < learnedNear && r.Seconds > learnedTime && a.now-a.learnAt > 30 {
		a.learnAt = a.now
		key, offset := a.key(), r.Offset
		a.saves.pending = append(a.saves.pending, func() { a.Store.KeepOffset(key, offset) })
	}
	if line := a.choose(a.now, a.answer, a.layout); line != "" {
		a.log("%s", line)
	}
	return
}

func (a *Aligner) headNow() bool    { return freshPose(a.match.SteamVR, a.now) }
func (a *Aligner) headsetNow() bool { return a.linked && freshPose(a.match.Headset, a.now) }
