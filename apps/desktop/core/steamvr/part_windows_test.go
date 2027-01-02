package steamvr

import (
	"image"
	"os"
	"path/filepath"
	"testing"
	"time"
	"unsafe"
)

// told asks SteamVR after each new texture what it has got.
type told struct {
	*session
	t *testing.T
}

func (s told) bind(texture uintptr) error {
	err := s.session.bind(texture)
	const getTextureSize = 64
	var w, h uint32
	code := uint32(s.overlay.call(getTextureSize, uintptr(s.panel), uintptr(unsafe.Pointer(&w)), uintptr(unsafe.Pointer(&h))))
	s.t.Logf("texture %#x: %v, SteamVR has %dx%d (%d)", texture, err, w, h, code)
	if texture != 0 && (err != nil || code != 0 || w != 1536 || h != 960) {
		s.t.Error("SteamVR did not get the picture of the app")
	}
	return err
}

// TestLivePart needs a SteamVR that runs as administrator, and two processes: one with the same rights and OVERLAP_PART=part, one
// without them and OVERLAP_PART=app. OVERLAP_PART=direct is the same work without a part, to compare the times.
// OVERLAP_STEAMVR is the folder of SteamVR.
func TestLivePart(t *testing.T) {
	folder, role := os.Getenv("OVERLAP_STEAMVR"), os.Getenv("OVERLAP_PART")
	if folder == "" || role == "" {
		t.Skip("OVERLAP_STEAMVR or OVERLAP_PART is not set")
	}
	app, _ := os.Executable()
	manifest := filepath.Join(os.TempDir(), "overlap-part-test.vrmanifest")
	o := Options{Runtime: folder, Version: "test", Key: "io.github.haor.overlap.test", Name: "Test", Icon: app, Manifest: manifest, Width: 960, Height: 600, Meters: 2.4}
	if err := WriteManifest(manifest, o.Key, app, app); err != nil {
		t.Fatal(err)
	}
	if role == "part" {
		conn, err := waitForApp()
		if err != nil {
			t.Fatal(err)
		}
		defer conn.Close()
		if had, _ := serve(conn, o.Version, func() (direct, error) {
			s, err := openDirect(o)
			if err != nil {
				return nil, err
			}
			return told{s.(*session), t}, nil
		}); !had {
			t.Fatal("no session")
		}
		return
	}
	s, err := Open(o)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	if ThroughPart(s) != (role == "app") {
		t.Fatal("the wrong way for", role)
	}
	way := func() {}
	if r, ok := s.(*remoteSession); ok {
		way = func() { r.ask(question{Do: "nothing"}) }
	}
	start := time.Now()
	for range 200 {
		way()
	}
	t.Log("the way to the part and back:", time.Since(start)/200)
	img := image.NewRGBA(image.Rect(0, 0, 1536, 960))
	var ways, asks, shows time.Duration
	const frames = 90
	for i := range frames {
		for j := range img.Pix {
			img.Pix[j] = byte(i * 2)
		}
		start := time.Now()
		way() // on a machine that draws on its processor, another process has to wait for its turn
		ways += time.Since(start)
		start = time.Now()
		if _, quit := s.Events(); quit {
			t.Fatal("SteamVR ends")
		}
		s.Visible()
		asked := time.Now()
		if err := s.Show(img); err != nil {
			t.Fatal(err)
		}
		asks, shows = asks+asked.Sub(start), shows+time.Since(asked)
	}
	t.Logf("each picture: %v there and back, %v for the events, %v to show", ways/frames, asks/frames, shows/frames)
	if err := s.Hide(); err != nil {
		t.Error(err)
	}
	for _, on := range []bool{true, false} {
		if err := s.SetStarts(on); err != nil || s.Starts() != on {
			t.Errorf("starts with SteamVR: %v, wanted %v, %v", s.Starts(), on, err)
		}
	}
	t.Log("devices", s.PowerDevices(), "batteries", s.Batteries())
}
