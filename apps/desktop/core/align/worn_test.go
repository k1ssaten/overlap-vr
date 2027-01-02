package align

import (
	"math"
	"math/rand/v2"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/sim"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// smooth is a slow random movement.
func smooth(rng *rand.Rand, hz, size float64) func(float64) float64 {
	var a, f, p [5]float64
	for i := range a {
		f[i], p[i], a[i] = 2*math.Pi*hz*(0.3+rng.Float64()), rng.Float64()*7, size*rng.NormFloat64()/2
	}
	return func(t float64) (v float64) {
		for i := range a {
			v += a[i] * math.Sin(f[i]*t+p[i])
		}
		return v
	}
}

func ease(x float64) float64 { x = max(0, min(1, x)); return x * x * (3 - 2*x) }

// actor is a user with devices, in the headset's world.
type actor struct {
	head func(t float64) geo.V3
	dev  []func(t float64) geo.V3
}

// newActor: act is still, turn, step, sway or play; dev names the devices.
func newActor(rng *rand.Rand, act string, dev ...string) actor {
	x, z, y := rng.Float64()*2-1, rng.Float64()*2-1, smooth(rng, 0.3, 0.01)
	if rng.Float64() < 0.3 { // in the middle between the stations
		x, z = 0.1*rng.NormFloat64(), 0.1*rng.NormFloat64()
	}
	sx, sz, turns := smooth(rng, 0.15, 0.02), smooth(rng, 0.15, 0.02), smooth(rng, 0.1, 0.1)
	a0 := rng.Float64() * 7
	gx, gz := func(float64) float64 { return 0 }, func(float64) float64 { return 0 }
	switch act {
	case "turn":
		slow := turns
		turns = func(t float64) float64 { return slow(t) + 2.5*math.Sin(t) }
	case "step":
		gx = func(t float64) float64 { return 0.6 * ease((t-2)/1.6) * math.Sin(a0) }
		gz = func(t float64) float64 { return 0.6 * ease((t-2)/1.6) * math.Cos(a0) }
	case "sway": // to both sides of the way to a station
		wide, slow := 0.25+0.05*rng.Float64(), 2.5+2*rng.Float64()
		side := func(t float64) float64 { return wide * math.Sin(2*math.Pi*t/slow) }
		gx, gz = func(t float64) float64 { return side(t) * math.Cos(a0) }, func(t float64) float64 { return -side(t) * math.Sin(a0) }
	case "play":
		gx, gz, turns = smooth(rng, 0.25, 0.3), smooth(rng, 0.25, 0.3), smooth(rng, 0.2, 1.2)
	}
	yaw := func(t float64) float64 { return a0 + turns(t) }
	body := func(t float64) geo.V3 { return geo.V3{x + sx(t) + gx(t), 1.55 + y(t), z + sz(t) + gz(t)} }
	u := actor{head: func(t float64) geo.V3 { return body(t).Add(geo.Yaw(yaw(t)).Rot(geo.V3{0, 0.1, -0.1})) }}
	for _, d := range dev {
		jx, jy, jz := smooth(rng, 0.5, 0.01), smooth(rng, 0.5, 0.01), smooth(rng, 0.5, 0.01)
		var off geo.V3
		switch d {
		case "desk":
			p := geo.V3{rng.Float64()*3.6 - 1.8, 0.75, rng.Float64()*3.6 - 1.8}
			u.dev = append(u.dev, func(float64) geo.V3 { return p })
			continue
		case "hip":
			off = geo.V3{0, -0.6, 0.1}
		case "foot":
			off, jx, jz = geo.V3{0.12, -1.45, 0}, smooth(rng, 0.8, 0.05), smooth(rng, 0.8, 0.05)
		case "hand":
			off, jx, jy, jz = geo.V3{0.25, -0.35, -0.35}, smooth(rng, 0.7, 0.05), smooth(rng, 0.7, 0.05), smooth(rng, 0.7, 0.05)
		case "swing": // blows to all sides, as in a sword game
			off, jx, jy, jz = geo.V3{0.25, -0.3, -0.4}, smooth(rng, 1.2, 0.3), smooth(rng, 1.2, 0.3), smooth(rng, 1.2, 0.3)
		}
		// a body follows the look late, and not as far
		late := func(t float64) float64 { return a0 + 0.7*turns(t-0.3) }
		u.dev = append(u.dev, func(t float64) geo.V3 {
			return body(t).Add(geo.Yaw(late(t)).Rot(off.Add(geo.V3{jx(t), jy(t), jz(t)})))
		})
	}
	return u
}

// turned are the placements that differ by a turn about the middle of the room; the first one is right.
func turned(rng *rand.Rand, turns ...float64) (light geo.Move, ways []geo.Move) {
	light = geo.Move{Q: geo.Yaw(rng.Float64() * 7), P: geo.V3{rng.NormFloat64(), 0.3 * rng.NormFloat64(), rng.NormFloat64()}}
	right := light.Inv()
	right.P = right.P.Add(geo.V3{0.02 * rng.NormFloat64(), 0.02 * rng.NormFloat64(), 0.02 * rng.NormFloat64()})
	for _, a := range turns {
		ways = append(ways, geo.Move{Q: geo.Yaw(a)}.Of(right))
	}
	return light, ways
}

// watchActor feeds an actor and judges twice a second. It returns the first judgement and counts all.
func watchActor(rng *rand.Rand, u actor, light geo.Move, ways []geo.Move, seconds float64) (first, right, wrong int) {
	w, head := worn{}, match.NewTrack(watch+3)
	first = -1
	for i := 0; float64(i)*0.02 < seconds; i++ {
		t := float64(i) * 0.02
		n := geo.V3{0.001 * rng.NormFloat64(), 0.001 * rng.NormFloat64(), 0.001 * rng.NormFloat64()}
		head.Add(match.Pose{T: t, P: u.head(t).Add(n), Q: geo.One})
		var list []vr.Device
		for k, d := range u.dev {
			list = append(list, vr.Device{Index: k, Kind: vr.Tracker, Valid: true, T: t - 0.005, Pose: light.Of(geo.Move{Q: geo.One, P: d(t - 0.005)})})
		}
		w.add(list)
		if i%25 != 0 || t < watch {
			continue
		}
		if k, _, ok := w.judge(head, ways, t-0.05); ok {
			if first < 0 {
				first = k
			}
			if k == 0 {
				right++
			} else {
				wrong++
			}
		}
	}
	return
}

var rooms = map[string][]float64{
	"two alike":      {0, math.Pi},
	"square of four": {0, math.Pi / 2, math.Pi, -math.Pi / 2},
	"three alike":    {0, 2 * math.Pi / 3, -2 * math.Pi / 3},
}

func TestOneStepTellsWhichStationIsWhich(t *testing.T) {
	const people = 300
	for name, turns := range rooms {
		for _, v := range []struct {
			act  string
			dev  []string
			told [2]float64 // least and largest share that is told
		}{
			{"step", []string{"hip"}, [2]float64{0.97, 1}},
			{"step", []string{"hand"}, [2]float64{0.8, 1}},
			{"step", []string{"hip", "foot", "foot", "hand", "hand"}, [2]float64{0.97, 1}},
			{"step", []string{"hand", "desk", "desk"}, [2]float64{0.8, 1}},
			{"step", []string{"swing"}, [2]float64{0, 1}},
			{"sway", []string{"hip"}, [2]float64{0.95, 1}},
			{"sway", []string{"hand"}, [2]float64{0.95, 1}},
			{"sway", []string{"desk"}, [2]float64{0, 0}},
			{"step", []string{"desk"}, [2]float64{0, 0}},
			{"step", []string{"desk", "desk", "desk"}, [2]float64{0, 0}},
			{"still", []string{"hip", "hand"}, [2]float64{0, 0.05}},
			{"turn", []string{"hip", "hand"}, [2]float64{0, 0.1}},
			{"step", nil, [2]float64{0, 0}},
		} {
			told, bad := 0, 0
			for k := range uint64(people) {
				rng := rand.New(rand.NewPCG(k, 5))
				u := newActor(rng, v.act, v.dev...)
				light, ways := turned(rng, turns...)
				first, _, wrong := watchActor(rng, u, light, ways, 8)
				if first >= 0 {
					told++
				}
				if first > 0 || wrong > 0 {
					bad++
				}
			}
			share := float64(told) / people
			t.Logf("%-14s %-5s %-28v told %3.0f%%, wrong %d", name, v.act, v.dev, 100*share, bad)
			if bad > 0 || share < v.told[0] || share > v.told[1] {
				t.Errorf("%s, %s with %v: told %.2f, wrong %d", name, v.act, v.dev, share, bad)
			}
		}
	}
}

func TestHardPlayIsNotTakenForAnotherPlacement(t *testing.T) {
	for _, dev := range [][]string{{"swing"}, {"hand", "desk"}, {"hip"}} {
		right, wrong := 0, 0
		for k := range uint64(20) {
			rng := rand.New(rand.NewPCG(k, 78))
			light, ways := turned(rng, rooms["square of four"]...)
			_, r, w := watchActor(rng, newActor(rng, "play", dev...), light, ways, 120)
			right, wrong = right+r, wrong+w
		}
		t.Logf("%v: right %d, wrong %d", dev, right, wrong)
		if wrong > 0 || right == 0 {
			t.Errorf("%v: right %d, wrong %d", dev, right, wrong)
		}
	}
}

// inAlikeRoom has measured the stations of a room in which they look the same.
func inAlikeRoom(t *testing.T, seed uint64, stations, first int, margin float64, prepare func(r *sim.Room)) *bench {
	b := newBench(t, seed)
	b.room.Alike(stations, first, margin)
	if prepare != nil {
		prepare(b.room)
	}
	b.connect()
	b.run(2, nil)
	b.look()
	return b
}

func aStep(b *bench, k int) {
	by := geo.V3{0.6, 0, 0.2}
	if k%2 == 1 {
		by = by.Mul(-1)
	}
	b.room.Walk(by, 1.6)
	b.run(5, nil)
}

func TestTheUserWalksOneStepAndTheRoomIsRight(t *testing.T) {
	for _, stations := range []int{2, 4} {
		for first := range stations {
			for _, only := range []int{0, 5, 3} {
				b := inAlikeRoom(t, uint64(10*first+only), stations, first, 1, func(r *sim.Room) {
					if only > 0 {
						r.Only(only)
					}
				})
				b.run(0.6, nil)
				if v := b.a.View(); v.Say != Which || v.Placement != -1 || b.pc.Placement != -1 || v.Ways != stations || v.Doubtful || b.a.Refuse() {
					t.Fatalf("%d stations: %s, placement %d, %d ways", stations, v.Say, v.Placement, v.Ways)
				}
				if _, on := b.a.runtime.Moved(); on {
					t.Error("the devices are moved before the placement is known")
				}
				aStep(b, 0)
				b.run(10, nil)
				b.want(Aligned, 6)
				if b.pc.Placement != first {
					t.Errorf("placement %d, not %d", b.pc.Placement, first)
				}
			}
		}
	}
}

// TestOpenOrdersAreInTheView: every place that can be right is there, and the wrong ones are out when the user has moved.
func TestOpenOrdersAreInTheView(t *testing.T) {
	for _, stations := range []int{2, 4} {
		b := inAlikeRoom(t, uint64(stations), stations, 1, 1, nil)
		b.run(0.6, nil)
		count := func(all []Guess) (seen, out int) {
			for _, g := range all {
				if g.Seen {
					seen++
				}
				if g.Out {
					out++
				}
			}
			return
		}
		o := b.a.View().Open
		if o == nil || len(o.Stations) != stations || len(o.Device) != stations {
			t.Fatalf("%d stations: %+v", stations, o)
		}
		if seen, out := count(o.Stations); seen != stations || out != 0 {
			t.Errorf("%d of %d places are measured, %d are out", seen, stations, out)
		}
		if _, out := count(o.Device); out != 0 {
			t.Errorf("%d places are out before a movement", out)
		}
		b.room.Walk(geo.V3{0.5}, 1.2)
		most := 0
		for range 100 {
			b.run(0.05, nil)
			if o := b.a.View().Open; o != nil {
				_, out := count(o.Device)
				most = max(most, out)
			}
		}
		if most != stations-1 || b.a.View().Open != nil {
			t.Errorf("%d of %d places were out, and then %+v", most, stations, b.a.View().Open)
		}
	}
}

func TestDevicesOnADeskTellNothing(t *testing.T) {
	b := inAlikeRoom(t, 1, 2, 1, 1, func(r *sim.Room) { r.Desk(3, 4, 5, 6, 7) })
	for k := range 8 {
		aStep(b, k)
	}
	b.want(CarryDevice, 1e9)
}

// refuse says that the devices are in the wrong place, and gives the state after it.
func refuse(b *bench) View {
	b.t.Helper()
	if !b.a.Refuse() {
		b.t.Fatal("cannot refuse")
	}
	b.run(1, nil)
	return b.a.View()
}

// walks lets the user walk until the devices have told the placement twice.
func walks(b *bench) {
	b.t.Helper()
	for k := 0; k < 8 && (b.a.View().Say != Aligned || b.a.View().Doubtful || b.a.View().Refused); k++ {
		aStep(b, k)
	}
	b.run(2, nil)
	b.want(Aligned, 6)
	if v := b.a.View(); v.Doubtful || v.Refused {
		b.t.Errorf("still in doubt after two walks: %+v", v)
	}
}

// The headset takes a wrong order. The user only says that the place is wrong. With two orders the other one must be
// right. With more of them a walk tells, not one try after the other.
func TestTheUserRefusesAWrongPlace(t *testing.T) {
	for _, stations := range []int{2, 3, 4} {
		// 1 of 4 is the quarter turn: there the devices are not on the opposite side of the room.
		for first := 1; first < stations; first++ {
			b := inAlikeRoom(t, uint64(30+first), stations, first, 700, nil)
			b.run(6, nil)
			if b.want(Aligned, 1e9); b.room.Off() < .5 {
				t.Fatal("this room does not test anything")
			}
			if v := b.a.View(); v.Doubtful || v.Refused {
				t.Fatalf("clear pictures, but in doubt: %+v", v)
			}
			v := refuse(b)
			if stations == 2 {
				b.want(Aligned, 6)
				if !v.Doubtful {
					t.Error("no way to object to the second place")
				}
			} else if v.Say != Which || v.Placement != -1 || v.Doubtful {
				t.Fatalf("%d stations: %s, placement %d", stations, v.Say, v.Placement)
			}
			if !v.Refused {
				t.Error("no way back")
			}
			walks(b)
			// A new look of the headset, which is wrong again, changes nothing.
			b.look()
			b.run(1, nil)
			b.want(Aligned, 6)
		}
	}
}

func TestARefusalCanBeTakenBack(t *testing.T) {
	for _, stations := range []int{2, 3, 4} {
		b := inAlikeRoom(t, uint64(40+stations), stations, 0, 1, nil)
		b.run(.6, nil)
		b.want(Which, 1e9)
		if b.a.Refuse() || b.a.Restore() {
			t.Fatal("nothing is in force yet")
		}
		for k := 0; k < 4 && b.a.View().Say != Aligned; k++ {
			aStep(b, k)
		}
		b.want(Aligned, 6)
		if !b.a.View().Doubtful {
			t.Fatal("one walk alone leaves no doubt")
		}
		refuse(b)
		if !b.a.Restore() {
			t.Fatal("no way back")
		}
		b.run(2, nil)
		b.want(Aligned, 6)
		if v := b.a.View(); v.Placement != 0 || v.Refused || !v.Doubtful {
			t.Errorf("%d stations: %+v", stations, v)
		}
		walks(b)
	}
}

// Somebody presses the button although the place is right. The walk is a measurement: it must win.
func TestAWalkCorrectsAWrongRefusal(t *testing.T) {
	for _, stations := range []int{2, 3, 4} {
		b := inAlikeRoom(t, uint64(50+stations), stations, 0, 700, nil)
		b.run(8, nil)
		b.want(Aligned, 6)
		refuse(b)
		walks(b)
		if b.a.View().Placement != 0 {
			t.Errorf("%d stations: placement %d", stations, b.a.View().Placement)
		}
	}
}

func TestAfterEveryPlaceIsRefusedOnlyAMeasurementHelps(t *testing.T) {
	b := inAlikeRoom(t, 61, 2, 0, 700, func(r *sim.Room) { r.Desk(3, 4, 5, 6, 7) })
	b.run(8, nil)
	refuse(b)
	if v := refuse(b); v.Say != Look || !v.Refused || v.Doubtful || v.Hold.On {
		t.Fatalf("%+v", v)
	}
	// The same answer again is no new measurement.
	b.look()
	b.run(1, nil)
	b.want(Look, 1e9)
	if !b.a.Restore() || !b.a.Restore() || b.a.Restore() {
		t.Fatal("each refusal can be taken back once")
	}
	b.run(2, nil)
	b.want(Aligned, 6)
	refuse(b)
	refuse(b)
	// A little to the side: the user has measured again.
	m := b.room.Answer(*b.layout)
	for i := range m.Stations {
		m.Stations[i].P[0] += .002
		m.Others[0][i].P[0] += .002
	}
	b.a.Hear(m)
	b.run(6, nil)
	b.want(Aligned, 8)
	if v := b.a.View(); v.Refused {
		t.Errorf("%+v", v)
	}
}

func TestAWrongPlacementOfTheHeadsetIsPutRight(t *testing.T) {
	for _, stations := range []int{2, 4} {
		b := inAlikeRoom(t, 3, stations, 1, 700, nil)
		b.run(6, nil)
		if b.want(Aligned, 1e9); b.room.Off() < 0.5 {
			t.Fatal("this room does not test anything")
		}
		steps := 0
		for ; b.room.Off() > 0.5 && steps < 10; steps++ {
			aStep(b, steps)
		}
		t.Logf("%d stations: right after %d steps", stations, steps)
		b.run(2, nil)
		b.want(Aligned, 6)
		if steps > 4 || b.pc.Placement != 1 {
			t.Errorf("%d steps, placement %d", steps, b.pc.Placement)
		}
		// A new look of the headset, which is wrong again, changes nothing.
		b.look()
		b.run(1, nil)
		b.want(Aligned, 6)
	}
}

func TestARightPlacementIsNeverTurned(t *testing.T) {
	for seed := range uint64(12) {
		b := inAlikeRoom(t, 100+seed, 2+2*int(seed%2), 0, 700, func(r *sim.Room) {
			if seed%3 == 1 {
				r.Only(4)
			}
			if seed%3 == 2 {
				r.Desk(3, 4)
			}
		})
		b.run(6, nil)
		for k := range 12 {
			aStep(b, k)
			if off := b.room.Off(); off > 0.02 || b.pc.Placement != 0 {
				t.Fatalf("seed %d, step %d: %.0f mm off, placement %d", seed, k, off*1e3, b.pc.Placement)
			}
		}
	}
}

func TestAnAnswerWithoutOthersIsTakenAsItIs(t *testing.T) {
	b := newBench(t, 4)
	b.room.Alike(2, 0, 1)
	b.connect()
	b.run(2, nil)
	m := b.room.Answer(*b.layout)
	m.Others, m.Margin = nil, nil
	b.a.Hear(m)
	b.run(8, nil)
	b.want(Aligned, 6)
	if v := b.a.View(); v.Ways != 1 || b.a.Refuse() {
		t.Errorf("%d ways", v.Ways)
	}
}

func TestAnotherPersonsSwingDoesNotChooseTheOppositeRoom(t *testing.T) {
	// A second person walks the other way and swings a tracker once per
	// second. The side-to-side motion cancels at the one-second lag.
	head := func(t float64) geo.V3 { return geo.V3{0.25 * (t - 3), 1.55, 0} }
	other := func(t float64) geo.V3 {
		return geo.Yaw(math.Pi).Rot(head(t).Add(geo.V3{0.92, -0.2, 0.7 * math.Sin(2*math.Pi*t)}))
	}
	rng := rand.New(rand.NewPCG(9, 7))
	u := actor{head: head, dev: []func(float64) geo.V3{other}}
	_, _, wrong := watchActor(rng, u, geo.Still, []geo.Move{geo.Still, {Q: geo.Yaw(math.Pi)}}, 6)
	if wrong != 0 {
		t.Fatalf("accepted %d misleading steps", wrong)
	}
}

// The first order carries the picture counts, but the user can stand in another one.
func TestSeenMarksFollowThePlaces(t *testing.T) {
	for _, n := range []int{3, 4} {
		b := inAlikeRoom(t, uint64(17550+n), n, 1, 1, nil)
		m := b.room.Answer(*b.layout)
		for i := range m.Stations {
			if i > 1 {
				m.Stations[i].Seen = 0
			}
			for _, other := range m.Others {
				other[i].Seen = 0
			}
		}
		b.a.Hear(m)
		b.run(.6, nil)
		aStep(b, 0)
		b.run(5, nil)
		b.want(Aligned, 6)
		v := b.a.View()
		if v.Placement != 1 || v.Found != 2 {
			t.Fatalf("bad setup %+v", v)
		}
		for _, thing := range v.Things {
			if thing.Kind != "station" {
				continue
			}
			var seen bool
			for _, p := range m.Others[0] {
				if p.ID == thing.ID {
					for _, s := range m.Stations {
						if s.Seen > 0 && s.P.Dist(p.P) < .01 {
							seen = true
						}
					}
				}
			}
			if thing.Seen != seen {
				t.Errorf("%d stations, channel %d seen %t want %t", n, thing.Channel, thing.Seen, seen)
			}
		}
	}
}

// The hand travels 40 mm between reports. The station update can arrive
// one report before the controller switches to the new raw frame.
func TestMovingHandCanLagBehindTheStations(t *testing.T) {
	hand := func(t, x float64) []vr.Device {
		return []vr.Device{{Kind: vr.Controller, Index: 3, T: t, Valid: true, Pose: geo.Move{Q: geo.One, P: geo.V3{x}}}}
	}
	var w worn
	w.add(hand(1, 0))
	last := hand(1.02, .04)
	w.add(last)
	change := geo.Move{Q: geo.One, P: geo.V3{.054}}
	for _, x := range []float64{.08, .115} {
		if w.followed(last, hand(1.04, x), change) {
			t.Errorf("took a swing to %.0f mm for a change of frame", x*1000)
		}
	}
	if !w.followed(last, hand(1.04, .134), change) {
		t.Error("missed the change during a steady swing")
	}
}

func TestWalkAdviceWaitsForTheObservationWindow(t *testing.T) {
	for _, desk := range []bool{false, true} {
		b := inAlikeRoom(t, 29, 2, 0, 0, func(r *sim.Room) {
			r.Only(5)
			if desk {
				r.Desk(5)
			}
		})
		distance, want := .20, Say("step_farther")
		if desk {
			distance, want = .65, "carry_device"
		}
		b.room.Walk(geo.V3{distance}, 1)
		b.run(watch-.1, func() {
			if b.a.Say() != Which {
				t.Fatalf("advice before a full window: %s", b.a.Say())
			}
		})
		b.run(1, nil)
		for range 2 {
			v := b.a.View()
			if v.Say != want || b.pc.Say != string(want) || v.Placement != -1 || b.pc.Placement != -1 || v.Hold.On {
				t.Errorf("desk=%t: want %s, got %+v, placement %d", desk, want, b.pc, v.Placement)
			}
			b.run(10, nil)
		}
		if !desk {
			b.room.Walk(geo.V3{.65}, 1)
			b.run(4, nil)
			b.want(Aligned, 6)
		}
	}
}
