// Package vr is SteamVR as the driver of this project shows it.
package vr

import (
	"errors"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
)

// Kind of a device.
type Kind int32

const (
	None Kind = iota
	Head
	Station
	Controller
	Tracker
)

// Device in SteamVR's raw world.
type Device struct {
	Index      int
	Kind       Kind
	Generation int // base stations: 1 or 2; 0: not known
	Channel    int
	Role       int // controllers: 1 left, 2 right
	Serial     string
	Model      string
	Valid      bool
	T          float64
	// Pose before this project moves it.
	Pose geo.Move
}

// Frame is what has happened since the last one.
type Frame struct {
	// Session is another number after each start of SteamVR.
	Session uint64
	// Beat is the time of the last driver frame, if available.
	Beat float64
	// Stalled frames identify a live session but carry no observations.
	Stalled bool
	// Restart means the driver enabled support for multiple drivers at startup.
	Restart bool
	// TapFailed means that the driver cannot receive poses from other drivers.
	TapFailed bool
	// Streamer names the program that shows the headset to SteamVR, with the model.
	Streamer string
	Heads    []match.Pose
	Devices  []Device
}

// Viewer is a running SteamVR that is only looked at.
type Viewer interface {
	// Poll does not wait. It returns ErrEnded when SteamVR has ended.
	Poll() (Frame, error)
	// Moved is the move that is in force, also when an earlier run of the app has set it.
	Moved() (geo.Move, bool)
	Close()
}

// Runtime is a running SteamVR.
type Runtime interface {
	Viewer
	// Move moves all controllers, trackers and base stations. on is false: leave them where they are.
	Move(m geo.Move, on bool) error
}

var (
	// ErrEnded: SteamVR has ended.
	ErrEnded = errors.New("SteamVR has ended")
	// ErrStalled: the driver did not accept a new command.
	ErrStalled = errors.New("SteamVR is stalled")
	// ErrNotRunning: SteamVR does not run, or it runs without our driver.
	ErrNotRunning = errors.New("the driver does not run")
	// ErrVersion: the driver belongs to another version of this app.
	ErrVersion = errors.New("the driver has another version")
)
