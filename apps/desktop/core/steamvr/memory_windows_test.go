package steamvr

import (
	"bytes"
	"errors"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"
	"unsafe"
)

// reads compares what SteamVR has with what it got.
type reads struct {
	*session
	t     *testing.T
	sent  []byte
	good  int
	every int
	n     int
	since time.Time // of the last picture
	told  bool
}

func (s *reads) raw(img *image.RGBA) error {
	s.sent, s.since, s.told = append(s.sent[:0], img.Pix...), time.Now(), false
	return s.session.raw(img)
}

func (s *reads) Events() ([]Pointer, bool) {
	p, quit := s.session.Events()
	if !quit && s.Picture() == Loaded && len(s.sent) > 0 {
		if s.n++; s.n%s.every == 1 {
			s.compare()
		}
		s.sent = s.sent[:0]
	}
	if !quit && s.Picture() == Loading && !s.told && !s.since.IsZero() && time.Since(s.since) > noWord-time.Second {
		var w, h uint32
		code := uint32(s.overlay.call(64, uintptr(s.panel), uintptr(unsafe.Pointer(&w)), uintptr(unsafe.Pointer(&h)))) // GetOverlayTextureSize
		s.t.Logf("no word about picture %d, the panel has %dx%d (%d)", s.n+1, w, h, code)
		s.told = true
	}
	return p, quit
}

func (s *reads) compare() {
	const getImage = 6
	got := make([]byte, len(s.sent))
	var w, h uint32
	code := uint32(s.overlay.call(getImage, uintptr(s.panel), uintptr(unsafe.Pointer(&got[0])), uintptr(len(got)), uintptr(unsafe.Pointer(&w)), uintptr(unsafe.Pointer(&h))))
	if code != 0 || w != 1152 || h != 720 || !bytes.Equal(got, s.sent) {
		s.t.Errorf("picture %d: SteamVR has another one, %dx%d (%d)", s.n, w, h, code)
		return
	}
	s.good++
}

// A machine without a graphics card is slow. A picture is late after the first of these, and has no answer after the second.
const (
	noWord = 10 * time.Second
	never  = 60 * time.Second
)

// trace writes one line for each picture, with the time of the logs of SteamVR.
func trace(format string, a ...any) {
	f, err := os.OpenFile(os.Getenv("OVERLAP_TRACE"), os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		return
	}
	defer f.Close()
	fmt.Fprintf(f, "%s "+format+"\n", append([]any{time.Now().UTC().Format("15:04:05.000")}, a...)...)
}

// answered polls until SteamVR has the picture, and counts what the questions cost.
func answered(s *session, most time.Duration) (took, slowest time.Duration, polls int, ok bool) {
	for start := time.Now(); time.Since(start) < most; polls++ {
		asked := time.Now()
		s.Events()
		slowest = max(slowest, time.Since(asked))
		if s.Picture() == Loaded {
			return time.Since(start), slowest, polls, true
		}
		time.Sleep(2 * time.Millisecond)
	}
	return most, slowest, polls, false
}

// control loads small pictures from files for two and a half minutes. That is the way that the samples of SteamVR use, and
// nothing in it is ours. It tells what this machine does to every program.
func control(t *testing.T, s *session) {
	folder := t.TempDir()
	img := image.NewRGBA(image.Rect(0, 0, 64, 64))
	var longest time.Duration
	n, slow := 0, 0
	for begin := time.Now(); time.Since(begin) < 150*time.Second; n++ {
		for i := range 64 * 64 {
			img.SetRGBA(i%64, i/64, color.RGBA{byte(n), byte(n >> 3), byte(i), 255})
		}
		name := filepath.Join(folder, fmt.Sprintf("%d.png", n))
		f, err := os.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		png.Encode(f, img)
		f.Close()
		start := time.Now()
		if err := s.did(s.overlay.call(setFromFile, uintptr(s.panel), uintptr(text(name)))); err != nil {
			t.Fatal(err)
		}
		call := time.Since(start)
		s.picture = Loading
		took, slowest, polls, ok := answered(s, 30*time.Second)
		trace("file %d call %d ms, answer %d ms %v, %d questions, slowest %d ms", n, call.Milliseconds(), took.Milliseconds(), ok, polls, slowest.Milliseconds())
		if longest = max(longest, call+took); call+took > 2*time.Second {
			slow++
		}
		time.Sleep(300 * time.Millisecond)
	}
	t.Logf("control: %d small files, %d took more than two seconds, the longest %v", n, slow, longest.Round(time.Millisecond))
}

// asleep waits for the standby, sends pictures into it as the card does, and looks what comes of them when SteamVR wakes.
func asleep(t *testing.T, s *session) {
	img := image.NewRGBA(image.Rect(0, 0, 1152, 720))
	send := func(n int) {
		for i := range img.Pix {
			img.Pix[i] = byte(n*31 + i%4*60)
		}
		if err := s.raw(img); err != nil {
			t.Fatal(err)
		}
	}
	n, sleeps := 0, false
	for begin := time.Now(); time.Since(begin) < 12*time.Minute && !sleeps; n++ {
		send(n)
		took, _, _, ok := answered(s, 15*time.Second)
		trace("before %d answer %d ms %v", n, took.Milliseconds(), ok)
		sleeps = !ok
		time.Sleep(3 * time.Second)
	}
	if !sleeps {
		t.Fatal("SteamVR never slept")
	}
	waiting := 1
	for ; waiting < 30; waiting++ {
		send(n)
		if took, _, _, ok := answered(s, 2*time.Second); ok {
			t.Fatalf("an answer in standby after %v", took)
		}
		n++
	}
	os.WriteFile(os.Getenv("OVERLAP_END"), nil, 0o600) // the script wakes SteamVR now
	var e event
	var first, last time.Duration
	words := 0
	start := time.Now()
	for time.Since(start) < 90*time.Second && (words == 0 || time.Since(start)-last < 15*time.Second) {
		for yes(s.overlay.call(pollOverlay, uintptr(s.panel), uintptr(unsafe.Pointer(&e)), unsafe.Sizeof(e))) {
			if e.kind == loaded || e.kind == notLoaded {
				if last = time.Since(start); words == 0 {
					first = last
				}
				words++
				trace("awake: word %d, event %d", words, e.kind)
			}
		}
		time.Sleep(5 * time.Millisecond)
	}
	if words == 0 {
		t.Fatal("no answer after the standby")
	}
	s.picture = Loaded
	r := &reads{session: s, t: t, sent: img.Pix, n: n}
	if r.compare(); r.good != 1 {
		t.Error("the panel does not have the last picture")
	}
	t.Logf("%d pictures without an answer in standby; awake, %d answers from %v to %v", waiting, words, first.Round(time.Millisecond), last.Round(time.Millisecond))
	for range 10 {
		n++
		send(n)
		if took, _, _, ok := answered(s, 15*time.Second); !ok {
			t.Fatalf("picture %d after the standby: no answer in %v", n, took)
		}
	}
	t.Log("ten more pictures after the standby")
}

// TestLiveMemory needs a real SteamVR in the folder OVERLAP_STEAMVR. OVERLAP_MEMORY is direct, or part and app in two processes.
// control and asleep are for the behaviour of SteamVR itself.
// The graphics card has no room here only because the test says so.
func TestLiveMemory(t *testing.T) {
	folder, role := os.Getenv("OVERLAP_STEAMVR"), os.Getenv("OVERLAP_MEMORY")
	if folder == "" || role == "" {
		t.Skip("OVERLAP_STEAMVR or OVERLAP_MEMORY is not set")
	}
	app, _ := os.Executable()
	manifest := filepath.Join(os.TempDir(), "overlap-memory-test.vrmanifest")
	o := Options{Runtime: folder, Version: "test", Key: "io.github.haor.overlap.memory", Name: "Test", Icon: app, Manifest: manifest, Width: 960, Height: 600, Meters: 2.4}
	if err := WriteManifest(manifest, o.Key, app, app); err != nil {
		t.Fatal(err)
	}
	if role == "part" {
		conn, err := waitForApp()
		if err != nil {
			t.Fatal(err)
		}
		defer conn.Close()
		var r *reads
		had, quit := serve(conn, o.Version, func() (direct, error) {
			s, err := openDirect(o)
			if err != nil {
				return nil, err
			}
			r = &reads{session: s.(*session), t: t, every: 25}
			return r, nil
		})
		if !had || r.good < 18 {
			t.Fatal("the part has no session, or compared too few pictures")
		}
		t.Logf("%d pictures read back, all the same; SteamVR said that it ends: %v", r.good, quit)
		return
	}
	s, err := Open(o)
	if err != nil {
		t.Fatal(err)
	}
	var c *canvas
	r := &reads{t: t, every: 25}
	switch s := s.(type) {
	case *session:
		r.session, c = s, &s.canvas
	case *remoteSession:
		c = &s.canvas
	}
	if ThroughPart(s) != (role == "app") {
		t.Fatal("the wrong way for", role)
	}
	switch role {
	case "control":
		defer s.Close()
		control(t, r.session)
		return
	case "asleep":
		defer s.Close()
		asleep(t, r.session)
		return
	}
	events := s.Events
	if r.session != nil {
		events = r.Events
	}
	full := func(int32) (surface, error) { return nil, errors.New("D3D11CreateDevice: 0x8007000e, says the test") }
	img := image.NewRGBA(image.Rect(0, 0, 1536, 960))
	paint := func(n int) {
		for y := range 960 {
			for x := range 1536 {
				i := img.PixOffset(x, y)
				img.Pix[i], img.Pix[i+1], img.Pix[i+2], img.Pix[i+3] = byte(x/6), byte(y/4), byte(n*37), 255
			}
		}
	}
	var calls, loads []time.Duration
	lost, late, again := 0, 0, 0
	// one shows a picture from memory and waits until SteamVR has it.
	one := func(n int) bool {
		paint(n)
		start := time.Now()
		if err := s.Show(img); err != nil {
			t.Errorf("picture %d: %v", n, err)
			return false
		}
		call := time.Since(start)
		calls = append(calls, call)
		waits, slowest, polls := time.Now(), time.Duration(0), 0
		defer func() {
			trace("picture %d call %d ms, then %d ms, %d questions, slowest %d ms, it is at %d", n, call.Milliseconds(), time.Since(waits).Milliseconds(), polls, slowest.Milliseconds(), s.Picture())
		}()
		if r.session != nil {
			r.sent, r.since, r.told = append(r.sent[:0], smaller(img).Pix...), start, false
		}
		for time.Since(waits) < never {
			asked := time.Now()
			_, quit := events()
			polls, slowest = polls+1, max(slowest, time.Since(asked))
			if quit {
				t.Errorf("picture %d: SteamVR ends", n)
				return false
			}
			switch s.Picture() {
			case Loaded:
				if time.Since(waits) > noWord {
					late++
				}
				loads, again = append(loads, time.Since(start)), 0
				return true
			case NotLoaded, OnCard:
				t.Errorf("picture %d: it is at %d", n, s.Picture())
				return false
			}
			time.Sleep(2 * time.Millisecond)
		}
		// The card goes on too, after two seconds.
		lost++
		again++
		t.Logf("picture %d: no word from SteamVR", n)
		if again == 3 || lost > 9 {
			t.Errorf("%d pictures without a word, %d of them one after the other", lost, again)
			return false
		}
		return true
	}
	c.open = full
	for n := range 450 {
		if !one(n) {
			t.FailNow()
		}
	}
	slices.Sort(calls)
	slices.Sort(loads)
	t.Logf("450 pictures, %d without an answer, %d late: call %v middle, %v longest; there after %v middle, %v longest", lost, late, calls[len(calls)/2], calls[len(calls)-1], loads[len(loads)/2], loads[len(loads)-1])
	if r.session != nil {
		if t.Logf("%d read back, all the same", r.good); r.good < 18 {
			t.Error("compared too few pictures")
		}
	}
	for round := range 3 {
		if err := s.Hide(); err != nil {
			t.Fatal(err)
		}
		c.open = openScreen
		if err := s.Show(img); err != nil || s.Picture() != OnCard {
			t.Fatalf("round %d: the usual way does not come back: %v, %d", round, err, s.Picture())
		}
		events()
		if err := s.Hide(); err != nil {
			t.Fatal(err)
		}
		c.open = full
		if !one(1000 + round) {
			t.FailNow()
		}
	}
	t.Log("the usual way and back, three times")
	if os.Getenv("OVERLAP_END") == "" {
		s.Close()
		return
	}
	// The test script ends SteamVR now, without a word to its programs.
	os.WriteFile(os.Getenv("OVERLAP_END"), nil, 0o600)
	start := time.Now()
	for n := 0; time.Since(start) < 90*time.Second; n++ {
		if s.Picture() == Loading {
			// One at a time, as the card does it.
		} else if err := s.Show(img); err != nil {
			t.Logf("SteamVR is gone, a picture fails after %v: %v", time.Since(start).Round(time.Millisecond), err)
		}
		if _, quit := events(); quit {
			t.Logf("SteamVR is gone, the session ends after %v", time.Since(start).Round(time.Millisecond))
			closing := time.Now()
			s.Close()
			t.Log("closed in", time.Since(closing).Round(time.Millisecond))
			return
		}
		time.Sleep(300 * time.Millisecond)
	}
	t.Error("the session outlives SteamVR")
}
