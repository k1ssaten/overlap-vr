package align

import (
	"math"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

func TestWalkRejectsAListWithNoRightOrder(t *testing.T) {
	for seed := uint64(8111); seed < 8117; seed++ {
		b := inAlikeRoom(t, seed, 4, 3, 1, nil)
		answer := b.room.Answer(*b.layout)
		answer.Others = answer.Others[:2]
		b.a.Hear(answer)
		b.run(1, nil)
		aStep(b, 0)
		// One step may already be enough to reject them all.
		if s := b.a.View().Say; s != Which && s != Look {
			t.Errorf("%s after one step", s)
		}
		aStep(b, 1)
		b.want(Look, 1e9)
		b.a.Hear(answer)
		b.run(1, nil)
		b.want(Look, 1e9)
		if _, on := b.a.runtime.Moved(); on {
			t.Fatal("moved devices without the right order")
		}
		b.look()
		aStep(b, 2)
		b.run(5, nil)
		b.want(Aligned, 6)
	}
}

func TestAPeriodicWaveCannotProveAnOrder(t *testing.T) {
	// A wave at 1 Hz disappears completely when positions one second apart are compared.
	for _, f := range []float64{.75, 1, 1.5} {
		for _, yaw := range []float64{math.Pi, math.Pi / 2} {
			p := picker{ways: []way{{pairs: 2, light: geo.Still}, {pairs: 2, light: geo.Move{Q: geo.Yaw(math.Pi)}}}}
			head := match.NewTrack(7)
			for i := 0; i < 800; i++ {
				now := float64(i) * .02
				pos := geo.V3{.28 * math.Cos(now), 1.6, 0}
				head.Add(match.Pose{T: now, P: pos, Q: geo.One})
				hand := geo.Yaw(yaw).Rot(pos).Add(geo.V3{0, -.3, .35 * math.Sin(2*math.Pi*f*now)})
				p.worn.add([]vr.Device{{Index: 3, Kind: vr.Controller, Valid: true, T: now, Pose: geo.Move{Q: geo.One, P: hand}}})
				if i%25 == 0 && i >= 200 {
					if line := p.step(head, now-.05, true); line != "" {
						t.Errorf("wave at %.2f Hz: %s", f, line)
						break
					}
				}
			}
		}
	}
}
