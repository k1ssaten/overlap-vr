//go:build !windows

package vr

import (
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"unsafe"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// The app and a second program that only looks have the same memory. The second mapping cannot be written, as the one
// of Watch: any write from it would end this test with a fault.
func TestASecondReaderDoesNotWrite(t *testing.T) {
	f, err := os.Create(filepath.Join(t.TempDir(), "memory"))
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if err := f.Truncate(int64(sharedSize)); err != nil {
		t.Fatal(err)
	}
	view := func(prot int) unsafe.Pointer {
		b, err := syscall.Mmap(int(f.Fd()), 0, int(sharedSize), prot, syscall.MAP_SHARED)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { syscall.Munmap(b) })
		return unsafe.Pointer(&b[0])
	}
	now := func() float64 { return 100 }
	driver := (*cShared)(view(syscall.PROT_READ | syscall.PROT_WRITE))
	*driver = cShared{Magic: magic, Version: version, Size: uint32(sharedSize), Session: 7, Beat: 100}
	app, err := openShared(view(syscall.PROT_READ|syscall.PROT_WRITE), now, func() {}, nil)
	if err != nil {
		t.Fatal(err)
	}
	second, err := openShared(view(syscall.PROT_READ), now, func() {}, nil)
	if err != nil {
		t.Fatal(err)
	}
	if _, on := second.Moved(); on {
		t.Error("a move out of nothing")
	}
	want := geo.Move{Q: geo.Yaw(0.5), P: geo.V3{1, 2, 3}}
	if err := app.Move(want, true); err != nil {
		t.Fatal(err)
	}
	driver.Head[0] = cPose{T: 99, Q: [4]float64{1}}
	driver.Heads = 1
	driver.Device[5] = cDevice{Seq: 2, Kind: int32(Tracker), Valid: 1, Pose: cPose{T: 99, Q: [4]float64{1}}}
	before := *driver
	for _, s := range []*shared{second, app, second} {
		f, err := s.Poll()
		if err != nil || len(f.Devices) != 1 {
			t.Errorf("%+v %v", f, err)
		}
		if m, on := s.Moved(); !on || m.P != want.P {
			t.Errorf("%v %v", m, on)
		}
	}
	if *driver != before {
		t.Error("reading has changed the memory")
	}
	// Each reader has its own place in the ring of head poses.
	driver.Head[1] = cPose{T: 99.1, Q: [4]float64{1}}
	driver.Heads = 2
	driver.Beat += .01
	for _, s := range []*shared{app, second} {
		if f, _ := s.Poll(); len(f.Heads) != 1 || f.Heads[0].T != 99.1 {
			t.Errorf("%+v", f.Heads)
		}
	}
}
