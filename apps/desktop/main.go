// Overlap VR aligns headset and Lighthouse coordinate systems in SteamVR.
package main

import (
	"context"
	_ "embed"
	"errors"
	"flag"
	"io/fs"
	"log"
	"log/slog"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/feedback"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

//go:embed resources/icon.png
var icon []byte

const product = "Overlap VR"

func main() {
	started := time.Now()
	demo := flag.Bool("demo", false, "play a simulated room")
	remove := flag.Bool("remove-driver", false, "take the driver out of SteamVR and end")
	updated := flag.Bool("updated", false, "reconcile the driver after an app update")
	quiet := flag.Bool("quiet", false, "start without the window, as the driver does")
	part := flag.Bool(steamvr.PartFlag[1:], false, "SteamVR has started this process: only carry the card if SteamVR has more rights")
	desktop := flag.Bool("desktop", false, "Explorer has already started this copy")
	flag.CommandLine.Init(os.Args[0], flag.ContinueOnError)
	flag.CommandLine.Parse(ownFlags(os.Args[1:]))

	if os.Getenv("MYGO_GENERATE") != "" {
		if err := mygo.App.Run(); err != nil {
			log.Fatal(err)
		}
		return
	}
	local := os.Getenv("LOCALAPPDATA")
	if local == "" {
		local, _ = os.UserConfigDir()
	}
	name := product
	if *demo {
		name = "Overlap VR Demo"
	}
	// MyGo derives its cache and crash logs from the same name as its preferences.
	mygo.App.SetName(name)
	data := filepath.Join(local, name)
	paths := filepath.Join(local, "openvr", "openvrpaths.vrpath")
	if runtime.GOOS == "windows" && !*demo && !*remove && handoff(data, paths, *part, *quiet, *updated, *desktop) {
		return
	}
	if *remove {
		if err := (setup.SteamVR{Paths: paths, Home: filepath.Join(data, "steamvr")}).Remove(); err != nil {
			// The uninstaller tells how to end a SteamVR without a window. It reads ASCII only.
			if server, window, launcher, _ := setup.Running(); errors.Is(err, setup.ErrInUse) && server != 0 && !window {
				if strings.IndexFunc(launcher, func(r rune) bool { return r > '~' }) < 0 {
					os.Stdout.WriteString(launcher)
				}
				os.Exit(10)
			}
			log.Fatal(err)
		}
		o := cardOptions(data, "")
		unlisted := (setup.SteamVR{Paths: paths}).Unlist(o.Manifest, o.Key)
		out, _ := openLog(data)
		removal := slog.New(slog.NewTextHandler(out, nil))
		removal.Info("driver removed for uninstall", "version", mygo.App.Version(), "list_error", unlisted)
		if err := os.WriteFile(filepath.Join(data, "last-version.txt"), []byte("removed"), 0600); err != nil {
			removal.Warn("version marker not saved")
		}
		return
	}
	if runtime.GOOS == "windows" {
		// The headset needs the adapter. Let MyGo redraw damaged regions on the CPU.
		if err := os.Setenv("MYGO_GPU", "0"); err != nil {
			log.Fatal(err)
		}
	}
	ui := &windows{}
	if !*demo && !onlyCopy(!*quiet, func() { mygo.App.WhenReady(ui.show) }) {
		return
	}
	created, clockErr := processStart()
	if clockErr != nil || created.After(started) {
		created = started
	}
	if runtime.GOOS == "windows" && !*quiet && !mygo.App.WasOpenedAtLogin() {
		ui.starting = ui.watchUI(created)
	}
	if !mygo.App.RequestSingleInstanceLock() {
		return
	}
	locked := time.Since(started)
	out, logPath := openLog(data)
	logger := slog.New(slog.NewTextHandler(out, &slog.HandlerOptions{ReplaceAttr: logAttr}))
	if err := crashOutput(data, logger); err != nil {
		logger.Warn("crash output unavailable", "error", err)
	}
	if !*demo {
		noteVersion(data, mygo.App.Version(), logger)
	}
	logger.Info("start", "version", mygo.App.Version(), "after_update", *updated, "elevated", feedback.Elevated(), "demo", *demo, "before_main_ms", started.Sub(created).Milliseconds(),
		"lock_ms", locked.Milliseconds(), "main_ms", time.Since(started).Milliseconds(),
		"pid", os.Getpid(), "desktop", *desktop, "steam_app_id", os.Getenv("SteamAppId") != "", "steam_game_id", os.Getenv("SteamGameId") != "")
	if clockErr != nil {
		logger.Warn("process start time unavailable", "error", clockErr)
	}
	ui.log = logger

	app, _ := os.Executable()
	up := &updates{log: logger, version: mygo.App.Version(), wake: make(chan struct{}, 1), relaunch: func() {
		mygo.RunOnMain(func() {
			if ui.win == nil || !ui.win.IsVisible() {
				mygo.App.Relaunch("-updated", "-quiet")
			} else {
				mygo.App.Relaunch("-updated")
			}
		})
	}}
	e := engine.NewPending(engine.Options{
		Updates: up.status,
		Data:    data, Driver: driverFiles(), Version: mygo.App.Version(), Paths: paths, Demo: *demo, App: app, Log: logger,
	})
	ui.engine = e
	service := &Service{log: logger, engine: e, logPath: logPath, updates: up}
	ui.do = service
	p := &panel{
		engine: e, log: logger, data: data, icon: icon, open: steamvr.Open, do: service,
		up: e.InUse,
	}
	mygo.App.OnSecondInstance(func([]string, string) { ui.show() })

	ctx, stop := context.WithCancel(context.Background())
	var workers sync.WaitGroup
	ui.loadSettings(ctx, &workers)
	mygo.App.OnReady(func() {
		testing := testPipes(os.Stdin, os.Stdout)
		ui.model = look.NewWindow(service, words.Of(mygo.App.Locale()))
		ui.afterLoad(ctx, &workers, func(settings store.Settings) {
			if !*demo && !testing {
				service.enableFeedback()
			}
			rolledBack := !*demo && !testing && mygo.Updater.RolledBack() != ""
			if rolledBack {
				up.state.Stage = "rolled-back"
				up.noteStage()
			}
			if !*demo && !testing && up.configure(settings.CheckUpdates) {
				ui.updates = up
				workers.Go(func() { up.run(ctx, checkUpdate, time.Now) })
				mygo.App.OnBeforeQuit(func(q *mygo.QuitEvent) {
					// Do not exit in the middle of MyGo's file replacement.
					up.mu.Lock()
					defer up.mu.Unlock()
					if up.state.Stage == "downloading" || up.state.Stage == "installing" {
						q.PreventDefault()
					}
				})
			}
			workers.Go(func() {
				if !*demo && (!testing || *updated) {
					e.UpgradeDriver()
				}
				e.Run(ctx)
			})
			if testing {
				go ui.runChecks(service, os.Stdin, os.Stdout)
			}
			if *demo {
				p.open, p.up = openDemoPanel, func(bool) bool { return true }
			}
			workers.Go(func() { p.run(ctx) })
		})
		ui.start(*quiet || mygo.App.WasOpenedAtLogin())
		if ui.win == nil && ui.tray != nil {
			mygo.Updater.ConfirmStart()
		}
	})
	err := mygo.App.Run()
	if service.feedback != nil {
		service.feedback.Reset()
	}
	stop()
	p.finishOpening()
	done := make(chan struct{})
	go func() { workers.Wait(); close(done) }()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
	}
	if err != nil {
		logger.Error("end", "error", err)
		os.Exit(1)
	}
}

// Tests have neither these rights nor SteamVR.
var lifted, serverRuns = setup.Lifted, setup.ServerRunning
var steamParent, launchDesktop = startedBySteamVR, startOnDesktop

// fromList tells if this start comes from the SteamVR list. The entry of a version without the part says only -quiet, until the
// app has run once. With the rights of an administrator such a start must not become the resident app. An update of an app that
// the user runs as administrator starts in the same way, but says -updated.
func fromList(part, quiet, updated bool) bool {
	if part || !quiet || updated || !lifted() {
		return part
	}
	running, _ := serverRuns()
	return running
}

// Steam can count a resident child of SteamVR as part of the game. Hand off
// before taking the app lock or letting MyGo judge the first updated start.
// The earlier app that requested the update may itself belong to SteamVR.
func handoff(data, paths string, part, quiet, updated, desktop bool) bool {
	if desktop {
		return false
	}
	if fromList(part, quiet, updated) {
		if lifted() {
			servePart(data, paths)
			return true
		}
		// A temporary entry for an elevated SteamVR can survive a crash.
		if on, elevated := store.SteamVRStartup(filepath.Join(data, "state.json")); elevated && !on {
			return true
		}
	} else if !updated && !(quiet && steamParent()) {
		return false
	}
	args := "-desktop"
	if updated {
		args += " -updated"
	}
	if quiet {
		args += " -quiet"
	}
	if err := launchDesktop(args, updated); err != nil {
		out, _ := openLog(data)
		slog.New(slog.NewTextHandler(out, &slog.HandlerOptions{ReplaceAttr: logAttr})).Warn("cannot start Overlap on the desktop", "error", err)
	}
	return true
}

// Read concurrently with native startup. A locked file must not hold the window.
func (w *windows) loadSettings(ctx context.Context, workers *sync.WaitGroup) {
	loaded := make(chan struct{})
	w.loading = loaded
	// A disk read can itself stall. Report the delay independently of the retry loop.
	workers.Go(func() {
		select {
		case <-ctx.Done():
		case <-loaded:
		case <-time.After(5 * time.Second):
			w.engine.SettingsDelayed()
		}
	})
	workers.Go(func() {
		if w.engine.Store.Wait(ctx) {
			close(loaded)
		}
	})
}

// afterLoad starts all consumers with the same initial settings on the UI thread.
func (w *windows) afterLoad(ctx context.Context, workers *sync.WaitGroup, start func(store.Settings)) {
	loaded := w.loading
	apply := func() {
		if ctx.Err() != nil {
			return
		}
		w.loading = nil
		settings := w.engine.Store.Settings()
		mygo.Theme.SetSource(themeOf(settings))
		start(settings)
	}
	select {
	case <-loaded:
		apply()
	default:
		workers.Go(func() {
			select {
			case <-ctx.Done():
			case <-loaded:
				mygo.RunOnMain(apply)
			}
		})
	}
}

// ownFlags leaves out what the system or MyGo adds to the command line.
func ownFlags(args []string) []string {
	var out []string
	for _, a := range args {
		if n := strings.TrimLeft(a, "-"); a != n && (n == "demo" || n == "remove-driver" || n == "quiet" || n == "updated" || n == "desktop" || n == steamvr.PartFlag[1:]) {
			out = append(out, a)
		}
	}
	return out
}

// driverFiles ship with the app in resources/driver.
func driverFiles() fs.FS {
	dir, err := mygo.App.Path(mygo.PathResources)
	if err != nil {
		dir = "."
	}
	return os.DirFS(filepath.Join(dir, "driver"))
}
