package align

import (
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

// The SteamVR stream returns at a new origin. The headset stops talking
// before a single pair can say whether the old match still works.
func TestInterruptedOriginCheck(t *testing.T) {
	for _, stop := range []string{"close", "timeout"} {
		t.Run(stop, func(t *testing.T) {
			b := aligned(t, 41)
			r := &pausedStream{b.a.runtime, true}
			b.a.runtime = r
			if stop == "timeout" {
				b.streamOnly(.9, nil)
			} else {
				b.run(.5, nil)
			}
			b.room.RecenterBy(geo.Move{Q: geo.One, P: geo.V3{.30}})
			r.paused = false
			b.streamOnly(.02, nil)
			if b.a.recovery.since == 0 {
				t.Fatal("no comparison in progress")
			}
			before, on := r.Moved()
			if stop == "close" {
				b.a.Hear(link.Closed{})
			}
			wrong := 0
			var last Say
			seen := map[Say]bool{}
			b.streamOnly(5, func() {
				v := b.a.View()
				if v.Say != last {
					if seen[v.Say] {
						t.Errorf("status returned to %s without a new head", v.Say)
					}
					last, seen[v.Say] = v.Say, true
				}
				if !b.a.headsetNow() && (v.Hold.On || v.Say == Holding || v.Say == Aligned) {
					wrong++
				}
			})
			after, stillOn := r.Moved()
			if !on || !stillOn || before != after || b.room.Off() < .29 {
				t.Error("abandoned the last driver command")
			}
			if wrong != 0 {
				t.Errorf("%d false confirmations, %.1f mm off, last %s", wrong, 1000*b.room.Off(), b.a.Say())
			}
			if stop == "close" {
				b.connect()
				b.run(.02, nil)
				b.look()
			}
			then := b.now
			back := 0.
			b.run(8, func() {
				if b.a.Say() == Aligned && b.room.Off() > .05 {
					t.Fatal("confirmed before correcting the origin")
				}
				if b.a.Say() == Aligned && back == 0 {
					back = b.now - then
				}
			})
			if back == 0 || back > 4 {
				t.Errorf("back %.2f s", back)
			}
			t.Logf("wrong %d frames, back %.2f s", wrong, back)
			b.want(Aligned, 6)
		})
	}
}

// A screen-off can be the last message, before the worker names a new room.
func TestLinkEndsAtScreenOff(t *testing.T) {
	b := aligned(t, 41)
	b.room.Sleep()
	b.a.Hear(link.State{Room: b.a.room, Awake: false})
	b.frozen(.5, nil)
	b.room.Wake()
	b.frozen(2, nil)
	if v := b.a.View(); v.Hold.On || v.Say == Holding {
		t.Errorf("claimed %s after sleep, %.1f mm off", v.Say, b.room.Off()*1000)
	}
	b.connect()
	b.run(1, nil)
	b.look()
	b.run(6, nil)
	b.want(Aligned, 6)
}
