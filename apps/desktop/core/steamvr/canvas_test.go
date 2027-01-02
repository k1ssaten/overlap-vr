package steamvr

import (
	"errors"
	"image"
	"image/color"
	"log/slog"
	"strings"
	"testing"
	"time"
)

// fakeOwner writes down what the panel gets.
type fakeOwner struct {
	did     []string
	picture *image.RGBA
	fault   error
}

func (f *fakeOwner) adapter() int32 { return 1 }
func (f *fakeOwner) bind(texture uintptr) error {
	if texture == 0 {
		f.did = append(f.did, "clear")
	} else {
		f.did = append(f.did, "texture")
	}
	return nil
}
func (f *fakeOwner) raw(img *image.RGBA) error {
	f.did, f.picture = append(f.did, "memory"), img
	return f.fault
}

type fakeSurface struct{ fault *error }

func (f fakeSurface) put(*image.RGBA) (uintptr, error)               { return 7, *f.fault }
func (fakeSurface) ready(time.Duration) error                        { return nil }
func (fakeSurface) close() (texture, upload, context, device uint32) { return }

func TestACardWithoutRoomOnTheGraphicsCard(t *testing.T) {
	full := errors.New("D3D11CreateDevice: 0x8007000e")
	device, texture := full, error(nil)
	opened := 0
	c := canvas{open: func(int32) (surface, error) {
		if opened++; device != nil {
			return nil, device
		}
		return fakeSurface{&texture}, nil
	}}
	o := &fakeOwner{}
	img := image.NewRGBA(image.Rect(0, 0, 1536, 960))
	check := func(step, want string, devices int) {
		t.Helper()
		if got := strings.Join(o.did, " "); got != want || opened != devices {
			t.Fatalf("%s: %q and %d devices, wanted %q and %d", step, got, opened, want, devices)
		}
		o.did = nil
	}
	show := func() {
		t.Helper()
		if err := c.show(o, img); err != nil {
			t.Fatal(err)
		}
	}
	show()
	check("no device", "memory", 1)
	if o.picture.Rect != image.Rect(0, 0, 1152, 720) || o.picture.Stride != 1152*4 {
		t.Fatal(o.picture.Rect)
	}
	device = nil
	show()
	check("the same opening stays with memory", "memory", 1)
	if err := c.hide(o); err != nil {
		t.Fatal(err)
	}
	check("closed: the old picture goes", "clear", 1)
	show()
	show()
	check("opened again: the usual way", "texture", 2)
	texture = errors.New("Map (upload): 0x887a0005")
	show()
	check("the device is lost: the texture goes first", "clear memory", 2)
	o.fault = errors.New("RequestFailed (23)")
	if err := c.show(o, img); err == nil || !strings.Contains(err.Error(), "RequestFailed (23)") {
		t.Fatal(err)
	}
	check("both ways fail", "memory", 2)
	if err := c.hide(o); err != nil {
		t.Fatal(err)
	}
	texture, o.fault, o.did = nil, nil, nil
	show()
	check("the next opening tries both again", "texture", 3)
}

// slowSurface writes down when somebody waits for its picture.
type slowSurface struct {
	owner *fakeOwner
	late  *error
	fakeSurface
}

func (s slowSurface) ready(atMost time.Duration) error {
	s.owner.did = append(s.owner.did, "waits")
	if atMost <= 0 || atMost > 200*time.Millisecond {
		s.owner.did = append(s.owner.did, atMost.String())
	}
	return *s.late
}

// SteamVR gets a new texture when its picture is there. Pictures after that do not wait.
func TestTheFirstPictureIsThere(t *testing.T) {
	var fault, late error
	var told strings.Builder
	o := &fakeOwner{}
	c := canvas{log: slog.New(slog.NewTextHandler(&told, nil)), open: func(int32) (surface, error) {
		return slowSurface{o, &late, fakeSurface{&fault}}, nil
	}}
	show := func(step, want string, size int) {
		t.Helper()
		o.did = nil
		if err := c.show(o, image.NewRGBA(image.Rect(0, 0, size, size))); err != nil {
			t.Fatal(err)
		}
		if got := strings.Join(o.did, " "); got != want {
			t.Errorf("%s: %q, wanted %q", step, got, want)
		}
	}
	show("the panel opens", "waits texture", 64)
	show("the next picture", "", 64)
	show("another size", "waits texture", 128)
	show("the next picture", "", 128)
	if strings.Contains(told.String(), "late") {
		t.Error(told.String())
	}
	if err := c.hide(o); err != nil {
		t.Fatal(err)
	}
	late = errors.New("not copied after 100 ms")
	show("a slow graphics card gets no longer", "waits texture", 128)
	if !strings.Contains(told.String(), "the first picture of the panel comes late") || !strings.Contains(told.String(), late.Error()) {
		t.Errorf("the log does not tell it: %s", told.String())
	}
	fault = errors.New("Map (upload): 0x887a0005")
	show("nobody waits for a picture from memory", "clear memory", 128)
}

func TestASmallerPicture(t *testing.T) {
	img := image.NewRGBA(image.Rect(0, 0, 16, 8))
	for y := range 8 {
		for x := range 16 {
			img.SetRGBA(x, y, color.RGBA{uint8(x * 12), uint8(y * 24), 77, 255})
		}
	}
	got := smaller(img)
	if got.Rect != image.Rect(0, 0, 12, 6) {
		t.Fatal(got.Rect)
	}
	for y := range 6 {
		for x := range 12 {
			// The middle of the new pixel in the old picture.
			r, g := (float64(x)+.5)*4/3-.5, (float64(y)+.5)*4/3-.5
			c := got.RGBAAt(x, y)
			if d := float64(c.R) - r*12; d > 1.6 || d < -1.6 || c.B != 77 || c.A != 255 {
				t.Errorf("%d,%d: %v, wanted red %.1f", x, y, c, r*12)
			}
			if d := float64(c.G) - g*24; d > 2.6 || d < -2.6 {
				t.Errorf("%d,%d: %v, wanted green %.1f", x, y, c, g*24)
			}
		}
	}
}
