package main

import (
	"math"
	"math/rand/v2"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/truth"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// world is a SteamVR with a person who does what the voice says. The clock runs as fast as the program asks for it.
type world struct {
	t        float64
	rng      *rand.Rand
	runs     float64 // SteamVR runs from here
	ends     float64 // it ends for 5 s
	shows    float64 // it has a headset from here
	aligns   float64 // the devices are moved from here
	slips    float64
	wrong    geo.Move
	mute     bool
	heard    []string
	from, to place
	begin    float64
	read     float64
	sounds   []sound
}

type place struct {
	yaw, pitch float64
	at         geo.V3
}

func (w *world) Silent() uint32 {
	if w.mute {
		return 1
	}
	return 0
}

func (w *world) Chinese() bool { return true }

func (w *world) Say(text, _ string) {
	w.heard = append(w.heard, text)
	p := place{at: w.to.at, yaw: 0.8}
	switch {
	case strings.Contains(text, "平视"):
		p.pitch = 0
	case strings.Contains(text, "天花板"):
		p.pitch = 0.6
	case strings.Contains(text, "地板"):
		p.pitch = -0.6
	case strings.Contains(text, "左边"):
		p.yaw += 0.7
	case strings.Contains(text, "右边"):
		p.yaw -= 0.7
	case strings.Contains(text, "走两步"):
		p.at = p.at.Add(geo.V3{1, 0, 0.3})
	default:
		return
	}
	w.from, w.to, w.begin = w.now(w.t), p, w.t+1
}

func (w *world) now(t float64) place {
	s := max(0, min(1, t-w.begin))
	s = s * s * (3 - 2*s)
	return place{w.from.yaw + (w.to.yaw-w.from.yaw)*s, w.from.pitch + (w.to.pitch-w.from.pitch)*s, w.from.at.Mix(w.to.at, s)}
}

func (w *world) head(t float64) geo.Move {
	p := w.now(t)
	q := geo.Yaw(p.yaw).Mul(geo.FromVec(geo.V3{p.pitch}))
	return geo.Move{Q: q, P: p.at.Add(geo.V3{0, 1.6, 0}).Add(q.Rot(geo.V3{0, 0.1, -0.1}))}
}

func (w *world) up() bool { return w.t >= w.runs && !(w.ends > 0 && w.t > w.ends && w.t < w.ends+5) }

func (w *world) watch() (vr.Viewer, error) {
	if !w.up() {
		return nil, vr.ErrNotRunning
	}
	w.read = w.t
	return w, nil
}

var raw = geo.Move{Q: geo.Yaw(2), P: geo.V3{1, -2, 0.5}} // the lighthouse world in SteamVR's

func (w *world) Poll() (vr.Frame, error) {
	if !w.up() {
		return vr.Frame{}, vr.ErrEnded
	}
	f := vr.Frame{Session: 1}
	small := func() geo.V3 {
		return geo.V3{w.rng.NormFloat64(), w.rng.NormFloat64(), w.rng.NormFloat64()}.Mul(0.0002)
	}
	for ; w.t >= w.shows && w.read < w.t; w.read += 1. / 90 {
		h := w.head(w.read)
		f.Heads = append(f.Heads, match.Pose{T: w.read, P: h.P.Add(small()), Q: h.Q})
	}
	tied := geo.Move{Q: geo.FromVec(geo.V3{1, 0.5, 0.2}), P: geo.V3{0.03, 0.12, 0.05}}
	if w.slips > 0 && w.t > w.slips {
		tied = tied.Of(geo.Move{Q: geo.FromVec(geo.V3{0.1}), P: geo.V3{0.02}})
	}
	d := raw.Inv().Of(w.head(w.t).Of(tied))
	d.P = d.P.Add(small())
	f.Devices = []vr.Device{
		{Index: 1, Kind: vr.Station, Valid: true, T: w.t, Pose: geo.Still, Serial: "LHB-SECRET"},
		{Index: 3, Kind: vr.Controller, Valid: true, T: w.t, Pose: geo.Move{Q: geo.One, P: small()}, Serial: "LHR-SECRET"},
		{Index: 4, Kind: vr.Tracker, Valid: true, T: w.t, Pose: d, Serial: "LHR-SECRET"},
	}
	return f, nil
}

func (w *world) Moved() (geo.Move, bool) { return w.wrong.Of(raw), w.t >= w.aligns }
func (w *world) Close()                  {}

func play(t *testing.T, w *world, dirs ...string) (screen string, all string) {
	w.rng = rand.New(rand.NewPCG(1, 2))
	w.t, w.to.yaw, w.from.yaw = 100, 0.8, 0.8
	if w.wrong == (geo.Move{}) {
		w.wrong = geo.Still
	}
	var out strings.Builder
	x := &tool{
		watch: w.watch, now: func() float64 { return w.t },
		sleep: func(d time.Duration) {
			if w.t += d.Seconds(); w.t > 1000 {
				t.Fatalf("it does not end: %q", w.heard)
			}
		},
		date: func() time.Time { return time.Date(2026, 1, 2, 3, 4, 5, 0, time.UTC) },
		face: &face{out: &out, voice: w, beep: func(s sound) { w.sounds = append(w.sounds, s) }},
		dirs: dirs,
	}
	x.measure()
	screens := strings.Split(out.String(), wordsTitle)
	return screens[len(screens)-1], out.String()
}

func lastLine(s string) string {
	lines := strings.Split(strings.TrimSpace(s), "\n")
	return lines[len(lines)-1]
}

func TestFromTheFirstWordToTheNumber(t *testing.T) {
	dir := t.TempDir()
	// The devices are shown 20 mm to the right of a user who looks along the yaw 0.8.
	w := &world{runs: 103, shows: 106, aligns: 110, wrong: geo.Move{Q: geo.One, P: geo.Yaw(0.8).Rot(geo.V3{0.02})}}
	screen, all := play(t, w, filepath.Join(dir, "missing"), dir)
	t.Log("\n" + all)
	t.Logf("%.0f s after the alignment", w.t-w.aligns)
	if got := lastLine(screen); got != "手上的误差大约 20 毫米：手柄显示的位置比真手偏右。" {
		t.Error(got)
	}
	for _, words := range []string{"连不上 SteamVR", "没有头显的画面", "没有在对齐"} {
		if !strings.Contains(all, words) {
			t.Errorf("%s was not said", words)
		}
	}
	if len(w.sounds) != 13 || w.sounds[12] != soundDone {
		t.Errorf("sounds %v", w.sounds)
	}
	text, err := os.ReadFile(filepath.Join(dir, "truth-20260102-030405.txt"))
	if err != nil {
		t.Fatal(err)
	}
	t.Log("\n" + string(text))
	poses, err := os.ReadFile(filepath.Join(dir, "truth-20260102-030405-raw.csv"))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(text)+string(poses), "SECRET") {
		t.Error("a serial number is in a file")
	}
	for _, what := range []string{",head,", ",device,4,", ",move,", ",step,"} {
		if !strings.Contains(string(poses), what) {
			t.Errorf("no %s in the raw poses", what)
		}
	}
	t.Logf("raw poses: %d kB\n%s", len(poses)/1000, poses[:600])
}

func TestAlreadyLookingUpAtStart(t *testing.T) {
	w := &world{from: place{pitch: 0.6}, to: place{pitch: 0.6}}
	play(t, w, t.TempDir())
	if len(w.sounds) != 13 || w.sounds[12] != soundDone {
		t.Fatalf("did not complete the measurement: %v", w.heard)
	}
}

func TestTheReasonIsSaidWhenThereIsNoNumber(t *testing.T) {
	w := &world{slips: 125}
	screen, _ := play(t, w, t.TempDir())
	if got := lastLine(screen); !strings.Contains(got, "松动") {
		t.Error(got)
	}
}

func TestSteamVRMayEndInTheMiddle(t *testing.T) {
	w := &world{ends: 118, mute: true}
	screen, all := play(t, w, t.TempDir())
	if got := lastLine(screen); !strings.HasPrefix(got, "手上的误差大约 0 毫米") {
		t.Error(got)
	}
	if !strings.Contains(all, "连不上 SteamVR") || !strings.Contains(all, wordsNoVoice) {
		t.Error("not said")
	}
}

func TestSidesAreNamed(t *testing.T) {
	r := func(e geo.V3) string { return sides(errorOf(e)) }
	for want, e := range map[string]geo.V3{"偏右": {0.02, 0.005, 0}, "偏左、偏低": {-0.02, -0.02, 0}, "偏高、偏远": {0, 0.01, -0.015}, "偏近": {0, 0, 0.01}} {
		if got := r(e); got != want {
			t.Errorf("%v: %s", e, got)
		}
	}
	e := errorOf(geo.V3{0.002})
	e.Size = math.Pi / 100
	if got := sides(e); got != "" {
		t.Error(got)
	}
}

func errorOf(e geo.V3) truth.Error { return truth.Error{Mean: e, Size: e.Len()} }
