// Package engine runs all parts together. The window and the tray are only viewers of it.
package engine

import (
	"context"
	"errors"
	"io/fs"
	"log/slog"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/clock"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/power"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/rival"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/sim"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// Setup says what is still missing on this PC.
type Setup struct {
	driverConfig string // Diagnostic only. Do not expose paths or settings.
	elevation    setup.Elevation
	// Unknown: nobody has looked yet, so nothing else here says anything.
	Unknown bool `json:"unknown,omitempty"`
	// Found: SteamVR is on this PC.
	Found bool `json:"found"`
	// Driver: our driver is in SteamVR.
	Driver        bool  `json:"driver"`
	DriverFailure error `json:"-"` // A sentinel without a file name, only for automatic renewal.
	// Off: our driver is there, but it is switched off in SteamVR. Blocked: SteamVR has done that itself, after a crash.
	Off     bool `json:"off,omitempty"`
	Blocked bool `json:"blocked,omitempty"`
	// HeadsetBlocked names the driver that InstallDriver will unblock.
	// The remaining names are for display only. Setup must stay comparable.
	HeadsetBlocked  string `json:"headsetBlocked,omitempty"`
	HeadsetDisabled string `json:"headsetDisabled,omitempty"`
	HeadsetChoices  string `json:"headsetChoices,omitempty"`
	StillBlocked    string `json:"stillBlocked,omitempty"`
	// OtherDriver is a registration outside this installation that would take precedence.
	OtherDriver string `json:"otherDriver,omitempty"`
	// Running: SteamVR runs now.
	Running bool `json:"running"`
	// Restart: SteamVR runs without our driver, or with an old one, until it is started again.
	Restart bool `json:"restart"`
	// Hidden: SteamVR runs, but the user sees nothing of it.
	Hidden bool `json:"hidden"`
	// Launcher is local to the background SteamVR notice.
	Launcher string `json:"-"`
	// Old names the enabled add-on the user can turn off.
	Old string `json:"old"`
	// Follows: SteamVR starts this app from now on.
	Follows bool `json:"follows"`
	// Waiting names the drivers that are switched off as soon as SteamVR has ended.
	Waiting string `json:"waiting"`
	// PanelUnavailable: the card in SteamVR did not open. Device polling can continue without graphics.
	PanelUnavailable bool `json:"panelUnavailable,omitempty"`
	// CardRefused: the reason is that SteamVR runs as administrator. It tells what brings the card back.
	CardRefused CardRefusal `json:"cardRefused,omitempty"`
	// TrayUnavailable: Windows did not take the tray icon.
	TrayUnavailable bool `json:"trayUnavailable,omitempty"`
}

// CardRefusal is empty for a card that is there, or missing for another reason.
type CardRefusal string

const (
	RestartHelps CardRefusal = "restart" // the next SteamVR can start the part, this one could not
	StartAsUsual CardRefusal = "usual"
)

type StationPower = power.Status
type StationState = power.Station

// Status is all that a window shows.
type Status struct {
	// SettingsUnreadable: startup is still waiting for the saved PC profile.
	SettingsUnreadable bool `json:"settingsUnreadable,omitempty"`

	View          align.View   `json:"view"`
	HeadsetAsleep bool         `json:"headsetAsleep"` // Last observed, even if the link has closed.
	HeadsetBusy   bool         `json:"headsetBusy"`   // Overlap on the headset is connected to another PC.
	Setup         Setup        `json:"setup"`
	Update        Update       `json:"update"`
	StationPower  StationPower `json:"stationPower"`

	RecallSight string // what the headset sees while positions come back: "", "none" or "seen"
	LookWay     Way    // where the station is that the user has to look at
}

// Update is for the desktop window only. PC is empty without an offer.
// Headset is the latest version, even if this PC is already current.
type Update struct {
	Check         string              `json:"check"` // Manual check only: "", checking, latest, failed
	PC            string              `json:"pc"`
	Manual        bool                `json:"manual,omitempty"` // The PC button opens the release page.
	Headset       string              `json:"headset"`
	HeadsetApp    string              `json:"headsetApp"`
	HeadsetOld    bool                `json:"headsetOld"`
	DriverChanged bool                `json:"driverChanged"`
	Stage         string              `json:"stage"` // "", ready, downloading, installing, restarting, failed, rolled-back
	Downloaded    int64               `json:"downloaded"`
	Total         int64               `json:"total"`
	Failure       string              `json:"failure"` // download, signature, files
	News          map[string][]string `json:"news,omitempty"`
}

// Options for a new engine.
type Options struct {
	// Data is the folder for the settings and the driver.
	Data string
	// Driver has the files of the SteamVR driver.
	Driver  fs.FS
	Version string
	// Paths is SteamVR's openvrpaths.vrpath.
	Paths string
	// Demo plays a simulated room in place of real devices.
	Demo bool
	// App is the path of the program that SteamVR starts, or empty.
	App     string
	Log     *slog.Logger
	Updates func(headset string) Update
}

// Engine of the app.
type Engine struct {
	o       Options
	Store   *store.Store
	steam   setup.SteamVR
	aligner *align.Aligner
	power   *power.Controller
	client  *link.Client
	lhsync  rival.LHSync

	driverMu   sync.Mutex // serialize renewal, install and removal without blocking Status
	renewBy    time.Time  // guarded by driverMu, zero after a manual action
	retryCheck bool       // guarded by driverMu, the setup watcher retries an unreadable file

	settingsDelayed bool // guarded by mu, only relevant until the store loads

	mu           sync.Mutex
	setup        Setup
	headsetApp   string
	serverID     uint32
	runningSince float64
	driverSeen   float64 // when the last session of our driver was still there
	compass      Compass
	movers       string
	pending      []string
	refused      map[string]int // how often one of these stayed on although SteamVR had ended
	stop         context.CancelFunc
	restart      chan struct{}
	looked       chan struct{} // closed after the first look at the setup
}

// New makes an engine. Nothing runs before Run.
func New(o Options) *Engine {
	e := NewPending(o)
	e.Store.Ready()
	return e
}

// NewPending creates the window's engine without waiting for state.json.
func NewPending(o Options) *Engine {
	e := &Engine{
		o: o, Store: store.Pending(filepath.Join(o.Data, "state.json")), restart: make(chan struct{}, 1), refused: map[string]int{},
		setup: Setup{Unknown: true}, looked: make(chan struct{}),
		steam: setup.SteamVR{Paths: o.Paths, Home: filepath.Join(o.Data, "steamvr"), Packed: o.Driver},
	}
	e.Store.Failed = func(err error) { o.Log.Error("settings are not written", "error", err) }
	a := align.New()
	a.Store = e.Store
	a.Open = func() (vr.Runtime, error) { return vr.OpenAfter(e.Store.Replaced()) }
	a.Log = func(s string) { o.Log.Info(s) }
	a.House = &together{on: func() bool { return e.Store.Settings().Together }}
	a.Rivals = e.rivals
	e.aligner = a
	e.power = power.New(e.Store, a.SteamStations, o.Log)
	a.StationPower = e.power.Switch
	name, _ := os.Hostname()
	e.client = &link.Client{Name: name, App: o.Version, Book: e.Store, Tell: e.hear}
	a.Send, a.HeadsetTime = e.client.Send, e.client.Offset
	e.client.Wanted = func() bool { e.mu.Lock(); defer e.mu.Unlock(); return e.setup.Running }
	return e
}

// Only the authenticated peer supplies a version. Status also checks that
// the link is still live, including when the user forgets a headset.
func (e *Engine) hear(event any) {
	if m, ok := event.(link.Connected); ok {
		e.mu.Lock()
		e.headsetApp = m.App
		e.mu.Unlock()
	}
	e.aligner.Hear(event)
}

// together asks OpenHouse only when the user wants it.
type together struct {
	house room.House
	on    func() bool
}

func (t *together) Layout() (room.Layout, bool) {
	if !t.on() {
		return room.Layout{}, false
	}
	return t.house.Layout()
}

func (e *Engine) rivals() align.Rival {
	e.mu.Lock()
	defer e.mu.Unlock()
	r := align.Rival{Moves: e.movers}
	if e.lhsync.Aligns() {
		r.Aligns = "LHSync"
	}
	return r
}

// Run works until the context ends.
func (e *Engine) Run(ctx context.Context) {
	// The first driver frame, station scan and greeting all depend on saved state.
	if !e.Store.Wait(ctx) {
		return
	}
	var wait sync.WaitGroup
	defer wait.Wait()
	if e.o.Demo {
		if h := e.demo(); h != nil {
			wait.Go(func() { h.Run(ctx) })
		}
	} else {
		wait.Go(func() { e.lhsync.Run(ctx) })
		wait.Go(func() { e.watch(ctx) })
		wait.Go(func() { e.power.Run(ctx) })
	}
	wait.Go(func() {
		e.client.ID = e.Store.ID()
		for ctx.Err() == nil {
			one, stop := context.WithCancel(ctx)
			go func() {
				select {
				case <-e.restart:
				case <-one.Done():
				}
				stop()
			}()
			if !e.o.Demo {
				e.client.Address = e.Store.Settings().Address
			}
			e.client.Run(one)
			stop()
		}
	})
	cost := usage{start: time.Now()}
	defer func() { cost.report(e.o.Log, time.Now()) }()
	tick := time.NewTicker(frameTime)
	defer tick.Stop()
	active := true
	for {
		select {
		case <-ctx.Done():
			return
		case due := <-tick.C:
			poses, live := e.aligner.Step(clock.Now())
			cost.update(e.o.Log, due, time.Now(), poses)
			if live != active {
				active = live
				if live {
					tick.Reset(frameTime)
				} else {
					tick.Reset(250 * time.Millisecond)
				}
			}
		}
	}
}

// watch looks at SteamVR's files and processes, which change seldom.
func (e *Engine) watch(ctx context.Context) {
	var last steamSample
	running := false
	for {
		e.Look()
		e.mu.Lock()
		up, config, elevated := e.setup.Running, e.setup.driverConfig, e.setup.elevation
		e.mu.Unlock()
		sample := e.sample()
		sample.driverConfig, sample.elevated = config, elevated
		up = up || sample.active
		switch {
		case up && !running:
			e.recordSession("start", sample)
		case up && sample != last:
			e.recordSession("change", sample)
		case !up && running:
			e.recordSession("server_off", last)
		}
		running, last = up, sample
		select {
		case <-ctx.Done():
			if running {
				e.recordSession("pc_exit", last)
			}
			return
		case <-time.After(3 * time.Second):
			if ctx.Err() == nil {
				e.retryDriver()
			}
		}
	}
}

func (e *Engine) steamSetup() setup.SteamVR {
	s := e.steam
	s.LastStreamer = e.Store.LastStreamer()
	return s
}

// Look checks the setup now.
func (e *Engine) Look() error {
	return e.look(setup.Running())
}

func (e *Engine) look(server uint32, window bool, launcher string, elevated setup.Elevation) error {
	running := server != 0
	e.mu.Lock()
	pending, another := slices.Clone(e.pending), running && server != e.serverID
	e.mu.Unlock()
	if another {
		switch setup.Joinable() {
		case "":
			e.Store.KeepSteamVRElevated(false)
		case setup.AccessDenied:
			e.Store.KeepSteamVRElevated(true)
		}
	}
	if !running {
		for _, n := range pending {
			err := e.turnOff(n)
			e.mu.Lock()
			if err != nil {
				e.refused[n]++
			}
			// SteamVR writes its settings while it ends, so one failure means little. After some of them nothing is
			// waiting anymore, and the warning comes back with its button.
			if err == nil || e.refused[n] >= 5 {
				e.pending = slices.DeleteFunc(e.pending, func(p string) bool { return p == n })
				delete(e.refused, n)
			}
			e.mu.Unlock()
		}
	}
	scan, err := e.steamSetup().Scan(e.o.Version)
	unchecked := errors.Is(err, setup.ErrDriverCheck)
	if unchecked {
		// The frame reader checks the loaded driver's protocol independently.
		scan.Installed = scan.DriverConfig == "enabled"
	} else if err != nil && !errors.Is(err, fs.ErrNotExist) {
		e.o.Log.Error("cannot check SteamVR drivers", "error", err)
	}
	s := Setup{Found: scan.Found, Driver: scan.Installed, Old: scan.Old, Running: running, Hidden: running && !window, Launcher: launcher, elevation: elevated}
	if !s.Driver {
		s.OtherDriver = scan.OtherDriver
	}
	// An older registered driver also reads app.txt after an upgrade.
	var followErr error
	follow := e.Store.Settings().WithSteamVR
	if e.o.App != "" && (!follow || err == nil && s.Driver) {
		app := e.o.App
		if !follow {
			app = ""
		}
		followErr = e.steam.Follow(app)
		if followErr != nil {
			e.o.Log.Error("the start with SteamVR", "error", followErr)
		}
		s.Follows = follow && followErr == nil
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	// SteamVR can stop and restart between two process snapshots.
	if server != e.serverID {
		e.serverID, e.runningSince = server, clock.Now()
	}
	s.PanelUnavailable, s.CardRefused, s.TrayUnavailable = e.setup.PanelUnavailable, e.setup.CardRefused, e.setup.TrayUnavailable
	s.Waiting = strings.Join(e.pending, ", ")
	if err == nil || unchecked {
		s.driverConfig = scan.DriverConfig
		s.Blocked = scan.DriverConfig == "blocked_by_safe_mode"
		s.Off = s.Blocked || scan.DriverConfig == "disabled_in_steamvr"
		s.HeadsetBlocked, s.HeadsetDisabled = scan.HeadsetBlocked, scan.HeadsetDisabled
		s.HeadsetChoices = strings.Join(scan.HeadsetChoices, ", ")
		s.StillBlocked = strings.Join(scan.StillBlocked, ", ")
		e.movers = strings.Join(scan.Movers, ", ")
	} else {
		s.driverConfig = "unknown"
		// A failed read must not let two drivers move the devices.
		s.Found, s.Driver, s.Old = e.setup.Found, e.setup.Driver, e.setup.Old
		s.OtherDriver, s.Off, s.Blocked = e.setup.OtherDriver, e.setup.Off, e.setup.Blocked
		s.HeadsetBlocked, s.HeadsetDisabled = e.setup.HeadsetBlocked, e.setup.HeadsetDisabled
		s.HeadsetChoices, s.StillBlocked = e.setup.HeadsetChoices, e.setup.StillBlocked
		s.Follows = follow && e.setup.Follows
	}
	if !s.Driver && (scan.Upgrade || err != nil) {
		s.DriverFailure = e.setup.DriverFailure
	}
	if followErr != nil || unchecked && follow {
		s.Follows = e.setup.Follows
	}
	if e.setup.Unknown {
		close(e.looked)
	}
	e.setup = s
	return followErr
}

// Looked waits for the first look at the setup, but not for long: a disk can sleep.
func (e *Engine) Looked(most time.Duration) {
	select {
	case <-e.looked:
	case <-time.After(most):
	}
}

// TrayFailed keeps the settings warning for this run, even across SteamVR restarts.
func (e *Engine) TrayFailed() {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.setup.TrayUnavailable = true
}

// SetPanelUnavailable reports a failed SteamVR session or a startup lockout.
func (e *Engine) SetPanelUnavailable(unavailable bool) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.setup.PanelUnavailable, e.setup.CardRefused = unavailable, ""
}

// SetCardRefused reports a SteamVR with more rights than this app, and no part of the app in it.
func (e *Engine) SetCardRefused(why CardRefusal) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.setup.PanelUnavailable, e.setup.CardRefused = true, why
}

// SteamVRClosed is what the last look has seen.
func (e *Engine) SteamVRClosed() bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	return !e.setup.Unknown && !e.setup.Running
}

// Listed tells if SteamVR starts this app from its own list, and if it has an entry for it.
func (e *Engine) Listed(key string) (on, known bool) { return e.steam.Listed(key) }

// List enters this app into the closed SteamVR's own list of programs.
func (e *Engine) List(manifest, key string, on, mine bool) (is, changed bool, err error) {
	return e.steam.List(manifest, key, on, mine)
}

// PollTrackerRoles reads the roles on the OpenVR thread.
func (e *Engine) PollTrackerRoles(read func(vr.Device) string) { e.aligner.PollTrackerRoles(read) }

// SetBatteries passes a snapshot from the OpenVR session to both windows.
func (e *Engine) SetBatteries(b map[string]steamvr.Battery) { e.aligner.SetBatteries(b) }

// PollPower and EndPower run on the OpenVR session thread.
func (e *Engine) PollPower(s steamvr.PowerSession, now time.Time) { e.aligner.PollPower(s, now) }
func (e *Engine) EndPower()                                       { e.aligner.EndPower() }

func (e *Engine) CheckStationAdapter() { e.power.CheckAdapter() }

func (e *Engine) CheckStations() { e.power.CheckStations() }

func (e *Engine) SwitchStations(on bool, serials ...string) error {
	e.o.Log.Info("press pc.switch_stations", "on", on, "count", len(serials))
	return e.power.SwitchStations(on, serials...)
}

// PowerOff waits for driver acceptance on the caller's action goroutine.
func (e *Engine) PowerOff(ids ...string) error {
	e.o.Log.Info("press pc.power_off", "count", len(ids))
	err := e.aligner.PowerOff(ids...)
	if err != nil {
		e.o.Log.Warn("fault pc.power_off")
	} else {
		e.o.Log.Info("device shutdown accepted", "count", len(ids))
	}
	return err
}

// SettingsDelayed runs once if startup is still waiting for the PC profile.
func (e *Engine) SettingsDelayed() {
	if kind := e.Store.ReadFailure(); kind != "" {
		e.mu.Lock()
		e.settingsDelayed = true
		e.mu.Unlock()
		e.o.Log.Warn("fault pc.settings_unreadable", "kind", kind)
	}
}

// Status for a window.
func (e *Engine) Status() Status {
	return e.status(clock.Now())
}

// Tray is the status needed with the window closed.
func (e *Engine) Tray() (say align.Say, kept bool) { return e.aligner.Say(), e.aligner.Kept() }

func (e *Engine) status(now float64) Status {
	e.mu.Lock()
	s, since, app := e.setup, e.runningSince, e.headsetApp
	delayed := e.settingsDelayed
	e.mu.Unlock()
	v, session, requested := e.aligner.Snapshot()
	e.mu.Lock()
	if v.SteamVR {
		e.driverSeen = now
	}
	seen := e.driverSeen
	e.mu.Unlock()
	// The first live station already proves the lighthouse driver is running.
	// A pending driver replacement still requires a restart.
	// When SteamVR closes, its driver goes some seconds before the process: that needs no restart.
	if s.Driver && s.Running && now-since >= 6 {
		s.Restart = !v.SteamVR && now-seen >= 6 || v.TapFailed || requested && v.Stations == 0 || session != 0 && e.Store.Replaced() == session
	}
	var old link.Old
	v.Pairing, old = e.client.Prompt()
	switch {
	case v.Linked:
	case old == link.OldHeadset:
		v.Say = align.UpdateHeadset
	case old == link.OldPC:
		v.Say = align.UpdatePC
	}
	out := Status{View: v, HeadsetAsleep: e.client.HeadsetAsleep(), Setup: s, StationPower: e.power.Status()}
	out.SettingsUnreadable = s.Unknown && delayed && !e.Store.Loaded()
	out.HeadsetBusy = v.Say == align.NoHeadset && e.client.HeadsetBusy()
	if v.Say == align.NoHeadset && !out.HeadsetBusy && e.client.FirstSearch() && len(e.Store.Headsets()) != 0 {
		out.View.Say = align.Joining
	}
	out.RecallSight = v.RecallSight
	e.mu.Lock()
	out.LookWay = e.compass.Step(v, now)
	e.mu.Unlock()
	if e.o.Updates != nil {
		if !v.Linked {
			app = ""
		}
		out.Update = e.o.Updates(app)
	}
	return out
}

// UpgradeDriver makes one attempt before the first frame.
func (e *Engine) UpgradeDriver() {
	e.driverMu.Lock()
	defer e.driverMu.Unlock()
	if e.renewBy.IsZero() {
		e.checkDriver()
	}
}

func (e *Engine) checkDriver() {
	err := e.renewDriver()
	e.retryCheck = errors.Is(err, setup.ErrDriverCheck)
	if !e.retryCheck && errors.Is(err, setup.ErrFileHeld) {
		e.renewBy = time.Now().Add(30 * time.Second)
	}
}

func (e *Engine) retryDriver() {
	if !e.driverMu.TryLock() {
		return
	}
	defer e.driverMu.Unlock()
	// A comparison can run with SteamVR open. Replacing a held file must wait.
	if e.retryCheck {
		e.checkDriver()
		return
	}
	if e.renewBy.IsZero() {
		return
	}
	if time.Now().After(e.renewBy) {
		e.renewBy = time.Time{}
		return
	}
	if running, known := setup.ServerRunning(); running || !known {
		return
	}
	if !errors.Is(e.renewDriver(), setup.ErrFileHeld) {
		e.renewBy = time.Time{}
	}
}

// Recheck ownership and the actual files before every attempt. A driver
// that was switched off gets the new files and stays off.
func (e *Engine) renewDriver() error {
	scan, err := e.steam.Scan(e.o.Version)
	if err != nil || !scan.Upgrade || scan.OtherDriver != "" {
		return err
	}
	// Keep this session out of the new app even if registration fails.
	if session := e.aligner.DriverSession(); session != 0 {
		if err := e.retireDriver(session); err != nil {
			e.o.Log.Error("cannot record previous driver", "error", err)
			return err
		}
	}
	err = e.steam.Renew(e.o.Driver, e.o.Version)
	e.driverResult("driver renewed", err)
	e.mu.Lock()
	e.setup.DriverFailure = nil
	for _, reason := range []error{setup.ErrFileHeld, fs.ErrPermission, setup.ErrExitToReplace} {
		if errors.Is(err, reason) {
			e.setup.DriverFailure = reason
			break
		}
	}
	e.mu.Unlock()
	e.Look()
	return err
}

// KeepReplacement also sets the in-memory session when the disk write fails.
func (e *Engine) retireDriver(session uint64) error {
	err := e.Store.KeepReplacement(session)
	e.aligner.RetireDriver(session)
	return err
}

func (e *Engine) manualDriver() {
	e.retryCheck = false
	e.renewBy = time.Time{}
	e.mu.Lock()
	e.setup.DriverFailure = nil
	e.mu.Unlock()
}

func (e *Engine) driverResult(action string, err error) {
	if errors.Is(err, setup.ErrDriverIncomplete) {
		e.o.Log.Warn("fault pc.driver_incomplete")
	}
	e.o.Log.Info(action, "error", err)
}

// InstallDriver puts our driver into SteamVR. It works after SteamVR's next start.
func (e *Engine) InstallDriver() error {
	e.driverMu.Lock()
	defer e.driverMu.Unlock()
	scan, err := e.steam.Scan(e.o.Version)
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		e.driverResult("driver checked", err)
		return err
	}
	e.manualDriver()
	var session uint64
	if !scan.Installed {
		session = e.aligner.DriverSession()
	}
	err = e.steamSetup().Install(e.o.Driver, e.o.Version)
	if err == nil && session != 0 {
		err = e.retireDriver(session)
	}
	e.driverResult("driver installed", err)
	e.Look()
	return err
}

// RemoveDriver takes it out.
func (e *Engine) RemoveDriver() error {
	e.driverMu.Lock()
	defer e.driverMu.Unlock()
	e.manualDriver()
	err := e.steam.Remove()
	e.o.Log.Info("driver removed", "error", err)
	e.Look()
	return err
}

// StopRival switches off the other drivers that move the devices, now or when SteamVR has ended. An error tells why one of
// them is still on.
func (e *Engine) StopRival() error {
	scan, err := e.steam.Scan("")
	if err != nil {
		e.o.Log.Error("cannot check SteamVR drivers", "error", err)
		return err
	}
	for _, name := range scan.Movers {
		err = errors.Join(err, e.switchOff(name))
	}
	return err
}

// StopOld switches off the add-on shown in the warning.
func (e *Engine) StopOld() error {
	e.mu.Lock()
	name := e.setup.Old
	e.mu.Unlock()
	if name == "" {
		return nil
	}
	return e.switchOff(name)
}

func (e *Engine) switchOff(driver string) (err error) {
	if server, _, _, _ := setup.Running(); server == 0 {
		err = e.turnOff(driver)
	} else {
		e.mu.Lock()
		if !slices.Contains(e.pending, driver) {
			e.pending = append(e.pending, driver)
		}
		e.mu.Unlock()
	}
	e.Look()
	return err
}

func (e *Engine) turnOff(driver string) error {
	err := e.steam.Switch(driver, false)
	if err != nil {
		e.o.Log.Error("driver not switched off", "driver", driver, "error", err)
	} else {
		e.o.Log.Info("driver switched off", "driver", driver)
	}
	return err
}

// EndSteamVR ends the server of SteamVR that runs without a window.
func (e *Engine) EndSteamVR() error {
	e.mu.Lock()
	server := e.serverID
	e.mu.Unlock()
	err := setup.EndServer(server)
	e.o.Log.Info("SteamVR without a window ended", "error", err)
	e.Look()
	return err
}

// InUse follows the driver. Only opening the panel needs a process
// snapshot to avoid starting the rest of a background SteamVR.
func (e *Engine) InUse(opening bool) bool {
	if !e.aligner.RuntimeSummary().Driver {
		return false
	}
	if !opening {
		return true
	}
	server, window, _, _ := setup.Running()
	return server != 0 && window
}

// Runtime is the folder of SteamVR, or empty.
func (e *Engine) Runtime() string { return e.steam.Runtime() }

// DriverSession identifies the running SteamVR across restarts of this app.
func (e *Engine) DriverSession() uint64 { return e.aligner.DriverSession() }

// AskAgain connects anew, also to a headset where the user has said no.
func (e *Engine) AskAgain() {
	e.client.Again()
	e.Reconnect()
}

// Forget revokes the live session before removing the saved pairing.
func (e *Engine) Forget(id string) error {
	e.client.Forget(id)
	return e.Store.Forget(id)
}

// StationPowerChanged applies the switch without waiting for another server poll.
func (e *Engine) StationPowerChanged() { e.power.Changed() }

// Reconnect applies an address change without clearing refusals.
func (e *Engine) Reconnect() {
	select {
	case e.restart <- struct{}{}:
	default:
	}
}

// FindStations asks the headset to look for the base stations now, without its window.
func (e *Engine) FindStations() error { return e.aligner.Look() }

// SetPart chooses a tracker location or restores automatic detection.
func (e *Engine) SetPart(id, part string) error {
	err := e.aligner.SetPart(id, part)
	if err != nil {
		e.o.Log.Warn("fault pc.tracker_part")
	} else {
		e.o.Log.Info("press pc.tracker_part", "part", part)
	}
	return err
}

// Refuse rules out the present placement of the base stations. It returns false when there is no other one.
func (e *Engine) Refuse() bool { return e.aligner.Refuse() }

// Restore takes the last Refuse back.
func (e *Engine) Restore() bool { return e.aligner.Restore() }

// demo plays the headset app in a simulated room.
func (e *Engine) demo() *link.Host {
	r := sim.New(5, clock.Now)
	e.aligner.Open = r.SteamVR
	e.mu.Lock()
	e.setup = Setup{Found: true, Driver: true, Running: true, Follows: true}
	close(e.looked)
	e.mu.Unlock()
	h := &link.Host{
		Hello: link.Hello{ID: "demo", Name: "PICO Space Pro", Model: "PICO Space Pro", App: e.o.Version},
		Keys:  map[string]string{}, Allow: func(string) string { return "" }, Clock: clock.Now,
		Serve: r.App,
	}
	if err := h.Listen("127.0.0.1:0"); err != nil {
		e.o.Log.Error("demo", "error", err)
		return nil
	}
	e.client.Address = h.Address()
	return h
}
