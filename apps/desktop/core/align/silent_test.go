package align

import (
	"errors"
	"math"
	"math/rand/v2"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
)

// frozen is what the headset does with an app that the user has left: the link breaks and no pose comes any more.
func (b *bench) frozen(seconds float64, each func()) {
	b.t.Helper()
	if b.a.linked {
		b.a.Hear(link.Closed{Err: errors.New("connection abort")})
	}
	b.streamOnly(seconds, each)
}

func (b *bench) streamOnly(seconds float64, each func()) {
	for end := b.now + seconds; b.now < end; {
		b.now += 0.02
		b.a.Step(b.now)
		if each != nil {
			each()
		}
	}
}

func TestTheDevicesStayWhenTheHeadsetAppIsFrozen(t *testing.T) {
	b := aligned(t, 11)
	b.frozen(120, func() {
		if off := b.room.Off(); off > 0.005 {
			t.Fatalf("%.2f: off by %.0f mm", b.now, off*1e3)
		}
	})
	b.want(Holding, 5)
	v := b.a.View()
	if !v.Hold.On || v.Hold.NearMM < 1 || v.Hold.Age < 100 || v.Hold.Age > 200 {
		t.Errorf("%+v", v.Hold)
	}
}

func TestARecenterIsFollowedWithoutTheHeadsetApp(t *testing.T) {
	for seed := range uint64(30) {
		b := newBench(t, seed)
		b.a.Log = func(string) {}
		b.connect()
		b.run(2, nil)
		b.look()
		b.run(30, nil)
		b.frozen(3, nil)
		for range 3 {
			b.room.Recenter()
			b.frozen(1, nil)
			if off := b.room.Off(); off > 0.03 || b.a.View().Say != Holding {
				t.Errorf("room %d: %s, %.0f mm off after a recenter", seed, b.a.View().Say, off*1e3)
			}
		}
		// The headset app comes back in the same world: the two heads tell it exactly again.
		b.connect()
		b.run(1, nil)
		b.look()
		b.run(12, nil)
		if off := b.room.Off(); off > 0.006 || b.a.View().Say != Aligned {
			t.Errorf("room %d: %s, %.1f mm off when the app is back", seed, b.a.View().Say, off*1e3)
		}
	}
}

func TestATiltedRecenterNeedsANewHeadMatch(t *testing.T) {
	for _, q := range []geo.Q{
		geo.FromVec(geo.V3{geo.Rad(12)}),
		geo.Yaw(.6).Mul(geo.FromVec(geo.V3{0, 0, geo.Rad(-15)})),
	} {
		b := aligned(t, 58)
		b.frozen(1, nil)
		before, _ := b.a.runtime.Moved()
		h, _ := b.a.match.SteamVR.Last()
		by := geo.Move{Q: q, P: h.P.Sub(q.Rot(h.P))}
		b.room.RecenterBy(by)
		b.frozen(2, nil)
		if v := b.a.View(); v.Say != Slept || v.Hold.On {
			t.Errorf("%s after tilt, held %t, %.0f mm off", v.Say, v.Hold.On, b.room.Off()*1000)
		}
		if m, on := b.a.runtime.Moved(); !on || m != before {
			t.Error("applied an unverified change of frame")
		}
		b.room.RecenterBy(by.Inv())
		b.connect()
		b.run(1, nil)
		b.look()
		b.run(6, nil)
		b.want(Aligned, 6)
	}
}

func TestTiltWithRepeatedPredictions(t *testing.T) {
	for _, frames := range []int{1, 3} {
		var s silent
		stopped := false
		for i := range 180 {
			at := float64(i-i%frames) / 90
			q := geo.Yaw(at)
			if at >= 1 {
				q = geo.FromVec(geo.V3{0, 0, .25}).Mul(q)
			}
			_, moved, lost := s.add(match.Pose{T: float64(i) / 90, Q: q})
			if moved || lost && at < 1 {
				t.Fatalf("%d copies: moved %t, lost %t at %.2f", frames, moved, lost, at)
			}
			stopped = stopped || lost
		}
		if !stopped {
			t.Errorf("%d copies: missed the tilted frame", frames)
		}
	}
}

func TestBriefTiltDuringATurnDoesNotLoseTheRoom(t *testing.T) {
	for _, hz := range []int{30, 90} {
		for bad := 20; bad < 2*hz; bad++ {
			var s silent
			for i := range 3 * hz {
				at := float64(i) / float64(hz)
				q := geo.Yaw(math.Sin(6 * at)).Mul(geo.FromVec(geo.V3{.5 * math.Sin(7*at)}))
				if i == bad || i == bad+1 {
					q = geo.FromVec(geo.V3{.2}).Mul(q)
				}
				if _, moved, lost := s.add(match.Pose{T: at, Q: q}); moved || lost {
					t.Fatalf("%d Hz, glitch at %d: moved %t, lost %t", hz, bad, moved, lost)
				}
			}
		}
	}
}

func TestASleepWithoutTheHeadsetAppIsNoticed(t *testing.T) {
	b := aligned(t, 12)
	b.frozen(5, nil)
	b.room.Sleep()
	b.frozen(12, nil)
	b.want(NoHead, 1e9)
	b.room.Wake()
	b.frozen(2, nil)
	b.want(Slept, 1e9)
	b.connect()
	b.run(3, nil)
	b.want(Slept, 1e9)
	b.look()
	b.run(6, nil)
	b.want(Aligned, 6)
}

func TestSilentHeadTimesOutWithoutAnotherPose(t *testing.T) {
	for _, repeat := range []bool{false, true} {
		b := aligned(t, 41)
		b.frozen(3, nil)
		if repeat {
			b.room.Hang(true)
		} else {
			b.room.Sleep()
		}
		start, stopped := b.now, 0.
		b.frozen(12, func() {
			v := b.a.View()
			if v.Say == NoHead && stopped == 0 {
				stopped = b.now - start
			}
			if b.now-start < 1.45 && v.Say != Holding {
				t.Fatal("short pause broke the hold")
			}
			if b.now-start > 1.55 && (v.Say != NoHead || v.Hold.On || v.Head || !v.Away) {
				t.Fatalf("repeated %t: %s, held %t, head %t, away %t", repeat, v.Say, v.Hold.On, v.Head, v.Away)
			}
			if _, on := b.a.runtime.Moved(); !on || v.Devices != 5 {
				t.Fatal("missing head data removed the placement or devices")
			}
		})
		t.Logf("repeated %t: stopped holding at %.2fs", repeat, stopped)
	}
}

func TestAHeadThatStandsStillIsNotWorn(t *testing.T) {
	b := aligned(t, 13)
	b.frozen(3, nil)
	// Some streaming apps repeat the last pose while the headset sleeps.
	b.room.Hang(true)
	b.frozen(10, nil)
	b.room.Hang(false)
	b.room.Wake()
	b.frozen(2, nil)
	b.want(Slept, 1e9)
}

func TestSilentIsQuietWhileAPersonMoves(t *testing.T) {
	for seed := range uint64(20) {
		b := newBench(t, seed)
		r, _ := b.room.SteamVR()
		var s silent
		for range 15000 { // 5 minutes
			b.now += 0.02
			f, _ := r.Poll()
			for _, p := range f.Heads {
				if m, moved, lost := s.add(p); moved || lost {
					t.Fatalf("room %d: moved %v lost %v %v", seed, moved, lost, m)
				}
			}
		}
	}
}

// The reported time can wobble even when the head moves smoothly. Some
// streamers send a second prediction for the same frame.
func TestFastPlayAndUnevenFramesDoNotRecenter(t *testing.T) {
	for _, hz := range []int{72, 90, 120} {
		for _, second := range []float64{-1, 0, 0.001, 0.5 / float64(hz)} {
			var s silent
			rng := rand.New(rand.NewPCG(17, 31))
			moves := 0
			for i := range hz * 30 {
				if i%97 == 0 || i%187 < hz/15 {
					continue
				}
				at := float64(i) / float64(hz)
				stamp := at + 0.0015*(2*rng.Float64()-1)
				for _, delay := range []float64{0, second} {
					if delay < 0 {
						break
					}
					q := geo.Yaw(geo.Rad(100) * math.Sin(6*at))
					p := geo.V3{0.25 * math.Sin(4*at), 1.35 + 0.32*math.Sin(7*at), 0}.Add(q.Rot(geo.V3{0, 0, -0.14}))
					if _, moved, _ := s.add(match.Pose{T: stamp + delay, P: p, Q: q}); moved {
						moves++
					}
					at += 0.010
				}
			}
			if moves != 0 {
				t.Errorf("%d Hz, second %.4f: %d false moves", hz, second, moves)
			}
		}
	}
}

func TestAlternatingPredictionsDuringATurn(t *testing.T) {
	var s silent
	for i := range 120 {
		at := float64(i) / 60
		stamp := at
		if i%2 == 1 && i <= 21 {
			at += .005
		}
		// One short interval between two late reports. The head
		// moves smoothly and the stream never changes origin.
		switch i {
		case 18, 19, 21:
			stamp -= .0035
		case 20, 22:
			stamp += .0035
		}
		q := geo.Yaw(1.1 * math.Sin(5*(at-.35)))
		if m, moved, lost := s.add(match.Pose{T: stamp, Q: q}); moved || lost {
			t.Fatalf("prediction %d: moved %t, lost %t, turn %.1f deg", i, moved, lost, geo.Deg(m.Q.YawOf()))
		}
	}
}

func TestARecenterInTheDirectionOfATurn(t *testing.T) {
	var s silent
	got := geo.Still
	for i := range 60 {
		at := float64(i) / 60
		yaw := 5 * at
		if i >= 30 {
			yaw += geo.Rad(8)
		}
		if by, moved, _ := s.add(match.Pose{T: at, Q: geo.Yaw(yaw)}); moved {
			got = by.Of(got)
		}
	}
	if got.Q.Angle(geo.Yaw(geo.Rad(8))) > .001 {
		t.Errorf("followed %.1f deg of an 8 degree recenter", geo.Deg(got.Q.YawOf()))
	}
}

func TestBriefTrackingErrorsDoNotMoveTheRoom(t *testing.T) {
	for _, frames := range []int{1, 2, 4} {
		var s silent
		for i := range 90 {
			p := match.Pose{T: float64(i) / 90, P: geo.V3{0.001 * float64(i)}, Q: geo.One}
			if i >= 30 && i < 30+frames {
				p.P[0] += 0.1
				p.Q = geo.Yaw(0.15)
			}
			if m, moved, lost := s.add(p); moved || lost {
				t.Errorf("%d bad frames: moved %v, lost %v, %v", frames, moved, lost, m)
				break
			}
		}
	}
}

func TestRepeatedFramesWhileWalkingDoNotMoveTheRoom(t *testing.T) {
	b := aligned(t, 26)
	b.frozen(1, nil)
	for _, pause := range []float64{0.05, 0.12, 0.3, 0.7, 1.4} {
		b.room.Walk(geo.V3{0.45, 0, 0}, 1.5)
		b.frozen(0.2, nil)
		b.room.Hang(true)
		b.frozen(pause, nil)
		b.room.Hang(false)
		b.frozen(2, func() {
			if off := b.room.Off(); off > 0.006 {
				t.Fatalf("%.2f s freeze: moved by %.1f mm", pause, off*1e3)
			}
		})
		b.want(Holding, 6)
	}
}

func TestSmallRecenterAndRecenterDuringATurn(t *testing.T) {
	for _, spin := range []float64{0.1, geo.Rad(600)} {
		for _, by := range []geo.Move{{Q: geo.One, P: geo.V3{0.02}}, {Q: geo.Yaw(geo.Rad(1))}, {Q: geo.Yaw(0.7), P: geo.V3{0.4, 0, -0.3}}} {
			if spin > 1 && by.P.Len() < 0.1 {
				continue
			}
			var s silent
			got := geo.Still
			for i := range 100 {
				at := float64(i) / 90
				q := geo.Yaw(spin * at)
				p := geo.Move{Q: q, P: q.Rot(geo.V3{0, 0, -0.14})}
				if i >= 50 {
					p = by.Of(p)
				}
				if m, moved, _ := s.add(match.Pose{T: at, P: p.P, Q: p.Q}); moved {
					got = m.Of(got)
				}
			}
			if got.P.Dist(by.P) > 0.003 || got.Q.Angle(by.Q) > 0.003 {
				t.Errorf("spin %.1f, got %v, want %v", spin, got, by)
			}
		}
	}
}

func TestTenRecentersInAnHour(t *testing.T) {
	b := aligned(t, 27)
	worst := 0.0
	for range 10 {
		b.frozen(359, nil)
		b.room.Recenter()
		b.frozen(1, nil)
		worst = max(worst, b.room.Off())
	}
	t.Logf("after ten recenters: %.1f mm, worst settled: %.1f mm", b.room.Off()*1e3, worst*1e3)
	if worst > 0.02 {
		t.Fatal("drift exceeds 2 cm")
	}
}

func TestRecenterJustAsTheHeadsetStopsSending(t *testing.T) {
	b := aligned(t, 28)
	b.room.Recenter()
	// TCP has not timed out yet, but no more headset poses arrive.
	b.streamOnly(3, nil)
	b.want(Holding, 8)
	b.frozen(3, nil)
	b.want(Holding, 8)
}

func TestAnAppTakingOverTheDriverCanStillFollowARecenter(t *testing.T) {
	b := aligned(t, 29)
	b.start()
	b.frozen(2, nil)
	b.room.Recenter()
	b.frozen(1, nil)
	b.want(Holding, 8)
}

func TestARecenterAfterTrackingLossNeedsConfirmation(t *testing.T) {
	b := aligned(t, 30)
	b.frozen(1, nil)
	b.room.Sleep()
	b.frozen(4, nil)
	b.room.Wake()
	b.frozen(1, nil)
	move, _ := b.a.runtime.Moved()
	b.room.Recenter()
	b.frozen(2, nil)
	if got, _ := b.a.runtime.Moved(); got != move {
		t.Fatal("a move was inferred across a tracking loss")
	}
	b.want(Slept, 1e9)
}

func TestEightSecondsOfSilenceOnAnOpenSocket(t *testing.T) {
	b := aligned(t, 36)
	b.streamOnly(8, nil)
	if !b.a.View().Linked || b.pc.Say != string(Holding) {
		t.Fatalf("still connected: %+v", b.pc)
	}
	b.want(Holding, 6)
	b.room.Recenter()
	b.streamOnly(2, nil)
	b.want(Holding, 8)
	b.room.Sleep()
	b.streamOnly(3, nil)
	b.room.Wake()
	b.streamOnly(0.2, nil)
	b.want(Slept, 1e9)
}

func TestAnInterruptedStreamDoesNotOverruleAKnownRoomChange(t *testing.T) {
	b := aligned(t, 41)
	b.room.Sleep()
	b.a.Hear(link.State{Room: "asleep", Awake: false})
	b.run(3, nil)
	b.want(Asleep, 1e9)
	b.frozen(3, nil)
	b.want(Slept, 1e9)
}

// Keep the stream history when the user takes off the headset to look at the monitor.
func TestHeadsetOffIsNotAMissingStream(t *testing.T) {
	b := newBench(t, 31)
	b.room.Stream(false)
	b.connect()
	b.run(3, nil)
	if v := b.a.View(); v.Say != NoHead || v.Away {
		t.Fatalf("before the stream: %s, away %t", v.Say, v.Away)
	}
	b = aligned(t, 31)
	if b.a.View().Away {
		t.Fatal("away while the head moves")
	}
	b.room.Stream(false)
	b.run(3, nil)
	if v := b.a.View(); v.Say != NoHead || !v.Away {
		t.Fatalf("headset off: %s, away %t", v.Say, v.Away)
	}
	// The headset finds another world after a sleep, which drops all old poses.
	b.room.Sleep()
	b.a.Hear(link.State{Awake: false})
	b.run(2, nil)
	b.room.Wake()
	b.a.Hear(link.State{Awake: true})
	b.run(3, func() {
		if v := b.a.View(); v.Say == NoHead && !v.Away {
			t.Fatalf("forgot the stream %.2f s after the sleep", b.now)
		}
	})
	b.room.Stream(true)
	b.run(3, nil)
	if v := b.a.View(); v.Away || !v.Head {
		t.Fatalf("headset on: %s, away %t", v.Say, v.Away)
	}
	b.room.SetSteamVR(false)
	b.run(3, nil)
	b.room.Stream(false)
	b.room.SetSteamVR(true)
	b.run(4, nil)
	if v := b.a.View(); v.Say != NoHead || v.Away {
		t.Fatalf("a new SteamVR: %s, away %t", v.Say, v.Away)
	}
}

// The headset has slept, and its map has not moved: it goes on with the places from before until it sees a station.
func TestPlacesKeptThroughASleep(t *testing.T) {
	b := aligned(t, 37)
	heads := func(recheck bool) {
		room, poses := b.room.HeadsInHeadset(b.now, b.now+.02)
		b.now += .02
		b.a.Hear(link.Heads{Room: room, Poses: poses, Recheck: recheck})
	}
	state := func(sd float64) { b.a.Hear(link.State{Room: b.a.room, Awake: true, SD: sd}) }
	want := func(when string, say Say, kept bool) {
		t.Helper()
		b.a.Step(b.now)
		if v := b.a.View(); v.Say != say || v.Kept != kept || kept && (v.Rough || v.Hold.On) {
			t.Fatalf("%s: %s, kept %t, rough %t, held %t", when, v.Say, v.Kept, v.Rough, v.Hold.On)
		}
	}
	state(.008)
	heads(true)
	want("the error is still that from before the gap", Relook, false)
	state(.016)
	heads(true)
	want("same map", Relook, true)
	if b.pc.Say != string(Relook) {
		t.Errorf("the headset hears %q", b.pc.Say)
	}
	// Without a stream the next step is not to look for a station.
	b.room.Stream(false)
	for range 150 {
		state(.016)
		heads(true)
		b.a.Step(b.now)
	}
	want("no stream", NoHead, false)
	if !b.a.View().Away {
		t.Error("forgot the stream")
	}
	b.room.Stream(true)
	for range 150 {
		state(.016)
		heads(true)
		b.a.Step(b.now)
	}
	want("the stream is back", Relook, true)
	state(.4)
	heads(true)
	want("lost", Relook, false)
	state(0)
	heads(true)
	want("no error told", Relook, false)
	state(.016)
	heads(false)
	want("seen again", Aligned, false)
	// The next gap begins without an error again.
	heads(true)
	want("the next gap", Relook, false)
}

func TestTakeoverBeforeTheFirstPose(t *testing.T) {
	b := aligned(t, 29)
	before, _ := b.a.runtime.Moved()
	b.room.Sleep()
	b.start()
	start := b.now
	b.frozen(12, func() {
		v := b.a.View()
		if v.Say != NoHead || v.Head || v.Hold.On || !v.Away {
			t.Fatalf("after %.2fs without a first pose: %s, held %t, away %t", b.now-start, v.Say, v.Hold.On, v.Away)
		}
	})
	b.room.Wake()
	b.frozen(3, nil)
	v := b.a.View()
	if v.Say != Slept || v.Hold.On || !v.Head {
		t.Fatalf("unverified origin after wake: %s, held %t, %.1f mm off", v.Say, v.Hold.On, 1000*b.room.Off())
	}
	if got, on := b.a.runtime.Moved(); !on || got != before {
		t.Fatal("lost the inherited command")
	}
	b.connect()
	b.run(1, nil)
	b.look()
	b.run(6, nil)
	b.want(Aligned, 6)
}
