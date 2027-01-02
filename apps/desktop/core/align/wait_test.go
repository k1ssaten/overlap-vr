package align

import (
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

type arriving struct {
	vr.Runtime
	count int
}

func TestConfirmEachLiveListEvenWhenTheStationsDoNotMove(t *testing.T) {
	b := newBench(t, 34)
	b.connect()
	b.run(1, nil)
	original := b.layout
	if original == nil || original.Provisional || b.pc.NoLayout {
		t.Fatal("missing current SteamVR list")
	}
	l := room.OfDevices(b.a.frame.Devices)
	l.From, l.Ready = room.OpenHouse, false
	b.a.House = otherOrigin{l}
	b.run(.5, nil)
	if b.layout == original || !b.layout.Provisional || b.layout.From != room.SteamVR {
		t.Fatal("raw geometry now belongs to an unfinished survey")
	}
	early := b.layout
	b.run(.5, nil)
	if b.layout != early {
		t.Fatal("repeated an unchanged provisional list")
	}
	b.a.House = otherOrigin{room.Layout{}}
	b.run(1, nil)
	if b.layout.Provisional || b.layout == early {
		t.Fatal("did not confirm the raw list when the survey ended")
	}
	confirmed := b.layout
	previous := b.a.layout
	b.a.layout = room.Layout{}
	b.a.tellLayout()
	b.a.tell(-1)
	if !b.pc.NoLayout {
		t.Fatal("old list survived loss of the stations")
	}
	b.a.layout = previous
	b.a.tellLayout()
	b.a.tell(-1)
	if b.pc.NoLayout || b.layout == confirmed {
		t.Fatal("did not confirm unchanged stations after a gap")
	}
}

func (r *arriving) Poll() (vr.Frame, error) {
	f, err := r.Runtime.Poll()
	n := 0
	for i, d := range f.Devices {
		if d.Kind == vr.Station {
			n++
			f.Devices[i].Valid = n <= r.count
		}
	}
	return f, err
}

func TestEachNewListGetsTimeForAColdFit(t *testing.T) {
	b := newBench(t, 41)
	b.room.Stage("four")
	r, err := b.room.SteamVR()
	if err != nil {
		t.Fatal(err)
	}
	start := &arriving{r, 2}
	b.a.Open = func() (vr.Runtime, error) { return start, nil }
	b.connect()
	b.a.Hear(link.State{Awake: true, Room: "world-1", Step: link.StepIdle, Locked: 4})
	for _, n := range []int{2, 3, 4} {
		start.count = n
		b.run(20, func() {
			if b.a.Say() == Look || b.a.Say() == StationWait {
				t.Fatalf("gave up with %d stations", n)
			}
		})
		if len(b.layout.Stations) != n || b.a.Say() != Joining || !b.a.View().Matching {
			t.Fatalf("not checking %d stations", n)
		}
	}
	b.run(11, nil)
	b.want(StationWait, 1e6)
	b.look()
	b.run(.1, nil)
	b.want(Aligned, 6)
}

func TestUnansweredSweepGetsHelpWithoutClaimingAFailure(t *testing.T) {
	b := newBench(t, 14)
	b.connect()
	b.run(2, nil)
	m := link.State{Awake: true, Room: b.a.room, Step: link.StepIdle, Stations: []link.Part{{Part: 1}, {Part: 1}}}
	for range 32 {
		b.a.Hear(m)
		b.run(1, nil)
	}
	if v := b.a.View(); v.Say != StationWait || !v.Matching || v.FailedChecks || !v.CanLook {
		t.Fatalf("no next step for a measured pair: %s", v.Say)
	}
	// Finishing another station, unlike repeating a status, is new evidence.
	m.Stations = append(m.Stations, link.Part{Part: 1})
	b.a.Hear(m)
	b.run(14, nil)
	b.want(Joining, 1e6)
	b.run(17, nil)
	b.want(StationWait, 1e6)
}

func TestOnlyCompletedMismatchesCountAgainstThisList(t *testing.T) {
	b := newBench(t, 62)
	b.connect()
	b.run(2, nil)
	state := func(look *link.Look) {
		b.a.Hear(link.State{Room: b.a.room, Awake: true, Locked: 3, Step: link.StepIdle, Look: look})
		b.run(.1, nil)
	}
	check := func(ended string) {
		state(&link.Look{On: true})
		state(&link.Look{Ended: ended})
	}
	check(link.LookNone)
	check(link.LookOff)
	state(&link.Look{Ended: link.LookOff})
	if b.a.View().FailedChecks || b.pc.FailedChecks || !b.pc.CheckingStations || b.a.Say() == Look {
		t.Fatal("counted a repeated outcome or a missed sighting")
	}
	check(link.LookOff)
	if !b.a.View().FailedChecks || !b.pc.FailedChecks || b.pc.CheckingStations || b.a.Say() != Look {
		t.Fatal("lost two separate failed checks")
	}
	b.room.PushStation(0, [3]float64{.1})
	b.run(.1, nil)
	if b.a.View().FailedChecks || b.pc.FailedChecks || !b.pc.CheckingStations || b.a.Say() != Joining {
		t.Fatal("a changed list kept old failures")
	}
}

func TestWaitingForOpenHouseWithoutAnAnswer(t *testing.T) {
	b := newBench(t, 34)
	b.connect()
	b.run(1, nil)
	l := room.OfDevices(b.a.frame.Devices)
	l.From, l.Ready = room.OpenHouse, false
	b.a.House = otherOrigin{l}
	b.a.Hear(link.State{Room: b.a.room, Awake: true, Locked: 4, Step: link.StepIdle})
	b.run(31, func() {
		if v := b.a.View(); v.Say != Early || v.Hold.On || b.pc.Say != string(Early) {
			t.Fatalf("unexpected state during a survey: %s", v.Say)
		}
	})
	if !b.a.View().SurveyDelayed {
		t.Fatal("no advice when OpenHouse never settles")
	}
	l.Ready = true
	b.a.House = otherOrigin{l}
	b.run(14, nil)
	if v := b.a.View(); v.Say != Joining || !v.Matching || v.SurveyDelayed || b.layout.From != room.OpenHouse {
		t.Fatalf("did not try the new source: %s", v.Say)
	}
	b.look()
	b.run(.1, nil)
	b.want(Aligned, 6)
}

func TestOpenHouseCannotHideTheFirstMeasurementOrRecovery(t *testing.T) {
	for _, c := range []struct {
		name    string
		locked  int
		recalls bool
		settle  bool
		want    Say
	}{
		{"never settles", 0, false, false, Look},
		{"settles after a minute", 0, false, true, Look},
		{"one measured", 1, false, false, Look},
		{"remembered room", 0, true, false, Slept},
	} {
		t.Run(c.name, func(t *testing.T) {
			b := newBench(t, 41)
			b.connect()
			b.run(1, nil)
			l := room.OfDevices(b.a.frame.Devices)
			l.From, l.Ready = room.OpenHouse, false
			b.a.House = otherOrigin{l}
			b.a.Hear(link.State{Room: b.a.room, Awake: true, Step: link.StepIdle, Locked: c.locked, Known: c.recalls})
			check := func() {
				if v := b.a.View(); v.Say != c.want || b.pc.Say != string(c.want) || v.SurveyDelayed || v.Hold.On {
					t.Fatalf("got %s on PC, %s on headset, want %s", v.Say, b.pc.Say, c.want)
				}
			}
			b.run(60, check)
			if !b.a.survey.pending() {
				t.Fatal("a survey finished without a placement")
			}
			l.Ready = c.settle
			b.a.House = otherOrigin{l}
			b.run(15, check)
			if b.a.survey.pending() == c.settle {
				t.Fatal("missed the survey outcome")
			}
		})
	}
}

func TestOpenHouseCannotHideAChangedRoomAfterSleep(t *testing.T) {
	b := aligned(t, 3)
	l := room.OfDevices(b.a.frame.Devices)
	l.From, l.Ready = room.OpenHouse, false
	b.a.House = otherOrigin{l}
	b.room.Sleep()
	b.a.Hear(link.State{Awake: false})
	b.run(1, nil)
	b.room.Wake()
	b.a.Hear(link.State{Awake: true, Locked: 2, Step: link.StepQuiet})
	b.run(4, nil)
	if !b.a.survey.pending() || !b.a.decision().changedRoom || b.a.View().Hold.On || b.pc.Say != string(Slept) {
		t.Fatal("the old room cannot be confirmed in a new world")
	}
	b.want(Slept, 1e9)
}

func TestTwoFailedChecksWaitForOpenHouse(t *testing.T) {
	b := newBench(t, 62)
	b.connect()
	b.run(2, nil)
	l := room.OfDevices(b.a.frame.Devices)
	l.From, l.Ready = room.OpenHouse, false
	b.a.House = otherOrigin{l}
	m := link.State{Room: b.a.room, Awake: true, Locked: 2, Step: link.StepIdle}
	for range 2 {
		m.Look = &link.Look{On: true}
		b.a.Hear(m)
		b.run(.1, nil)
		m.Look = &link.Look{Ended: link.LookOff}
		b.a.Hear(m)
		b.run(.1, nil)
	}
	b.run(31, func() {
		if v := b.a.View(); v.Say != Early || v.FailedChecks || b.pc.Say != string(Early) {
			t.Fatal("asked for another measurement before OpenHouse settled")
		}
	})
	if b.a.failedChecks != 2 || !b.a.View().SurveyDelayed {
		t.Fatal("expected two completed checks and advice for a slow survey")
	}
}

func TestARepeatNeedsNewMeasuredStationsAfterAConflict(t *testing.T) {
	b := newBench(t, 124)
	b.connect()
	b.run(2, nil)
	tell := func(sweep uint64, locked int, l *link.Look) {
		b.a.Hear(link.State{Room: b.a.room, Awake: true, Locked: locked, Sweep: sweep, Step: link.StepIdle, Look: l})
		b.run(.1, nil)
	}
	fail := func(sweep uint64) {
		tell(sweep, 2, &link.Look{On: true})
		tell(sweep, 2, &link.Look{Ended: link.LookOff})
	}
	fail(1)
	fail(1)
	tell(1, 2, nil)
	tell(2, 0, nil)
	if b.pc.MeasuredAgain || b.a.View().MeasuredAgain {
		t.Fatal("an interruption or the start of a new sweep is not a new pair")
	}
	tell(2, 2, nil)
	fail(2)
	fail(2)
	if !b.pc.MeasuredAgain || !b.pc.FailedChecks || !b.a.View().FailedAgain {
		t.Fatal("the second mismatch would suggest measuring for the third time")
	}
	b.room.PushStation(0, [3]float64{.2})
	b.run(.1, nil)
	if b.pc.MeasuredAgain || b.a.View().MeasuredAgain {
		t.Fatal("reused a mismatch for another layout")
	}
}

func TestWakeStatusChangesBeforeAnyStationIsVisible(t *testing.T) {
	b := newBench(t, 123)
	b.connect()
	enabled, waking := true, true
	b.a.StationPower = func() (bool, bool) { return enabled, waking }
	b.a.tell(-1)
	if !b.pc.Waking || !b.pc.Power || !b.pc.NoLayout {
		t.Fatal("no wake signal before the first station")
	}
	waking = false
	b.a.tell(-1)
	if b.pc.Waking || !b.pc.Power {
		t.Fatal("wake did not finish")
	}
	enabled = false
	b.a.tell(-1)
	if b.pc.Waking || b.pc.Power {
		t.Fatal("switch stayed on after disabling power control")
	}
}

func TestRejectedSweepBelongsToOneConfirmedList(t *testing.T) {
	b := newBench(t, 142)
	b.connect()
	b.run(2, nil)
	id := b.layout.ListID
	tell := func(sweep, rejected uint64) {
		b.a.Hear(link.State{Room: b.a.room, Awake: true, Locked: 2, Sweep: sweep, Step: link.StepIdle, RejectedList: rejected, Hint: "accuracy"})
		b.run(.1, nil)
	}
	tell(1, id)
	tell(1, id)
	if id == 0 || !b.pc.FailedChecks || !b.a.View().LowAccuracy || b.a.View().FailedAgain || b.a.Say() != Look {
		t.Fatal("a complete rejected sweep remained busy or counted twice")
	}
	tell(2, 0)
	if b.pc.FailedChecks || !b.pc.CheckingStations {
		t.Fatal("a new survey has not finished yet")
	}
	tell(2, id)
	if !b.pc.FailedChecks || !b.a.View().FailedAgain {
		t.Fatal("missed the fresh measurement")
	}
	b.room.PushStation(0, [3]float64{.2})
	b.run(.1, nil)
	tell(2, id)
	if b.layout.ListID == id || b.pc.FailedChecks || b.a.View().LowAccuracy || b.a.View().FailedAgain {
		t.Fatal("believed a late rejection from the previous list")
	}
}

// A rigid move of both stations during a restart leaves their relative poses unchanged.
func TestRestartAfterListWithdrawal(t *testing.T) {
	for _, scenario := range []string{"ordinary", "provisional", "sweep", "withdraw", "cancel", "reconnect"} {
		t.Run(scenario, func(t *testing.T) {
			b := newBench(t, 34)
			b.connect()
			b.run(2, nil)
			if scenario == "provisional" {
				l := room.OfDevices(b.a.frame.Devices)
				l.From, l.Ready = room.OpenHouse, false
				b.a.House = otherOrigin{l}
				b.run(.1, nil)
				if !b.layout.Provisional {
					t.Fatal("expected a provisional list")
				}
			}
			answer := b.room.Answer(*b.layout)
			answer.Revision, answer.TrackingSD, answer.SurveySD = 1, .006, .005
			b.a.Hear(answer)
			state := link.State{Room: answer.Room, Awake: true, Step: link.StepIdle, Locked: 2, Revision: 1, SD: .006}
			state.Sweep = 1
			b.a.Hear(state)
			b.run(6, nil)
			b.room.SetSteamVR(false)
			b.run(1, nil)
			if !b.pc.NoLayout {
				t.Fatal("restart did not withdraw the list")
			}
			switch scenario {
			case "sweep":
				state.Sweep++
				state.SD = 0
				b.a.Hear(state)
			case "withdraw", "cancel", "reconnect":
				b.a.Hear(link.Answer{Room: answer.Room, Revision: 2})
				if scenario == "reconnect" {
					b.a.Hear(link.Closed{})
					b.connect()
					b.a.Hear(link.Answer{Room: answer.Room, Revision: 3})
				}
				b.a.Hear(answer) // delayed on the same link, or older than the repeated withdrawal
			}
			if scenario == "sweep" || scenario == "withdraw" {
				for i := range 2 {
					b.room.PushStation(i, [3]float64{.25})
				}
			}
			b.a.House = noSource{}
			b.room.SetSteamVR(true)
			if scenario == "ordinary" {
				b.run(8, nil)
				b.want(Aligned, 6)
				return
			}
			b.run(8, func() {
				if b.a.answer != nil || b.a.View().Say == Aligned || b.pc.Say == string(Aligned) {
					t.Fatal("the new list revived an abandoned answer")
				}
			})
			if scenario == "cancel" {
				answer.Revision = 3
				b.a.Hear(answer)
				b.run(2, nil)
				b.want(Aligned, 6)
			}
		})
	}
}

func TestCurrentRejectionRetiresAnEarlierAnswer(t *testing.T) {
	b := aligned(t, 34)
	answer := b.room.Answer(*b.layout)
	answer.Revision = 2
	b.a.Hear(answer)
	state := link.State{Room: answer.Room, Awake: true, Locked: 2, Revision: 1, RejectedList: b.layout.ListID}
	b.a.Hear(state)
	state.Revision, state.RejectedList = 2, b.layout.ListID+1
	b.a.Hear(state)
	b.run(.1, nil)
	b.want(Aligned, 6)
	state.RejectedList = b.layout.ListID
	b.a.Hear(state)
	b.a.Hear(answer)
	b.run(.1, nil)
	if b.a.answer != nil || !b.a.View().FailedChecks || !b.pc.FailedChecks || b.pc.Say == string(Aligned) {
		t.Fatal("ignored a rejection for the current list")
	}
	answer.Revision++
	b.a.Hear(answer)
	b.run(.1, nil)
	b.want(Aligned, 6)
}

// A new origin needs a fresh placement. Looking around cannot repair a rejected list.
func TestRejectionAfterSleepTakesPrecedenceOverRecovery(t *testing.T) {
	b := aligned(t, 34)
	b.room.Sleep()
	b.a.Hear(link.State{Awake: false})
	b.run(1, nil)
	b.room.Wake()
	b.a.Hear(link.State{Awake: true, Locked: 2, Step: link.StepQuiet})
	b.run(4, nil)
	for _, sweep := range []uint64{1, 2} {
		m := link.State{Awake: true, Room: b.a.room, Locked: 2, Sweep: sweep, Step: link.StepIdle}
		b.a.Hear(m)
		b.run(.3, nil)
		if b.a.Say() != Slept || b.pc.Say != string(Slept) || b.pc.FailedChecks {
			t.Fatal("recovery should remain visible until the current measurement is rejected")
		}
		m.RejectedList = b.layout.ListID
		b.a.Hear(m)
		b.run(.3, nil)
		v := b.a.View()
		if v.Say != Look || !v.FailedChecks || v.FailedAgain != (sweep == 2) ||
			b.pc.Say != string(Look) || !b.pc.FailedChecks || b.pc.MeasuredAgain != (sweep == 2) {
			t.Errorf("sweep %d: page %v, headset %v, repeated %v", sweep, v.Say, b.pc.Say, b.pc.MeasuredAgain)
		}
		b.streamOnly(2, func() {
			if b.a.Say() != Look || b.pc.Say != string(Look) {
				t.Fatal("a gap in head poses hid the completed rejection")
			}
		})
	}
}

// The headset finished before SteamVR started. It has the pictures but no answer yet.
func TestLateAnswerWaitsThroughLevelling(t *testing.T) {
	for _, oldRoom := range []string{"", "earlier"} {
		t.Run("previous="+oldRoom, func(t *testing.T) {
			b := newBench(t, 34)
			b.store.rooms["hs"] = oldRoom
			b.run(.1, nil)
			b.connect()
			b.a.Hear(link.State{Awake: true, Room: "world-1", Step: link.StepIdle, Locked: 2, Sweep: 1})
			l := room.OfDevices(b.a.frame.Devices)
			l.From, l.Ready = room.OpenHouse, false
			b.a.House = otherOrigin{l}
			check := func() {
				v := b.a.View()
				if v.Say != Joining || !v.Matching || v.Hold.On || b.pc.Say != string(Joining) || !b.pc.CheckingStations {
					t.Fatalf("unanswered pair: %s, matching %t, headset %s, checking %t", v.Say, v.Matching, b.pc.Say, b.pc.CheckingStations)
				}
			}
			b.run(1, check)
			if !b.layout.Provisional || !b.a.survey.pending() {
				t.Fatal("expected a raw list")
			}
			b.room.PushStation(0, [3]float64{.006})
			b.room.Stream(false)
			b.run(2, check)
			b.room.Stream(true)
			b.run(2, check)
			l = room.OfDevices(b.a.frame.Devices)
			l.From, l.Ready = room.OpenHouse, true
			b.a.House = otherOrigin{l}
			b.run(7, check)
			if b.layout.Provisional || b.a.survey.pending() {
				t.Fatal("expected a confirmed list")
			}
			b.look()
			b.run(.1, nil)
			b.want(Aligned, 6)
		})
	}
}

func TestLateAnswerRejected(t *testing.T) {
	b := newBench(t, 34)
	b.store.rooms["hs"] = "earlier"
	b.connect()
	m := link.State{Awake: true, Room: "world-1", Step: link.StepIdle, Locked: 2}
	b.a.Hear(m)
	b.run(1, nil)
	b.want(Joining, 1e9)
	m.RejectedList = b.layout.ListID
	b.a.Hear(m)
	b.run(.1, nil)
	if b.a.Say() != Look || !b.a.View().FailedChecks || b.pc.CheckingStations || !b.pc.FailedChecks {
		t.Fatal("the rejected fit hid the next step")
	}
}

func TestLateAnswerCannotWaitForEver(t *testing.T) {
	b := newBench(t, 34)
	b.store.rooms["hs"] = "earlier"
	b.connect()
	b.a.Hear(link.State{Awake: true, Room: "world-1", Step: link.StepIdle, Locked: 2})
	for i := range 4 {
		b.room.PushStation(0, [3]float64{.006})
		b.run(8, nil)
		if i < 3 {
			b.want(Joining, 1e9)
		}
	}
	b.want(Slept, 1e9)
	if b.pc.CheckingStations || b.pc.Say != string(Slept) {
		t.Fatal("list corrections hid recovery")
	}
}

// A restarted desktop can receive the first poses before the station count
// and the answer that the headset sends for the new connection.
func TestWaitForReturningHeadset(t *testing.T) {
	b := aligned(t, 34)
	answer := *b.a.answer
	b.room.SetSteamVR(false)
	b.room.SetSteamVR(true)
	b.start()
	b.run(.5, nil)
	b.connect()
	if v := b.a.View(); v.Say != Joining {
		t.Fatalf("connected before the next driver frame: %s", v.Say)
	}
	b.run(.1, func() {
		if b.a.Say() != Joining || b.pc.Say != string(Joining) || b.a.View().Hold.On {
			t.Fatalf("waiting for the first state: %s, headset %s", b.a.Say(), b.pc.Say)
		}
	})
	state := link.State{Awake: true, Room: answer.Room, Step: link.StepIdle}
	b.a.Hear(state)
	b.run(.1, nil)
	b.want(Look, 1e9) // the headset really has no stations
	b.a.Hear(answer)
	b.run(5, nil)
	b.want(Aligned, 6)
}
