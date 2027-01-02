package steamvr

import (
	"image"
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"
	"unsafe"
)

const showDashboard = 70

// TestLive puts a panel into a SteamVR that runs with a headset. OVERLAP_STEAMVR is its folder.
func TestLive(t *testing.T) {
	folder := os.Getenv("OVERLAP_STEAMVR")
	if folder == "" {
		t.Skip("OVERLAP_STEAMVR is not set")
	}
	app, _ := os.Executable()
	icon, manifest, key := filepath.Join("..", "..", "resources", "icon.png"), filepath.Join(t.TempDir(), "app.vrmanifest"), "io.github.haor.overlap.test"
	icon, _ = filepath.Abs(icon)
	if err := WriteManifest(manifest, key, app, icon); err != nil {
		t.Fatal(err)
	}
	s, err := Open(Options{Runtime: folder, Key: key, Name: "Test", Icon: icon, Manifest: manifest, Width: 960, Height: 600, Meters: 2.4})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	for _, on := range []bool{true, false} {
		if err := s.SetStarts(on); err != nil || s.Starts() != on {
			t.Errorf("starts with SteamVR: %v, wanted %v, %v", s.Starts(), on, err)
		}
	}
	live := s.(*session)
	if live.surface != nil {
		t.Fatal("hidden dashboard allocated a device")
	}
	live.overlay.call(showDashboard, uintptr(text(key+".panel")))
	seen := false
	for i := range 40 {
		img := image.NewRGBA(image.Rect(0, 0, 1536, 960))
		for j := range img.Pix {
			img.Pix[j] = byte(i * 6)
		}
		if err := s.Show(img); err != nil {
			t.Fatal(err)
		}
		pointer, quit := s.Events()
		if quit {
			t.Fatal("SteamVR ends")
		}
		if len(pointer) > 0 {
			t.Log(pointer)
		}
		seen = seen || s.Visible()
		time.Sleep(100 * time.Millisecond)
	}
	if !seen {
		t.Fatal("dashboard did not become visible")
	}
	if err := s.Hide(); err != nil || live.surface != nil {
		t.Fatalf("release: %v", err)
	}
	if err := s.Show(image.NewRGBA(image.Rect(0, 0, 1536, 960))); err != nil {
		t.Fatal(err)
	}
}

// TestClient needs no headset and no compositor: vrserver.exe --keepalive with the null driver is enough.
func TestClient(t *testing.T) {
	folder := os.Getenv("OVERLAP_STEAMVR")
	if folder == "" {
		t.Skip("OVERLAP_STEAMVR is not set")
	}
	app, _ := os.Executable()
	manifest, key := filepath.Join(t.TempDir(), "app.vrmanifest"), "io.github.haor.overlap.test"
	if err := WriteManifest(manifest, key, app, app); err != nil {
		t.Fatal(err)
	}
	dll := syscall.MustLoadDLL(filepath.Join(folder, "bin", "win64", "openvr_api.dll"))
	var code int32
	dll.MustFindProc("VR_InitInternal").Call(uintptr(unsafe.Pointer(&code)), 3) // background
	t.Log("init", code)
	if code != 0 {
		t.FailNow()
	}
	s := &session{o: Options{Key: key, Manifest: manifest, Height: 600}, end: dll.MustFindProc("VR_ShutdownInternal")}
	defer s.Close()
	get := func(name string, size int) table {
		p, _, _ := dll.MustFindProc("VR_GetGenericInterface").Call(uintptr(text(name)), uintptr(unsafe.Pointer(&code)))
		t.Logf("%s %#x %d", name, p, code)
		if p == 0 {
			return nil
		}
		return unsafe.Slice((*uintptr)(at(p)), size)
	}
	s.system, s.apps = get(systemTable, 46), get(appsTable, 30) // SteamVR gives the table of the panels only with a compositor
	t.Log("add manifest", uint32(s.apps.call(addManifest, uintptr(text(manifest)), 0)))
	t.Log("identify", uint32(s.apps.call(identify, uintptr(os.Getpid()), uintptr(text(key)))))
	for _, on := range []bool{true, false, true} {
		if err := s.SetStarts(on); err != nil || s.Starts() != on {
			t.Errorf("starts with SteamVR: %v, wanted %v, %v", s.Starts(), on, err)
		}
	}
	adapter := int32(-7)
	s.system.call(getAdapter, uintptr(unsafe.Pointer(&adapter)))
	t.Log("graphics card", adapter)
	events := map[uint32]int{}
	var e event
	for yes(s.system.call(pollNextEvent, uintptr(unsafe.Pointer(&e)), unsafe.Sizeof(e))) {
		events[e.kind]++
	}
	t.Log("events", events)
}
