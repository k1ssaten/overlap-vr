package main

import (
	"bytes"
	"context"
	"image"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

type hiddenPanel struct {
	starts atomic.Bool
	reads  atomic.Int32
}

func (s *hiddenPanel) Batteries() map[string]steamvr.Battery {
	s.reads.Add(1)
	return nil
}
func (*hiddenPanel) TrackerRole(vr.Device) string                 { return "" }
func (*hiddenPanel) PowerDevices() map[string]steamvr.PowerDevice { return nil }
func (*hiddenPanel) RequestOff(steamvr.PowerDevice) bool          { return false }

func (s *hiddenPanel) Starts() bool            { return s.starts.Load() }
func (s *hiddenPanel) SetStarts(on bool) error { s.starts.Store(on); return nil }
func (*hiddenPanel) Hide() error               { return nil }
func (*hiddenPanel) Picture() steamvr.Picture  { return steamvr.OnCard }
func (*hiddenPanel) Close()                    {}

func (*hiddenPanel) Show(*image.RGBA) error            { return nil }
func (*hiddenPanel) Visible() bool                     { return false }
func (*hiddenPanel) Events() ([]steamvr.Pointer, bool) { return nil, false }

type changingPanel struct {
	hiddenPanel
	changed func()
}

func (s *changingPanel) Starts() bool {
	s.changed()
	return s.hiddenPanel.Starts()
}

func TestSteamVRStartupKeepsChangesFromTheWindow(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	e := engine.New(engine.Options{Data: t.TempDir(), Log: log})
	p := &panel{engine: e, log: log}
	// The window saves another setting while the panel reads SteamVR's switch.
	s := &changingPanel{changed: func() {
		v := e.Store.Settings()
		v.Together = false
		if err := e.Store.SetSettings(v); err != nil {
			t.Fatal(err)
		}
	}}
	p.follow(s, true)
	if got := e.Store.Settings(); got.Together || got.WithSteamVR {
		t.Fatalf("lost a change: %+v", got)
	}
}

func TestSteamVRStartupWhileThePanelIsHidden(t *testing.T) {
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	e := engine.New(engine.Options{Data: t.TempDir(), Log: log})
	p := &panel{engine: e, log: log, up: func(bool) bool { return true }}
	synctest.Test(t, func(t *testing.T) {
		s := &hiddenPanel{}
		go p.serve(t.Context(), s, func() {})
		synctest.Wait()
		if !s.Starts() {
			t.Fatal("the initial setting did not reach SteamVR")
		}
		v := e.Store.Settings()
		v.WithSteamVR = false
		if err := e.Store.SetSettings(v); err != nil {
			t.Fatal(err)
		}
		time.Sleep(2 * panelAsks)
		synctest.Wait()
		if s.Starts() {
			t.Fatal("the desktop disabled startup but SteamVR still starts the app")
		}
		s.starts.Store(true)
		time.Sleep(2 * panelAsks)
		synctest.Wait()
		if !e.Store.Settings().WithSteamVR {
			t.Fatal("the change in SteamVR did not reach the desktop")
		}
		if s.reads.Load() != 1 {
			t.Fatal("expected one initial battery check")
		}
		time.Sleep(panelBattery)
		synctest.Wait()
		if s.reads.Load() != 2 {
			t.Fatal("expected one more battery check while hidden")
		}
	})
}

func TestPanelShutdownDuringStartup(t *testing.T) {
	p := &panel{data: t.TempDir(), log: slog.New(slog.NewTextHandler(io.Discard, nil))}
	path, version := p.mark()
	ctx, stop := context.WithCancel(t.Context())
	defer stop()
	if !p.recordOpening(ctx, "") {
		t.Fatal("panel did not start")
	}
	var exits sync.WaitGroup
	exits.Go(func() { stop(); p.finishOpening() })
	exits.Go(p.finishOpening)
	exits.Wait()
	if p.recordOpening(ctx, "") {
		t.Fatal("a late request recreated the marker after shutdown")
	}
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Fatalf("startup marker left after clean shutdown: %v", err)
	}
	// A process that never opened the panel must preserve two past failures.
	if err := os.WriteFile(path, []byte(version+version), 0o600); err != nil {
		t.Fatal(err)
	}
	if p.recordOpening(t.Context(), "") {
		t.Fatal("opened after two startup failures")
	}
	p.finishOpening()
	if _, err := os.Stat(path); err != nil {
		t.Fatal(err)
	}
	p.session++
	if !p.recordOpening(t.Context(), "") {
		t.Fatal("a new SteamVR could not open the panel")
	}
	p.finishOpening()
}

func TestUnusableMarkerIsNotACrash(t *testing.T) {
	p := &panel{data: t.TempDir(), log: slog.New(slog.DiscardHandler)}
	path, _ := p.mark()
	if err := os.MkdirAll(path, 0o700); err != nil {
		t.Fatal(err)
	}
	if !p.recordOpening(t.Context(), "") || p.marker != "" {
		t.Fatal("an unreadable marker disabled the device session")
	}
	if err := os.WriteFile(path+"-graphics", nil, 0o400); err != nil {
		t.Fatal(err)
	}
	if f, err := os.OpenFile(path+"-graphics", os.O_WRONLY, 0); err == nil {
		f.Close()
		t.Skip("the test process can write read-only files")
	}
	if !p.recordOpening(t.Context(), "-graphics") || p.marker != "" {
		t.Fatal("an unavailable marker disabled graphics")
	}
}

func TestPanelCrashBeforeFirstFrame(t *testing.T) {
	p := &panel{data: t.TempDir(), log: slog.New(slog.DiscardHandler)}
	for range 2 {
		if !p.recordOpening(t.Context(), "") {
			t.Fatal("could not connect")
		}
		p.finishOpening()
		if !p.recordOpening(t.Context(), "-graphics") {
			t.Fatal("could not present")
		}
		// Simulate process loss. Only the marker survives.
		p = &panel{data: p.data, log: p.log}
	}
	if !p.recordOpening(t.Context(), "") {
		t.Fatal("graphics crashes disabled OpenVR")
	}
	p.finishOpening()
	if p.recordOpening(t.Context(), "-graphics") {
		t.Fatal("successful OpenVR startup masked two graphics crashes")
	}
	p.session++
	if !p.recordOpening(t.Context(), "-graphics") {
		t.Fatal("graphics startup did not recover with a new SteamVR")
	}
	p.finishOpening()
}

type visiblePanel struct {
	hiddenPanel
	shows atomic.Int32
}

func (*visiblePanel) Visible() bool { return true }
func (s *visiblePanel) Show(*image.RGBA) error {
	s.shows.Add(1)
	return nil
}

func TestPanelFailureAndRecoveryReachTheWindow(t *testing.T) {
	for _, failure := range []string{"open", "graphics"} {
		t.Run(failure, func(t *testing.T) {
			log := slog.New(slog.DiscardHandler)
			dir := t.TempDir()
			e := engine.New(engine.Options{Data: dir, Log: log})
			p := &panel{engine: e, log: log, data: dir, up: func(bool) bool { return true }}
			card := &visiblePanel{}
			var attempts atomic.Int32
			p.open = func(steamvr.Options) (steamvr.Session, error) {
				if attempts.Add(1) == 1 && failure == "open" {
					return nil, os.ErrPermission
				}
				if failure == "graphics" {
					return card, nil
				}
				return &hiddenPanel{}, nil
			}
			if failure == "graphics" {
				path, version := p.mark()
				if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
					t.Fatal(err)
				}
				if err := os.WriteFile(path+"-graphics", []byte(version+version), 0600); err != nil {
					t.Fatal(err)
				}
			}
			synctest.Test(t, func(t *testing.T) {
				ctx, cancel := context.WithCancel(t.Context())
				defer cancel()
				go p.run(ctx)
				time.Sleep(panelSteady*time.Second + panelLooks)
				synctest.Wait()
				e.Look()
				if !e.Status().Setup.PanelUnavailable {
					t.Error("the panel failure was lost")
				}
				time.Sleep((panelAgain + 1) * time.Second)
				synctest.Wait()
				if failure == "graphics" {
					time.Sleep(panelBattery)
					synctest.Wait()
					if !e.Status().Setup.PanelUnavailable || attempts.Load() != 1 || card.shows.Load() != 0 || card.reads.Load() < 2 {
						t.Fatal("graphics crashes must stop drawing and keep the device session alive")
					}
				} else if e.Status().Setup.PanelUnavailable || attempts.Load() != 2 {
					t.Fatal("the panel did not recover")
				}
			})
		})
	}
}

// steamVR is one with more rights than the app, as the panel sees it through its files and its state.
func elevatedSteamVR(t *testing.T) (p *panel, e *engine.Engine, up *atomic.Bool, entry string, log *bytes.Buffer) {
	dir := t.TempDir()
	config := filepath.Join(dir, "config")
	for name, text := range map[string]string{
		"openvrpaths.vrpath":        `{"config":["` + filepath.ToSlash(config) + `"],"runtime":[]}`,
		"config/steamvr.vrsettings": "{}", "config/appconfig.json": `{"manifest_paths":[]}`,
	} {
		if err := os.MkdirAll(config, 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, name), []byte(text), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	log, up = new(bytes.Buffer), new(atomic.Bool)
	e = engine.New(engine.Options{Data: dir, Log: slog.New(slog.DiscardHandler), Paths: filepath.Join(dir, "openvrpaths.vrpath")})
	e.Look()
	e.Store.KeepSteamVRElevated(true)
	p = &panel{engine: e, log: slog.New(slog.NewTextHandler(log, nil)), data: dir, up: func(bool) bool { return up.Load() }}
	return p, e, up, filepath.Join(config, "vrappconfig", panelKey+".vrappconfig"), log
}

func autolaunch(entry string) string {
	b, err := os.ReadFile(entry)
	switch {
	case err != nil:
		return "none"
	case bytes.Contains(b, []byte("true")):
		return "on"
	}
	return "off"
}

// SteamVR starts the part some seconds after its driver. Nobody shall read about a missing card in that time.
func TestTheCardWaitsForItsPart(t *testing.T) {
	p, e, up, entry, log := elevatedSteamVR(t)
	var part atomic.Bool
	p.open = func(steamvr.Options) (steamvr.Session, error) {
		if part.Load() {
			return &hiddenPanel{}, nil
		}
		return nil, steamvr.Refused(setup.AccessDenied)
	}
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		go p.run(ctx)
		time.Sleep(3 * time.Second)
		synctest.Wait()
		if got := autolaunch(entry); got != "on" {
			t.Fatal("the closed SteamVR does not know the app:", got)
		}
		up.Store(true)
		time.Sleep((panelSteady + panelPart - 3) * time.Second)
		synctest.Wait()
		if s := e.Status().Setup; s.PanelUnavailable {
			t.Fatalf("a fault while the part is on its way: %+v", s)
		}
		part.Store(true)
		time.Sleep(2 * time.Second)
		synctest.Wait()
		if s := e.Status().Setup; s.PanelUnavailable || !strings.Contains(log.String(), "the panel is in SteamVR") || strings.Contains(log.String(), "fault") {
			t.Fatalf("%+v, %s", s, log)
		}
	})
}

// The page tells what brings the card back, and the log tells once for each SteamVR why it is missing.
func TestARefusedCard(t *testing.T) {
	for _, c := range []struct {
		name    string
		before  string // the entry of the app
		present bool   // the app has seen this SteamVR start
		want    engine.CardRefusal
	}{
		{"the part does not come", "", true, engine.StartAsUsual},
		{"the app comes later than SteamVR", `{"autolaunch":true}`, false, engine.RestartHelps},
		{"SteamVR does not know the app yet", "", false, engine.RestartHelps},
		{"the user has switched the app off in SteamVR", `{"autolaunch":false}`, true, engine.StartAsUsual},
	} {
		t.Run(c.name, func(t *testing.T) {
			p, e, up, entry, log := elevatedSteamVR(t)
			p.open = func(steamvr.Options) (steamvr.Session, error) { return nil, steamvr.Refused(setup.AccessDenied) }
			if c.before != "" {
				if err := os.MkdirAll(filepath.Dir(entry), 0o700); err != nil {
					t.Fatal(err)
				}
				if err := os.WriteFile(entry, []byte(c.before), 0o600); err != nil {
					t.Fatal(err)
				}
			}
			up.Store(!c.present)
			synctest.Test(t, func(t *testing.T) {
				ctx, cancel := context.WithCancel(t.Context())
				defer cancel()
				go p.run(ctx)
				time.Sleep(3 * time.Second)
				up.Store(true)
				for session := 1; session <= 2; session++ {
					time.Sleep(2 * time.Minute)
					synctest.Wait()
					if s := e.Status().Setup; !s.PanelUnavailable || session == 1 && s.CardRefused != c.want {
						t.Fatalf("session %d: %+v", session, s)
					}
					if n := strings.Count(log.String(), `msg="fault pc.card_refused.access_denied"`); n != session {
						t.Fatalf("%d lines in session %d: %s", n, session, log)
					}
					up.Store(false)
					time.Sleep((panelAgain + 2) * time.Second)
					synctest.Wait()
					if s := e.Status().Setup; s.PanelUnavailable {
						t.Fatalf("a fault without SteamVR: %+v", s)
					}
					up.Store(true)
				}
				if off := strings.Contains(c.before, "false"); (autolaunch(entry) == "off") != off {
					t.Error("the entry is", autolaunch(entry))
				}
			})
		})
	}
}

// partPanel is a session through the part. Its pipe breaks when the part ends, or SteamVR with it.
type partPanel struct {
	hiddenPanel
	alive *atomic.Bool
}

func (*partPanel) ThroughPart()                        {}
func (s *partPanel) Events() ([]steamvr.Pointer, bool) { return nil, !s.alive.Load() }

func TestTheCardComesBackThroughThePart(t *testing.T) {
	p, e, up, _, log := elevatedSteamVR(t)
	var part atomic.Bool
	var tries, cards atomic.Int32
	p.open = func(steamvr.Options) (steamvr.Session, error) {
		tries.Add(1)
		if !part.Load() {
			return nil, steamvr.Refused(setup.AccessDenied)
		}
		cards.Add(1)
		return &partPanel{alive: &part}, nil
	}
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		go p.run(ctx)
		wait := func(d time.Duration) engine.Setup {
			time.Sleep(d)
			synctest.Wait()
			return e.Status().Setup
		}
		start := func(card int32) {
			t.Helper()
			up.Store(true)
			wait(10 * time.Second) // its list comes after its driver
			part.Store(true)
			if s := wait(10 * time.Second); cards.Load() != card || s.PanelUnavailable {
				t.Fatalf("%d cards, wanted %d: %+v", cards.Load(), card, s)
			}
		}
		wait(3 * time.Second)
		start(1)

		// SteamVR is gone without a word, and starts again.
		up.Store(false)
		part.Store(false)
		wait(4 * time.Second)
		start(2)
		if strings.Contains(log.String(), "fault") {
			t.Fatal("a fault although the card came back:", log)
		}

		// Only the part is gone. SteamVR does not start another one.
		part.Store(false)
		tries.Store(0)
		if s := wait(20 * time.Second); s.CardRefused != engine.RestartHelps {
			t.Errorf("the page does not tell that a restart brings the card back: %+v", s)
		}
		wait(100 * time.Second)
		if n := tries.Load(); n < 5 || n > 12 {
			t.Errorf("%d attempts in two minutes", n)
		}
		if n := strings.Count(log.String(), "fault"); n != 1 {
			t.Errorf("%d lines in the log: %s", n, log)
		}
		up.Store(false)
		wait(4 * time.Second)
		start(3)
	})
}

func TestARefusedCardAfterTheListCouldNotBeWritten(t *testing.T) {
	p, _, _, entry, _ := elevatedSteamVR(t)
	list := filepath.Join(p.data, "config", "appconfig.json")
	if err := os.WriteFile(list, []byte(`{}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if p.refusal() != engine.RestartHelps {
		t.Fatal("the app has not tried to enter the list yet")
	}
	p.list(true)
	p.listed = "" // SteamVR has started again.
	if got := p.refusal(); got != engine.StartAsUsual {
		t.Fatalf("the app could not enter the list, but it suggests %q", got)
	}
	if err := os.WriteFile(list, []byte(`{"manifest_paths":[]}`), 0o600); err != nil {
		t.Fatal(err)
	}
	p.list(true)
	if autolaunch(entry) != "on" {
		t.Fatal("did not enter the repaired list")
	}
	if err := os.Remove(entry); err != nil {
		t.Fatal(err)
	}
	if p.refusal() != engine.RestartHelps {
		t.Fatal("a previous failure still rules out a restart")
	}
}

// An entry of an older version starts the app without the word that makes it the part.
func TestAnOldEntryLearnsAboutThePart(t *testing.T) {
	p, _, _, _, _ := elevatedSteamVR(t)
	manifest := cardOptions(p.data, "").Manifest
	if err := os.MkdirAll(filepath.Dir(manifest), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(manifest, []byte(`{"applications":[{"arguments":"-quiet"}]}`), 0o600); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	p.run(ctx)
	if b, _ := os.ReadFile(manifest); !bytes.Contains(b, []byte(`"-quiet `+steamvr.PartFlag+`"`)) {
		t.Fatalf("%s", b)
	}
}

// People close SteamVR and open it again within some seconds. That must be enough for the app to get into its list.
func TestAQuickRestartOfSteamVRIsEnough(t *testing.T) {
	p, _, up, entry, _ := elevatedSteamVR(t)
	p.open = func(steamvr.Options) (steamvr.Session, error) { return nil, steamvr.Refused(setup.AccessDenied) }
	up.Store(true)
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		go p.run(ctx)
		time.Sleep(time.Minute + 300*time.Millisecond)
		if got := autolaunch(entry); got != "none" {
			t.Fatal("an entry in the files of a running SteamVR:", got)
		}
		up.Store(false)
		time.Sleep(2 * time.Second)
		up.Store(true)
		if got := autolaunch(entry); got != "on" {
			t.Fatal("two seconds were not enough:", got)
		}
	})
}

// A running app wants its card. Without the app only the setting counts. What the user has switched off in SteamVR stays off.
func TestTheListOfSteamVRFollowsTheApp(t *testing.T) {
	p, e, _, entry, _ := elevatedSteamVR(t)
	set := func(on bool) {
		if _, _, err := e.Store.UpdateSettings(func(v *store.Settings) { v.WithSteamVR = on }); err != nil {
			t.Fatal(err)
		}
	}
	check := func(when, want string) {
		t.Helper()
		if got := autolaunch(entry); got != want {
			t.Errorf("%s: %s, wanted %s", when, got, want)
		}
	}
	set(false)
	p.list(false)
	check("never entered, the app ends", "none")
	p.list(true)
	check("the app runs", "on")
	p.list(false)
	check("the app ends", "off")
	p.list(true)
	check("the app runs again", "on")
	set(true)
	p.list(false)
	check("the app ends with the setting on", "on")
	if err := os.WriteFile(entry, []byte(`{"autolaunch":false}`), 0o600); err != nil {
		t.Fatal(err)
	}
	for range 2 {
		p.listed = "" // another SteamVR was there
		p.list(true)
		check("the user has switched it off in SteamVR", "off")
		p.list(false)
	}
	e.Store.KeepSteamVRElevated(false)
	if err := os.Remove(entry); err != nil {
		t.Fatal(err)
	}
	p.list(true)
	check("a SteamVR that lets the app in is asked while it runs", "none")
}

func TestTemporaryCardEntryAfterACrash(t *testing.T) {
	if setup.Lifted() {
		t.Skip("needs a desktop start with normal rights")
	}
	p, e, _, entry, _ := elevatedSteamVR(t)
	start := launchDesktop
	defer func() { launchDesktop = start }()
	var requests []string
	launchDesktop = func(args string, _ bool) error {
		requests = append(requests, args)
		return nil
	}
	if _, _, err := e.Store.UpdateSettings(func(v *store.Settings) { v.WithSteamVR = false }); err != nil {
		t.Fatal(err)
	}
	p.list(true)
	if autolaunch(entry) != "on" {
		t.Fatal("missing temporary entry")
	}
	// Lose the app without its p.list(false). The next SteamVR starts the entry with normal rights.
	if !handoff(p.data, "", true, true, false, false) || len(requests) != 0 {
		t.Error("the temporary entry would start the desktop app despite the setting")
	}
	if _, _, err := e.Store.UpdateSettings(func(v *store.Settings) { v.WithSteamVR = true }); err != nil {
		t.Fatal(err)
	}
	if !handoff(p.data, "", true, true, false, false) || len(requests) != 1 || requests[0] != "-desktop -quiet" {
		t.Error("the copy started by SteamVR became the resident app")
	}
}

func TestDesktopHandoffKeepsUpdateAndWindowMode(t *testing.T) {
	if got := strings.Join(ownFlags([]string{"-desktop", "-updated", "-quiet"}), " "); got != "-desktop -updated -quiet" {
		t.Fatalf("a desktop restart would lose its origin or window mode: %q", got)
	}
	before, parent, start := lifted, steamParent, launchDesktop
	defer func() { lifted, steamParent, launchDesktop = before, parent, start }()
	lifted = func() bool { return false }
	for _, c := range []struct {
		name                          string
		quiet, update, desktop, steam bool
		want                          string
	}{
		{"old driver or manifest", true, false, false, true, "-desktop -quiet"},
		{"ordinary quiet start", true, false, false, false, ""},
		{"manual", false, false, false, false, ""},
		{"update in tray", true, true, false, false, "-desktop -updated -quiet"},
		{"update with window", false, true, false, false, "-desktop -updated"},
		{"updated resident", true, true, true, false, ""},
		{"resident", true, false, true, true, ""},
	} {
		steamParent = func() bool { return c.steam }
		got := ""
		launchDesktop = func(args string, update bool) error {
			if update != c.update || got != "" {
				t.Fatal(c.name)
			}
			got = args
			return nil
		}
		if stop := handoff(t.TempDir(), "", false, c.quiet, c.update, c.desktop); stop != (c.want != "") || got != c.want {
			t.Fatalf("%s: exit=%t args=%q", c.name, stop, got)
		}
	}
}

// SteamVR as administrator can meet the new program before anybody has opened it. Its entry is then still the old one.
func TestAnOldEntryNeverStartsAnElevatedApp(t *testing.T) {
	defer func(l func() bool, r func() (bool, bool)) { lifted, serverRuns = l, r }(lifted, serverRuns)
	for _, c := range []struct {
		name                          string
		part, quiet, updated          bool
		elevated, steamVR, wantedPart bool
	}{
		{"old entry, SteamVR as administrator", false, true, false, true, true, true},
		{"old entry, normal SteamVR", false, true, false, false, true, false},
		{"new entry, SteamVR as administrator", true, true, false, true, true, true},
		{"new entry, normal SteamVR", true, true, false, false, true, true}, // handoff checks the setting
		{"an update of an app that runs as administrator", false, true, true, true, true, false},
		{"opened as administrator by hand", false, false, false, true, true, false},
		{"a quiet start as administrator without SteamVR", false, true, false, true, false, false},
		{"start with Windows", false, false, false, false, false, false},
	} {
		lifted = func() bool { return c.elevated }
		serverRuns = func() (bool, bool) { return c.steamVR, true }
		if got := fromList(c.part, c.quiet, c.updated); got != c.wantedPart {
			t.Errorf("%s: %v", c.name, got)
		}
	}
}

// A killed vrserver need not send VREvent_Quit. A hidden panel gets no
// drawing calls either, so the old session must not wait for an error.
func TestPanelReopensAfterServerLossWithoutQuit(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	dir := t.TempDir()
	e := engine.New(engine.Options{Data: dir, Log: log})
	synctest.Test(t, func(t *testing.T) {
		var running atomic.Bool
		running.Store(true)
		opens := 0
		p := &panel{engine: e, log: log, data: dir, up: func(bool) bool { return running.Load() }}
		p.open = func(steamvr.Options) (steamvr.Session, error) {
			opens++
			return &hiddenPanel{}, nil
		}
		go p.run(t.Context())
		time.Sleep(panelSteady * time.Second)
		synctest.Wait()
		if opens != 1 {
			t.Fatal("panel never opened")
		}
		running.Store(false)
		time.Sleep(30 * time.Second)
		synctest.Wait()
		if opens != 1 {
			t.Fatal("opened while SteamVR was gone")
		}
		running.Store(true)
		time.Sleep(panelAgain + panelSteady*time.Second)
		synctest.Wait()
		if opens != 2 {
			t.Fatalf("opened %d times across two sessions", opens)
		}
	})
}
