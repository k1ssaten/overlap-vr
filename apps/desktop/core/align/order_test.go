package align

import (
	"testing"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
)

func TestAnswerOrderOnOneLink(t *testing.T) {
	b := aligned(t, 8)
	a := b.room.Answer(*b.layout)
	a.Revision = 2
	b.a.Hear(a)
	if v := b.a.View(); v.Say == Aligned || v.Hold.On {
		t.Fatal("new answer inherited the previous confirmation")
	}
	b.run(.02, nil)
	if b.pc.Revision != 2 || b.pc.Say != string(Aligned) {
		t.Fatalf("no fresh confirmation for the same stations: %+v", b.pc)
	}
	for _, rev := range []uint64{1, 2} {
		b.a.Hear(link.Answer{Revision: rev, Room: "old"})
		if b.a.room != a.Room || !b.a.placed {
			t.Fatalf("revision %d displaced the current answer", rev)
		}
	}
	b.a.Hear(link.Answer{Revision: 3, Room: a.Room})
	b.a.Hear(a)
	if b.a.placed {
		t.Fatal("a delayed answer undid the withdrawal")
	}
	b.a.Hear(link.Closed{})
	b.connect()
	a.Revision = 1
	b.a.Hear(a)
	if !b.a.placed {
		t.Fatal("a new link inherited the old revision")
	}
}

func TestWithdrawalAndUncertaintyTravelTogether(t *testing.T) {
	for _, order := range []string{"state first", "same frame", "answer first", "answer alone"} {
		t.Run(order, func(t *testing.T) {
			b := aligned(t, 41)
			moved := b.room.Answer(*b.layout)
			moved.Revision, moved.TrackingSD = 1, .02
			for i := range moved.Stations {
				moved.Stations[i].P[0] += .12
			}
			b.a.Hear(moved)
			b.run(.1, nil)
			if b.room.Off() < .11 {
				t.Fatal("the disputed correction was never applied")
			}

			back := b.room.Answer(*b.layout)
			back.Revision, back.TrackingSD, back.Rollback = 2, .12, true
			doubt := link.State{Room: back.Room, Awake: true, Revision: 2, SD: .12}
			if order == "state first" {
				b.a.Hear(doubt)
				b.run(.04, nil)
				b.want(Relook, 150)
			}
			b.a.Hear(back)
			if order == "same frame" {
				b.a.Hear(doubt)
			}
			if v := b.a.View(); v.Say == Aligned || v.Hold.On {
				t.Fatal("confirmed a withdrawn correction")
			}
			b.run(.04, nil)
			b.want(Relook, 5)
			if order == "answer first" {
				b.a.Hear(doubt)
			}
			b.a.Hear(link.State{Room: back.Room, Awake: true, Revision: 1, SD: .001})
			b.a.Hear(moved)
			b.a.Hear(back)
			b.run(.1, nil)
			b.want(Relook, 5)
			if b.a.pending || b.a.View().LookMM < 100 {
				t.Fatal("a duplicate or delayed message reopened the correction")
			}

			next := b.room.Answer(*b.layout)
			next.Revision, next.TrackingSD = 3, .01
			b.a.Hear(next)
			b.a.Hear(doubt)
			b.a.Hear(back)
			b.run(.1, nil)
			b.want(Aligned, 5)
		})
	}
}

func TestDoubtfulAnswerCannotMoveDevicesBeforeItsState(t *testing.T) {
	b := aligned(t, 41)
	m := b.room.Answer(*b.layout)
	for i := range m.Stations {
		m.Stations[i].P[0] += .15
	}
	m.Revision, m.TrackingSD = 1, .15
	b.a.Hear(m)
	b.run(.1, nil)
	b.want(Relook, 5)

	// A rollback is local to an existing placement in this room.
	m.Revision, m.Rollback, m.Room = 2, true, "other"
	b.a.Hear(m)
	b.run(.1, nil)
	if b.room.Off() > .005 || b.a.Say() == Aligned {
		t.Fatal("a rollback crossed rooms")
	}
}

// Each row starts with a working two-station fit. The columns distinguish
// fresh poses, an open but silent link and a closed link.
func TestDecision(t *testing.T) {
	type words [3]Say
	for _, c := range []struct {
		name   string
		change func(*decision)
		want   words
	}{
		{"both heads", func(d *decision) {}, words{Aligned, Holding, Holding}},
		{"recheck", func(d *decision) { d.recheck = true }, words{Relook, Relook, NoHeadset}},
		{"moved during recheck", func(d *decision) { d.recheck, d.moved = true, true }, words{Relook, Relook, NoHeadset}},
		{"no runtime", func(d *decision) { d.running, d.on, d.placed = false, false, false }, words{NoSteamVR, NoSteamVR, NoHeadset}},
		{"no command", func(d *decision) { d.on = false }, words{Joining, Joining, NoHeadset}},
		{"no current head", func(d *decision) { d.freshHead = false }, words{NoHead, Holding, Holding}},
		{"same pose", func(d *decision) { d.stale = true }, words{NoHead, NoHead, NoHead}},
		{"sparse", func(d *decision) { d.stream = NoHead }, words{NoHead, NoHead, NoHead}},
		{"paused", func(d *decision) { d.stream = Paused }, words{Paused, Paused, Paused}},
		{"recover stream", func(d *decision) { d.previous, d.recovering, d.settled = NoHead, true, false }, words{NoHead, Joining, Joining}},
		{"short pause", func(d *decision) { d.previous, d.recovering = Aligned, true }, words{Aligned, Holding, Holding}},
		{"lost across silence", func(d *decision) { d.doubt, d.sure, d.stale = true, false, true }, words{NoHead, Slept, Slept}},
		{"no stations", func(d *decision) { d.stations, d.placed = 0, false }, words{NoStations, NoHeadset, NoHeadset}},
		{"first station", func(d *decision) { d.stations, d.placed, d.early = 1, false, true }, words{Second, NoHeadset, NoHeadset}},
		{"first revoked", func(d *decision) { d.stations, d.placed, d.early, d.answered = 1, false, true, false }, words{NoStations, NoHeadset, NoHeadset}},
		{"one at takeover", func(d *decision) { d.stations, d.placed, d.inherited = 1, false, true }, words{NoStations, NoStations, NoStations}},
		{"different room", func(d *decision) { d.placed, d.changedRoom, d.solving = false, true, true }, words{Slept, Slept, Slept}},
		{"waiting for answer", func(d *decision) { d.placed, d.answered, d.solving = false, false, true }, words{Joining, NoHeadset, NoHeadset}},
		{"remembered room", func(d *decision) { d.placed, d.answered, d.recalls = false, false, true }, words{Slept, NoHeadset, NoHeadset}},
		{"incomplete answer", func(d *decision) { d.placed = false }, words{Look, NoHeadset, NoHeadset}},
		{"moved", func(d *decision) { d.moved, d.needsLook = true, true }, words{Moved, Moved, Moved}},
		{"ambiguous", func(d *decision) { d.placement, d.needsLook = -1, true }, words{Which, NoHeadset, NoHeadset}},
		{"another mount", func(d *decision) { d.needsLook, d.roughly = true, true }, words{Glance, NoHeadset, NoHeadset}},
		{"limited survey", func(d *decision) { d.remeasure = true }, words{Remeasure, NoHeadset, NoHeadset}},
		{"poor estimate", func(d *decision) { d.needsLook = true }, words{Relook, NoHeadset, NoHeadset}},
		{"in transit", func(d *decision) { d.settled = false }, words{Joining, Joining, Joining}},
		{"survey", func(d *decision) { d.settled, d.surveying, d.surveyAge = false, true, 20.49 }, words{Joining, Joining, Joining}},
		{"long survey", func(d *decision) { d.settled, d.surveying, d.surveyAge = false, true, 20.5 }, words{Early, Early, Early}},
		{"survey needs turn", func(d *decision) {
			d.settled, d.surveying, d.surveyAge = false, true, 21
			d.sure, d.match, d.seconds = false, match.NeedMove, 4
		}, words{Turn, Early, Early}},
		{"survey needs stream", func(d *decision) {
			d.settled, d.surveying, d.surveyAge = false, true, 21
			d.sure, d.match = false, match.Rough
		}, words{Rough, Early, Early}},
		{"survey during recovery", func(d *decision) {
			d.settled, d.surveying, d.recovering = false, true, true
			d.sure, d.match = false, match.Rough
		}, words{Joining, Joining, Joining}},
		{"no pairs", func(d *decision) { d.sure, d.match = false, match.NoPoses }, words{Joining, NoHeadset, NoHeadset}},
		{"wrong heads", func(d *decision) { d.sure, d.match = false, match.Rough }, words{Rough, NoHeadset, NoHeadset}},
		{"short track", func(d *decision) { d.sure, d.match, d.seconds = false, match.NeedMove, 3.99 }, words{Joining, NoHeadset, NoHeadset}},
		{"turn", func(d *decision) { d.sure, d.match, d.seconds = false, match.NeedMove, 4 }, words{Turn, NoHeadset, NoHeadset}},
	} {
		for i, want := range c.want {
			d := decision{linked: i != 2, freshHeadset: i == 0, running: true, freshHead: true, on: true, stations: 2, answered: true, placed: true, sure: true, match: match.Good, quality: quality{settled: true}}
			c.change(&d)
			check := func(want Say) {
				t.Helper()
				if got := decide(d); got != want {
					t.Fatalf("%s column %d: got %s, want %s (%+v)", c.name, i, got, want, d)
				}
			}
			check(want)
			if d.linked {
				for _, word := range []Say{Asleep, Looking} {
					d.guide = word
					check(word)
				}
			} else {
				d.guide = Denied
				check(Denied)
				d.guide = Allow
				check(Allow)
			}
			d.rival.Aligns = "other"
			check(Other)
			d.rival.Moves = "mover"
			check(Conflict)
			d.old = true
			check(OldDriver)
		}
	}
	takeover := decision{anonymous: true, running: true, on: true, inherited: true, stations: 2, quality: quality{settled: true}}
	if decide(takeover) != Holding {
		t.Fatal("lost the inherited placement before pairing")
	}
}

func TestHeadsetPrompts(t *testing.T) {
	h := headsetInput{denied: true}
	if h.prompt() != Denied {
		t.Fatal("refusal")
	}
	h.asking = true
	if h.prompt() != Allow {
		t.Fatal("new request")
	}
	h.connect(link.Hello{})
	h.state.Awake = false
	if h.prompt() != Asleep {
		t.Fatal("sleep")
	}
	h.state.Awake = true
	for _, c := range []struct {
		steps []string
		want  Say
	}{
		{[]string{"", link.StepIdle, link.StepCheck, link.StepDone, link.StepQuiet}, ""},
		{[]string{link.StepFind, link.StepHold, link.StepWalk, link.StepOther, link.StepMore}, Looking},
	} {
		for _, step := range c.steps {
			h.state.Step = step
			if got := h.prompt(); got != c.want {
				t.Fatalf("%q: %s, want %s", step, got, c.want)
			}
		}
	}
}

type blockedRoomStore struct {
	Store
	saving, release chan struct{}
}

func (s blockedRoomStore) KeepRoom(id, room string) {
	close(s.saving)
	<-s.release
	s.Store.KeepRoom(id, room)
}

func TestFirstSaveLeavesTheFrameAndBothReadersFree(t *testing.T) {
	b := newBench(t, 53)
	b.connect()
	b.run(2, nil)
	slow := blockedRoomStore{b.a.Store, make(chan struct{}), make(chan struct{})}
	b.a.Store = slow
	saved := make(chan struct{})
	answer := b.room.Answer(*b.layout)
	go func() { b.a.Hear(answer); close(saved) }()
	select {
	case <-slow.saving:
	case <-time.After(time.Second):
		close(slow.release)
		t.Fatal("answer did not start a save")
	}
	done := make(chan struct{}, 3)
	go func() { b.a.Step(b.now + .02); done <- struct{}{} }()
	go func() { b.a.Snapshot(); done <- struct{}{} }()
	go func() { b.a.Say(); done <- struct{}{} }()
	deadline := time.After(time.Second)
	for range 3 {
		select {
		case <-done:
		case <-deadline:
			close(slow.release)
			t.Fatal("a slow save blocked another frame or a reader")
		}
	}
	close(slow.release)
	<-saved
	if b.store.Room("hs") != answer.Room {
		t.Fatal("lost the accepted room")
	}
}
