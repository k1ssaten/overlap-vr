package truth

import (
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// The other way to deal with a late head is to take all poses, also those in movement, and to solve the delay too. Here
// it is a little better, because it has more poses against the noise. But it needs a model of what the streamer does to a
// moving head, and only separate looks show a slip. So the looks are used as long as they are good enough.
func TestLooksDoNotNeedTheDelay(t *testing.T) {
	for _, x := range [][2]float64{{0, 0}, {30, 0}, {60, 0}, {30, 0.5}, {60, 0.5}} {
		c := normal(30, 1, x[0])
		c.uneven = x[1]
		var looks, ignored, solved, delay []float64
		for seed := range *people {
			head, device := match.NewTrack(300), match.NewTrack(300)
			var moved Move
			o := play(c, uint64(seed), func(f vr.Frame, m Move) {
				moved = m
				for _, h := range f.Heads {
					head.Add(h)
				}
				for _, d := range f.Devices {
					device.Add(match.Pose{T: d.T, P: d.Pose.P, Q: d.Pose.Q})
				}
			})
			if o.status.Failure != NoFailure {
				continue
			}
			end, _ := head.Last()
			fitAt := func(late float64) (fit, []Hold) {
				var h []Hold
				for at := end.T - o.seconds + 3; at < end.T-0.2; at += 0.25 {
					a, _, _, ok1 := head.At(at)
					b, _, _, ok2 := device.At(at - late)
					if ok1 && ok2 {
						h = append(h, Hold{T: at, Head: Move{Q: a.Q, P: a.P}, Device: Move{Q: b.Q, P: b.P}, Moved: moved})
					}
				}
				f, _, _ := descend(h, 1, nil, moved)
				return f, h
			}
			// The mistake in the middle of the hands of all places, as for the looks.
			off := func(f fit) float64 {
				want, got := V3{}, V3{}
				last := len(o.want) - 1
				g := o.guide
				centre, n := make([]V3, 3), make([]float64, 3)
				for _, l := range g.looks {
					centre[l.place], n[l.place] = centre[l.place].Add(l.head.P), n[l.place]+1
				}
				for i := range g.facing {
					for _, p := range hands {
						at := centre[i].Mul(1 / n[i]).Add(geo.Yaw(g.facing[i]).Rot(p))
						got = got.Add(moved.Of(f.world[0].Inv()).At(at).Sub(at).Mul(1 / float64(len(hands)*len(g.facing))))
					}
				}
				want = geo.Yaw(g.facing[0]).Rot(o.want[last].Mean)
				return got.Dist(want) * 1000
			}
			f, _ := fitAt(0)
			ignored = append(ignored, off(f))
			left := func(late float64) float64 {
				f, h := fitAt(late)
				return f.left / float64(len(h))
			}
			a, b := -0.08, 0.12
			for range 11 {
				x, y := a+(b-a)*0.382, a+(b-a)*0.618
				if left(x) < left(y) {
					b = y
				} else {
					a = x
				}
			}
			f, _ = fitAt((a + b) / 2)
			solved = append(solved, off(f))
			delay = append(delay, (a+b)/2*1000)
			looks = append(looks, o.off[len(o.off)-1]*1000)
		}
		t.Logf("%2.0f ms, uneven %.1f: looks %.1f, %.1f mm; all poses %.1f, %.1f; all poses and the delay (%.0f ms) %.1f, %.1f (median, 90 %%, %d people)", x[0], x[1],
			part(looks, .5), part(looks, .9), part(ignored, .5), part(ignored, .9), part(delay, .5), part(solved, .5), part(solved, .9), len(looks))
		if !(part(looks, .9) < 3.5) {
			t.Error("the delay does harm")
		}
	}
}
