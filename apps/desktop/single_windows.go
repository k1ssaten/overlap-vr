package main

import (
	"log"
	"os"
	"slices"
	"syscall"
	"time"
	"unsafe"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/locales"
)

// MyGo's lock is a file in the temporary folder. A copy that was started with another temporary folder does not see it,
// and two copies would give the driver opposite orders. These names belong to the user's session, as the driver's memory.
const (
	lockName   = `Local\overlap-app`
	showName   = `Local\overlap-show`
	endingName = `Local\overlap-ending`
)

// onlyCopy is false when another copy runs in this session. That one shows its window instead, if show is set. Later
// copies call shown in the first one.
func onlyCopy(show bool, shown func()) bool {
	kernel := syscall.NewLazyDLL("kernel32.dll")
	showEvent, _ := syscall.UTF16PtrFromString(showName)
	endingEvent, _ := syscall.UTF16PtrFromString(endingName)
	mutex, _ := syscall.UTF16PtrFromString(lockName)
	event, _, _ := kernel.NewProc("CreateEventW").Call(0, 0, 0, uintptr(unsafe.Pointer(showEvent)))
	ending, _, _ := kernel.NewProc("CreateEventW").Call(0, 1, 0, uintptr(unsafe.Pointer(endingEvent)))
	// The handle stays open until this process ends.
	create := kernel.NewProc("CreateMutexW")
	lock, _, err := create.Call(0, 0, uintptr(unsafe.Pointer(mutex)))
	// A copy draining the engine no longer handles show requests. Give it
	// its shutdown allowance. Never keep its mutex alive while waiting.
	until := time.Now().Add(3500 * time.Millisecond)
	// A tray relaunch after an update must wait for the same lock.
	relaunch := slices.Contains(os.Args[1:], "-updated")
	for (show || relaunch) && ending != 0 && lock != 0 && err == syscall.ERROR_ALREADY_EXISTS {
		if r, _ := syscall.WaitForSingleObject(syscall.Handle(ending), 0); r != syscall.WAIT_OBJECT_0 {
			break
		}
		syscall.CloseHandle(syscall.Handle(lock))
		if time.Now().After(until) {
			if show {
				notice(locales.AppClosing())
			}
			return false
		}
		time.Sleep(30 * time.Millisecond)
		lock, _, err = create.Call(0, 0, uintptr(unsafe.Pointer(mutex)))
	}
	if lock == 0 {
		// An elevated first copy can deny access to its existing mutex.
		log.Print("cannot acquire the session lock: ", err)
		return false
	}
	if err == syscall.ERROR_ALREADY_EXISTS {
		if show && event != 0 {
			syscall.NewLazyDLL("user32.dll").NewProc("AllowSetForegroundWindow").Call(^uintptr(0)) // any process
			kernel.NewProc("SetEvent").Call(event)
		}
		return false
	}
	if ending != 0 {
		kernel.NewProc("ResetEvent").Call(ending)
		mygo.App.OnWillQuit(func(*mygo.QuitEvent) { kernel.NewProc("SetEvent").Call(ending) })
	}
	if event != 0 {
		go func() {
			for {
				if r, _ := syscall.WaitForSingleObject(syscall.Handle(event), syscall.INFINITE); r != syscall.WAIT_OBJECT_0 {
					return
				}
				shown()
			}
		}()
	}
	return true
}
