package align

import (
	"slices"
	"strings"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

func TestLayoutHistoryAfterSteamVREnds(t *testing.T) {
	b := newBench(t, 29)
	b.run(.1, nil)
	if seen, settled := b.a.OpenHouseHistory(); seen || settled {
		t.Fatal("SteamVR alone counted as a settled survey")
	}
	l := room.OfDevices(b.a.frame.Devices)
	l.From, l.Ready = room.OpenHouse, false
	b.a.House = otherOrigin{l}
	var logs []string
	b.a.Log = func(s string) {
		if strings.HasPrefix(s, "layout:") {
			logs = append(logs, s)
		}
	}
	b.connect()
	b.run(.1, nil)
	if seen, settled := b.a.OpenHouseHistory(); !seen || settled {
		t.Fatal("missed the survey behind the SteamVR list")
	}
	b.room.PushStation(1, geo.V3{.04})
	b.run(.1, nil)
	l = room.OfDevices(b.a.frame.Devices)
	l.From = room.OpenHouse
	b.a.House = otherOrigin{l}
	b.run(.1, nil)
	b.room.SetSteamVR(false)
	b.run(.1, nil)
	if seen, settled := b.a.OpenHouseHistory(); !seen || !settled || b.a.runtime != nil {
		t.Fatal("lost the survey history at shutdown")
	}
	if len(logs) != 3 || !strings.Contains(logs[0], "source steamvr, ready false, OpenHouse active true settled false, 2 stations") ||
		!strings.Contains(logs[1], "max shift 40.0 mm") || !strings.Contains(logs[2], "source openhouse, ready true") {
		t.Fatalf("sent lists: %v", logs)
	}
	for _, s := range l.Stations {
		if strings.Contains(strings.Join(logs, "\n"), s.ID) {
			t.Error("a layout log contains a station ID")
		}
	}
}

func TestLevellingAfterTheSecondStation(t *testing.T) {
	b := newBench(t, 29)
	b.room.Ceiling()
	b.connect()
	b.run(8, nil)
	answer := split(b.room.Answer(*b.layout), 0, .018, .014, 1)
	l := room.OfDevices(b.a.frame.Devices)
	start := &starting{Runtime: b.a.runtime, one: true}
	b.a.runtime = start
	b.run(.1, nil)
	b.a.Hear(answer)
	b.a.Hear(told(answer))
	b.seen = nil
	b.run(1, nil)
	b.want(Second, 100)
	start.one = false

	// The first list has a baseline error. Two later surveys refine it.
	adjust := func(by geo.V3, seconds float64) {
		renewing := b.a.Say() == Aligned
		b.room.PushStation(1, by)
		l.From, l.Ready = room.OpenHouse, false
		b.a.House = otherOrigin{l}
		b.run(seconds, func() {
			v := b.a.View()
			if !renewing && (v.Say != Joining || v.Hold.On || !v.Rough) {
				t.Fatalf("confirmed the first survey too soon: %s", v.Say)
			}
			if v.Say == Aligned && (v.Rough || !v.Hold.On || b.pc.Say != string(Aligned) || b.room.Off() >= coarseNear) {
				t.Fatalf("unconfirmed devices during a sync: %.1f mm off", b.room.Off()*1000)
			}
		})
		l = room.OfDevices(b.a.frame.Devices)
		l.From = room.OpenHouse
		b.a.House = otherOrigin{l}
		b.run(.6, nil)
		t.Logf("misfit %.1f mm, hands %.1f mm off, states %v", b.a.miss*1000, b.room.Off()*1000, b.seen)
	}
	adjust(geo.V3{.016, 0, .014}, 6)
	b.want(Aligned, 16)
	b.run(12, nil)
	adjust(geo.V3{-.0076, 0, -.0066}, 3)
	b.run(19, nil)
	adjust(geo.V3{-.0027, 0, -.0024}, 3)
	b.run(4, nil)
	b.want(Aligned, 8)
	if !slices.Equal(b.seen, []Say{Second, Joining, Aligned}) {
		t.Errorf("a small refinement restarted the sync: %v", b.seen)
	}
}

func levelling(t *testing.T) *bench {
	b := aligned(t, 62)
	l := room.OfDevices(b.a.frame.Devices)
	l.From, l.Ready = room.OpenHouse, false
	b.a.House = otherOrigin{l}
	return b
}

func TestSurveyOriginChanges(t *testing.T) {
	for _, test := range []struct {
		name string
		by   geo.Move
	}{
		{"5cm", geo.Move{Q: geo.One, P: geo.V3{.05}}},
		{"30cm", geo.Move{Q: geo.One, P: geo.V3{.30}}},
		{"171deg", geo.Move{Q: geo.Yaw(geo.Rad(171))}},
	} {
		t.Run(test.name, func(t *testing.T) {
			b := levelling(t)
			b.room.ShiftLighthouseBy(test.by)
			b.run(.02, nil)
			if v := b.a.View(); v.Say != Joining || !v.Rough || v.Hold.On || b.pc.Say != string(Joining) {
				t.Fatalf("missed a jump on the first poll: %s, held %t", v.Say, v.Hold.On)
			}
		})
	}
}

func TestSurveyTurnAtTheHand(t *testing.T) {
	b := levelling(t)
	m := &b.a.mover
	body := m.goal.Inv().At(m.body)
	q := geo.Yaw(.017)
	turn := geo.Move{Q: q, P: body.Sub(q.Rot(body))}
	// The body stays put. The hand turns 17 mm each time.
	b.room.ShiftLighthouseBy(turn)
	b.run(3.5, nil)
	b.want(Aligned, 6)
	b.room.ShiftLighthouseBy(turn)
	b.run(.02, nil)
	if b.a.Say() != Joining {
		t.Fatal("missed the turn at arm's length")
	}
}

func TestSurveyConsumesTheRemainingHandError(t *testing.T) {
	b := levelling(t)
	b.a.Hear(link.State{Room: b.a.room, Awake: true, SD: .046})
	for i := range 2 {
		b.room.ShiftLighthouseBy(geo.Move{Q: geo.One, P: geo.V3{.003}})
		b.run(1, nil)
		b.want([]Say{Aligned, Joining}[i], 5)
	}
}

func TestSurveyDriftDespiteAGlide(t *testing.T) {
	b := levelling(t)
	// Levelling can pause with plausible controller heights and then resume.
	b.run(surveyTime+1, nil)
	for mm := 1; mm <= 31; mm++ {
		b.room.ShiftLighthouseBy(geo.Move{P: geo.V3{.001}, Q: geo.One})
		b.run(.2, nil)
		if mm <= 28 && b.a.Say() != Aligned {
			t.Fatalf("lost sync at %d mm", mm)
		}
		if mm >= 30 && (b.a.Say() == Aligned || b.a.View().Hold.On || b.pc.Say == string(Aligned)) {
			t.Fatalf("missed cumulative drift at %d mm", mm)
		}
	}
	if off := b.room.Off(); off > .005 {
		t.Fatalf("the driver stopped following: %.1f mm off", off*1000)
	}
}
