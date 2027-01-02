package main

import (
	"log"
	"os"
	"path/filepath"
	"strings"
	"time"

	win "golang.org/x/sys/windows"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
)

// servePart is the whole life of the part: a process that SteamVR has started with the rights of an administrator, while the app
// has the usual ones. It has no window, no tray icon and none of the locks of the app, and it writes no file. It ends with
// SteamVR, with the app, or if no app comes.
func servePart(data, paths string) {
	end := func() { os.Exit(0) }
	if !setup.WhenServerEnds(end) {
		return
	}
	if !appRuns() {
		if on, _ := store.SteamVRStartup(filepath.Join(data, "state.json")); !on {
			return
		}
		if err := startOnDesktop("-desktop -quiet", false); err != nil {
			log.Print("cannot start Overlap on the desktop: ", err)
			return
		}
	}
	runtime := (setup.SteamVR{Paths: paths}).Runtime()
	steamvr.ServeApp(cardOptions(data, runtime), partAlone, end)
}

func appRuns() bool {
	name, _ := win.UTF16PtrFromString(lockName)
	h, err := win.OpenMutex(win.SYNCHRONIZE, false, name)
	if err != nil {
		return err == win.ERROR_ACCESS_DENIED
	}
	win.CloseHandle(h)
	return true
}

// Earlier drivers and manifests passed only -quiet. A quiet start by
// Windows or by the user must not depend on SteamVR being open.
func startedBySteamVR() bool {
	// An old launcher may have exited before the process snapshot.
	if os.Getenv("SteamAppId") == "250820" || os.Getenv("SteamGameId") == "250820" {
		return true
	}
	h, err := win.OpenProcess(win.PROCESS_QUERY_LIMITED_INFORMATION, false, uint32(os.Getppid()))
	if err != nil {
		return false
	}
	defer win.CloseHandle(h)
	var path [32768]uint16
	n := uint32(len(path))
	if win.QueryFullProcessImageName(h, 0, &path[0], &n) != nil {
		return false
	}
	switch strings.ToLower(filepath.Base(win.UTF16ToString(path[:n]))) {
	case "vrserver.exe", "vrmonitor.exe", "vrcompositor.exe", "vrdashboard.exe", "vrstartup.exe":
		return true
	}
	return false
}

func startOnDesktop(args string, updated bool) error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	// MyGo's previous version may still hold the app lock. A concurrent
	// SteamVR request can see that lock and do nothing, so it cannot
	// replace this restart. onlyCopy waits until the old version leaves.
	if updated {
		return explorerStart(exe, args)
	}
	return requestDesktop(func() error { return explorerStart(exe, args) })
}

// The driver and SteamVR's list can ask at the same time. Keep their
// request separate from the resident lock, which only the app may own.
func requestDesktop(start func() error) error {
	name, _ := win.UTF16PtrFromString(`Local\overlap-desktop-start`)
	request, err := win.CreateMutex(nil, false, name)
	if request != 0 {
		defer win.CloseHandle(request)
	}
	if err == win.ERROR_ALREADY_EXISTS {
		return nil
	}
	if err != nil {
		return err
	}
	if appRuns() {
		return nil
	}
	if err := start(); err != nil {
		return err
	}
	// ShellExecute can return before the new process takes its lock.
	// Only the request waits. Neither Explorer nor vrserver does.
	until := time.Now().Add(3500 * time.Millisecond)
	for !appRuns() && time.Now().Before(until) {
		time.Sleep(30 * time.Millisecond)
	}
	return nil
}
