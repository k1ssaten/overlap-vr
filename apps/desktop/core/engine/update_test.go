package engine

import (
	"bytes"
	"context"
	"errors"
	"io/fs"
	"os"
	"sync/atomic"
	"testing"
	"testing/fstest"
	"testing/synctest"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/sim"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

func TestUpgradeUsesTheInstalledDriverUntilItsFilesChange(t *testing.T) {
	o := installOptions(t)
	e := New(o)
	e.UpgradeDriver()
	if e.steam.Installed(o.Version) {
		t.Fatal("installed a driver without permission")
	}
	if err := e.InstallDriver(); err != nil {
		t.Fatal(err)
	}
	before, err := os.ReadFile(o.Paths)
	if err != nil {
		t.Fatal(err)
	}
	o.Version = "3"
	e = New(o)
	e.UpgradeDriver()
	after, err := os.ReadFile(o.Paths)
	if err != nil || !bytes.Equal(before, after) || !e.steam.Installed(o.Version) {
		t.Fatal("an app-only update changed the driver")
	}
	o.Driver.(fstest.MapFS)["bin/win64/driver_overlap.dll"].Data = []byte("new DLL")
	room := sim.New(29, func() float64 { return 100 })
	e.aligner.Open = room.SteamVR
	e.UpgradeDriver()
	if !e.steam.Installed(o.Version) || e.Store.Replaced() == 0 {
		t.Fatal("replacement did not record the loaded session")
	}
	e.setup.Running = true
	e.aligner.Open = func() (vr.Runtime, error) { return nil, vr.ErrVersion }
	e.aligner.Step(100)
	if !e.status(100).Setup.Restart {
		t.Fatal("missing restart page")
	}
}

func TestOnlyTheConnectedHeadsetSuppliesItsVersion(t *testing.T) {
	o := installOptions(t)
	o.Updates = func(app string) Update { return Update{HeadsetApp: app} }
	e := New(o)
	e.client.Tell(link.Connected{Hello: link.Hello{ID: "a", App: "0.12.4"}})
	if got := e.Status().Update.HeadsetApp; got != "0.12.4" {
		t.Fatal(got)
	}
	e.client.Tell(link.Closed{})
	if got := e.Status().Update.HeadsetApp; got != "" {
		t.Fatal("stale version", got)
	}
}

type unreadableDLL struct {
	fstest.MapFS
	held bool
}

func (p *unreadableDLL) Open(name string) (fs.File, error) {
	if p.held && name == "bin/win64/driver_overlap.dll" {
		return nil, fs.ErrPermission
	}
	return p.MapFS.Open(name)
}

func TestDriverReadFailureDoesNotRetireALiveSession(t *testing.T) {
	for _, changed := range []bool{false, true} {
		o := installOptions(t)
		if err := New(o).InstallDriver(); err != nil {
			t.Fatal(err)
		}
		p := &unreadableDLL{MapFS: o.Driver.(fstest.MapFS), held: true}
		o.Driver, o.Version = p, "3"
		e := New(o)
		e.aligner.Open = sim.New(29, func() float64 { return 100 }).SteamVR
		e.UpgradeDriver()
		for n := range 3 {
			e.retryDriver()
			e.look(1, true, "", setup.NoElevation)
			now := 100. + float64(n)
			e.aligner.Step(now)
			s := e.status(now)
			if e.Store.Replaced() != 0 || s.Setup.Unknown || !s.Setup.Driver || s.Setup.Restart || !s.View.SteamVR {
				t.Fatal("an unreadable file hid a working driver or retired the session")
			}
		}
		if changed {
			p.MapFS["bin/win64/driver_overlap.dll"].Data = []byte("new DLL")
		}
		p.held = false
		e.retryDriver()
		e.Look()
		if s := e.Status(); !s.Setup.Driver || (e.Store.Replaced() != 0) != changed || s.View.SteamVR == changed {
			t.Fatalf("wrong decision after the read succeeded, changed=%t", changed)
		}
		p.held = true
		e.Look()
		if !e.Status().Setup.Driver {
			t.Fatal("a later read failure discarded a known installation")
		}
	}
}

// Fail at the first file of placement. Inventory checks and the later
// installation still use the real registry and version folders.
type heldPackage struct {
	fstest.MapFS
	blocked atomic.Bool
	tries   atomic.Int32
}

func (p *heldPackage) Stat(name string) (fs.FileInfo, error) {
	if name == "driver.vrdrivermanifest" {
		p.tries.Add(1)
		if p.blocked.Load() {
			return nil, setup.ErrFileHeld
		}
	}
	return p.MapFS.Stat(name)
}

func TestHeldDriverRenewal(t *testing.T) {
	for _, scenario := range []string{"release", "timeout", "manual", "quit", "removed"} {
		t.Run(scenario, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				o := installOptions(t)
				old := New(o)
				if err := old.InstallDriver(); err != nil {
					t.Fatal(err)
				}
				p := &heldPackage{MapFS: o.Driver.(fstest.MapFS)}
				p.blocked.Store(true)
				p.MapFS["bin/win64/driver_overlap.dll"].Data = []byte("changed")
				o.Version, o.Driver = "3", p
				e := New(o)
				start := time.Now()
				e.UpgradeDriver()
				if time.Since(start) > 2*time.Second || p.tries.Load() != 1 {
					t.Fatal("more than the initial attempt before the first frame")
				}
				ctx, stop := context.WithCancel(t.Context())
				defer stop()
				go e.watch(ctx)
				synctest.Wait()
				if scenario == "quit" {
					stop()
					synctest.Wait()
				}
				if scenario == "manual" {
					if err := e.InstallDriver(); !errors.Is(err, setup.ErrFileHeld) {
						t.Fatalf("manual install: %v", err)
					}
				}
				if scenario == "removed" {
					if err := e.RemoveDriver(); err != nil {
						t.Fatal(err)
					}
				}
				if scenario == "timeout" {
					time.Sleep(40 * time.Second)
					synctest.Wait()
					if p.tries.Load() < 2 || !errors.Is(e.Status().Setup.DriverFailure, setup.ErrFileHeld) {
						t.Fatal("the setup page lost the reason for the failed renewal")
					}
				} else {
					time.Sleep(5 * time.Second)
					synctest.Wait()
				}
				before := p.tries.Load()
				p.blocked.Store(false)
				time.Sleep(40 * time.Second)
				synctest.Wait()
				s := e.Status().Setup
				if scenario == "release" {
					if !s.Driver || s.DriverFailure != nil || !e.steam.Installed(o.Version) {
						t.Fatal("the driver did not recover in the background")
					}
				} else if p.tries.Load() != before || s.Driver {
					t.Fatal("renewal continued after its deadline, a press or shutdown")
				}
			})
		})
	}
}

func TestReadOnlyRegistryDoesNotScheduleRenewal(t *testing.T) {
	o := installOptions(t)
	if err := New(o).InstallDriver(); err != nil {
		t.Fatal(err)
	}
	o.Version = "3"
	o.Driver.(fstest.MapFS)["bin/win64/driver_overlap.dll"].Data = []byte("changed")
	if err := os.Chmod(o.Paths, 0400); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(o.Paths, 0600)
	e := New(o)
	e.UpgradeDriver()
	if !errors.Is(e.Status().Setup.DriverFailure, fs.ErrPermission) {
		t.Fatal("read-only registry did not report permission denied")
	}
	if err := os.Chmod(o.Paths, 0600); err != nil {
		t.Fatal(err)
	}
	e.retryDriver()
	if e.steam.Installed(o.Version) {
		t.Fatal("a permission failure triggered a background installation")
	}
	if err := e.InstallDriver(); err != nil || !e.Status().Setup.Driver || e.Status().Setup.DriverFailure != nil {
		t.Fatalf("manual repair: %v", err)
	}
}
