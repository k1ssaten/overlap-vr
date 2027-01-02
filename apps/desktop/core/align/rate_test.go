package align

import (
	"fmt"
	"math/rand/v2"
	"slices"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// Keep hz samples of each 90 from the stream, without slowing the headset app.
type limitedStream struct {
	vr.Runtime
	hz, n int
	gap   func() int // optional intervals in 90 Hz ticks
}

func (s *limitedStream) Poll() (vr.Frame, error) {
	f, err := s.Runtime.Poll()
	kept := f.Heads[:0]
	for _, p := range f.Heads {
		if s.gap != nil {
			if s.n == 0 {
				kept = append(kept, p)
				s.n = s.gap()
			}
			s.n--
			continue
		}
		if s.n == 0 || s.n*s.hz/90 != (s.n-1)*s.hz/90 {
			kept = append(kept, p)
		}
		s.n++
	}
	f.Heads = kept
	return f, err
}

func TestBurstsDuringAStationCheck(t *testing.T) {
	b := aligned(t, 41)
	b.a.Hear(link.State{Room: b.a.room, Awake: true, SD: .072})
	b.run(.2, nil)
	b.want(Relook, 5)
	s := &limitedStream{Runtime: b.a.runtime, hz: 10}
	b.a.runtime = s
	b.run(.4, nil)
	b.want(Relook, 5) // not enough intervals yet
	b.seen = nil
	for range 18 {
		s.hz = 90
		b.run(.18, nil)
		s.hz = 10
		b.run(.38, nil)
	}
	if !slices.Equal(b.seen, []Say{Relook, NoHead}) {
		t.Errorf("short bursts changed the prompt: %v", b.seen)
	}
	s.hz = 15
	b.run(1.2, nil)
	b.want(Relook, 5)
	if b.pc.Say != string(Relook) || b.a.View().Hold.On {
		t.Error("the stream recovered but the stations still need a check")
	}
}

func TestStreamWithFewHeadPoses(t *testing.T) {
	for _, hz := range []int{90, 45, 30, 20, 15, 10, 8, 5} {
		t.Run(fmt.Sprint(hz), func(t *testing.T) {
			b := aligned(t, 41)
			s := &limitedStream{Runtime: b.a.runtime, hz: hz}
			b.a.runtime = s
			b.seen = nil
			b.run(16, nil)
			want := Aligned
			if hz == 10 {
				want = Paused
			} else if hz < 10 {
				want = NoHead
			}
			if len(b.seen) > 3 || b.a.Say() != want {
				t.Errorf("unchanged origin: %s, %d transitions", b.a.Say(), len(b.seen)-1)
			}
			b.room.RecenterBy(geo.Move{Q: geo.One, P: geo.V3{.3}})
			deadline := 15.
			if want == Paused {
				before, _ := s.Moved()
				b.run(40, func() {
					if after, on := s.Moved(); !on || after != before || b.a.Say() != Paused || b.a.View().Hold.On {
						t.Fatal("changed the command during passthrough")
					}
				})
				s.hz, want, deadline = 90, Aligned, 4
			}
			start, corrected, wrong := b.now, 0., 0.
			b.run(40, func() {
				off := b.room.Off()
				if off > .05 && (b.a.Say() == Aligned || b.a.View().Hold.On || b.pc.Say == string(Aligned)) {
					wrong += .02
				}
				if corrected == 0 && off < .005 {
					corrected = b.now - start
				}
			})
			t.Logf("wrong %.2fs, corrected at %.2fs", wrong, corrected)
			limit := map[int]float64{90: .08, 45: .14, 30: 0, 20: 1.04, 15: 2}
			if wrong > limit[hz]+1e-6 || corrected == 0 || corrected > deadline {
				t.Error("missed a change of origin or confirmed a stale fit")
			}
			b.want(want, 5)
			s.hz = 90
			b.run(5, nil)
			b.want(Aligned, 5)
		})
	}
}

func TestPassthrough(t *testing.T) {
	b := aligned(t, 41)
	raw := b.a.runtime
	random := rand.New(rand.NewPCG(91, 12))
	// Delivery one frame early or late gives 78 to 122 ms between poses.
	phase := 0
	jitter := func() int {
		old := phase
		phase = random.IntN(3) - 1
		return 9 + phase - old
	}
	unstable := func() int { return 2 + random.IntN(23) }
	change := func(gap func() int, duration, deadline float64, want Say) {
		t.Helper()
		b.a.runtime = raw
		if gap != nil {
			b.a.runtime = &limitedStream{Runtime: raw, gap: gap}
		}
		was, start, delay := b.a.Say(), b.now, 0.
		before, _ := raw.Moved()
		b.seen = []Say{was}
		b.run(duration, func() {
			v := b.a.View()
			if v.Say == want && delay == 0 {
				delay = b.now - start
			}
			if v.Say == Paused {
				if !v.Head || v.Away || v.Hold.On || b.pc.Say != string(Joining) || b.pc.Near != 0 || b.a.Say() != Paused {
					t.Fatal("a paused stream was lost or confirmed")
				}
				if was == Aligned {
					if after, on := raw.Moved(); !on || after != before || v.Rough {
						t.Fatal("the synced room changed during passthrough")
					}
				}
			}
		})
		t.Logf("%s to %s in %.2fs: %v", was, want, delay, b.seen)
		if delay == 0 || delay > deadline || !slices.Equal(b.seen, []Say{was, want}) {
			t.Errorf("expected only %s -> %s within %.2fs", was, want, deadline)
		}
	}
	change(jitter, 35, .65, Paused)
	change(nil, 2, .6, Aligned)
	change(unstable, 6, 1, NoHead)
	change(jitter, 4, 1.3, Paused)
	change(unstable, 6, .7, NoHead)
	change(nil, 2, 1.2, Aligned)
	change(jitter, 2, .65, Paused)
	b.room.Stream(false)
	change(nil, 2, 1.55, NoHead)
	if v := b.a.View(); !v.Away || v.Head || v.Hold.On {
		t.Fatal("did not report a stopped stream")
	}
	b.room.Stream(true)
	b.run(6, nil)
	b.want(Aligned, 5)
}

func TestPauseBeforeFirstAlignment(t *testing.T) {
	for _, waiting := range []bool{true, false} {
		b := newBench(t, 41)
		b.connect()
		if waiting {
			b.a.Hear(link.State{Room: "world-1", Awake: true, Locked: 2, Step: link.StepIdle})
		}
		b.run(.12, nil)
		if !waiting {
			b.look()
		}
		b.run(.04, nil)
		if v := b.a.View(); v.Say != Joining || v.Matching != waiting {
			t.Fatalf("expected to be joining, waiting for stations %t: %s", waiting, v.Say)
		}
		s := &limitedStream{Runtime: b.a.runtime, hz: 10}
		b.a.runtime = s
		b.seen = []Say{Joining}
		b.run(6, func() {
			if _, on := s.Moved(); on || b.a.View().Hold.On {
				t.Fatal("first command during passthrough")
			}
		})
		if !slices.Equal(b.seen, []Say{Joining, Paused}) {
			t.Fatalf("unexpected prompts: %v", b.seen)
		}
		s.hz = 90
		b.run(.6, nil)
		if waiting {
			b.want(Joining, 1e9)
			b.look()
		}
		b.run(5, nil)
		b.want(Aligned, 5)
	}
}
