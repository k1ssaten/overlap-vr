package steamvr

import (
	"context"
	"strings"
	"unsafe"
)

func (s *session) slot(i uintptr) (uint32, bool) {
	class := uint32(s.system.call(deviceClass, i))
	return class, class != 0 && yes(s.system.call(connected, i))
}

func (s *session) boolProp(i, prop uintptr) bool {
	var code int32
	return yes(s.system.call(boolProperty, i, prop, uintptr(unsafe.Pointer(&code)))) && code == 0
}

func (s *session) PowerDevices() map[string]PowerDevice {
	devices, claims := scanPower(s, s.debug != nil, s.console != "")
	s.claims = claims
	return devices
}

func (s *session) ReceiverInUse(id string) bool {
	return s.claims[strings.ToUpper(id)] != 0
}

func (s *session) RequestOff(d PowerDevice) bool {
	if d.ViaConsole || s.debug == nil || !stillTarget(s, d) {
		return false
	}
	var reply [128]byte
	n := uint32(s.debug.call(3, uintptr(d.Index), uintptr(text("poweroff")), uintptr(unsafe.Pointer(&reply)), uintptr(len(reply))))
	return acceptedOff(n, reply[:])
}

func (s *session) PrepareConsoleOff(d PowerDevice) func(context.Context) bool {
	return prepareConsoleOff(s, s.console, d)
}
