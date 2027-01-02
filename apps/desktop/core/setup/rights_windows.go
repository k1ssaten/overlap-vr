package setup

import (
	"unsafe"

	"golang.org/x/sys/windows"
)

// WhenServerEnds calls end once the SteamVR of this session has ended. It returns false if there is not one.
func WhenServerEnds(end func()) bool {
	vr := processes(0)
	if !vr.known || vr.server == 0 || vr.multiple {
		return false
	}
	h, err := windows.OpenProcess(windows.SYNCHRONIZE, false, vr.server)
	if err != nil {
		return false
	}
	go func() {
		windows.WaitForSingleObject(h, windows.INFINITE)
		end()
	}()
	return true
}

// Lifted tells if this process has the rights of an administrator while the desktop of the same user does not. Without the
// question of Windows for these rights, or with the built-in administrator, all programs have the same ones.
func Lifted() bool {
	const full = 2 // TokenElevationTypeFull: the user has a second token without these rights
	var kind, size uint32
	err := windows.GetTokenInformation(windows.GetCurrentProcessToken(), windows.TokenElevationType, (*byte)(unsafe.Pointer(&kind)), 4, &size)
	return err == nil && kind == full
}
