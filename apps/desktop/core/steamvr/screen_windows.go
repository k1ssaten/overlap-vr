package steamvr

import (
	"errors"
	"fmt"
	"image"
	"syscall"
	"time"
	"unsafe"
)

// screen is a texture of Direct3D 11 on the graphics card that draws for the headset. SteamVR takes pictures from memory
// too, but then the panel is empty for a moment at every change.
type screen struct {
	device, context, texture, upload uintptr
	shared                           uintptr
	size                             image.Point
}

// The places of the methods in the tables of the interfaces, as in d3d11.h and dxgi.h.
const (
	queryInterface  = 0
	release         = 2
	getSharedHandle = 8
	enumAdapters    = 7
	createTexture2D = 5
	createQuery     = 24
	mapResource     = 14
	unmapResource   = 15
	endQuery        = 28
	getData         = 29
	copyResource    = 47
	clearState      = 110
	flush           = 111

	hardware = 1
	warp     = 5
)

// These entry points live for the process. Opening the dashboard again
// must not add another LoadLibrary reference each time.
var (
	createFactory = syscall.NewLazyDLL("dxgi.dll").NewProc("CreateDXGIFactory1")
	createDevice  = syscall.NewLazyDLL("d3d11.dll").NewProc("D3D11CreateDevice")
)

var resource = syscall.GUID{Data1: 0x035f3ab4, Data2: 0x482e, Data3: 0x4e50, Data4: [8]byte{0xb4, 0x1f, 0x8a, 0x7f, 0x8b, 0xd8, 0x96, 0x0b}}
var factory1 = syscall.GUID{Data1: 0x770aae78, Data2: 0xf26f, Data3: 0x4dba, Data4: [8]byte{0xa8, 0x29, 0x25, 0x3c, 0x83, 0xd1, 0xb3, 0x87}}

//go:uintptrescapes
func method(object uintptr, i int, args ...uintptr) uintptr {
	functions := *(*uintptr)(at(object))
	f := *(*uintptr)(unsafe.Add(at(functions), uintptr(i)*unsafe.Sizeof(functions)))
	r, _, _ := syscall.SyscallN(f, append([]uintptr{object}, args...)...)
	return r
}

func openScreen(adapter int32) (surface, error) {
	s, err := newScreen(adapter)
	if err != nil {
		return nil, err
	}
	return s, nil
}

func failed(r uintptr) bool { return int32(r) < 0 }

// newScreen uses the graphics card with this number, or the first one for -1.
func newScreen(adapter int32) (*screen, error) {
	var card uintptr
	if adapter >= 0 {
		var factory uintptr
		if r, _, _ := createFactory.Call(uintptr(unsafe.Pointer(&factory1)), uintptr(unsafe.Pointer(&factory))); failed(r) {
			return nil, fmt.Errorf("CreateDXGIFactory1: %#x", uint32(r))
		}
		defer method(factory, release)
		if r := method(factory, enumAdapters, uintptr(adapter), uintptr(unsafe.Pointer(&card))); failed(r) {
			return nil, fmt.Errorf("graphics card %d: %#x", adapter, uint32(r))
		}
		defer method(card, release)
	}
	s := &screen{}
	kinds := []uintptr{0} // the card tells the kind
	if card == 0 {
		kinds = []uintptr{hardware, warp}
	}
	var r uintptr
	for _, k := range kinds {
		r, _, _ = createDevice.Call(card, k, 0, 0, 0, 0, 7, uintptr(unsafe.Pointer(&s.device)), 0, uintptr(unsafe.Pointer(&s.context)))
		if !failed(r) {
			return s, nil
		}
	}
	return nil, fmt.Errorf("D3D11CreateDevice: %#x", uint32(r))
}

type textureDesc struct {
	width, height, mips, count, format, samples, quality, usage, bind, cpu, misc uint32
}

func (s *screen) allocate(size image.Point) error {
	d := textureDesc{
		width: uint32(size.X), height: uint32(size.Y), mips: 1, count: 1, format: 28, // R8G8B8A8_UNORM
		samples: 1, bind: 0x28, misc: 2, // shader resource, render target, shared
	}
	if r := method(s.device, createTexture2D, uintptr(unsafe.Pointer(&d)), 0, uintptr(unsafe.Pointer(&s.texture))); failed(r) {
		return fmt.Errorf("CreateTexture2D (shared): %#x", uint32(r))
	}
	var dxgi uintptr
	if r := method(s.texture, queryInterface, uintptr(unsafe.Pointer(&resource)), uintptr(unsafe.Pointer(&dxgi))); failed(r) {
		return fmt.Errorf("IDXGIResource: %#x", uint32(r))
	}
	defer method(dxgi, release)
	// This legacy DXGI handle belongs to the texture. It must never go to CloseHandle.
	if r := method(dxgi, getSharedHandle, uintptr(unsafe.Pointer(&s.shared))); failed(r) || s.shared == 0 {
		return fmt.Errorf("GetSharedHandle: %#x", uint32(r))
	}
	d.usage, d.bind, d.cpu, d.misc = 3, 0, 0x10000, 0 // staging, CPU write
	if r := method(s.device, createTexture2D, uintptr(unsafe.Pointer(&d)), 0, uintptr(unsafe.Pointer(&s.upload))); failed(r) {
		return fmt.Errorf("CreateTexture2D (upload): %#x", uint32(r))
	}
	s.size = size
	return nil
}

type mapping struct {
	data         unsafe.Pointer
	pitch, depth uint32
}

// SteamVR reads the shared texture directly. Publish a complete frame with
// CopyResource, as required by OpenVR for TextureType_DXGISharedHandle.
func (s *screen) put(img *image.RGBA) (uintptr, error) {
	size := img.Rect.Size()
	if img.Rect.Empty() {
		return 0, errors.New("the picture is empty")
	}
	if size != s.size {
		s.freeImages()
		if err := s.allocate(size); err != nil {
			s.freeImages()
			return 0, err
		}
	}
	var dest mapping
	if r := method(s.context, mapResource, s.upload, 0, 2, 0, uintptr(unsafe.Pointer(&dest))); failed(r) {
		return 0, fmt.Errorf("Map (upload): %#x", uint32(r))
	}
	width := size.X * 4
	if width == img.Stride && width == int(dest.pitch) {
		copy(unsafe.Slice((*byte)(dest.data), width*size.Y), img.Pix)
	} else {
		for y := range size.Y {
			row := unsafe.Add(dest.data, y*int(dest.pitch))
			copy(unsafe.Slice((*byte)(row), width), img.Pix[y*img.Stride:])
		}
	}
	method(s.context, unmapResource, s.upload, 0)
	method(s.context, copyResource, s.texture, s.upload)
	method(s.context, flush)
	return s.shared, nil
}

// ready asks the graphics card itself. Flush only hands the copy over, and tells nothing about its end.
func (s *screen) ready(atMost time.Duration) error {
	var query uintptr
	kind := [2]uint32{} // D3D11_QUERY_EVENT: all that came before End is done
	if r := method(s.device, createQuery, uintptr(unsafe.Pointer(&kind)), uintptr(unsafe.Pointer(&query))); failed(r) {
		return fmt.Errorf("CreateQuery: %#x", uint32(r))
	}
	defer method(query, release)
	method(s.context, endQuery, query)
	for start := time.Now(); ; time.Sleep(time.Millisecond) {
		// 1 is S_FALSE: not yet.
		if r := method(s.context, getData, query, 0, 0, 0); uint32(r) != 1 {
			if failed(r) {
				return fmt.Errorf("GetData: %#x", uint32(r))
			}
			return nil
		}
		if gone := time.Since(start); gone >= atMost {
			return fmt.Errorf("not copied after %d ms", gone.Milliseconds())
		}
	}
}

func (s *screen) freeImages() (texture, upload uint32) {
	if s.texture != 0 {
		texture = uint32(method(s.texture, release))
	}
	if s.upload != 0 {
		upload = uint32(method(s.upload, release))
	}
	s.texture, s.upload, s.shared, s.size = 0, 0, 0, image.Point{}
	return
}

// Release counts are diagnostic only. Never use them to release another owner's reference.
func (s *screen) close() (texture, upload, context, device uint32) {
	texture, upload = s.freeImages()
	if s.context != 0 {
		// D3D11 defers destruction until the context drains the last copy.
		method(s.context, clearState)
		method(s.context, flush)
		context = uint32(method(s.context, release))
	}
	if s.device != 0 {
		device = uint32(method(s.device, release))
	}
	*s = screen{}
	return
}
