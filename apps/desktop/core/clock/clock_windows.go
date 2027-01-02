// Package clock is the steady clock of this computer, in seconds. On Windows it is the performance counter, which other
// processes read too.
package clock

import (
	"syscall"
	"unsafe"
)

var (
	kernel  = syscall.NewLazyDLL("kernel32.dll")
	counter = kernel.NewProc("QueryPerformanceCounter")
	second  = func() float64 {
		var f int64
		kernel.NewProc("QueryPerformanceFrequency").Call(uintptr(unsafe.Pointer(&f)))
		return float64(f)
	}()
)

// Now is the time in seconds since a fixed moment.
func Now() float64 {
	var n int64
	counter.Call(uintptr(unsafe.Pointer(&n)))
	return float64(n) / second
}
