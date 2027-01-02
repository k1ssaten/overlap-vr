package setup

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unicode"
	"unsafe"

	"golang.org/x/sys/windows"
)

func session(id uint32) (uint32, bool) {
	var s uint32
	err := windows.ProcessIdToSessionId(id, &s)
	return s, err == nil
}

type vrProcesses struct {
	server, parent          uint32
	window, multiple, known bool
}

// The process snapshot includes other users' SteamVR sessions.
func processes(serverID uint32) (vr vrProcesses) {
	ours, ok := session(uint32(os.Getpid()))
	if !ok {
		return vr
	}
	h, err := windows.CreateToolhelp32Snapshot(windows.TH32CS_SNAPPROCESS, 0)
	if err != nil {
		return vr
	}
	defer windows.CloseHandle(h)
	known := true
	var e windows.ProcessEntry32
	e.Size = uint32(unsafe.Sizeof(e))
	for err = windows.Process32First(h, &e); err == nil; err = windows.Process32Next(h, &e) {
		if serverID != 0 && e.ProcessID != serverID {
			continue
		}
		name := strings.ToLower(windows.UTF16ToString(e.ExeFile[:]))
		if name != "vrserver.exe" && name != "vrmonitor.exe" && name != "vrcompositor.exe" {
			continue
		}
		if s, ok := session(e.ProcessID); !ok || s != ours {
			if !ok && name == "vrserver.exe" {
				known = false
			}
			continue
		}
		if name == "vrserver.exe" {
			vr.multiple = vr.server != 0
			vr.server, vr.parent = e.ProcessID, e.ParentProcessID
		} else {
			vr.window = true
		}
	}
	vr.known = known && err == windows.ERROR_NO_MORE_FILES
	return vr
}

// ServerRunning distinguishes a stopped server from a failed process snapshot.
// Only a confirmed absence may start or complete the delay before sleep.
func ServerRunning() (running, known bool) {
	vr := processes(0)
	return vr.server != 0, vr.server != 0 || vr.known
}

// WatchServer pins the writer of one mapping, even if its PID is reused.
func WatchServer(id uint32) (running func() bool, close func()) {
	h, err := windows.OpenProcess(windows.SYNCHRONIZE|windows.PROCESS_QUERY_LIMITED_INFORMATION, false, id)
	if err == nil {
		ours, ok := session(uint32(os.Getpid()))
		theirs, found := session(id)
		var path [windows.MAX_PATH]uint16
		n := uint32(len(path))
		if ok && found && windows.QueryFullProcessImageName(h, 0, &path[0], &n) == nil {
			server := ours == theirs && strings.EqualFold(filepath.Base(windows.UTF16ToString(path[:n])), "vrserver.exe")
			return func() bool {
				state, err := windows.WaitForSingleObject(h, 0)
				return server && err == nil && state == uint32(windows.WAIT_TIMEOUT)
			}, func() { windows.CloseHandle(h) }
		}
		windows.CloseHandle(h)
	}
	// An elevated server can deny access. Limit snapshots during a stall.
	var checked time.Time
	var up bool
	return func() bool {
		if time.Since(checked) >= 250*time.Millisecond {
			vr := processes(id)
			if vr.known {
				up = vr.server == id
			}
			checked = time.Now()
		}
		return up
	}, func() {}
}

var serverWindow = windows.NewCallback(func(hwnd windows.HWND, vr *vrProcesses) uintptr {
	var pid uint32
	if _, err := windows.GetWindowThreadProcessId(hwnd, &pid); err == nil && pid == vr.server && windows.IsWindowVisible(hwnd) {
		vr.window = true
		return 0
	}
	return 1
})

// A monitor or compositor already indicates an active session. A server
// can also have its own window, even if neither companion is running.
func desktop() vrProcesses {
	vr := processes(0)
	if vr.server != 0 && !vr.window {
		if err := windows.EnumWindows(serverWindow, unsafe.Pointer(&vr)); err != nil && !vr.window {
			vr.known = false
		}
	}
	return vr
}

// Running returns the server PID and reports a launcher only for a single background server.
func Running() (server uint32, window bool, launcher string, elevated Elevation) {
	before := time.Now().UnixNano()
	vr := desktop()
	if vr.known && !vr.window && !vr.multiple && vr.parent != 0 {
		launcher = serverLauncher(vr.server, vr.parent, before)
	}
	elevated = NoElevation
	if vr.known && !vr.multiple && vr.server != 0 {
		elevated = serverElevated(vr.server)
	}
	return vr.server, vr.window, launcher, elevated
}

// Only a confirmed elevation of the server prevents driver startup of
// the PC app. The app's own token cannot answer this question.
func serverElevated(id uint32) Elevation {
	h, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION, false, id)
	if err != nil {
		return Unreadable
	}
	defer windows.CloseHandle(h)
	var token windows.Token
	if windows.OpenProcessToken(h, windows.TOKEN_QUERY, &token) != nil {
		return Unreadable
	}
	defer token.Close()
	if token.IsElevated() {
		return Elevated
	}
	return NotElevated
}

// Joinable tells if OpenVR in this process may join the running SteamVR, or why not. Its client connects to the pipe of the
// server and then opens the server's process with exactly these rights. If Windows refuses, the client drops the pipe, and
// that server never takes a new program again. A SteamVR that runs as administrator refuses a normal app in this way.
func Joinable() Refusal {
	vr := processes(0)
	switch {
	case vr.multiple:
		return SeveralServers
	case !vr.known:
		return UnknownServers
	case vr.server == 0:
		return NoServer
	}
	return mayJoin(vr.server)
}

func mayJoin(server uint32) Refusal {
	h, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION|windows.PROCESS_DUP_HANDLE, false, server)
	if errors.Is(err, windows.ERROR_ACCESS_DENIED) {
		return AccessDenied
	}
	if err != nil {
		return NoServer // it has ended since the list was read
	}
	windows.CloseHandle(h)
	return ""
}

// A parent identifies who started the server, not who still needs it.
// Keep both handles open and reject a PID reused since creation or the snapshot.
func serverLauncher(id, parent uint32, before int64) string {
	server, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION, false, id)
	if err != nil {
		return ""
	}
	defer windows.CloseHandle(server)
	app, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION|windows.SYNCHRONIZE, false, parent)
	if err != nil {
		return ""
	}
	defer windows.CloseHandle(app)
	s, ok := session(id)
	if other, found := session(parent); !ok || !found || s != other {
		return ""
	}
	var started, launched, exit, kernel, user windows.Filetime
	if windows.GetProcessTimes(server, &started, &exit, &kernel, &user) != nil ||
		windows.GetProcessTimes(app, &launched, &exit, &kernel, &user) != nil ||
		launched.Nanoseconds() >= started.Nanoseconds() || started.Nanoseconds() > before {
		return ""
	}
	var path [windows.MAX_PATH]uint16
	n := uint32(len(path))
	if windows.QueryFullProcessImageName(app, 0, &path[0], &n) != nil {
		return ""
	}
	if state, err := windows.WaitForSingleObject(app, 0); err != nil || state != uint32(windows.WAIT_TIMEOUT) {
		return ""
	}
	name := filepath.Base(windows.UTF16ToString(path[:n]))
	if len([]rune(name)) > 32 || strings.IndexFunc(name, func(r rune) bool { return !unicode.IsPrint(r) }) >= 0 {
		return ""
	}
	return name
}

// EndServer acts only on a single background server at the user's request.
func EndServer(expected uint32) error {
	vr := desktop()
	if !vr.known || vr.window || vr.multiple {
		return errors.New("SteamVR is in use")
	}
	if vr.server == 0 {
		return nil
	}
	if vr.server != expected {
		return errors.New("SteamVR changed while stopping the server")
	}
	h, err := windows.OpenProcess(windows.PROCESS_TERMINATE, false, vr.server)
	if err != nil {
		return err
	}
	defer windows.CloseHandle(h)
	// Recheck with the handle open in case the PID was reused or a window appeared.
	if desktop() != vr {
		return errors.New("SteamVR changed while stopping the server")
	}
	return windows.TerminateProcess(h, 0)
}
