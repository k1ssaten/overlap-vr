package steamvr

import (
	"bytes"
	"fmt"
	"image"
	"math"
	"os"
	"path/filepath"
	"runtime"
	"syscall"
	"unsafe"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// The interfaces have been in SteamVR since 2.2, and later versions keep them. The numbers are the places of the
// functions in the tables of openvr_capi.h of OpenVR 2.5.1.
const (
	systemTable   = "FnTable:IVRSystem_022"
	settingsTable = "FnTable:IVRSettings_003"
	getString     = 8 // IVRSettings::GetString
	debugTable    = "FnTable:IVRDebug_001"
	appsTable     = "FnTable:IVRApplications_007"
	overlayTable  = "FnTable:IVROverlay_027"

	getAdapter    = 7 // GetDXGIOutputInfo
	deviceClass   = 19
	connected     = 20
	boolProperty  = 21
	floatProperty = 22
	textProperty  = 27
	pollNextEvent = 29

	isCharging      = 1011
	batteryLevel    = 1012
	providesBattery = 1026

	addManifest  = 0
	identify     = 11
	setAutoStart = 17
	getAutoStart = 18

	overlayErrorName = 7
	setWidth         = 21
	pollOverlay      = 46
	setInputMethod   = 48
	setMouseScale    = 50
	setTexture       = 58
	clearTexture     = 59
	setRaw           = 60
	setFromFile      = 61
	createDashboard  = 65
	dashboardVisible = 66
	isActive         = 67

	dxgiSharedHandle = 5 // TextureType_DXGISharedHandle
	overlayApp       = 2 // VRApplication_Overlay
	mouse            = 1 // VROverlayInputMethod_Mouse

	mouseMove  = 300
	mouseDown  = 301
	mouseUp    = 302
	focusLeave = 304
	loaded     = 508
	notLoaded  = 517
	quitEvent  = 700
)

// event is VREvent_t. The longest data are 48 bytes.
type event struct {
	kind   uint32
	device uint32
	age    float32
	_      uint32
	x, y   float32
	_      [40]byte
}

// table of functions of an interface.
type table []uintptr

//go:uintptrescapes
func (t table) call(i int, args ...uintptr) uintptr {
	r, _, _ := syscall.SyscallN(t[i], args...)
	return r
}

func yes(r uintptr) bool { return r&0xff != 0 }

// at is an address that is not memory of Go. The way through a pointer to it says so to vet.
func at(p uintptr) unsafe.Pointer { return *(*unsafe.Pointer)(unsafe.Pointer(&p)) }

// text must be turned into a number only in the call itself, so that the memory stays.
func text(s string) unsafe.Pointer {
	b, err := syscall.BytePtrFromString(s)
	if err != nil {
		b = new(byte)
	}
	return unsafe.Pointer(b)
}

type session struct {
	o                            Options
	console                      string
	claims                       map[string]int
	end                          *syscall.Proc
	library                      *syscall.DLL
	system, apps, overlay, debug table
	settings                     table
	panel, icon                  uint64
	picture                      Picture
	canvas
}

func open(o Options) (direct, error) {
	if o.Runtime == "" {
		return nil, ErrNone // without a folder, Windows would search everywhere
	}
	dll, err := syscall.LoadDLL(filepath.Join(o.Runtime, "bin", "win64", "openvr_api.dll"))
	if err != nil {
		return nil, err
	}
	procs := map[string]*syscall.Proc{}
	for _, n := range []string{"VR_InitInternal", "VR_ShutdownInternal", "VR_GetGenericInterface"} {
		if procs[n], err = dll.FindProc(n); err != nil {
			dll.Release()
			return nil, err
		}
	}
	var code int32
	if procs["VR_InitInternal"].Call(uintptr(unsafe.Pointer(&code)), overlayApp); code != 0 {
		dll.Release()
		return nil, fmt.Errorf("SteamVR does not answer: %d", code)
	}
	s := &session{o: o, library: dll, end: procs["VR_ShutdownInternal"], canvas: canvas{log: o.Log, open: openScreen}}
	if stockDriver(o.Runtime) {
		s.console = consolePath(o.Runtime)
	}
	get := func(name string, size int) (t table, err error) {
		p, _, _ := procs["VR_GetGenericInterface"].Call(uintptr(text(name)), uintptr(unsafe.Pointer(&code)))
		if p == 0 || code != 0 {
			return nil, fmt.Errorf("%s: %d", name, code)
		}
		return unsafe.Slice((*uintptr)(at(p)), size), nil
	}
	if s.system, err = get(systemTable, 46); err == nil {
		if s.apps, err = get(appsTable, 30); err == nil {
			if s.overlay, err = get(overlayTable, 80); err == nil {
				err = s.begin()
			}
		}
	}
	if err != nil {
		s.Close()
		return nil, err
	}
	// A runtime without IVRDebug can still show the dashboard.
	if debug, err := get(debugTable, 4); err == nil && debug[3] != 0 {
		s.debug = debug
	}
	if settings, err := get(settingsTable, 11); err == nil && settings[getString] != 0 {
		s.settings = settings
	}
	return s, nil
}

func (s *session) begin() error {
	// Resolve the entry points before the first click, without opening a device.
	if err := createFactory.Find(); err != nil {
		return err
	}
	if err := createDevice.Find(); err != nil {
		return err
	}
	key := text(s.o.Key)
	if r := s.apps.call(addManifest, uintptr(text(s.o.Manifest)), 0); uint32(r) != 0 {
		return fmt.Errorf("SteamVR does not take the app into its list: %d", uint32(r))
	}
	// The driver or the user may have started this copy. SteamVR should know that it is the one from the list.
	s.apps.call(identify, uintptr(os.Getpid()), uintptr(key))

	if err := s.did(s.overlay.call(createDashboard, uintptr(text(s.o.Key+".panel")), uintptr(text(s.o.Name)), uintptr(unsafe.Pointer(&s.panel)), uintptr(unsafe.Pointer(&s.icon)))); err != nil {
		return fmt.Errorf("the panel: %w", err)
	}
	scale := [2]float32{s.o.Width, s.o.Height}
	for _, r := range []uintptr{
		// Go gives the first four values in the registers for whole numbers and in those for floats.
		s.overlay.call(setWidth, uintptr(s.panel), uintptr(math.Float32bits(s.o.Meters))),
		s.overlay.call(setInputMethod, uintptr(s.panel), mouse),
		s.overlay.call(setMouseScale, uintptr(s.panel), uintptr(unsafe.Pointer(&scale))),
		s.overlay.call(setFromFile, uintptr(s.icon), uintptr(text(s.o.Icon))),
	} {
		if err := s.did(r); err != nil {
			return fmt.Errorf("the panel: %w", err)
		}
	}
	return nil
}

func (s *session) did(r uintptr) error {
	if uint32(r) == 0 {
		return nil
	}
	name := "?"
	if p := s.overlay.call(overlayErrorName, uintptr(uint32(r))); p != 0 {
		b := unsafe.Slice((*byte)(at(p)), 128)
		for i, c := range b {
			if c == 0 {
				name = string(b[:i])
				break
			}
		}
	}
	return fmt.Errorf("%s (%d)", name, uint32(r))
}

func (s *session) Events() (out []Pointer, quit bool) {
	var e event
	for yes(s.system.call(pollNextEvent, uintptr(unsafe.Pointer(&e)), unsafe.Sizeof(e))) {
		quit = quit || e.kind == quitEvent
	}
	for yes(s.overlay.call(pollOverlay, uintptr(s.panel), uintptr(unsafe.Pointer(&e)), unsafe.Sizeof(e))) {
		if s.picture == Loading && (e.kind == loaded || e.kind == notLoaded) {
			if s.picture = Loaded; e.kind == notLoaded {
				s.picture = NotLoaded
			}
			continue
		}
		kind := map[uint32]string{mouseMove: "move", mouseDown: "down", mouseUp: "up", focusLeave: "leave"}[e.kind]
		if kind == "" {
			quit = quit || e.kind == quitEvent
			continue
		}
		p := Pointer{Kind: kind}
		if kind != "leave" {
			p.X, p.Y = float64(e.x), float64(s.o.Height-e.y) // SteamVR counts from the lower left corner
		}
		// Only the last of many small movements is of use.
		if n := len(out); n > 0 && kind == "move" && out[n-1].Kind == "move" {
			out[n-1] = p
			continue
		}
		out = append(out, p)
	}
	return out, quit
}

func (s *session) serial(i uintptr) string {
	return s.stringProp(i, serialNumber)
}

func (s *session) stringProp(i, prop uintptr) string {
	var code int32
	var buf [256]byte
	n := uint32(s.system.call(textProperty, i, prop, uintptr(unsafe.Pointer(&buf)), uintptr(len(buf)), uintptr(unsafe.Pointer(&code))))
	if code != 0 || n < 2 || n > uint32(len(buf)) || buf[n-1] != 0 {
		return ""
	}
	return string(buf[:n-1])
}

func (s *session) TrackerRole(d vr.Device) string { return trackerRole(s, d) }

func (s *session) trackerSetting(key string) string {
	if s.settings == nil {
		return ""
	}
	var code int32
	var buf [128]byte
	s.settings.call(getString, uintptr(text("trackers")), uintptr(text(key)), uintptr(unsafe.Pointer(&buf)), uintptr(len(buf)), uintptr(unsafe.Pointer(&code)))
	if code != 0 {
		return ""
	}
	value, _, _ := bytes.Cut(buf[:], []byte{0})
	return string(value)
}

func (s *session) Batteries() map[string]Battery {
	out := map[string]Battery{}
	for i := range uintptr(64) { // k_unMaxTrackedDeviceCount
		if !yes(s.system.call(connected, i)) {
			continue
		}
		if class := uint32(s.system.call(deviceClass, i)); class != 2 && class != 3 { // controller or generic tracker
			continue
		}
		var code int32
		if !yes(s.system.call(boolProperty, i, providesBattery, uintptr(unsafe.Pointer(&code)))) || code != 0 {
			continue
		}
		id := s.serial(i)
		if id == "" {
			continue
		}
		// Only Windows amd64 returns XMM0 in the second result of SyscallN.
		var level float32
		levelError := int32(-1)
		if runtime.GOARCH == "amd64" {
			_, bits, _ := syscall.SyscallN(s.system[floatProperty], i, batteryLevel, uintptr(unsafe.Pointer(&levelError)))
			level = math.Float32frombits(uint32(bits))
		}
		charging := yes(s.system.call(boolProperty, i, isCharging, uintptr(unsafe.Pointer(&code))))
		if b := battery(level, levelError, charging, code); b != (Battery{}) && s.serial(i) == id {
			out[id] = b
		}
	}
	return out
}

func (s *session) Visible() bool {
	return yes(s.overlay.call(dashboardVisible)) && yes(s.overlay.call(isActive, uintptr(s.panel)))
}

func (s *session) adapter() int32 {
	adapter := int32(-1)
	s.system.call(getAdapter, uintptr(unsafe.Pointer(&adapter)))
	return adapter
}

func (s *session) bind(texture uintptr) error {
	s.picture = OnCard
	if texture == 0 {
		return s.did(s.overlay.call(clearTexture, uintptr(s.panel)))
	}
	t := struct {
		handle      uintptr
		kind, color int32
	}{texture, dxgiSharedHandle, 1} // gamma
	return s.did(s.overlay.call(setTexture, uintptr(s.panel), uintptr(unsafe.Pointer(&t))))
}

// raw goes through a block of memory that SteamVR gives back with an event for the picture. It gives back nothing for a picture
// that another one follows too early, and after 200 such blocks it takes no more.
func (s *session) raw(img *image.RGBA) error {
	size := img.Rect.Size()
	if err := s.did(s.overlay.call(setRaw, uintptr(s.panel), uintptr(unsafe.Pointer(&img.Pix[0])), uintptr(size.X), uintptr(size.Y), 4)); err != nil {
		s.picture = NotLoaded
		return err
	}
	s.picture = Loading
	return nil
}

func (s *session) Picture() Picture { return s.picture }

func (s *session) receivers() map[string]int { return s.claims }

func (s *session) Hide() error                { return s.canvas.hide(s) }
func (s *session) Show(img *image.RGBA) error { return s.canvas.show(s, img) }

func (s *session) Starts() bool { return yes(s.apps.call(getAutoStart, uintptr(text(s.o.Key)))) }

func (s *session) SetStarts(on bool) error {
	v := uintptr(0)
	if on {
		v = 1
	}
	if r := uint32(s.apps.call(setAutoStart, uintptr(text(s.o.Key)), v)); r != 0 {
		return fmt.Errorf("the start with SteamVR: %d", r)
	}
	return nil
}

func (s *session) Close() {
	s.end.Call()
	s.canvas.release()
	if s.library != nil {
		s.library.Release()
	}
}
