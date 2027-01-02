package vr

import (
	"fmt"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"unsafe"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// The driver's header and the Go structs must agree byte for byte.
func TestTheLayoutIsThatOfTheDriver(t *testing.T) {
	cxx, err := exec.LookPath("c++")
	if err != nil {
		t.Skip("no C++ compiler")
	}
	var c cShared
	want := map[string]uintptr{
		"sizeof(overlap_shared)":             sharedSize,
		"sizeof(overlap_device)":             unsafe.Sizeof(cDevice{}),
		"offsetof(overlap_shared, session)":  unsafe.Offsetof(c.Session),
		"offsetof(overlap_shared, beat)":     unsafe.Offsetof(c.Beat),
		"offsetof(overlap_shared, moved)":    unsafe.Offsetof(c.Moved),
		"offsetof(overlap_shared, move_seq)": unsafe.Offsetof(c.MoveSeq),
		"offsetof(overlap_shared, move_on)":  unsafe.Offsetof(c.MoveOn),
		"offsetof(overlap_shared, move_q)":   unsafe.Offsetof(c.MoveQ),
		"offsetof(overlap_shared, move_p)":   unsafe.Offsetof(c.MoveP),
		"offsetof(overlap_shared, app_beat)": unsafe.Offsetof(c.AppBeat),
		"offsetof(overlap_shared, heads)":    unsafe.Offsetof(c.Heads),
		"offsetof(overlap_shared, head)":     unsafe.Offsetof(c.Head),
		"offsetof(overlap_shared, device)":   unsafe.Offsetof(c.Device),
		"offsetof(overlap_device, serial)":   unsafe.Offsetof(c.Device[0].Serial),
		"offsetof(overlap_device, model)":    unsafe.Offsetof(c.Device[0].Model),
		"offsetof(overlap_device, system)":   unsafe.Offsetof(c.Device[0].System),
		"offsetof(overlap_device, pose)":     unsafe.Offsetof(c.Device[0].Pose),
		"OVERLAP_MAGIC":                      magic,
		"OVERLAP_VERSION":                    version,
		"OVERLAP_RESTART":                    restart,
		"OVERLAP_HEADS":                      heads,
		"OVERLAP_DEVICES":                    devices,
		"OVERLAP_TAP_FAILED":                 tapFailed,
		"OVERLAP_TAPPED":                     tapped,
		"(size_t)OVERLAP_TRACKER":            uintptr(Tracker),
	}
	var src strings.Builder
	src.WriteString("#include <stddef.h>\n#include \"shared.h\"\n")
	for k, v := range want {
		fmt.Fprintf(&src, "static_assert(%s == %d, %q);\n", k, v, k)
	}
	var a cApplied
	for k, v := range map[string]uintptr{
		"sizeof(overlap_applied)":            unsafe.Sizeof(a),
		"offsetof(overlap_applied, seq)":     unsafe.Offsetof(a.Seq),
		"offsetof(overlap_applied, on)":      unsafe.Offsetof(a.On),
		"offsetof(overlap_applied, session)": unsafe.Offsetof(a.Session),
		"offsetof(overlap_applied, q)":       unsafe.Offsetof(a.Q),
		"offsetof(overlap_applied, p)":       unsafe.Offsetof(a.P),
	} {
		fmt.Fprintf(&src, "static_assert(%s == %d, %q);\n", k, v, k)
	}
	file := filepath.Join(t.TempDir(), "check.cpp")
	if err := os.WriteFile(file, []byte(src.String()), 0o600); err != nil {
		t.Fatal(err)
	}
	header, _ := filepath.Abs("../../../driver/src")
	if out, err := exec.Command(cxx, "-std=c++17", "-fsyntax-only", "-I", header, file).CombinedOutput(); err != nil {
		t.Errorf("%s", out)
	}
}

func TestTheMemoryIsReadAndWritten(t *testing.T) {
	now := 100.0
	m := &cShared{Magic: magic, Version: version, Size: uint32(sharedSize), Session: 7, Beat: now}
	head := func(n int) {
		for range n {
			m.Head[m.Heads%heads] = cPose{T: 50 + float64(m.Heads), Q: [4]float64{1}}
			m.Heads++
		}
	}
	head(3)
	s, err := openShared(unsafe.Pointer(m), func() float64 { return now }, func() {}, nil)
	if err != nil {
		t.Fatal(err)
	}
	copy(m.Device[0].System[:], "pico")
	copy(m.Device[0].Model[:], "PICO Space Pro")
	m.Device[0].Kind = int32(Head)
	m.Device[5] = cDevice{Seq: 2, Kind: int32(Station), Generation: 2, Channel: 3, Valid: 1, Pose: cPose{T: 60, P: [3]float64{1, 2, 3}, Q: [4]float64{1}}}
	copy(m.Device[5].Serial[:], "LHB-1")
	m.Device[6] = cDevice{Seq: 3, Kind: int32(Tracker)} // the driver writes it now
	// The repeater of OpenHouse, as on the user's PC on 2026-12-27.
	m.Device[7] = cDevice{Seq: 2, Kind: int32(Tracker), Valid: 1, Pose: cPose{T: 60, P: [3]float64{0, -1000, 0}, Q: [4]float64{1}}}
	m.State = tapped | restart
	head(2)
	f, err := s.Poll()
	if err != nil || !f.Restart || len(f.Heads) != 2 || f.Heads[0].T != 53 || f.Streamer != "pico PICO Space Pro" || len(f.Devices) != 2 {
		t.Fatalf("%+v %v", f, err)
	}
	if d := f.Devices[1]; d.Serial != "LHB-1" || d.Channel != 3 || !d.Valid || d.Pose.P != (geo.V3{1, 2, 3}) {
		t.Errorf("%+v", d)
	}
	m.Device[5].Seq++
	if f, _ = s.Poll(); len(f.Devices) != 2 || f.Devices[1].Kind != Station {
		t.Error("lost the station during a write")
	}
	m.Device[5] = cDevice{Seq: 4}
	if f, _ = s.Poll(); len(f.Devices) != 1 {
		t.Error("kept a retired station")
	}
	m.Beat = now + .01
	head(1000)
	if f, _ = s.Poll(); len(f.Heads) != heads/2 || f.Heads[len(f.Heads)-1].T != 50+float64(m.Heads-1) {
		t.Errorf("%d heads after a long pause", len(f.Heads))
	}
	if err := s.Move(geo.Move{Q: geo.Yaw(1), P: geo.V3{1}}, true); err != nil || m.MoveOn != 1 || m.MoveP[0] != 1 || m.MoveSeq != 2 {
		t.Errorf("%v %+v", err, m.MoveOn)
	}
	if s.Move(geo.Move{Q: geo.One, P: geo.V3{math.NaN()}}, true); m.MoveOn != 0 || m.MoveP[0] != 0 {
		t.Error("a broken move was sent")
	}
	// An app that ended while it wrote has left the counter odd. The next one repairs it.
	m.MoveSeq, m.MoveOn = 7, 1
	if _, on := s.Moved(); on {
		t.Error("a move that was half written is used")
	}
	want := geo.Move{Q: geo.Yaw(0.5), P: geo.V3{0, 0, 2}}
	if s.Move(want, true); m.MoveSeq != 8 {
		t.Errorf("counter %d", m.MoveSeq)
	}
	if got, on := s.Moved(); !on || got.P != want.P || got.Q.Angle(want.Q) > 1e-9 {
		t.Errorf("%v %v", got, on)
	}
	now += silent + 1
	if _, err := s.Poll(); err != ErrEnded {
		t.Errorf("%v", err)
	}
	m.Version = 2
	if _, err := openShared(unsafe.Pointer(m), func() float64 { return now }, func() {}, nil); err != ErrVersion {
		t.Errorf("%v", err)
	}
}

func TestNewDriverDoesNotInheritAWriteFromTheOldSession(t *testing.T) {
	now := 10.0
	c := &cShared{Magic: magic, Version: version, Size: uint32(sharedSize), Session: 1, Beat: now, MoveOn: 1}
	s, err := openShared(unsafe.Pointer(c), func() float64 { return now }, func() {}, nil)
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := s.Moved(); ok {
		t.Fatal("adopted a zero quaternion rejected by the driver")
	}
	if err := s.Move(geo.Still, true); err != nil {
		t.Fatal(err)
	}
	seq := c.MoveSeq
	now += 0.02
	if err := s.Move(geo.Still, true); err != nil || c.MoveSeq != seq || c.AppBeat != now {
		t.Fatal("keeping a move opened a partial write")
	}
	c.Session++
	c.MoveOn, c.MoveSeq = 0, 0
	if err := s.Move(geo.Still, true); err != ErrEnded || c.MoveSeq != 0 || c.MoveOn != 0 {
		t.Fatal("wrote into a new session")
	}
}

// The driver cleared the mapping after the old app wrote Q, but before it
// wrote P and MoveOn. The old app's final compare and swap will fail.
func TestRestartDuringMove(t *testing.T) {
	c := &cShared{Magic: magic, Version: version, Size: uint32(sharedSize), Session: 2, Beat: 10, MoveQ: geo.One, MoveP: geo.V3{1}, MoveOn: 1}
	s := shared{m: c, session: 2, now: func() float64 { return 10 }}
	if got, on := s.Moved(); on {
		t.Errorf("inherited an unpublished move after restart: %v", got)
	}
	want := geo.Move{Q: geo.One, P: geo.V3{1}}
	if err := s.Move(want, true); err != nil || c.MoveSeq == 0 {
		t.Errorf("first command was never published: seq=%d, err=%v", c.MoveSeq, err)
	}
	c.MoveSeq = math.MaxUint32 - 1
	if err := s.Move(geo.Still, true); err != nil || c.MoveSeq == 0 || c.MoveSeq&1 != 0 {
		t.Errorf("counter wrapped to an unpublished command: seq=%d, err=%v", c.MoveSeq, err)
	}
}

func TestTwoWritersShareOneCommand(t *testing.T) {
	c := &cShared{Magic: magic, Version: version, Size: uint32(sharedSize), Session: 1, Beat: 10}
	done := make(chan error, 2)
	for i := range 2 {
		go func() {
			s := shared{m: c, session: 1, now: func() float64 { return 10 }}
			for k := range 1000 {
				n := float64(2*k + i + 1)
				if err := s.Move(geo.Move{Q: geo.Yaw(n), P: geo.V3{n}}, true); err != nil {
					done <- err
					return
				}
			}
			done <- nil
		}()
	}
	for range 2 {
		if err := <-done; err != nil {
			t.Error(err)
		}
	}
	if c.MoveOn == 0 || geo.Q(c.MoveQ) != geo.Yaw(c.MoveP[0]) {
		t.Errorf("parts of two commands: q=%v, p=%v", c.MoveQ, c.MoveP)
	}
}

func TestTakeoverUsesOnlyTheDriversCompleteLiveCommand(t *testing.T) {
	page := &cShared{Magic: magic, Version: version, Size: uint32(sharedSize), Session: 7, Beat: 10, MoveSeq: 5, MoveOn: 0, MoveP: geo.V3{9}, MoveQ: geo.One}
	s := shared{m: page, session: 7, now: func() float64 { return 10 }}
	last := cApplied{Seq: 4, On: 1, Session: 7, Q: geo.Yaw(.3), P: geo.V3{1, 2, 3}}
	if got, on := s.applied(5, &last); !on || got.P != last.P || got.Q.Angle(last.Q) > 1e-9 {
		t.Fatalf("lost complete move: %v %t", got, on)
	}
	for _, change := range []func(*cApplied){
		func(a *cApplied) { a.Seq = 0 },
		func(a *cApplied) { a.Seq = 3 },
		func(a *cApplied) { a.Session++ },
		func(a *cApplied) { a.On = 0 },
		func(a *cApplied) { a.Q[0] = 2 },
		func(a *cApplied) { a.P[1] = math.Inf(1) },
	} {
		bad := last
		change(&bad)
		if _, on := s.applied(5, &bad); on {
			t.Fatalf("accepted %+v", bad)
		}
	}
	page.MoveSeq = 6
	if _, on := s.applied(5, &last); on {
		t.Fatal("a complete command superseded the interrupted one")
	}
	page.MoveSeq = 5
	page.Session++
	if _, on := s.applied(5, &last); on {
		t.Fatal("adopted a move after a SteamVR restart")
	}
}

func TestPoseTapStartupAndFailure(t *testing.T) {
	for _, state := range []uint32{tapped, tapped | restart, tapFailed, tapFailed | restart} {
		m := &cShared{Magic: magic, Version: version, Size: uint32(sharedSize), Session: 7, Beat: 10, State: state}
		s, err := openShared(unsafe.Pointer(m), func() float64 { return 11 }, func() {}, nil)
		if err != nil {
			t.Fatal(err)
		}
		f, err := s.Poll()
		if err != nil || f.TapFailed != (state&tapFailed != 0) || f.Restart != (state&restart != 0) {
			t.Fatalf("state %d: %+v, %v", state, f, err)
		}
		s.Close()
	}
}
