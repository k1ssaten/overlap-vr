// Package shm opens shared memory of other processes.
package shm

import (
	"syscall"
	"unsafe"
)

var (
	kernel  = syscall.NewLazyDLL("kernel32.dll")
	openMap = kernel.NewProc("OpenFileMappingW")
	mapView = kernel.NewProc("MapViewOfFile")
	unmap   = kernel.NewProc("UnmapViewOfFile")
)

const (
	read  = 4
	write = 2
)

// Open maps at least size bytes of a named mapping; nil when there is none, or a smaller one. The function closes it.
func Open(name string, writable bool, size uintptr) (unsafe.Pointer, func()) {
	n, err := syscall.UTF16PtrFromString(name)
	if err != nil {
		return nil, nil
	}
	access := uintptr(read)
	if writable {
		access |= write
	}
	h, _, _ := openMap.Call(access, 0, uintptr(unsafe.Pointer(n)))
	if h == 0 {
		return nil, nil
	}
	p, _, _ := mapView.Call(h, access, 0, 0, size)
	if p == 0 {
		syscall.CloseHandle(syscall.Handle(h))
		return nil, nil
	}
	// The address is not memory of Go. The way through a pointer to it says so to vet.
	return *(*unsafe.Pointer)(unsafe.Pointer(&p)), func() {
		unmap.Call(p)
		syscall.CloseHandle(syscall.Handle(h))
	}
}
