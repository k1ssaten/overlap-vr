package look

import (
	"fmt"
	"math"
	"slices"
	"testing"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// TestOnlyOneStandsOut: while one station is asked for, the others step back in the picture. All of them come back after it.
func TestOnlyOneStandsOut(t *testing.T) {
	p := play(words.English, 968, 643, false)
	defer p.Close()
	both := append(frames(t), variants(t)...)
	dark := func(name string) (all []bool) {
		p.show(both[slices.IndexFunc(both, func(f stories.Frame) bool { return f.Name == name })])
		for _, i := range p.win.room.items {
			if i.station() {
				c := inkAt(p, i)
				all = append(all, int(c[0])+int(c[1])+int(c[2]) < 300)
			}
		}
		return
	}
	if all := dark("ceiling/settled glance way"); len(all) != 2 || !all[0] || all[1] {
		t.Errorf("asked for the first one: %v", all)
	}
	if all := dark("ceiling/settled"); len(all) != 2 || !all[0] || !all[1] {
		t.Errorf("after it: %v", all)
	}
}

// TestTheWayInThePicture: a page that tells the way to a station tells the one that its own picture shows. The angle is
// measured here between where the head looks and where the station stands in the picture, and not by the engine.
func TestTheWayInThePicture(t *testing.T) {
	ways := [...]engine.Way{"ahead", "ahead-right", "right", "behind-right", "behind", "behind-left", "left", "ahead-left"}
	told := map[engine.Way]int{}
	for _, l := range tongues {
		p, c := play(l, 968, 643, false), NewCard(l)
		p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
		all := append(frames(t), variants(t)...)
		// Somebody turns around in the room.
		at := slices.IndexFunc(all, func(f stories.Frame) bool { return f.Name == "ceiling/settled glance way" })
		for turned := 20.; turned < 360; turned += 20 {
			f := all[at]
			me := *f.Status.View.Me
			me.Q = geo.Yaw(geo.Rad(turned)).Mul(me.Q)
			f.Name += fmt.Sprint(" turned ", turned)
			f.Status.View.Me = &me
			f.Status.LookWay = new(engine.Compass).Step(f.Status.View, 0)
			all = append(all, f)
		}
		for _, f := range all {
			v := f.Status.View
			if v.Say != align.Glance && !(v.Say == align.Aligned && v.Look.On) {
				continue
			}
			p.show(f)
			c.Show(f.Status)
			m, page := p.win.room, p.win.page.Peek()
			var asked []*item
			for i := range m.inside {
				if i.name.Wanted {
					asked = append(asked, i)
				}
			}
			if len(asked) != 1 || v.Me == nil {
				continue
			}
			angle := func(i *item) float64 {
				front, to := m.head.Q.Rot(geo.V3{0, 0, -1}), i.at().P.Sub(m.head.P)
				turn := math.Atan2(to[0], -to[2]) - math.Atan2(front[0], -front[2])
				return math.Mod(turn*180/math.Pi+720, 360)
			}
			at := angle(asked[0])
			shown := ways[int(math.Round(at/45))%8]
			twice := slices.ContainsFunc(m.items, func(i *item) bool {
				return i.station() && i != asked[0] && ways[int(math.Round(angle(i)/45))%8] == shown
			})
			want := f.Status
			if want.LookWay = shown; twice || asked[0].Headset == nil { // only SteamVR has its place
				want.LookWay = engine.Marked
			}
			if right := words.For(l, want); !slices.Equal(page.Do, right.Do) {
				t.Errorf("%v %s: the station stands at %.0f degrees, and the page says %q, not %q", l, f.Name, at, page.Do, right.Do)
			}
			if right := words.ForCard(l, want); !slices.Equal(c.page.Do, right.Do) {
				t.Errorf("%v %s: the station stands at %.0f degrees, and the card says %q, not %q", l, f.Name, at, c.page.Do, right.Do)
			}
			told[want.LookWay]++
		}
		p.Close()
	}
	t.Log(told)
	if len(told) != len(ways)+1 {
		t.Errorf("only %v", told)
	}
}
