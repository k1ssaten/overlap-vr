package engine

import (
	"math"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// asks is a view of somebody at the origin who looks turned to the right by so many degrees. The station that they have to
// look at stands ahead of the room, the others at these directions.
func asks(turned float64, others ...float64) align.View {
	at := func(deg float64) *align.Pose {
		a := geo.Rad(deg)
		return &align.Pose{P: geo.V3{2 * math.Sin(a), 2.2, -2 * math.Cos(a)}, Q: geo.Yaw(0)}
	}
	v := align.View{Say: align.Glance, Linked: true, Head: true, Me: &align.Pose{P: geo.V3{0, 1.6, 0}, Q: geo.Yaw(geo.Rad(-turned))}}
	v.Things = []align.Thing{{ID: "a", Kind: "station", Wanted: true, Headset: at(0)}}
	for _, d := range others {
		v.Things = append(v.Things, align.Thing{ID: "b", Kind: "station", Headset: at(d)})
	}
	return v
}

func TestWay(t *testing.T) {
	for turned, want := range map[float64]Way{0: "ahead", 45: "ahead-left", 90: "left", 135: "behind-left", 180: "behind", -135: "behind-right", -90: "right", -45: "ahead-right"} {
		for _, off := range []float64{-20, 0, 20} {
			if got := new(Compass).Step(asks(turned+off), 0); got != want {
				t.Errorf("turned by %.0f: %s, want %s", turned+off, got, want)
			}
		}
	}
	// Somebody who looks at the ceiling or at the floor still has a right hand.
	for _, pitch := range []float64{-80, 80} {
		v := asks(90)
		v.Me.Q = v.Me.Q.Mul(geo.FromVec(geo.V3{geo.Rad(pitch)}))
		if got := new(Compass).Step(v, 0); got != "left" {
			t.Errorf("pitch %.0f: %s", pitch, got)
		}
	}
}

// TestWayNotSure: without a sure way the text points to the picture. While positions come back there is none at all.
func TestWayNotSure(t *testing.T) {
	for name, change := range map[string]func(*align.View){
		"no head":        func(v *align.View) { v.Me = nil },
		"stream falters": func(v *align.View) { v.Head = false },
		"headset off":    func(v *align.View) { v.Away = true },
		"app gone":       func(v *align.View) { v.Linked = false },
		"no place":       func(v *align.View) { v.Things[0].Headset = nil },
		"over the head":  func(v *align.View) { v.Me.P = geo.V3{0, 1.6, -1.8} },
		"two there":      func(v *align.View) { *v = asks(0, 15) },
	} {
		v := asks(0)
		change(&v)
		if got := new(Compass).Step(v, 0); got != Marked {
			t.Errorf("%s: %q", name, got)
		}
	}
	for _, say := range []align.Say{align.Slept, align.Relook, align.Look, align.NoHead, align.NoSteamVR, align.Joining, align.Paused, align.Asleep, align.Aligned} {
		v := asks(0)
		v.Say, v.Look.On = say, say != align.Aligned
		if got := new(Compass).Step(v, 0); got != NoWay {
			t.Errorf("%s: %q, and nobody knows the place of the headset", say, got)
		}
	}
	two := asks(0, 90)
	two.Things[1].Wanted = true
	if got := new(Compass).Step(two, 0); got != NoWay {
		t.Errorf("two left: %q", got)
	}
}

// TestWayIsCalm counts how often the words change while somebody turns from the station to the other side of the room.
func TestWayIsCalm(t *testing.T) {
	turn := func(long, shake float64) (all []Way) {
		var c Compass
		for now := 0.; now < long+2; now += .05 {
			s := min(1, now/long)
			way := c.Step(asks(180*s*s*(3-2*s)+shake*math.Sin(now*9)), now)
			if len(all) == 0 || way != all[len(all)-1] {
				all = append(all, way)
			}
		}
		return
	}
	for _, x := range []struct {
		long, shake float64
		most        int
	}{{.8, 0, 1}, {1.5, 0, 2}, {3, 3, 4}, {8, 3, 4}} {
		all := turn(x.long, x.shake)
		t.Logf("%.1f s: %v", x.long, all)
		if len(all)-1 > x.most || all[len(all)-1] != "behind" {
			t.Errorf("in %.1f s the words go %v", x.long, all)
		}
	}
	// A head that shakes at the edge of two directions keeps the words.
	var c Compass
	first := c.Step(asks(22), 0)
	for now := 0.; now < 20; now += .05 {
		if way := c.Step(asks(22.5+8*math.Sin(now*4)), now); way != first {
			t.Fatalf("at %.2f s: %s, then %s", now, first, way)
		}
	}
	if way := c.Step(asks(90), 21); way != first {
		t.Error("it does not wait")
	}
	if way := c.Step(asks(90), 21.7); way != "left" {
		t.Errorf("it waits too long: %s", way)
	}
}

func TestWaySettlesAfterTurningToAnEdge(t *testing.T) {
	var c Compass
	c.Step(asks(0), 0)
	// A small sway across the edge between behind and behind-left
	// must not leave the station ahead for as long as the head moves.
	for i := range 100 {
		turned := 157.5 + 2*math.Sin(float64(i)*math.Pi/5)
		got := c.Step(asks(turned), 1+float64(i)/20)
		if i >= 20 && got != "behind" && got != "behind-left" {
			t.Fatalf("after the turn the station is still %q", got)
		}
	}
}
