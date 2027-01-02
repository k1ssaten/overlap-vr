//go:build !windows

package setup

// Running returns the server PID, or zero when SteamVR is closed.
func Running() (server uint32, window bool, launcher string, elevated Elevation) {
	return 0, false, "", NoElevation
}

// Joinable tells if OpenVR in this process may join the running SteamVR, or why not.
func Joinable() Refusal { return NoServer }

func Lifted() bool { return false }

// EndServer ends SteamVR's server when it has no window.
func EndServer(expected uint32) error { return nil }

func ServerRunning() (running, known bool) { return false, true }

func WatchServer(id uint32) (running func() bool, close func()) {
	return func() bool { return false }, func() {}
}
