package vr

import (
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/clock"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/shm"
)

// Open connects to the driver in a running SteamVR.
func Open() (Runtime, error) { return OpenAfter(0) }

// OpenAfter leaves the last move alone while SteamVR has the replaced DLL loaded.
func OpenAfter(replaced uint64) (Runtime, error) {
	s, err := open(true)
	if err != nil {
		return nil, err
	}
	if replaced != 0 && s.session == replaced {
		s.Close()
		return nil, ErrVersion
	}
	return s, nil
}

// Watch connects without the right to write: the memory is mapped read only. The driver keeps nothing about its
// readers, so this does not disturb an app that runs at the same time.
func Watch() (Viewer, error) {
	s, err := open(false)
	if err != nil {
		return nil, err
	}
	return s, nil
}

func open(writable bool) (*shared, error) {
	// Both mapping names are part of the shipped driver ABI.
	p, done := shm.Open(`Local\overlap-driver`, writable, sharedSize)
	if p == nil {
		return nil, ErrNotRunning
	}
	return openShared(p, clock.Now, done, setup.WatchServer)
}
