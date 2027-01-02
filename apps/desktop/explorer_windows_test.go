package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"testing"
	"time"
	"unsafe"

	win "golang.org/x/sys/windows"
)

// Use a separate requester so the rest of the tests never join our test job.
// No Steam, driver or headset is needed, but Explorer must have a desktop.
func TestExplorerStartsOutsideRequester(t *testing.T) {
	const marker = "OVERLAP_TEST_REQUESTER"
	args := os.Args
	if len(args) >= 4 && args[len(args)-3] == "--" {
		dir := args[len(args)-1]
		switch args[len(args)-2] {
		case "resident":
			info := fmt.Sprintf("%d %d %t", os.Getpid(), os.Getppid(), os.Getenv(marker) != "")
			if err := os.WriteFile(filepath.Join(dir, "resident"), []byte(info), 0600); err != nil {
				t.Fatal(err)
			}
			// Stay until the requester has checked membership in its job.
			for until := time.Now().Add(15 * time.Second); time.Now().Before(until); {
				if fileExists(filepath.Join(dir, "done")) {
					return
				}
				time.Sleep(20 * time.Millisecond)
			}
			t.Fatal("the requester never finished")
		case "request":
			t.Setenv(marker, "1")
			job, err := win.CreateJobObject(nil, nil)
			if err != nil {
				t.Fatal(err)
			}
			defer win.CloseHandle(job)
			if err := win.AssignProcessToJobObject(job, win.CurrentProcess()); err != nil {
				t.Fatal(err)
			}
			exe, err := os.Executable()
			if err != nil {
				t.Fatal(err)
			}
			var shell uint32
			if _, err := win.GetWindowThreadProcessId(win.GetShellWindow(), &shell); err != nil {
				t.Fatal(err)
			}
			line := win.ComposeCommandLine([]string{"-test.run=^TestExplorerStartsOutsideRequester$", "--", "resident", dir})
			if err := explorerStart(exe, line); err != nil {
				t.Fatal(err)
			}
			var pid, parent uint32
			var inherited bool
			for until := time.Now().Add(15 * time.Second); time.Now().Before(until); {
				b, err := os.ReadFile(filepath.Join(dir, "resident"))
				if err == nil {
					if _, err := fmt.Sscan(string(b), &pid, &parent, &inherited); err == nil {
						break
					}
				}
				time.Sleep(20 * time.Millisecond)
			}
			proc, err := win.OpenProcess(win.PROCESS_QUERY_LIMITED_INFORMATION|win.SYNCHRONIZE, false, pid)
			if err != nil {
				t.Fatal(err)
			}
			defer win.CloseHandle(proc)
			defer func() {
				if err := os.WriteFile(filepath.Join(dir, "done"), nil, 0600); err != nil {
					t.Error(err)
				}
				if result, err := win.WaitForSingleObject(proc, 5000); err != nil || result != win.WAIT_OBJECT_0 {
					t.Errorf("waiting for the resident: result=%d err=%v", result, err)
				}
			}()
			if parent != shell || inherited {
				t.Fatalf("pid=%d parent=%d shell=%d inherited=%t", pid, parent, shell, inherited)
			}
			var member int32
			ok, _, err := win.NewLazySystemDLL("kernel32.dll").NewProc("IsProcessInJob").Call(uintptr(proc), uintptr(job), uintptr(unsafe.Pointer(&member)))
			if ok == 0 || member != 0 {
				t.Fatalf("requester's job: member=%d, ok=%d, error=%v", member, ok, err)
			}
			return
		}
	}
	if win.GetShellWindow() == 0 {
		t.Skip("needs an interactive Windows desktop")
	}
	if err := checkDesktop(); err != nil {
		if win.GetCurrentProcessToken().IsElevated() {
			t.Skip(err)
		}
		t.Fatal(err)
	}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	dir := filepath.Join(t.TempDir(), "desktop request "+strconv.Itoa(os.Getpid()))
	if err := os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	cmd := exec.CommandContext(t.Context(), exe, "-test.run=^TestExplorerStartsOutsideRequester$", "--", "request", dir)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("desktop request: %v\n%s", err, out)
	}
}

func TestDriverAndManifestRequestOneCopy(t *testing.T) {
	if appRuns() {
		t.Skip("a resident app is already running")
	}
	var starts int
	unexpected := func() error {
		t.Fatal("asked Explorer again")
		return nil
	}
	err := requestDesktop(func() error {
		starts++
		// The other request arrives while Explorer is still starting the app.
		if err := requestDesktop(unexpected); err != nil {
			return err
		}
		name, _ := win.UTF16PtrFromString(lockName)
		h, err := win.CreateMutex(nil, false, name)
		if h != 0 {
			t.Cleanup(func() { win.CloseHandle(h) })
		}
		return err
	})
	if err != nil || starts != 1 {
		t.Fatalf("desktop starts=%d err=%v", starts, err)
	}
	// A later SteamVR start must also leave the resident alone.
	if err := requestDesktop(unexpected); err != nil {
		t.Fatal(err)
	}
}
