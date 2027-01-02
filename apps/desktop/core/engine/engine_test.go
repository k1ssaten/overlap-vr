package engine

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net"
	"os"
	"path/filepath"
	"testing"
	"testing/fstest"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/sim"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// The whole way, in real time and over a real connection: search, permission, poses, layout, answer, alignment.
func TestTheDemoReachesTheAlignment(t *testing.T) {
	if testing.Short() {
		t.Skip("takes 20 s")
	}
	dir := t.TempDir()
	e := New(Options{Data: dir, Driver: fstest.MapFS{}, Version: "1", Paths: filepath.Join(dir, "none"), Demo: true, Log: slog.New(slog.NewTextHandler(io.Discard, nil))})
	ctx, stop := context.WithTimeout(t.Context(), 40*time.Second)
	defer stop()
	done := make(chan struct{})
	go func() { e.Run(ctx); close(done) }()
	var seen []align.Say
	for ctx.Err() == nil {
		v := e.Status().View
		if len(seen) == 0 || seen[len(seen)-1] != v.Say {
			seen = append(seen, v.Say)
		}
		if v.Say == align.Aligned && v.NearMM > 0 && v.Me != nil && len(v.Things) == 7 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Log(seen)
	if ctx.Err() != nil {
		t.Errorf("%+v", e.Status().View)
	}
	stop()
	<-done
}

type loading struct {
	vr.Runtime
	request  bool
	failed   bool
	stations int
	stalled  float64
	ended    bool
}

func (r *loading) Poll() (vr.Frame, error) {
	if r.ended {
		return vr.Frame{}, vr.ErrEnded
	}
	f, err := r.Runtime.Poll()
	if r.stalled != 0 && err == nil {
		return vr.Frame{Session: f.Session, Stalled: true, Beat: r.stalled}, nil
	}
	f.Restart = r.request
	f.TapFailed = r.failed
	if err == nil {
		f.Devices = f.Devices[:r.stations]
	}
	return f, err
}

// SteamVR closes: its driver goes first, the process some seconds later. The page must not ask for a restart in between.
func TestTheEndOfSteamVRNeedsNoRestart(t *testing.T) {
	e := New(Options{Data: t.TempDir(), Log: slog.New(slog.NewTextHandler(io.Discard, nil))})
	now := 100.0
	room := sim.New(1, func() float64 { return now })
	r, _ := room.SteamVR()
	driver := &loading{Runtime: r, stations: 2}
	e.aligner.Open = func() (vr.Runtime, error) {
		if driver.ended {
			return nil, vr.ErrNotRunning
		}
		return driver, nil
	}
	e.setup = Setup{Found: true, Running: true, Driver: true}
	e.runningSince = now
	step := func(by float64) Status {
		now += by
		e.aligner.Step(now)
		return e.status(now)
	}
	step(.02)
	if s := step(60); !s.View.SteamVR || s.Setup.Restart {
		t.Fatalf("a running session: %+v", s.Setup)
	}
	driver.ended = true
	for _, by := range []float64{.02, 1, 4} {
		if s := step(by); s.View.SteamVR || s.Setup.Restart {
			t.Fatalf("the driver has just gone: %+v", s.Setup)
		}
	}
	if !step(2).Setup.Restart {
		t.Fatal("SteamVR goes on without our driver")
	}
}

func TestStallKeepsTheDriverInStatusHistoryAndFeedback(t *testing.T) {
	e := New(Options{Data: t.TempDir(), Log: slog.New(slog.NewTextHandler(io.Discard, nil))})
	now := 100.
	room := sim.New(1, func() float64 { return now })
	r, _ := room.SteamVR()
	driver := &loading{Runtime: r, request: true, stations: 2}
	e.aligner.Open = func() (vr.Runtime, error) { return driver, nil }
	e.setup = Setup{Found: true, Running: true, Driver: true}
	e.aligner.Hear(link.Connected{Hello: link.Hello{ID: "set", App: "1.0.0"}})
	e.aligner.Step(now)
	now += .1
	e.aligner.Step(now)
	before := e.sample()
	driver.stalled = now
	now += 60
	e.aligner.Step(now)
	s := e.status(now)
	if s.Setup.Restart || !s.View.SteamVR || s.PageCode() != "stream_lost" || !before.active || e.sample() != before {
		t.Fatalf("page %s, before %+v, after %+v", s.PageCode(), before, e.sample())
	}
	pc := e.feedbackPC("en")
	if !pc.SteamVRRunning || !pc.Running || pc.Restart || pc.Stations != 2 || pc.Streamer == "" || len(pc.Serials) != 2 || pc.Page != s.PageCode() {
		t.Fatal("lost the current session in feedback")
	}
	if err := e.Store.KeepReplacement(e.aligner.DriverSession()); err != nil {
		t.Fatal(err)
	}
	if !e.status(now).Setup.Restart {
		t.Fatal("a stall hid a real driver replacement")
	}
}

func TestRestartWaitsForTheDriverAndClearsOnTheFirstFrame(t *testing.T) {
	e := New(Options{Data: t.TempDir(), Log: slog.New(slog.NewTextHandler(io.Discard, nil))})
	now := 100.0
	room := sim.New(1, func() float64 { return now })
	r, _ := room.SteamVR()
	driver := &loading{Runtime: r}
	e.aligner.Open = func() (vr.Runtime, error) { return driver, nil }
	e.setup = Setup{Running: true, Driver: true}
	e.runningSince = now
	if e.status(now+5.99).Setup.Restart || !e.status(now+6).Setup.Restart {
		t.Fatal("wrong startup grace period")
	}
	now += 6.01
	check := func(want bool) {
		t.Helper()
		now += 0.02
		e.aligner.Step(now)
		if s := e.status(now); s.Setup.Restart != want {
			t.Fatalf("restart: %+v", s)
		}
	}
	check(false)
	driver.request = true
	check(true)
	driver.stations = 1
	check(false)
	driver.stations = 2
	check(false)
	driver.failed = true
	check(true)
	if !e.Status().View.TapFailed {
		t.Fatal("missing tap failure in the room view")
	}
	driver.failed = false
	check(false)
	if err := e.Store.KeepReplacement(1); err != nil {
		t.Fatal(err)
	}
	check(true)
	if err := e.Store.KeepReplacement(2); err != nil {
		t.Fatal(err)
	}
	check(false)
}

func TestOnlyACompleteScanCanReleaseAConflict(t *testing.T) {
	dir := t.TempDir()
	registry := filepath.Join(dir, "openvrpaths.vrpath")
	driver := filepath.Join(dir, "drivers", "third")
	manifest := filepath.Join(driver, "driver.vrdrivermanifest")
	settings := filepath.Join(dir, "steamvr.vrsettings")
	if err := os.MkdirAll(driver, 0700); err != nil {
		t.Fatal(err)
	}
	write := func(path, text string) {
		t.Helper()
		if err := os.WriteFile(path, []byte(text), 0600); err != nil {
			t.Fatal(err)
		}
	}
	data, err := json.Marshal(map[string][]string{"runtime": {dir}, "config": {dir}})
	if err != nil {
		t.Fatal(err)
	}
	write(registry, string(data))
	write(manifest, `{"name":"spacecalibrator"}`)
	write(settings, "{}")
	e := New(Options{Data: dir, Paths: registry, Log: slog.New(slog.NewTextHandler(io.Discard, nil))})
	check := func(want string) {
		t.Helper()
		e.Look()
		if got := e.rivals().Moves; got != want {
			t.Fatalf("active driver %q, want %q", got, want)
		}
	}
	check("spacecalibrator")
	for _, path := range []string{registry, manifest, settings} {
		good, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		write(path, "{")
		check("spacecalibrator")
		write(path, string(good))
	}
	write(settings, `{"driver_spacecalibrator":{"enable":false}}`)
	check("")
}

func installOptions(t *testing.T) Options {
	t.Helper()
	dir := t.TempDir()
	o := Options{Data: dir, Paths: filepath.Join(dir, "paths.json"), Version: "2", Log: slog.New(slog.NewTextHandler(io.Discard, nil)),
		Driver: fstest.MapFS{
			"driver.vrdrivermanifest":      {Data: []byte(`{"name":"overlap"}`)},
			"bin/win64/driver_overlap.dll": {Data: []byte("v2")},
		}}
	data, err := json.Marshal(map[string][]string{"runtime": {dir}})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(o.Paths, data, 0600); err != nil {
		t.Fatal(err)
	}
	return o
}

// Before the first look nobody knows if SteamVR is there. The log must not say that it is missing, or each report has a fault.
func TestNothingIsMissingBeforeTheFirstLook(t *testing.T) {
	e := New(installOptions(t))
	if s := e.Status(); !s.Setup.Unknown || s.PageCode() != "starting" {
		t.Errorf("%+v, page %q", s.Setup, s.PageCode())
	}
	looked := make(chan struct{})
	go func() { e.Looked(time.Minute); close(looked) }()
	e.Look()
	e.Look()
	<-looked
	if s := e.Status(); s.Setup.Unknown || s.PageCode() == "starting" {
		t.Errorf("after the look: %+v", s.Setup)
	}
}

func TestTurnOffOnlyTheOfferedAddon(t *testing.T) {
	e := withLHSync(t)
	for _, want := range []string{"lhsync", ""} {
		if s := e.Status().Setup; !s.Driver || s.Old != want {
			t.Fatalf("expected %q beside active driver: %+v", want, s)
		}
		if err := e.StopOld(); err != nil {
			t.Fatal(err)
		}
	}
}

// A press that changes nothing says why, and the button stays. Nothing is said to wait for the end of SteamVR, which has
// ended already.
func TestTurnOffTellsWhatFailed(t *testing.T) {
	e := withLHSync(t)
	settings := filepath.Join(e.o.Data, "steamvr.vrsettings")
	good, err := os.ReadFile(settings)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(settings, []byte("{"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := e.StopOld(); err == nil || e.Status().Setup.Waiting != "" {
		t.Fatalf("%v, waiting %q", err, e.Status().Setup.Waiting)
	}
	if err := e.StopRival(); err == nil {
		t.Error("nobody hears that the add-ons cannot be read")
	}
	// The user pressed while SteamVR ran. It ends, but the add-on cannot be switched off.
	e.pending = []string{"lhsync"}
	for i := range 5 {
		if e.Look(); (e.Status().Setup.Waiting != "") != (i < 4) {
			t.Fatalf("look %d: waiting %q", i+1, e.Status().Setup.Waiting)
		}
	}
	if err := os.WriteFile(settings, good, 0600); err != nil {
		t.Fatal(err)
	}
	if err := e.StopOld(); err != nil || e.Status().Setup.Old != "" {
		t.Errorf("%v %+v", err, e.Status().Setup)
	}
}

func withLHSync(t *testing.T) *Engine {
	t.Helper()
	o := installOptions(t)
	put := func(file, text string) {
		t.Helper()
		if err := os.MkdirAll(filepath.Dir(file), 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(file, []byte(text), 0600); err != nil {
			t.Fatal(err)
		}
	}
	put(filepath.Join(o.Data, "drivers", "lhsync", "driver.vrdrivermanifest"), `{"name":"lhsync"}`)
	put(filepath.Join(o.Data, "steamvr.vrsettings"), "{}")
	paths, _ := json.Marshal(map[string][]string{"runtime": {o.Data}, "config": {o.Data}})
	put(o.Paths, string(paths))
	e := New(o)
	if err := e.InstallDriver(); err != nil {
		t.Fatal(err)
	}
	return e
}

func TestLiveInstallBeforeTheFirstFrameSurvivesAppRestart(t *testing.T) {
	o := installOptions(t)
	now := 100.
	room := sim.New(29, func() float64 { return now })
	start := func() *Engine {
		e := New(o)
		e.aligner.Open = room.SteamVR
		return e
	}
	if err := start().InstallDriver(); err != nil {
		t.Fatal(err)
	}
	check := func(want bool) {
		t.Helper()
		e := start()
		e.Look()
		e.setup.Running = true
		now += .02
		e.aligner.Step(now)
		s := e.status(now)
		if !s.Setup.Driver || s.View.Stations != 2 || s.Setup.Restart != want {
			t.Fatalf("restart %t: %+v", want, s.Setup)
		}
	}
	check(true)
	room.SetSteamVR(false)
	room.SetSteamVR(true)
	check(false)
}

func TestOptOutAlsoStopsAnOlderDriverStartingTheApp(t *testing.T) {
	o := installOptions(t)
	o.App = filepath.Join(o.Data, "PC.exe")
	if err := New(o).InstallDriver(); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(o.Data, "steamvr", "app.txt")
	if b, err := os.ReadFile(path); err != nil || string(b) != o.App {
		t.Fatal("missing launch file")
	}
	o.Version = "3"
	e := New(o)
	settings := e.Store.Settings()
	settings.WithSteamVR = false
	if err := e.Store.SetSettings(settings); err != nil {
		t.Fatal(err)
	}
	if err := e.Look(); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Fatal("old driver can still launch the app")
	}
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(path, "busy"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	if err := e.Look(); err == nil {
		t.Fatal("reported success with a blocked launch file")
	}
}

func TestRestartBetweenProcessSnapshots(t *testing.T) {
	e := New(installOptions(t))
	if err := e.InstallDriver(); err != nil {
		t.Fatal(err)
	}
	e.look(41, false, "", setup.NotElevated)
	e.runningSince -= 10
	e.driverSeen = e.runningSince
	if e.Status().PageCode() != "driver_hidden" {
		t.Fatal("missed a background server")
	}
	e.look(42, false, "", setup.NotElevated)
	if e.Status().Setup.Restart {
		t.Fatal("offered to end the new server")
	}
	// Use an exact start for the boundary check. A fractional start
	// plus six seconds can round down when we subtract it again.
	e.runningSince, e.driverSeen = 100, 90
	e.look(42, false, "", setup.NotElevated)
	if e.status(105.9).Setup.Restart || e.status(106).PageCode() != "driver_hidden" {
		t.Fatal("the same process must get exactly one startup delay")
	}
}

func TestMissingDriverRecordsTheRepairReason(t *testing.T) {
	o := installOptions(t)
	var log bytes.Buffer
	o.Log = slog.New(slog.NewTextHandler(&log, nil))
	delete(o.Driver.(fstest.MapFS), "bin/win64/driver_overlap.dll")
	e := New(o)
	if err := e.InstallDriver(); err == nil || !bytes.Contains(log.Bytes(), []byte("fault pc.driver_incomplete")) {
		t.Fatalf("install returned %v, log %s", err, log.String())
	}
}

// The reason goes away with the fault, and a look at the setup in between must not lose it.
func TestTheReasonOfAMissingCard(t *testing.T) {
	e := New(installOptions(t))
	e.SetCardRefused(RestartHelps)
	e.look(21, true, "", setup.Elevated)
	if s := e.Status().Setup; !s.PanelUnavailable || s.CardRefused != RestartHelps {
		t.Fatalf("%+v", s)
	}
	for _, unavailable := range []bool{true, false} {
		e.SetCardRefused(StartAsUsual)
		e.SetPanelUnavailable(unavailable)
		if s := e.Status().Setup; s.PanelUnavailable != unavailable || s.CardRefused != "" {
			t.Fatalf("%+v", s)
		}
	}
}

// An unseen station normally keeps its pose in the driver. Even if the
// driver retires its slot, a smaller layout alone cannot prove a move.
func TestFewerStationsDoNotAskForAnotherMeasurement(t *testing.T) {
	now := 100.
	e := New(Options{Data: t.TempDir(), Log: slog.New(slog.DiscardHandler)})
	r := sim.New(73, func() float64 { return now })
	r.Alike(4, 0, 700)
	runtime, _ := r.SteamVR()
	driver := &loading{Runtime: runtime, stations: 4}
	a := e.aligner
	a.Open = func() (vr.Runtime, error) { return driver, nil }
	var layout link.Layout
	a.Send = func(msg any) {
		if next, ok := msg.(link.Layout); ok {
			layout = next
		}
	}
	e.hear(link.Connected{Hello: link.Hello{ID: "set"}})
	step := func() {
		before := now
		now += .02
		name, poses := r.HeadsInHeadset(before, now)
		e.hear(link.Heads{Room: name, Poses: poses})
		a.Step(now)
	}
	for range 50 {
		step()
	}
	e.hear(r.Answer(layout))
	for range 600 {
		step()
	}
	for _, n := range []int{4, 2, 1, 0, 2, 4} {
		driver.stations = n
		want := align.Aligned
		if n < 2 {
			want = align.NoStations
		}
		for range 150 {
			step()
			if got := e.status(now).View.Say; got != want {
				t.Fatalf("with %d stations in the layout: %s, want %s", n, got, want)
			}
			if _, on := runtime.Moved(); !on {
				t.Fatalf("lost the driver transform with %d stations", n)
			}
		}
	}
}

// Startup can discover a saved headset while SteamVR is already streaming.
// Only a failed attempt is a reason to ask the user to open its app.
func TestGiveThePairedHeadsetTimeToAnswer(t *testing.T) {
	e := New(Options{Data: t.TempDir(), Log: slog.New(slog.DiscardHandler)})
	e.Store.Keep(link.Known{ID: "hs", Key: "v3:" + link.NewSecret(32)})
	now := 100.
	e.aligner.Open = sim.New(34, func() float64 { return now }).SteamVR
	now++
	e.aligner.Step(now)
	l, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	l.SetDeadline(time.Now().Add(3 * time.Second))
	e.client.Address = l.Addr().String()
	ctx, stop := context.WithCancel(t.Context())
	defer stop()
	done := make(chan struct{})
	go func() { defer close(done); e.client.Run(ctx) }()
	conn, err := l.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if v := e.status(now).View; !v.Head || v.Say != align.Joining || v.Linked {
		t.Errorf("before the reply: %s, streaming %t, linked %t", v.Say, v.Head, v.Linked)
	}
	stop()
	<-done
	if v := e.status(now).View; v.Say != align.NoHeadset {
		t.Fatalf("after the attempt: %s", v.Say)
	}
}

func TestManualAddressShowsWhichAppIsOld(t *testing.T) {
	t.Run("headset", func(t *testing.T) { mismatch(t, 2, align.UpdateHeadset) })
	t.Run("PC", func(t *testing.T) { mismatch(t, 4, align.UpdatePC) })
}

func mismatch(t *testing.T, version int, say align.Say) {
	e := New(Options{Data: t.TempDir(), Log: slog.New(slog.DiscardHandler)})
	listener, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	listener.SetDeadline(time.Now().Add(3 * time.Second))
	e.client.Address = listener.Addr().String()
	ctx, cancel := context.WithCancel(t.Context())
	done := make(chan struct{})
	go func() { defer close(done); e.client.Run(ctx) }()
	defer func() { cancel(); <-done }()
	conn, err := listener.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(3 * time.Second))
	var hello link.Hello
	if err := json.NewDecoder(conn).Decode(&hello); err != nil || hello.V != 3 {
		t.Fatalf("unexpected greeting: %+v, %v", hello, err)
	}
	if _, err := fmt.Fprintf(conn, "{\"t\":\"hello\",\"v\":%d,\"id\":\"hs\"}\n", version); err != nil {
		t.Fatal(err)
	}
	if n, err := conn.Read(make([]byte, 1)); n != 0 || err != io.EOF {
		t.Fatalf("expected close after greeting, got %d bytes, %v", n, err)
	}
	if v := e.Status().View; v.Say != say || v.Linked || v.Pairing != nil || len(e.Store.Headsets()) != 0 {
		t.Fatalf("protocol mismatch: %+v", v)
	}
}
