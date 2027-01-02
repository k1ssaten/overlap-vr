package align

import (
	"errors"
	"fmt"
	"math"
	"slices"
	"strings"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/sim"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

type store struct {
	offsets       map[string]match.Offset
	rooms         map[string]string
	provisional   uint64
	numbers       map[string]int
	parts, chosen map[string]string
}

func (*store) KeepStreamer(string) {}
func (s *store) Offset(k string) *match.Offset {
	if o, ok := s.offsets[k]; ok {
		return &o
	}
	return nil
}
func (s *store) KeepOffset(k string, o match.Offset) { s.offsets[k] = o }
func (s *store) Room(h string) string                { return s.rooms[h] }
func (s *store) KeepRoom(h, r string)                { s.rooms[h] = r }
func (*store) Local(string, string) (bool, bool)     { return false, false }
func (*store) KeepLocal(string, string, bool)        {}

func (s *store) ProvisionalSession() uint64            { return s.provisional }
func (s *store) KeepProvisionalSession(session uint64) { s.provisional = session }

func (s *store) Numbers() map[string]int                       { return s.numbers }
func (s *store) KeepNumbers(all map[string]int)                { s.numbers = all }
func (s *store) Parts() (map[string]string, map[string]string) { return s.parts, s.chosen }
func (s *store) KeepParts(parts, chosen map[string]string) error {
	s.parts, s.chosen = parts, chosen
	return nil
}

func (*store) Heights(string) room.Heights                      { return room.Heights{} }
func (*store) ReplaceHeights(string, room.Heights) room.Heights { return room.Heights{} }

// bench runs an aligner in a simulated room, with a time of its own.
type bench struct {
	t      *testing.T
	now    float64
	room   *sim.Room
	a      *Aligner
	store  *store
	layout *link.Layout
	pc     link.PCState
	seen   []Say
}

func newBench(t *testing.T, seed uint64) *bench {
	b := &bench{t: t, now: 100, store: &store{offsets: map[string]match.Offset{}, rooms: map[string]string{}}}
	b.room = sim.New(seed, func() float64 { return b.now })
	b.start()
	return b
}

// start makes a new aligner, as after a start of the app.
func (b *bench) start() {
	b.layout = nil
	b.a = New()
	b.a.Open, b.a.Store = b.room.SteamVR, b.store
	b.a.Log = func(s string) { b.t.Logf("%7.2f  %s", b.now, s) }
	b.a.HeadsetTime = func() (float64, bool) { return 0, true }
	b.a.Send = func(v any) {
		switch m := v.(type) {
		case link.Layout:
			b.layout = &m
		case link.PCState:
			b.pc = m
		}
	}
}

func (b *bench) connect() {
	b.a.Hear(link.Connected{Hello: link.Hello{ID: "hs", Model: "PICO Space Pro", App: "1.0.0"}})
}

func (b *bench) look() { b.a.Hear(b.room.Answer(*b.layout)) }

// run goes on for some seconds and calls each after every step.
func (b *bench) run(seconds float64, each func()) {
	for end := b.now + seconds; b.now < end; {
		from := b.now
		b.now += 0.02
		if name, p := b.room.HeadsInHeadset(from, b.now); len(p) > 0 {
			b.a.Hear(link.Heads{Room: name, Poses: p})
		}
		b.a.Step(b.now)
		if s := b.a.View().Say; len(b.seen) == 0 || b.seen[len(b.seen)-1] != s {
			b.seen = append(b.seen, s)
		}
		if each != nil {
			each()
		}
	}
}

func (b *bench) want(s Say, mm float64) {
	b.t.Helper()
	off := b.room.Off() * 1000
	b.t.Logf("%7.2f  hands, hip and feet are %.1f mm off", b.now, off)
	if got := b.a.View().Say; got != s || off > mm {
		b.t.Errorf("%s, %.1f mm off; not %s and at most %.0f mm", got, off, s, mm)
	}
}

func TestFromTheFirstStartToTheAlignment(t *testing.T) {
	for seed := range uint64(6) {
		b := newBench(t, seed)
		b.run(1, nil)
		b.want(NoHeadset, 1e9)
		b.connect()
		b.run(3, nil)
		b.want(Look, 1e9)
		if b.layout == nil || len(b.layout.Stations) != 2 || b.layout.Stations[0].Channel != 3 {
			t.Fatalf("layout %+v", b.layout)
		}
		b.a.Hear(link.State{Awake: true, Step: link.StepHold})
		b.run(1, nil)
		b.want(Looking, 1e9)
		b.look()
		b.a.Hear(link.State{Awake: true, Step: link.StepDone})
		b.run(10, nil)
		b.want(Aligned, 5)
		if b.pc.Say != string(Aligned) || b.pc.Near <= 0 {
			t.Errorf("the headset hears %+v", b.pc)
		}
		b.run(40, nil)
		b.want(Aligned, 3)
		if len(b.store.offsets) != 1 {
			t.Error("nothing was learned")
		}
	}
}

// aligned has gone through the first alignment.
func aligned(t *testing.T, seed uint64) *bench {
	b := newBench(t, seed)
	b.connect()
	b.run(2, nil)
	b.look()
	b.run(30, nil)
	b.want(Aligned, 4)
	return b
}

func TestARecenterIsFollowedWithinSeconds(t *testing.T) {
	b := aligned(t, 1)
	b.room.Recenter()
	t0, back := b.now, math.Inf(1)
	b.run(12, func() {
		if back > 1e6 && b.room.Off() < 0.03 {
			back = b.now - t0
		}
	})
	t.Logf("within 3 cm after %.1f s", back)
	if back > 4 {
		t.Error("too late")
	}
	b.want(Aligned, 6)
}

func TestTheWholeLighthouseWorldMayMove(t *testing.T) {
	b := aligned(t, 2)
	b.room.ShiftLighthouse()
	b.run(1.2, nil)
	b.want(Aligned, 5)
}

func TestAfterSleepTheUserMustLookAgain(t *testing.T) {
	b := aligned(t, 3)
	b.room.Sleep()
	b.a.Hear(link.State{Awake: false})
	b.run(5, nil)
	b.want(Asleep, 1e9)
	b.room.Wake()
	b.a.Hear(link.State{Awake: true})
	b.run(5, nil)
	b.want(Slept, 1e9)
	// The headset's world begins at the head, 1.4 m above the floor.
	floor := -1.4
	b.a.Hear(link.State{Awake: true, Step: link.StepQuiet, Floor: &floor, Places: []link.Placed{{ID: b.layout.Stations[1].ID, Q: geo.One}, {Q: geo.One, P: geo.V3{1}}}})
	b.run(1, nil)
	b.want(Slept, 1e9)
	if v := b.a.View(); v.Hold.On {
		t.Error("the devices are said to be in their places in another world")
	} else if n := slices.IndexFunc(v.Things, func(d Thing) bool { return d.ID == b.layout.Stations[1].ID }); v.Things[n].Headset == nil {
		t.Error("a measured station is not in the picture")
	} else if d := v.Things[len(v.Things)-1]; d.Kind != "station" || d.Headset.P != (geo.V3{1, 1.4}) || !v.Floor || d.SteamVR != nil {
		t.Errorf("a station without a name: %+v", d)
	}
	b.look()
	b.a.Hear(link.State{Awake: true, Step: link.StepDone})
	b.run(5, nil)
	b.want(Aligned, 6)
	for _, d := range b.a.View().Things {
		if d.Kind == "station" && (d.OffMM <= 0 || d.OffMM > 15) {
			t.Errorf("station %s is %.1f mm off in the picture", d.ID, d.OffMM)
		}
	}
}

// OpenHouse counts from a station under the ceiling, and the headset from where the head was at the start. So before the
// alignment SteamVR has the controllers under the floor, and the picture must say so.
func TestThePictureStandsOnTheRealFloor(t *testing.T) {
	for seed := range uint64(8) {
		b := newBench(t, seed)
		b.room.Ceiling()
		b.connect()
		b.run(0.6, nil)
		if v := b.a.View(); !v.Floor || !v.Rough || v.Me == nil || v.Me.P[1] < 1.4 || v.Me.P[1] > 1.8 {
			t.Fatalf("by the heads alone: floor %v, rough %v, head %+v", v.Floor, v.Rough, v.Me)
		}
		b.run(3, nil)
		b.want(Look, 1e9)
		v := b.a.View()
		for _, d := range v.Things {
			if d.Headset != nil || d.SteamVR == nil {
				t.Fatalf("%s: a place that nobody has measured, or none in SteamVR", d.Kind)
			}
			if y := d.SteamVR.P[1]; d.Kind == "station" && math.Abs(y) > 0.2 || d.Kind != "station" && (y > -0.9 || y < -2.6) {
				t.Errorf("%s at a height of %.2f m", d.Kind, y)
			}
		}
		b.a.Hear(link.State{Awake: true, Step: link.StepOther, Places: b.room.Answer(*b.layout).Stations[:1]})
		b.run(0.1, nil)
		if v = b.a.View(); math.Abs(v.Lower-2.35) > 0.15 || math.Abs(v.Turned) < 5 {
			t.Errorf("SteamVR is said to be %.2f m too low and turned by %.0f degrees", v.Lower, v.Turned)
		}
		b.look()
		b.a.Hear(link.State{Awake: true, Step: link.StepDone})
		b.run(10, nil)
		b.want(Aligned, 5)
		v = b.a.View()
		for _, d := range v.Things {
			if d.Kind == "station" && math.Abs(d.Headset.P[1]-2.375) > 0.06 {
				t.Errorf("a station under the ceiling is drawn at %.2f m", d.Headset.P[1])
			}
		}
		if v.Rough || math.Abs(v.Lower) > 0.02 {
			t.Errorf("after the alignment: rough %v, %.3f m too low", v.Rough, v.Lower)
		}
	}
}

func TestAStationThatWasPushedIsNoticed(t *testing.T) {
	b := aligned(t, 4)
	a, c := b.a.layout.Stations[0].Pose.P, b.a.layout.Stations[1].Pose.P
	unit := func(v geo.V3) geo.V3 { return v.Mul(1 / v.Len()) }
	line := unit(c.Sub(a))
	for name, way := range map[string]geo.V3{
		"to the other one": line,
		// The distance between the stations stays the same.
		"to the side": unit(line.Cross(geo.V3{0, 1, 0})),
		"up":          {0, 1, 0},
	} {
		t.Run(name, func(t *testing.T) {
			b := aligned(t, 4)
			// SteamVR learns the new place, the headset still has the old one
			b.room.PushStation(0, way.Mul(0.10))
			b.run(2, nil)
			b.want(Moved, 1e9)
			b.look()
			b.run(3, nil)
			b.want(Aligned, 5)
		})
	}
}

func TestSteamVRMayEndAndStartAgain(t *testing.T) {
	b := aligned(t, 5)
	b.room.SetSteamVR(false)
	b.run(3, nil)
	b.want(NoSteamVR, 1e9)
	b.room.Recenter()
	b.room.SetSteamVR(true)
	b.run(9, nil)
	b.want(Aligned, 6)
}

func TestARestartOfTheAppNeedsNoNewLook(t *testing.T) {
	b := aligned(t, 6)
	b.start()
	// The devices stay in their places all the time.
	stay := func() {
		if off := b.room.Off(); off > 0.01 {
			t.Fatalf("%.2f: off by %.0f mm", b.now, off*1e3)
		}
	}
	b.run(2, stay)
	b.connect()
	b.run(0.5, stay)
	b.look() // the headset app sends its last answer to each new link
	b.run(6, stay)
	b.want(Aligned, 5)
}

func TestOnlyOneProgramMovesTheDevices(t *testing.T) {
	b := aligned(t, 7)
	b.a.Rivals = func() Rival { return Rival{Aligns: "LHSync"} }
	b.run(3, nil)
	b.want(Other, 1e9)
	if b.room.Off() < 0.02 {
		t.Error("the devices are still moved")
	}
	b.a.Rivals = func() Rival { return Rival{Moves: "Space Calibrator"} }
	b.run(3, nil)
	b.want(Conflict, 1e9)
	b.a.Rivals = func() Rival { return Rival{} }
	b.run(3, nil)
	b.want(Aligned, 5)
}

func TestSmallCorrectionsAreSlow(t *testing.T) {
	b := aligned(t, 8)
	a := b.room.Answer(*b.layout)
	for i := range a.Stations {
		a.Stations[i].P[0] += 0.02
	}
	b.a.Hear(a)
	last, fastest := b.room.Off(), 0.0
	b.run(6, func() {
		off := b.room.Off()
		fastest = max(fastest, math.Abs(off-last)/0.02)
		last = off
	})
	t.Logf("%.1f mm off, fastest change %.0f mm/s", last*1000, fastest*1000)
	if last < 0.015 || fastest > 0.03 {
		t.Error("the correction is missing or too quick")
	}
}

func TestWhatIsMissingIsSaid(t *testing.T) {
	b := newBench(t, 9)
	b.a.Open = func() (vr.Runtime, error) { return nil, vr.ErrVersion }
	b.run(1, nil)
	b.want(OldDriver, 1e9)
	b.a.Open = b.room.SteamVR
	b.a.Hear(link.Asking{Name: "x"})
	b.run(3, nil)
	b.want(Allow, 1e9)
	b.a.Hear(link.Closed{Err: link.Refused{Why: link.ByUser}})
	b.run(1, nil)
	b.want(Denied, 1e9)
	b.connect()
	b.a.Hear(link.Closed{Err: errors.New("gone")})
	b.run(1, nil)
	b.want(NoHeadset, 1e9)
}

func TestTheBetterSourceOfTheStationsIsUsed(t *testing.T) {
	b := aligned(t, 10)
	b.a.House = house{b}
	b.run(1, nil)
	if v := b.a.View(); v.From != room.OpenHouse || v.Stations != 2 || b.layout.From != room.OpenHouse {
		t.Errorf("%+v", v)
	}
	b.want(Aligned, 5)
}

type house struct{ b *bench }

func (h house) Layout() (room.Layout, bool) {
	r, _ := h.b.room.SteamVR()
	f, _ := r.Poll()
	l := room.OfDevices(f.Devices)
	l.From = room.OpenHouse
	for i := range l.Stations {
		l.Stations[i].Sigma = 0.002
	}
	return l, true
}

func TestTheLogHasTheNumbersBehindAnAlignment(t *testing.T) {
	b := newBench(t, 3)
	var lines []string
	b.a.Log = func(s string) { lines = append(lines, s) }
	count := func(start string) (n int, last string) {
		for _, l := range lines {
			if strings.HasPrefix(l, start) {
				n, last = n+1, l
			}
		}
		return n, last
	}
	b.connect()
	b.run(2, nil)
	if n, _ := count("move:"); n != 0 {
		t.Error("a move before there is one")
	}
	b.look()
	b.run(50, nil)
	if n, line := count("SteamVR head source"); n != 1 || !strings.Contains(line, "sim PICO Space Pro") {
		t.Errorf("expected one source for the session, got %d: %q", n, line)
	}
	for _, start := range []string{"heads good:", "stations: listed by steamvr", "move:"} {
		if n, last := count(start); n < 3 || n > 8 {
			t.Errorf("%q: %d lines in 50 s", start, n)
		} else {
			t.Log(last)
		}
	}
	var x, y, z float64
	_, last := count("move:")
	if _, err := fmt.Sscanf(last, "move: %f %f %f mm", &x, &y, &z); err != nil {
		t.Fatal(err)
	}
	if m, _ := b.a.runtime.Moved(); m.P.Dist(geo.V3{x / 1e3, y / 1e3, z / 1e3}) > 0.003 {
		t.Errorf("the log says %q, the driver has %v", last, m.P)
	}
	before, _ := count("heads")
	b.run(600, nil)
	if n, _ := count("heads"); n-before < 8 || n-before > 14 {
		t.Errorf("%d lines in 10 quiet minutes", n-before)
	}
	for _, l := range lines {
		for _, s := range b.layout.Stations {
			if strings.Contains(l, s.ID) {
				t.Errorf("a serial number in %q", l)
			}
		}
	}
}

func TestEmptyAnswerWithdrawsPlacementImmediately(t *testing.T) {
	b := aligned(t, 20)
	b.a.Hear(link.Answer{Room: b.a.room})
	if v := b.a.View(); v.Ways != 0 || v.Found != 0 {
		t.Fatalf("withdrawn answer still shown: %+v", v)
	}
	b.run(0.1, nil)
	b.want(Look, 5)
}

func TestSteamRestartWhileFrozenCannotReuseAnEarlierRecenter(t *testing.T) {
	b := aligned(t, 21)
	b.room.Recenter()
	b.run(8, nil)
	b.want(Aligned, 6)
	b.frozen(1, nil)
	b.room.SetSteamVR(false)
	b.frozen(3, nil)
	b.room.Recenter()
	b.room.SetSteamVR(true)
	b.frozen(4, nil)
	if b.a.View().Hold.On {
		t.Fatal("sent the old world's move to the new driver")
	}
	b.connect()
	b.look()
	b.run(8, nil)
	b.want(Aligned, 6)
}

func TestSameRoomReconnectKeepsTheUsersChoice(t *testing.T) {
	b := inAlikeRoom(t, 22, 2, 1, 700, nil)
	if !b.a.Refuse() {
		t.Fatal("no other placement")
	}
	b.run(12, nil)
	b.want(Aligned, 6)
	b.frozen(3, nil)
	b.connect()
	b.look()
	b.run(12, func() {
		if off := b.room.Off(); off > 0.01 {
			t.Fatalf("reconnect moved the devices by %.0f mm", off*1000)
		}
	})
	b.want(Aligned, 6)
}

func TestNoFitFromTwoOldTracksAfterDisconnection(t *testing.T) {
	b := newBench(t, 20)
	b.connect()
	b.run(0.6, nil)
	b.look()
	b.run(0.56, nil) // too short for a fit
	b.frozen(3, nil)
	if b.a.View().Hold.On {
		t.Fatal("started moving the devices after the link was lost")
	}
}

type otherOrigin struct{ l room.Layout }

func (o otherOrigin) Layout() (room.Layout, bool) { return o.l, true }

func TestOpenHouseAndSteamVRCanUseDifferentOrigins(t *testing.T) {
	b := aligned(t, 24)
	l := room.OfDevices(b.a.frame.Devices)
	l.From = room.OpenHouse
	shift := geo.Move{Q: geo.Yaw(1.2), P: geo.V3{0.8, 0.1, -0.4}}
	for i := range l.Stations {
		l.Stations[i].Pose = shift.Of(l.Stations[i].Pose)
	}
	b.a.House = otherOrigin{l}
	check := func() {
		if off := b.room.Off(); off > 0.006 {
			t.Fatalf("changed origin: %.0f mm off", off*1000)
		}
	}
	b.run(1, check)
	if b.a.View().From != room.OpenHouse {
		t.Fatal("the better layout was discarded")
	}
	b.room.ShiftLighthouse()
	b.frozen(1, check)
	b.a.House = noSource{}
	b.frozen(1, check)
}

func TestUnlistedStationsCannotSupplyAnAlignment(t *testing.T) {
	b := aligned(t, 25)
	for _, name := range []string{"", "unknown", b.layout.Stations[0].ID} {
		m := b.room.Answer(*b.layout)
		m.Stations[1].ID = name
		m.Stations[0].P[0] += 0.4
		b.a.Hear(m)
		b.run(1, nil)
		b.want(Look, 6)
	}
}

func TestSmallRecentersWithBothHeadsDoNotWaitForOldPosesToExpire(t *testing.T) {
	b := aligned(t, 31)
	for _, by := range []geo.Move{{Q: geo.One, P: geo.V3{0.02}}, {Q: geo.Yaw(geo.Rad(1))}} {
		b.room.RecenterBy(by)
		b.run(7, nil)
		b.want(Aligned, 5)
	}
}

type failedWrite struct{ vr.Runtime }

func (failedWrite) Move(geo.Move, bool) error { return vr.ErrEnded }

func TestLostDriverWriteWithdrawsSuccess(t *testing.T) {
	b := aligned(t, 32)
	b.a.runtime = failedWrite{b.a.runtime}
	b.run(0.02, nil)
	if v := b.a.View(); v.Say != NoSteamVR || v.SteamVR || v.Hold.On || b.pc.Say != string(NoSteamVR) {
		t.Fatalf("after rejected write: %+v", v)
	}
	b.run(7, nil)
	b.want(Aligned, 6)
}

func TestGuideComesBeforeStreaming(t *testing.T) {
	b := newBench(t, 33)
	b.connect()
	b.room.SetSteamVR(false)
	for _, step := range []string{link.StepFind, link.StepHold, link.StepWalk, link.StepOther, link.StepMore, link.StepQuiet} {
		b.a.Hear(link.State{Awake: true, Step: step})
		b.run(0.02, nil)
		want := Looking
		if step == link.StepQuiet {
			want = NoSteamVR
		}
		if b.a.View().Say != want || b.pc.Say != string(want) {
			t.Fatalf("%s: %+v", step, b.pc)
		}
	}
	b.a.Hear(link.State{Awake: true, Step: link.StepDone})
	b.run(0.02, nil)
	b.want(NoSteamVR, 1e9)
}

func TestOneMatchedStationCannotStartMovingDevices(t *testing.T) {
	b := newBench(t, 34)
	b.connect()
	b.run(10, nil)
	a := b.room.Answer(*b.layout)
	a.Stations = a.Stations[:1]
	a.Others = nil
	b.a.Hear(a)
	b.run(1, nil)
	if v := b.a.View(); v.Hold.On || v.Say == Aligned || v.Ways != 0 || b.a.placed {
		t.Fatalf("one station: %+v", v)
	}
}

func TestRivalTakesOverOnTheNextPose(t *testing.T) {
	b := aligned(t, 35)
	b.a.Rivals = func() Rival { return Rival{Aligns: "LHSync"} }
	b.run(0.02, nil)
	if _, on := b.a.runtime.Moved(); on || b.a.View().Say != Other {
		t.Fatal("two orders on the same frame")
	}
}

func TestUncertainMeasurementCannotReplaceTheLastMove(t *testing.T) {
	b := aligned(t, 116)
	m := b.room.Answer(*b.layout)
	m.SD = 0.5
	for i := range m.Stations {
		m.Stations[i].P[0] += 0.6
	}
	b.a.Hear(m)
	b.run(1, nil)
	b.want(Look, 5)
	if b.a.View().Hold.On {
		t.Error("confirmed a rejected measurement")
	}
	b.look()
	b.run(1, nil)
	b.want(Aligned, 5)
}

func TestSilenceCannotConfirmAnInvalidPlacement(t *testing.T) {
	for _, fault := range []string{"station moved", "answer withdrawn", "new room"} {
		t.Run(fault, func(t *testing.T) {
			b := aligned(t, 111)
			want := NoHeadset
			switch fault {
			case "station moved":
				b.room.PushStation(1, geo.V3{0.35})
				want = Moved
			case "answer withdrawn":
				b.a.Hear(link.Answer{Room: b.a.room})
			case "new room":
				b.a.Hear(link.State{Room: "next", Awake: true})
				want = Slept
			}
			b.frozen(2, nil)
			b.want(want, 5)
			if b.a.View().Hold.On {
				t.Error("last command shown as a confirmed placement")
			}
		})
	}
}

func TestConfirmedRecenterWithdrawsTheOldFit(t *testing.T) {
	for _, seed := range []uint64{105, 572} {
		b := aligned(t, seed)
		b.room.RecenterBy(geo.Move{Q: geo.Yaw(1), P: geo.V3{0.4, 0, -0.2}})
		b.run(0.12, nil)
		b.run(5, func() {
			if v := b.a.View(); b.room.Off() > 0.03 && (v.Say == Aligned || v.Hold.On) {
				t.Fatalf("a stale world was confirmed at %.2f s", b.now)
			}
		})
		b.want(Aligned, 6)
	}
}

func TestAReusedStationIndexCannotConfirmTheOldRoom(t *testing.T) {
	b := aligned(t, 231)
	f := b.a.frame
	f.Devices[0].Serial = "replacement"
	b.a.runtime = &stream{Frame: f}
	b.run(0.02, nil)
	if v := b.a.View(); v.Stations != 2 || v.Say == Aligned || v.Hold.On {
		t.Fatalf("a replaced station still counts: %d %s", v.Stations, v.Say)
	}
}

func TestForgottenMeasurementsCannotMoveTheRoom(t *testing.T) {
	b := aligned(t, 450)
	before, _ := b.a.runtime.Moved()
	b.a.Hear(link.Forgotten{ID: "hs"})
	if v := b.a.View(); v.Linked || v.Found != 0 || v.Hold.On || v.Say != NoHeadset {
		t.Fatalf("retained revoked answer: %+v", v)
	}
	b.room.Recenter()
	b.streamOnly(3, nil)
	after, on := b.a.runtime.Moved()
	if !on || after != before || b.a.View().Say != NoHeadset {
		t.Fatal("moved devices using a revoked answer")
	}
}

func TestAnOldOpenHouseRoomCannotHideAMovedStation(t *testing.T) {
	b := aligned(t, 603)
	old := room.OfDevices(b.a.frame.Devices)
	old.From = room.OpenHouse
	b.a.House = otherOrigin{old}
	b.room.PushStation(0, geo.V3{0.4})
	b.run(2, nil)
	b.want(Moved, 6)
	if b.a.View().Hold.On {
		t.Fatal("old layout still confirmed")
	}
}

func TestARecenterIsConfirmedOnlyAfterTheCorrectionArrives(t *testing.T) {
	for seed, distance := range map[uint64]float64{601: 0.045, 602: 0.055, 1101: 0.055} {
		b := aligned(t, seed)
		b.seen = nil
		b.room.RecenterBy(geo.Move{Q: geo.One, P: geo.V3{distance}})
		b.run(0.15, nil)
		b.run(9, func() {
			v := b.a.View()
			if b.room.Off() > 0.03 && (v.Say == Aligned || v.Hold.On) {
				t.Fatalf("confirmed the target while still %.1f mm away", 1000*b.room.Off())
			}
			if v.Say == Aligned && b.a.mover.going && float64(v.NearMM)+1 < b.a.mover.remaining()*1000 {
				t.Fatal("the reported error omits the unfinished correction")
			}
		})
		b.want(Aligned, 6)
		if !slices.Equal(b.seen, []Say{Aligned, Joining, Aligned}) {
			t.Errorf("room %d: flicker during correction: %v", seed, b.seen)
		}
	}
}

func TestStationEstimateBeforeTheFirstTrackingUpdate(t *testing.T) {
	b := aligned(t, 31)
	m := *b.a.answer
	m.Stations = slices.Clone(m.Stations)
	m.Stations[0].Seen, m.Stations[1].Seen = 13, 14
	m.SD = 0
	b.a.Hear(m)
	b.run(0.1, nil)
	if v := b.a.View(); v.NearMM != 0 || v.LookMM != 0 {
		t.Fatal("picture counts alone cannot give an estimate")
	}
	m.SD = 0.008
	b.a.Hear(m)
	b.a.Hear(link.State{Room: m.Room, Awake: true, Step: link.StepDone})
	b.run(0.1, nil)
	v := b.a.View()
	if v.Say != Aligned || v.LookMM != 8 || v.NearMM < 8 || v.NearMM > 12 {
		t.Fatalf("from the answer: %s, station %.1f mm, total %d mm", v.Say, v.LookMM, v.NearMM)
	}
	b.frozen(2, nil)
	if held := b.a.View(); held.Say != Holding || !held.Hold.On || held.Hold.NearMM != v.NearMM {
		t.Fatalf("lost the last estimate: %+v", held.Hold)
	}
}

func TestThePictureTellsWhichStationsWereSeenAndWhen(t *testing.T) {
	b := aligned(t, 31)
	m := *b.a.answer
	m.Age, m.Stations = 600, slices.Clone(m.Stations)
	m.Stations[1].Seen = 0 // its place comes from the list
	b.a.Hear(m)
	b.run(1, nil)
	v := b.a.View()
	if v.Hold.Age < 600 || v.Hold.Age > 605 || v.Found != 1 {
		t.Errorf("measured %.0f s ago, %d seen", v.Hold.Age, v.Found)
	}
	for _, d := range v.Things {
		if d.Kind == "station" && d.Seen != (d.ID == m.Stations[0].ID) {
			t.Errorf("%s seen: %v", d.ID, d.Seen)
		}
	}
}

// The headset loses its place in the room by a little. Both heads show the same error, so only a look at a station can
// tell, and the headset takes one by itself.
func TestTheDevicesComeBackAfterASlip(t *testing.T) {
	for seed := range uint64(6) {
		b := aligned(t, seed)
		b.room.Slip(geo.Move{Q: geo.Yaw(geo.Rad(2)), P: geo.V3{0.03, 0, -0.04}})
		b.run(30, nil)
		if off := b.room.Off(); off < 0.045 || b.a.View().Say != Aligned {
			t.Fatalf("%s, %.0f mm off: nothing can be seen from the PC", b.a.View().Say, off*1000)
		}
		// The headset has not seen a station for some time: the PC must not promise a small error.
		old := 400.0
		b.a.Hear(link.State{Room: b.a.room, Awake: true, Step: link.StepIdle, SD: 0.03, Checked: &old})
		b.run(1, nil)
		if v := b.a.View(); v.NearMM < 30 || v.LookMM < 30 || v.Hold.Age < 60 {
			t.Errorf("%d mm expected, stations %.0f mm, %.0f s ago", v.NearMM, v.LookMM, v.Hold.Age)
		}
		// It saw them at other places than expected.
		b.a.Hear(link.State{Room: b.a.room, Awake: true, Step: link.StepIdle, SD: 0.12})
		b.run(1, nil)
		if v := b.a.View(); v.Say != Relook || b.pc.Say != string(Relook) {
			t.Errorf("%s while the stations are lost", v.Say)
		}
		now := 0.0
		b.look()
		b.a.Hear(link.State{Room: b.a.room, Awake: true, Step: link.StepIdle, SD: 0.008, Checked: &now})
		b.run(10, nil)
		b.want(Aligned, 5)
		if v := b.a.View(); v.NearMM < 8 || v.NearMM > 15 || v.Hold.Age > 11 {
			t.Errorf("%d mm expected, %.0f s ago", v.NearMM, v.Hold.Age)
		}
	}
}

func TestAGameWithoutALookAtTheStationsStaysAligned(t *testing.T) {
	b := aligned(t, 41)
	for k := range 20 {
		// The estimate of the headset without any look, as in Keep.error.
		age := 60. * float64(k)
		b.a.Hear(link.State{Room: b.a.room, Awake: true, Step: link.StepIdle, SD: .004 + .0013*math.Sqrt(min(age, 600)), Checked: &age})
		b.run(10, func() {
			if s := b.a.Say(); s != Aligned {
				t.Fatalf("%s after %.0f s without a look", s, age)
			}
		})
	}
}

// A small correction must not be felt: no jump, and SteamVR's devices are never farther away than before.
// The headset has lost the stations. What it had measured before must neither count as held nor move anything again.
func TestALostAnswerIsNotUsed(t *testing.T) {
	b := aligned(t, 3)
	old := *b.a.answer
	lost := func() link.State { return link.State{Room: b.a.room, Awake: true, Step: link.StepIdle, SD: .12} }
	b.a.Hear(lost())
	b.run(1, nil)
	b.want(Relook, 5)
	b.frozen(2, nil)
	if v := b.a.View(); v.Hold.On || v.Say == Holding {
		t.Fatalf("still held: %s %+v", v.Say, v.Hold)
	}
	b.room.SetSteamVR(false)
	b.frozen(3, nil)
	b.room.SetSteamVR(true)
	b.connect()
	b.run(3, nil)
	b.a.Hear(lost())
	b.a.Hear(old)
	b.run(7, nil)
	if _, on := b.a.runtime.Moved(); on {
		t.Fatalf("the old answer moves the devices again: %s", b.a.View().Say)
	}
}

func TestASmallSlipIsTakenBackSlowly(t *testing.T) {
	b := aligned(t, 3)
	b.room.Slip(geo.Move{Q: geo.Yaw(geo.Rad(0.7)), P: geo.V3{0.02, 0, 0}})
	b.run(1, nil)
	b.look()
	last, step := b.room.Off(), 0.0
	first := last
	b.run(8, func() {
		off := b.room.Off()
		step, last = max(step, math.Abs(off-last)), off
		if off > first+0.004 {
			t.Fatalf("%.1f mm off on the way, %.1f before", off*1000, first*1000)
		}
	})
	b.want(Aligned, 5)
	if step > 0.003 {
		t.Errorf("a step of %.1f mm in 20 ms", step*1000)
	}
}

// A recenter need not settle to exactly the same local frame on successive packets.
func TestRecoveryWithLocalJitter(t *testing.T) {
	b := aligned(t, 41)
	batch := func(local geo.Move) {
		from := b.now
		b.now += .02
		room, poses := b.room.HeadsInHeadset(from, b.now)
		b.a.Hear(link.Heads{Room: room, Poses: poses, Local: &local})
		b.a.Step(b.now)
	}
	batch(geo.Still)
	by := geo.Move{Q: geo.One, P: geo.V3{.18}}
	b.room.RecenterBy(by)
	// Express the same movement in headset coordinates.
	local := b.a.world.Inv().Of(by).Of(b.a.world)
	for i := range 500 {
		f := local
		f.P[0] += .0007 * float64(i%2)
		batch(f)
	}
	b.want(Aligned, 5)
}

func TestPositionCheckReportsLossOfTheLastDevice(t *testing.T) {
	b := aligned(t, 41)
	b.room.Only(3)
	b.a.Hear(link.State{Room: b.a.room, Awake: true, Step: link.StepCheck})
	var last link.Devices
	b.a.Send = func(msg any) {
		if d, ok := msg.(link.Devices); ok {
			last = d
		}
	}
	b.run(.08, nil)
	if len(last.D) != 1 || last.D[0].N != 3 {
		t.Fatal("no controller at the start of the check")
	}
	before := last.At

	// SteamVR leaves the last pose in the slot when tracking fails.
	s := &stream{Frame: b.a.frame}
	b.a.runtime = s
	for i := range s.Devices {
		if s.Devices[i].Kind == vr.Controller {
			s.Devices[i].Valid = false
		}
	}
	b.run(.08, nil)
	if last.D == nil || len(last.D) != 0 || last.At <= before {
		t.Fatalf("the headset needs a fresh empty array, got %+v", last)
	}
	if v := b.a.View(); v.Devices != 0 || v.Say != Aligned {
		t.Fatal("controller loss changed the room alignment")
	}
	for i := range s.Devices {
		s.Devices[i].Valid = true
	}
	b.run(.08, nil)
	if len(last.D) != 1 || last.D[0].N != 3 {
		t.Fatal("the controller did not return")
	}
}

func TestOpenHouseChecksANewOriginButKeepsTheSameStations(t *testing.T) {
	b := aligned(t, 62)
	l := room.OfDevices(b.a.frame.Devices)
	l.From, l.Ready = room.OpenHouse, false
	b.a.House = otherOrigin{l}
	b.run(3, func() {
		v := b.a.View()
		if v.Say != Aligned || b.pc.Say != string(Aligned) || !v.Hold.On || v.Rough {
			t.Fatalf("lost the same room: %s, held %t", v.Say, v.Hold.On)
		}
		if v.From != room.SteamVR || v.Devices != 5 || b.room.Off() > .006 {
			t.Fatal("a pending survey changed the devices")
		}
	})
	l.Ready = true
	b.a.House = otherOrigin{l}
	b.run(.6, nil)
	b.want(Aligned, 6)

	// After an origin change OpenHouse may never come to rest.
	b.room.ShiftLighthouseBy(geo.Move{Q: geo.One, P: geo.V3{.30}})
	l.Ready = false
	b.a.House = otherOrigin{l}
	start := b.now
	b.seen = nil
	b.run(surveyTime-1, nil)
	b.want(Joining, 6)
	back := 0.
	b.run(2, func() {
		if back == 0 && b.a.Say() == Aligned {
			back = b.now - start
		}
	})
	t.Logf("still survey confirmed after %.2fs, %v", back, b.seen)
	if !slices.Equal(b.seen, []Say{Joining, Aligned}) {
		t.Errorf("still survey: %v", b.seen)
	}
	b.want(Aligned, 6)
	l.Ready = true
	b.a.House = otherOrigin{l}
	b.run(.1, nil)

	// A survey of other stations says nothing about this room.
	l.Ready = false
	l.Stations[0].ID = "another"
	b.a.House = otherOrigin{l}
	b.run(.02, nil)
	b.want(Aligned, 6)
}

func TestAnAppThatStartsDuringASurveyWaitsForIt(t *testing.T) {
	l := room.OfDevices(aligned(t, 62).a.frame.Devices)
	l.From, l.Ready = room.OpenHouse, false
	b := newBench(t, 62)
	b.now += 1000 // the computer has been on for a while
	b.a.House = otherOrigin{l}
	b.connect()
	b.run(2, nil)
	b.look()
	b.run(12, func() {
		if v := b.a.View(); v.Say == Aligned {
			t.Fatal("confirmed an unsettled room")
		}
	})
	b.run(surveyTime, nil)
	b.want(Aligned, 6)
}

func TestSnapshotBetweenHearAndStep(t *testing.T) {
	for _, event := range []string{"withdraw", "room", "gap", "disconnect", "replacement"} {
		t.Run(event, func(t *testing.T) {
			b := aligned(t, 3)
			switch event {
			case "withdraw":
				b.a.Hear(link.Answer{Room: b.a.room})
			case "room":
				b.a.Hear(link.State{Room: "next", Awake: true})
			case "gap":
				room, poses := b.room.HeadsInHeadset(b.now, b.now+.02)
				b.a.Hear(link.Heads{Room: room, Poses: poses, Recheck: true})
			case "disconnect":
				b.a.Hear(link.Closed{})
			case "replacement":
				m := b.room.Answer(*b.layout)
				for i := range m.Stations {
					m.Stations[i].P[0] += .3
				}
				b.a.Hear(m)
			}
			if v := b.a.View(); v.Say == Aligned || b.a.Say() == Aligned {
				t.Errorf("window %s, tray %s before the next Step", v.Say, b.a.Say())
			}
		})
	}
}

type pausedStream struct {
	vr.Runtime
	paused bool
}

func (s *pausedStream) Poll() (vr.Frame, error) {
	f, err := s.Runtime.Poll()
	if s.paused {
		f.Heads = nil
	}
	return f, err
}

func TestSameStreamAfterAPause(t *testing.T) {
	for _, gap := range []float64{.2, .5, 1.2, 3} {
		for _, shift := range []float64{0, .30} {
			t.Run(fmt.Sprintf("%.1fs/%.0fcm", gap, shift*100), func(t *testing.T) {
				b := aligned(t, 41)
				r := &pausedStream{b.a.runtime, true}
				b.a.runtime = r
				b.seen = nil
				b.run(gap, nil)
				b.room.RecenterBy(geo.Move{Q: geo.One, P: geo.V3{shift}})
				r.paused = false
				start, back, wrong := b.now, 0., 0.
				b.run(6, func() {
					v := b.a.View()
					if _, on := r.Moved(); !on || v.Devices != 5 {
						t.Fatal("lost the driver placement or devices during the check")
					}
					if b.room.Off() > .05 && (v.Say == Aligned || v.Hold.On || b.pc.Say == string(Aligned)) {
						wrong += .02
					}
					if back == 0 && v.Say == Aligned && b.room.Off() < .005 {
						back = b.now - start
					}
				})
				t.Logf("wrong %.2fs, back %.2fs, states %v", wrong, back, b.seen)
				// The check may keep the status for 240 ms after a pause too short to be told.
				if wrong > .25 || gap > 1 && wrong > 0 || back == 0 || back > 4 {
					t.Error("stale or late confirmation")
				}
				if shift == 0 && gap <= 1.2 && (back > .12 || len(b.seen) > 3) {
					t.Error("an unchanged origin should need only the first pose pairs")
				}
				if shift == 0 && gap < 1 && len(b.seen) > 1 {
					t.Error("a short pause made the status blink")
				}
				b.want(Aligned, 5)
			})
		}
	}
}

type driftingSurvey struct {
	vr.Runtime
	height float64
	base   float64
}

func (s *driftingSurvey) Poll() (vr.Frame, error) {
	f, err := s.Runtime.Poll()
	for i, d := range f.Devices {
		if d.Kind == vr.Station {
			f.Devices[i].Pose.P[0] += s.base
		} else {
			f.Devices[i].Pose.P[1] += s.height
		}
	}
	return f, err
}

func TestUnsettledSurveyNeedsMoreThanTime(t *testing.T) {
	for _, height := range []float64{1.2, -1.2, 0} {
		b := aligned(t, 62)
		l := room.OfDevices(b.a.frame.Devices)
		l.From, l.Ready = room.OpenHouse, false
		b.a.House = otherOrigin{l}
		r := &driftingSurvey{Runtime: b.a.runtime, height: height}
		b.a.runtime = r
		if height == 0 {
			// Start a new survey, then keep drifting throughout the check.
			b.room.ShiftLighthouse()
		}
		start, wrong := b.now, 0.
		b.run(25, func() {
			if height == 0 {
				// A slow common drift leaves the shape of the room unchanged.
				r.base += .00002
			}
			v := b.a.View()
			if v.Say == Aligned || v.Hold.On || b.pc.Say == string(Aligned) {
				wrong += .02
			}
			if v.Devices != 5 || v.From != room.SteamVR {
				t.Fatal("survey removed devices or replaced raw poses")
			}
			if height != 0 && b.room.Off() > .006 {
				t.Fatal("survey changed the driver command to mask a tracking fault")
			}
		})
		if wrong > 0 || b.a.Say() != Early {
			t.Errorf("height %.1f: confirmed %.2fs in %.2fs, now %s", height, wrong, b.now-start, b.a.Say())
		}
		r.height = 0
		b.run(.2, nil)
		if b.a.Say() == Aligned {
			t.Fatal("a controller crossing waist height briefly cannot confirm the survey")
		}
		b.run(.8, nil)
		if height != 0 {
			b.want(Aligned, 6)
		} else if b.a.Say() == Aligned {
			t.Fatal("drift must restart the still interval")
		}
	}
}

func TestSurveyNeedsAHeadMatchBeforeCheckingTheWaist(t *testing.T) {
	b := newBench(t, 62)
	b.connect()
	b.run(.1, nil)
	b.look()
	l := room.OfDevices(b.a.frame.Devices)
	l.From, l.Ready = room.OpenHouse, false
	b.a.House = otherOrigin{l}
	s := &stream{Frame: b.a.frame}
	b.a.runtime = s
	// Both sides see the same small sway. Only turning the head can resolve the offset.
	for i := range 1800 {
		b.now += .02
		p := match.Pose{T: b.now, P: geo.V3{.0004 * math.Sin(b.now), 1.6, 0}, Q: geo.One}
		if i >= 1500 {
			p.Q = geo.Yaw(.25 * math.Sin(2*b.now)).Mul(geo.FromVec(geo.V3{.15 * math.Cos(3*b.now)}))
		}
		s.Heads = []match.Pose{p}
		for j := range s.Devices {
			d := &s.Devices[j]
			if d.Kind == vr.Controller {
				d.T, d.Pose.P[1] = b.now, b.a.place.Inv().At(geo.V3{0, 1, 0})[1]
			}
		}
		b.a.Hear(link.Heads{Room: b.a.room, Poses: s.Heads})
		b.a.Step(b.now)
		if i == 1499 && (b.a.View().Say != Turn || b.pc.Say != string(Turn)) {
			t.Errorf("still waiting at waist height: %s", b.a.Say())
		}
	}
	if v := b.a.View(); v.Say != Aligned || !v.Hold.On {
		t.Fatalf("after the turn: %s", v.Say)
	}
}

func TestSurveyCannotHideAWrongHeadset(t *testing.T) {
	b := newBench(t, 62)
	b.a.Open = sim.New(88, func() float64 { return b.now }).SteamVR
	b.connect()
	b.run(1, nil)
	l := room.OfDevices(b.a.frame.Devices)
	l.From, l.Ready = room.OpenHouse, false
	b.a.House = otherOrigin{l}
	b.look()
	b.run(30, nil)
	if v := b.a.View(); v.Say != Rough || v.Hold.On || b.pc.Say != string(Rough) {
		t.Fatalf("different head motion: %s", v.Say)
	}
}

func TestShortReadyPulsesCannotConfirmASurvey(t *testing.T) {
	b := aligned(t, 62)
	l := room.OfDevices(b.a.frame.Devices)
	l.From = room.OpenHouse
	b.seen = nil
	for i := range 8 {
		if i == 1 {
			b.room.ShiftLighthouse()
		}
		l.Ready = i%2 == 0
		b.a.House = otherOrigin{l}
		b.run(.2, nil)
	}
	b.a.House = noSource{}
	b.run(.1, nil)
	if !slices.Equal(b.seen, []Say{Aligned, Joining}) {
		t.Errorf("unstable room status: %v", b.seen)
	}
	l.Ready = true
	b.a.House = otherOrigin{l}
	b.run(.6, nil)
	b.want(Aligned, 6)
}

func TestHandErrorIncludesTheSurvey(t *testing.T) {
	b := aligned(t, 41)
	l := room.OfDevices(b.a.frame.Devices)
	l.From = room.OpenHouse
	l.Stations[0].Sigma = .018
	b.a.House = otherOrigin{l}
	b.a.Hear(link.State{Room: b.a.room, Awake: true, SD: .04862})
	b.run(.2, func() {
		if v := b.a.View(); v.Say != Relook || v.Hold.On || b.pc.Say == string(Aligned) {
			t.Fatalf("combined hand error is over 5 cm: %s (%d mm)", v.Say, v.NearMM)
		}
	})
	b.a.Hear(link.State{Room: b.a.room, Awake: true, SD: .008})
	b.run(.2, nil)
	b.want(Aligned, 5)
}

func TestPositionCheckDatesEachDevice(t *testing.T) {
	b := aligned(t, 41)
	b.a.Hear(link.State{Room: b.a.room, Awake: true, Step: link.StepCheck})
	b.a.HeadsetTime = func() (float64, bool) { return -20, true }
	s := &stream{Frame: b.a.frame}
	b.a.runtime = s
	for i := range s.Devices {
		if s.Devices[i].Index == 3 {
			s.Devices[i].T -= 2
		}
	}
	var last link.Devices
	b.a.Send = func(msg any) {
		if d, ok := msg.(link.Devices); ok {
			last = d
		}
	}
	now := b.now + 20
	b.run(.08, nil)
	if len(last.D) < 2 || last.At != now {
		t.Fatalf("missing fresh devices at %.3f: %+v", now, last)
	}
	for _, d := range last.D {
		if d.N == 3 && d.At == now-2 {
			return
		}
	}
	t.Fatal("another device made the old hand appear fresh")
}

// Moving the head between two places changes the estimate at the hands by some millimetres.
func TestAnEstimateNearTheLimitDoesNotSwitchTheStatus(t *testing.T) {
	b := aligned(t, 31)
	changes, last := 0, b.a.say
	hear := func(sd float64) {
		b.a.Hear(link.State{Room: b.a.room, Awake: true, Step: link.StepIdle, SD: sd})
		b.run(.3, nil)
		if b.a.say != last {
			changes, last = changes+1, b.a.say
		}
	}
	for range 20 {
		hear(.0511)
		hear(.0463)
	}
	if last != Relook || changes != 1 {
		t.Fatalf("%d changes, now %s", changes, last)
	}
	// The headset ends its looks below 5 cm. Waiting for less than it can reach would never end.
	hear(.0463)
	b.run(1.2, nil)
	b.want(Aligned, 20)
}

func TestAHighOpenHouseUncertaintyIsReportedOnce(t *testing.T) {
	b := aligned(t, 41)
	l := room.OfDevices(b.a.frame.Devices)
	l.From = room.OpenHouse
	notes := 0
	b.a.Log = func(line string) {
		if strings.Contains(line, "openhouse") && strings.Contains(line, "50.0 mm") {
			notes++
		}
	}
	l.Stations[0].Sigma = .018
	b.a.House = otherOrigin{l}
	b.run(.2, nil)
	b.want(Aligned, 5)

	// Inject an out-of-range report. Measuring again on the headset
	// cannot fix a station uncertainty supplied by the PC.
	l.Stations[0].Sigma = .05
	b.a.House = otherOrigin{l}
	for i := range 4 {
		if i != 0 {
			b.look()
		}
		b.run(30, nil)
		b.want(StationWait, 5)
		if b.pc.Say != string(StationWait) || b.a.View().Hold.On {
			t.Fatal("asked the headset to fix the PC list")
		}
	}
	if notes != 1 {
		t.Errorf("got %d reports for one uncertain survey", notes)
	}
	l.Stations[0].Sigma = .046
	b.a.House = otherOrigin{l}
	b.run(.3, nil)
	b.want(StationWait, 5)
	l.Stations[0].Sigma = .018
	b.a.House = otherOrigin{l}
	b.run(.2, nil)
	b.want(Aligned, 5)
}

func TestStreamStatusCannotEndTheStationCheck(t *testing.T) {
	for _, c := range []struct {
		name             string
		before, after    float64
		earliest, latest float64
	}{
		{"still lost", .051, .051, 0, 0},
		{"steady through pause", .0463, .0463, 0, .2},
		{"borderline only on return", .051, .0463, .98, 1.1},
		{"clear on return", .051, .008, 0, .2},
	} {
		t.Run(c.name, func(t *testing.T) {
			b := aligned(t, 41)
			set := func(sd float64) {
				b.a.Hear(link.State{Room: b.a.room, Awake: true, SD: sd})
			}
			set(.051)
			b.run(.3, nil)
			b.want(Relook, 5)
			p := &pausedStream{b.a.runtime, true}
			b.a.runtime = p
			set(c.before)
			b.run(1.2, nil)
			b.want(NoHead, 5)
			set(c.after)
			p.paused = false
			start, back := b.now, 0.
			b.run(1.3, func() {
				if back == 0 && (b.a.Say() == Aligned || b.a.View().Hold.On || b.pc.Say == string(Aligned)) {
					back = b.now - start
				}
			})
			if back < c.earliest-1e-6 || back > c.latest {
				t.Fatalf("confirmed after %.2fs, expected %.2f to %.2fs", back, c.earliest, c.latest)
			}
			if c.latest == 0 {
				b.want(Relook, 5)
			} else {
				b.want(Aligned, 5)
			}
		})
	}
}

func TestStaleDevicesKeepTheirLastPosition(t *testing.T) {
	b := aligned(t, 53)
	before := b.a.View()
	b.a.now += .51
	v := b.a.View()
	if v.Devices != 0 || v.StaleDevices != before.Devices || len(v.Things) != len(before.Things) {
		t.Fatalf("invalid device count: %d", v.Devices)
	}
	for i, d := range v.Things {
		if d.Valid != (d.Kind == "station") || d.SteamVR == nil || *d.SteamVR != *before.Things[i].SteamVR {
			t.Fatalf("changed pose or tracking status for %s", d.Kind)
		}
	}
}

// The third station can arrive on either side first.
func TestAnExtraStationDoesNotEndASurvey(t *testing.T) {
	for _, first := range []string{room.OpenHouse, room.SteamVR} {
		b := aligned(t, 62)
		l := room.OfDevices(b.a.frame.Devices)
		l.From, l.Ready = room.OpenHouse, false
		b.a.House = otherOrigin{l}
		b.run(1, nil)
		b.want(Aligned, 6)
		extra := l.Stations[0]
		extra.ID = "extra"
		extra.Pose.P[2] += 2
		if first == room.OpenHouse {
			l.Stations = append(l.Stations, extra)
			l.Sort()
			b.a.House = otherOrigin{l}
		} else {
			b.a.runtime = extraStation{b.a.runtime, extra}
		}
		b.run(.02, nil)
		b.want(Joining, 6)
		s := &driftingSurvey{Runtime: b.a.runtime, height: 1.2}
		b.a.runtime = s
		wrong := 0.
		b.run(4, func() {
			if v := b.a.View(); v.Say == Aligned || v.Hold.On || b.pc.Say == string(Aligned) {
				wrong += .02
			}
		})
		if wrong != 0 {
			t.Errorf("%s first: confirmed for %.2fs with an unsettled third station", first, wrong)
		}
		s.height = 0
		l.Ready = true
		b.a.House = otherOrigin{l}
		b.run(1, nil)
		b.want(Aligned, 6)
	}
}

type extraStation struct {
	vr.Runtime
	base room.Station
}

func (s extraStation) Poll() (vr.Frame, error) {
	f, err := s.Runtime.Poll()
	f.Devices = append(f.Devices, vr.Device{Kind: vr.Station, Serial: s.base.ID, Valid: true, Pose: s.base.Pose, Index: 8})
	return f, err
}
