package main

import (
	"runtime"
	"sync"
	"syscall"
	"time"
	"unsafe"

	"github.com/k1ssaten/overlap-vr/apps/desktop/locales"
)

// Under memory pressure Windows can spend seconds starting the process
// before main runs. That time counts towards the user's wait too.
func processStart() (time.Time, error) {
	h, err := syscall.GetCurrentProcess()
	if err != nil {
		return time.Time{}, err
	}
	var created, exit, kernel, user syscall.Filetime
	if err := syscall.GetProcessTimes(h, &created, &exit, &kernel, &user); err != nil {
		return time.Time{}, err
	}
	return time.Unix(0, created.Nanoseconds()), nil
}

// A healthy first launch after installation can take three to four seconds.
const noticeDelay = 4 * time.Second

func (w *windows) watchUI(asked time.Time) func() {
	message := locales.WindowSlow()
	done := make(chan struct{})
	timer := time.AfterFunc(noticeDelay-time.Since(asked), func() { startingNotice(message, done) })
	return sync.OnceFunc(func() {
		if !timer.Stop() {
			close(done)
			w.log.Warn("window waiting", "step", "UI thread")
		}
	})
}

var (
	user32            = syscall.NewLazyDLL("user32.dll")
	enumThreadWindows = user32.NewProc("EnumThreadWindows")
	getClassName      = user32.NewProc("GetClassNameW")
	postMessage       = user32.NewProc("PostMessageW")
	closeBox          = syscall.NewCallback(func(hwnd, _ uintptr) uintptr {
		var class [16]uint16
		getClassName.Call(hwnd, uintptr(unsafe.Pointer(&class[0])), uintptr(len(class)))
		if syscall.UTF16ToString(class[:]) == "#32770" {
			postMessage.Call(hwnd, 0x10, 0, 0) // WM_CLOSE
			return 0
		}
		return 1
	})
)

// The main thread may be busy or blocked. Keep the message box on a
// thread of its own until the closer has stopped looking at that thread.
func startingNotice(message string, done <-chan struct{}) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	thread, _, _ := syscall.NewLazyDLL("kernel32.dll").NewProc("GetCurrentThreadId").Call()
	closed := make(chan struct{})
	var closer sync.WaitGroup
	closer.Go(func() {
		select {
		case <-closed:
			return
		case <-done:
		}
		// Show may win the race with MessageBoxW creating its HWND.
		for {
			enumThreadWindows.Call(thread, closeBox, 0)
			select {
			case <-closed:
				return
			case <-time.After(25 * time.Millisecond):
			}
		}
	})
	select {
	case <-done:
	default:
		notice(message)
	}
	close(closed)
	closer.Wait()
}

func notice(message string) {
	text, _ := syscall.UTF16PtrFromString(message)
	title, _ := syscall.UTF16PtrFromString("Overlap")
	user32.NewProc("MessageBoxW").Call(0, uintptr(unsafe.Pointer(text)), uintptr(unsafe.Pointer(title)), 0x40)
}
