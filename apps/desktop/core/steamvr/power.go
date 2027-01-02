package steamvr

import (
	"context"
	"strconv"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// PowerDevice identifies a slot and the receiver it was using when selected.
type PowerDevice struct {
	Serial      string
	Index       int
	Kind        vr.Kind
	Connected   bool
	Receiver    string
	CanPowerOff bool
	ViaConsole  bool
}

// PowerSession runs only on the thread that owns the OpenVR session.
type PowerSession interface {
	PowerDevices() map[string]PowerDevice
	// RequestOff returns true only if the driver accepts the request.
	RequestOff(PowerDevice) bool
}

// ConsoleSession checks the slot on the OpenVR thread. The returned
// command holds only strings and must run on a worker.
type ConsoleSession interface {
	PrepareConsoleOff(PowerDevice) func(context.Context) bool
}

const (
	trackingSystem = 1000
	serialNumber   = 1002
	wirelessDongle = 1009
	isWireless     = 1010
	canPowerOff    = 1027
	driverVersion  = 1031
	registeredType = 1036
	actualSystem   = 1054
)

type powerReader interface {
	slot(i uintptr) (class uint32, online bool)
	stringProp(i, prop uintptr) string
	boolProp(i, prop uintptr) bool
}

// OpenHouse shares the lighthouse name with the stock driver. Accept
// release builds from 1.0.5 up to, but excluding, the next major version.
func powerRelease(version string) bool {
	rest, ok := strings.CutPrefix(version, "openhouse 1.")
	if !ok {
		return false
	}
	minor, patch, ok := strings.Cut(rest, ".")
	if !ok || len(minor) > 1 && minor[0] == '0' || len(patch) > 1 && patch[0] == '0' {
		return false
	}
	m, minorErr := strconv.ParseUint(minor, 10, 64)
	p, patchErr := strconv.ParseUint(patch, 10, 64)
	return minorErr == nil && patchErr == nil && (m > 0 || p >= 5)
}

func supported(r powerReader, i uintptr, d PowerDevice) bool {
	if !r.boolProp(i, canPowerOff) || !r.boolProp(i, isWireless) ||
		r.stringProp(i, trackingSystem) != "lighthouse" || r.stringProp(i, actualSystem) != "lighthouse" {
		return false
	}
	version := r.stringProp(i, driverVersion)
	registered := r.stringProp(i, registeredType)
	if d.ViaConsole {
		return validReceiver(d.Receiver) && !strings.Contains(strings.ToLower(version), "openhouse") &&
			!strings.HasPrefix(registered, "ALVR/tracker/") && !strings.HasPrefix(registered, "openhouse/")
	}
	// OpenHouse v1.0.5, src/openvr/driver_lighthouse.cpp:507-520,817-835.
	if !powerRelease(version) {
		return false
	}
	switch d.Kind {
	case vr.Controller:
		return registered == "htc/vive_controller"+d.Serial || registered == "valve/index_controller"+d.Serial
	case vr.Tracker:
		return registered == "htc/vive_tracker"+d.Serial || registered == "lighthouse/"+d.Serial
	}
	return false
}

func readPower(r powerReader, debug bool) map[string]PowerDevice {
	return powerTargets(r, debug, false)
}

func powerTargets(r powerReader, debug, console bool) map[string]PowerDevice {
	devices, _ := scanPower(r, debug, console)
	return devices
}

// Keep every serial and connected receiver in the same snapshot, including
// slots without a usable device ID and classes that cannot be powered off.
func scanPower(r powerReader, debug, console bool) (map[string]PowerDevice, map[string]int) {
	out := map[string]PowerDevice{}
	serials, claims := map[string]int{}, map[string]int{}
	for i := range uintptr(64) { // k_unMaxTrackedDeviceCount
		class, online := r.slot(i)
		if class == 0 {
			continue
		}
		var receiver string
		if online && (debug || console) {
			receiver = r.stringProp(i, wirelessDongle)
			claims[strings.ToUpper(receiver)]++
		}
		id := r.stringProp(i, serialNumber)
		if id == "" {
			continue
		}
		key := strings.ToUpper(id)
		serials[key]++
		claims[key]++
		d := PowerDevice{Serial: id, Index: int(i), Connected: online}
		switch class {
		case 2:
			d.Kind = vr.Controller
		case 3:
			d.Kind = vr.Tracker
		default:
			continue
		}
		if receiver != "" && !strings.EqualFold(receiver, id) && i != 0 {
			d.Receiver = receiver
			d.ViaConsole = console && !strings.Contains(strings.ToLower(r.stringProp(i, driverVersion)), "openhouse")
			d.CanPowerOff = (debug || d.ViaConsole) && supported(r, i, d)
		}
		out[id] = d
	}
	// A Doorman slot has its own receiver string, including the slot number.
	for id, d := range out {
		if serials[strings.ToUpper(id)] != 1 {
			delete(out, id)
		} else if d.CanPowerOff && claims[strings.ToUpper(d.Receiver)] != 1 {
			d.CanPowerOff = false
			out[id] = d
		}
	}
	return out, claims
}

// Check the exact slot again after the scan. The controller and tracker
// classes are 2 and 3 in OpenVR, distinct from the driver's vr.Kind values.
func stillTarget(r powerReader, d PowerDevice) bool {
	if !d.CanPowerOff || !d.Connected || d.Index <= 0 || d.Index >= 64 || d.Serial == "" || d.Receiver == "" {
		return false
	}
	i := uintptr(d.Index)
	for other := range uintptr(64) {
		if other == i {
			continue
		}
		class, connected := r.slot(other)
		if class == 0 {
			continue
		}
		id := r.stringProp(other, serialNumber)
		if strings.EqualFold(id, d.Serial) || strings.EqualFold(id, d.Receiver) ||
			connected && strings.EqualFold(r.stringProp(other, wirelessDongle), d.Receiver) {
			return false
		}
	}
	class, online := r.slot(i)
	return online && (class == 2 && d.Kind == vr.Controller || class == 3 && d.Kind == vr.Tracker) &&
		r.stringProp(i, wirelessDongle) == d.Receiver && supported(r, i, d) && r.stringProp(i, serialNumber) == d.Serial
}

// IVRDebug_001 counts the trailing null in the response length.
func acceptedOff(n uint32, reply []byte) bool {
	return n == 3 && len(reply) >= 3 && string(reply[:3]) == "ok\x00"
}

func prepareConsoleOff(r powerReader, path string, d PowerDevice) func(context.Context) bool {
	if path == "" || !d.ViaConsole || !stillTarget(r, d) {
		return nil
	}
	receiver := d.Receiver
	return func(ctx context.Context) bool { return runConsole(ctx, path, receiver) }
}
