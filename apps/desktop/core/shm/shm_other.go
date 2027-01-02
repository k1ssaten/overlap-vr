//go:build !windows

// Package shm opens shared memory of other processes.
package shm

import "unsafe"

// Open maps at least size bytes of a named mapping. Only Windows has the programs that make them.
func Open(name string, writable bool, size uintptr) (unsafe.Pointer, func()) { return nil, nil }
