package steamvr

import (
	"bytes"
	"image"
	"log/slog"
	"runtime"
	"strings"
	"syscall"
	"testing"
	"time"
	"unsafe"
)

func TestScreen(t *testing.T) {
	s, err := newScreen(-1)
	if err != nil {
		t.Fatal(err)
	}
	defer s.close()
	first, err := s.put(image.NewRGBA(image.Rect(0, 0, 1536, 960)))
	if err != nil {
		t.Fatal(err)
	}
	if again, err := s.put(image.NewRGBA(image.Rect(0, 0, 1536, 960))); err != nil || again != first {
		t.Errorf("the same size made another texture: %v", err)
	}
	if _, err := s.put(image.NewRGBA(image.Rect(0, 0, 300, 200))); err != nil {
		t.Error(err)
	}
	s.close()
	if *s != (screen{}) {
		t.Fatal("graphics handles retained after close")
	}
	s.close()
	if _, err := newScreen(99); err == nil {
		t.Error("there is no card 99")
	}
}

func TestEvent(t *testing.T) {
	if n := unsafe.Sizeof(event{}); n != 64 {
		t.Errorf("VREvent_t has 64 bytes, not %d", n)
	}
	if n := unsafe.Offsetof(event{}.x); n != 16 {
		t.Errorf("its data begin at 16, not %d", n)
	}
}

// Use a second device as the consumer. A texture pointer from the first
// device cannot pass this test, even if the caller labels it a DXGI handle.
//
// The consumer reads the first picture of each new texture as soon as it has the handle, as SteamVR does. Only the product
// waits for that one. For a later picture the old one may still be there, so the test waits itself.
func TestDashboardSharedTexture(t *testing.T) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	reader, err := newScreen(-1)
	if err != nil {
		t.Fatal(err)
	}
	defer reader.close()

	var told strings.Builder
	s := &session{system: make(table, 46), overlay: make(table, 80), panel: 1, canvas: canvas{log: slog.New(slog.NewTextHandler(&told, nil)), open: openScreen}}
	s.system[getAdapter] = syscall.NewCallback(func(ptr uintptr) uintptr {
		*(*int32)(at(ptr)) = -1
		return 0
	})
	var handle uintptr
	var binds, clears int
	s.overlay[setTexture] = syscall.NewCallback(func(panel, p uintptr) uintptr {
		v := (*struct {
			handle      uintptr
			kind, color int32
		})(at(p))
		if panel == 1 && v.kind == 5 && v.color == 1 {
			handle = v.handle
		}
		binds++
		return 0
	})
	s.overlay[clearTexture] = syscall.NewCallback(func(panel uintptr) uintptr {
		if panel == 1 && handle != 0 && s.surface != nil && s.surface.(*screen).texture != 0 {
			clears++
		}
		handle = 0
		return 0
	})
	defer s.Hide()
	// A subimage exercises both the Go and D3D row strides. The other one has the size of the card.
	sizes := []*image.RGBA{
		image.NewRGBA(image.Rect(0, 0, 97, 44)).SubImage(image.Rect(2, 3, 91, 42)).(*image.RGBA),
		image.NewRGBA(image.Rect(0, 0, 1536, 960)),
	}
	const rounds, frames = 20, 2
	late, registered := 0, 0
	for round := 1; round <= rounds; round++ {
		for _, img := range sizes {
			registered++ // another size needs another texture
			for frame := range frames {
				for i := range img.Pix {
					img.Pix[i] = byte(13*round + frame + i)
				}
				told.Reset()
				if err := s.Show(img); err != nil {
					t.Fatal(err)
				}
				if binds != registered || handle == 0 {
					t.Fatalf("round %d frame %d: %d registrations, handle %#x", round, frame, binds, handle)
				}
				gaveUp := strings.Contains(told.String(), "comes late")
				if gaveUp {
					late++
					t.Logf("round %d frame %d: %s", round, frame, told.String())
				}
				if frame > 0 || gaveUp {
					if err := s.surface.(*screen).ready(10 * time.Second); err != nil {
						t.Fatal(err)
					}
				}
				checkSharedImage(t, reader, handle, img)
			}
		}
		if err := s.Hide(); err != nil {
			t.Fatal(err)
		}
		if err := s.Hide(); err != nil || clears != round || s.surface != nil {
			t.Fatalf("round %d: %d clears, %v", round, clears, err)
		}
	}
	// A busy machine without a graphics card can need longer now and then. If it is the rule, the wait does nothing.
	if late > registered/4 {
		t.Errorf("%d of %d first pictures came late", late, registered)
	}
}

func checkSharedImage(t *testing.T, reader *screen, handle uintptr, img *image.RGBA) {
	t.Helper()
	const openSharedResource = 28
	iid := syscall.GUID{Data1: 0x6f15aaf2, Data2: 0xd208, Data3: 0x4e89, Data4: [8]byte{0x9a, 0xb4, 0x48, 0x95, 0x35, 0xd3, 0x4f, 0x9c}}
	var source, dest uintptr
	if r := method(reader.device, openSharedResource, handle, uintptr(unsafe.Pointer(&iid)), uintptr(unsafe.Pointer(&source))); failed(r) {
		t.Fatalf("OpenSharedResource: %#x", uint32(r))
	}
	defer method(source, release)
	d := textureDesc{width: uint32(img.Rect.Dx()), height: uint32(img.Rect.Dy()), mips: 1, count: 1, format: 28, samples: 1, usage: 3, cpu: 0x20000}
	if r := method(reader.device, createTexture2D, uintptr(unsafe.Pointer(&d)), 0, uintptr(unsafe.Pointer(&dest))); failed(r) {
		t.Fatalf("CreateTexture2D: %#x", uint32(r))
	}
	defer method(dest, release)
	method(reader.context, copyResource, dest, source)
	var data mapping
	if r := method(reader.context, mapResource, dest, 0, 1, 0, uintptr(unsafe.Pointer(&data))); failed(r) {
		t.Fatalf("Map: %#x", uint32(r))
	}
	defer method(reader.context, unmapResource, dest, 0)
	for y := range img.Rect.Dy() {
		row := unsafe.Slice((*byte)(unsafe.Add(data.data, y*int(data.pitch))), img.Rect.Dx()*4)
		if !bytes.Equal(row, img.Pix[y*img.Stride:y*img.Stride+len(row)]) {
			t.Fatalf("shared image differs on row %d", y)
		}
	}
}
