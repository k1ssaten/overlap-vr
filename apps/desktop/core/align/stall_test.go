package align

import (
	"fmt"
	"slices"
	"strings"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

type stalledDriver struct {
	vr.Runtime
	clock   *float64
	beat    float64
	stopped bool
	writes  int
}

func (s *stalledDriver) Poll() (vr.Frame, error) {
	f, err := s.Runtime.Poll()
	if err != nil {
		return f, err
	}
	if !s.stopped {
		f.Beat, s.beat = *s.clock, *s.clock
		return f, nil
	}
	return vr.Frame{Session: f.Session, Beat: s.beat, Stalled: *s.clock-s.beat >= 3}, nil
}

func (s *stalledDriver) Move(m geo.Move, on bool) error {
	s.writes++
	return s.Runtime.Move(m, on)
}

func (b *bench) stall(seconds float64) *stalledDriver {
	b.t.Helper()
	r := &stalledDriver{Runtime: b.a.runtime, clock: &b.now}
	b.a.runtime = r
	b.run(.02, nil)
	r.stopped, r.writes, b.seen = true, 0, nil
	layout, session := b.layout, b.a.frame.Session
	before, on := r.Moved()
	b.run(seconds, func() {
		if b.a.runtime != r || b.layout != layout || b.a.frame.Session != session || b.pc.NoLayout || r.writes != 0 {
			b.t.Fatalf("lost session or wrote during stall: %s, %d writes", b.a.Say(), r.writes)
		}
	})
	if got, active := r.Moved(); got != before || active != on {
		b.t.Fatal("changed the applied command")
	}
	if v := b.a.View(); !v.SteamVR || v.Head || v.Hold.On || v.Say != NoHead || v.Stations != 2 || v.Devices != 0 {
		b.t.Fatalf("stall: %s, %d stations, %d live devices", v.Say, v.Stations, v.Devices)
	}
	return r
}

func TestDriverStall(t *testing.T) {
	for _, seconds := range []float64{4, 12, 60} {
		t.Run(fmt.Sprint(seconds), func(t *testing.T) {
			b := aligned(t, 41)
			if hz := map[float64]int{12: 30, 60: 72}[seconds]; hz != 0 {
				b.a.runtime = &limitedStream{Runtime: b.a.runtime, hz: hz}
			}
			var lines []string
			b.a.Log = func(line string) {
				if strings.Contains(line, "SteamVR") {
					lines = append(lines, line)
				}
			}
			layout, place := b.layout, b.a.place
			r := b.stall(seconds)
			if b.a.place != place || !b.a.placed || len(b.a.SteamStations()) != 2 || !b.a.RuntimeSummary().Driver {
				t.Fatal("lost the room")
			}
			r.stopped = false
			b.seen = []Say{NoHead}
			b.run(.12, nil)
			b.want(Aligned, 5)
			b.run(3, func() {
				if b.room.Off() > .005 {
					t.Fatal("devices jumped")
				}
			})
			if !slices.Equal(b.seen, []Say{NoHead, Aligned}) || b.layout != layout || len(lines) != 1 ||
				!strings.HasPrefix(lines[0], fmt.Sprintf("SteamVR stalled for %.0f.", seconds)) {
				t.Fatalf("states %v, logs %v", b.seen, lines)
			}
		})
	}
}

func TestRecenterDuringDriverStall(t *testing.T) {
	b := aligned(t, 41)
	// A refinement that was still gliding must not continue in the wrong world.
	adjusted := b.room.Answer(*b.layout)
	for i := range adjusted.Stations {
		adjusted.Stations[i].P[0] += .02
	}
	b.a.Hear(adjusted)
	r := b.stall(12)
	before, _ := r.Moved()
	b.look()
	b.room.RecenterBy(geo.Move{Q: geo.Yaw(.16), P: geo.V3{.3}})
	b.room.Stream(false)
	b.run(.1, nil)
	r.stopped = false
	b.run(.4, nil)
	if r.writes != 0 || b.a.Say() != NoHead {
		t.Fatal("heartbeat alone resumed movement")
	}
	b.room.Stream(true)
	b.run(4, func() {
		if m, on := r.Moved(); !on || m != before && b.room.Off() > .05 {
			t.Fatal("applied a correction for the old world")
		}
		if b.room.Off() > .05 && (b.a.Say() == Aligned || b.a.View().Hold.On || b.pc.Say == string(Aligned)) {
			t.Fatal("confirmed the old origin")
		}
	})
	b.want(Aligned, 6)
}

type stalledWrite struct{ vr.Runtime }

func (stalledWrite) Move(geo.Move, bool) error { return vr.ErrStalled }

func TestStallBetweenPollAndMove(t *testing.T) {
	b := aligned(t, 41)
	driver := b.a.runtime
	before, _ := driver.Moved()
	adjusted := b.room.Answer(*b.layout)
	for i := range adjusted.Stations {
		adjusted.Stations[i].P[0] += .2
	}
	b.a.Hear(adjusted)
	b.a.runtime = stalledWrite{driver}
	b.run(.02, nil)
	if b.a.runtime == nil || b.a.mover.now != before || !b.a.pending || b.a.Say() != NoHead {
		t.Fatal("rejected command changed the session or the applied placement")
	}
	b.look()
	b.a.runtime = driver
	b.run(.2, nil)
	b.want(Aligned, 5)
}

func TestStallDuringJoining(t *testing.T) {
	b := newBench(t, 41)
	b.connect()
	b.run(.2, nil)
	b.look()
	b.run(.5, nil)
	b.want(Joining, 1e9)
	r := b.stall(4)
	r.stopped = false
	b.run(5, nil)
	b.want(Aligned, 5)
}

func TestStallDuringSurvey(t *testing.T) {
	b := levelling(t)
	b.run(8, nil)
	s := b.a.survey
	if !s.pending() || s.before == nil {
		t.Fatal("expected pending survey")
	}
	r := b.stall(60)
	r.stopped = false
	b.run(1, nil)
	b.want(Aligned, 5)
	still := b.now - b.a.survey.still
	if !b.a.survey.pending() || !slices.Equal(s.before, b.a.survey.before) || still < 8 || still > 10 {
		t.Fatal("lost the survey or counted the stall as stillness")
	}
	b.room.ShiftLighthouseBy(geo.Move{P: geo.V3{.3}, Q: geo.One})
	b.run(.02, nil)
	if b.a.Say() == Aligned {
		t.Fatal("missed a change of raw origin after the stall")
	}
}

func TestStallDuringPause(t *testing.T) {
	b := aligned(t, 41)
	limited := &limitedStream{Runtime: b.a.runtime, hz: 10}
	b.a.runtime = limited
	b.run(1, nil)
	b.want(Paused, 5)
	r := b.stall(4)
	before, _ := r.Moved()
	b.room.RecenterBy(geo.Move{Q: geo.One, P: geo.V3{.3}})
	r.stopped = false
	b.run(2, func() {
		if after, on := r.Moved(); !on || after != before || b.a.Say() == Aligned {
			t.Fatal("continued a correction in passthrough")
		}
	})
	b.want(Paused, 310)
	limited.hz = 90
	b.run(4, nil)
	b.want(Aligned, 5)
}

func TestServerReplacedDuringStall(t *testing.T) {
	b := aligned(t, 41)
	r := b.stall(4)
	session := b.a.frame.Session
	b.room.SetSteamVR(false)
	b.run(.02, nil)
	if b.a.runtime != nil || b.a.placed || b.a.mover.on || b.a.Say() != NoSteamVR || !b.pc.NoLayout {
		t.Fatal("kept a dead session")
	}
	b.room.SetSteamVR(true)
	b.run(6, nil)
	if b.a.frame.Session == session || r.writes != 0 {
		t.Fatal("used the old session")
	}
	b.want(Aligned, 5)
}
