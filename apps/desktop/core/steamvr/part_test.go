package steamvr

import (
	"context"
	"errors"
	"image"
	"net"
	"reflect"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

type fakeDirect struct {
	texture uintptr
	starts  bool
	quit    bool
	closed  int
	off     PowerDevice
	picture *image.RGBA
	where   Picture
	fault   error
}

func (f *fakeDirect) Events() ([]Pointer, bool) { return []Pointer{{"down", 12.5, 40}}, f.quit }
func (f *fakeDirect) Visible() bool             { return f.texture != 0 }
func (f *fakeDirect) Starts() bool              { return f.starts }
func (f *fakeDirect) SetStarts(on bool) error   { f.starts = on; return errors.New("told anyway") }
func (f *fakeDirect) Batteries() map[string]Battery {
	return map[string]Battery{"LHR-1": {Percent: new(0), Charging: new(false)}}
}
func (f *fakeDirect) TrackerRole(d vr.Device) string {
	if d.Kind == vr.Tracker && d.Index == 4 && d.Serial == "LHR-2" {
		return "TrackerRole_Waist"
	}
	return ""
}
func (f *fakeDirect) PowerDevices() map[string]PowerDevice {
	return map[string]PowerDevice{"LHR-2": {Serial: "LHR-2", Index: 4, Kind: vr.Tracker, Connected: true, Receiver: "AB12", CanPowerOff: true}}
}
func (f *fakeDirect) RequestOff(d PowerDevice) bool { f.off = d; return true }
func (f *fakeDirect) PrepareConsoleOff(d PowerDevice) func(context.Context) bool {
	if !d.ViaConsole {
		return nil
	}
	return func(context.Context) bool { panic("the part must not start the tool") }
}
func (f *fakeDirect) Show(*image.RGBA) error     { panic("the app draws") }
func (f *fakeDirect) Hide() error                { panic("the app draws") }
func (f *fakeDirect) Close()                     { f.closed++ }
func (f *fakeDirect) adapter() int32             { return 2 }
func (f *fakeDirect) bind(texture uintptr) error { f.texture = texture; return nil }
func (f *fakeDirect) raw(img *image.RGBA) error  { f.picture, f.where = img, Loading; return f.fault }
func (f *fakeDirect) Picture() Picture           { return f.where }
func (f *fakeDirect) receivers() map[string]int  { return map[string]int{"AB12": 1} }

type ended struct{ had, quit bool }

func pair(t *testing.T, open func() (direct, error)) (net.Conn, <-chan ended) {
	app, part := net.Pipe()
	end := make(chan ended, 1)
	go func() {
		had, quit := serve(part, "1.2.3", open)
		end <- ended{had, quit}
		part.Close()
	}()
	t.Cleanup(func() { app.Close() })
	return app, end
}

// All that the app does with a session of its own must come through the part unchanged.
func TestThePartCarriesTheWholeSession(t *testing.T) {
	f := &fakeDirect{}
	conn, had := pair(t, func() (direct, error) { return f, nil })
	r, err := dial(conn, "1.2.3")
	if err != nil || r.adapter() != 2 {
		t.Fatal(r, err)
	}
	if p, end := r.Events(); end || r.Visible() || !reflect.DeepEqual(p, []Pointer{{"down", 12.5, 40}}) {
		t.Error(p, end, r.Visible())
	}
	if err := r.bind(0x40001234); err != nil || f.texture != 0x40001234 {
		t.Errorf("texture %#x, %v", f.texture, err)
	}
	if r.Events(); !r.Visible() {
		t.Error("the card is not visible")
	}
	if b := r.Batteries(); !reflect.DeepEqual(b, f.Batteries()) {
		t.Error("an empty battery that does not charge is a reading:", b)
	}
	if role := r.TrackerRole(vr.Device{Kind: vr.Tracker, Index: 4, Serial: "LHR-2"}); role != "TrackerRole_Waist" {
		t.Error(role)
	}
	d := r.PowerDevices()
	if !reflect.DeepEqual(d, f.PowerDevices()) || !r.ReceiverInUse("ab12") || r.ReceiverInUse("CD34") {
		t.Error(d, r.claims)
	}
	if !r.RequestOff(d["LHR-2"]) || f.off != d["LHR-2"] {
		t.Error(f.off)
	}
	console := d["LHR-2"]
	if r.PrepareConsoleOff(console) != nil {
		t.Error("the tool is offered for a device that has its own way")
	}
	if console.ViaConsole = true; r.PrepareConsoleOff(console) == nil {
		t.Error("the tool is not offered")
	}
	if err := r.SetStarts(true); err == nil || err.Error() != "told anyway" || !r.Starts() {
		t.Error("the switch or its error is lost:", err)
	}
	f.quit = true
	if _, end := r.Events(); !end {
		t.Error("the end of SteamVR is lost")
	}
	if got := <-had; got != (ended{true, true}) || f.closed != 1 {
		t.Errorf("%+v, closed %d times", got, f.closed)
	}
	if _, end := r.Events(); !end {
		t.Error("a part that has ended must end the session of the app")
	}
}

func TestTheSessionEndsWithTheApp(t *testing.T) {
	f := &fakeDirect{}
	conn, had := pair(t, func() (direct, error) { return f, nil })
	r, err := dial(conn, "1.2.3")
	if err != nil {
		t.Fatal(err)
	}
	r.Close()
	// SteamVR goes on, so the app may come again.
	if got := <-had; got != (ended{true, false}) || f.closed != 1 {
		t.Fatalf("%+v, closed %d times", got, f.closed)
	}
}

func TestLostPartDoesNotSwitchOffStartup(t *testing.T) {
	f := &fakeDirect{starts: true}
	conn, had := pair(t, func() (direct, error) { return f, nil })
	r, err := dial(conn, "1.2.3")
	if err != nil || !r.Starts() {
		t.Fatal("missing initial startup setting", err)
	}
	if _, quit := r.Events(); quit {
		t.Fatal("unexpected end of session")
	}
	// The pipe breaks between Events and the startup check in the same frame.
	conn.Close()
	<-had
	if !r.Starts() {
		t.Fatal("the app would save a change that the user did not make")
	}
	if _, quit := r.Events(); !quit {
		t.Fatal("the session must still end")
	}
}

// SteamVR can still be starting, so the part must wait for the next try.
func TestThePartTellsWhyThereIsNoSession(t *testing.T) {
	why := errors.New("SteamVR does not answer: 306")
	conn, had := pair(t, func() (direct, error) { return nil, why })
	if _, err := dial(conn, "1.2.3"); err == nil || err.Error() != why.Error() || (<-had).had {
		t.Error(err)
	}
	conn, had = pair(t, func() (direct, error) { t.Error("another version got a session"); return nil, why })
	if _, err := dial(conn, "1.2.4"); err == nil || err.Error() != errVersion.Error() || (<-had).had {
		t.Error(err)
	}
	conn, had = pair(t, func() (direct, error) { t.Error("a session without the greeting"); return nil, why })
	conn.Write([]byte(`{"do":"start","on":true}` + "\n"))
	if (<-had).had {
		t.Error("a question without a session was answered")
	}
}

// The part is only for a SteamVR with more rights than the app, and it never comes in the way of the direct session.
func TestOnlyARefusalAsksThePart(t *testing.T) {
	defer func(j func() setup.Refusal, v func(Options) (Session, error)) { joinable, viaPart = j, v }(joinable, viaPart)
	part := &fakeDirect{}
	for _, c := range []struct {
		why  setup.Refusal
		part error
		want error
		via  bool
	}{
		{"", nil, ErrNone, false},
		{setup.NoServer, nil, Refused(setup.NoServer), false},
		{setup.AccessDenied, nil, nil, true},
		{setup.AccessDenied, errNoPart, Refused(setup.AccessDenied), true},
		{setup.AccessDenied, errVersion, errVersion, true},
	} {
		asked := false
		joinable = func() setup.Refusal { return c.why }
		viaPart = func(Options) (Session, error) {
			asked = true
			if c.part != nil {
				return nil, c.part
			}
			return part, nil
		}
		s, err := Open(Options{})
		if err != c.want || asked != c.via || (s != nil) != (c.want == nil) {
			t.Errorf("%q: %v, %v, asked %v", c.why, s, err, asked)
		}
	}
}

func TestAPictureFromMemoryThroughThePart(t *testing.T) {
	f := &fakeDirect{}
	conn, _ := pair(t, func() (direct, error) { return f, nil })
	r, err := dial(conn, "1.2.3")
	if err != nil {
		t.Fatal(err)
	}
	img := image.NewRGBA(image.Rect(0, 0, 1152, 720))
	for i := range img.Pix {
		img.Pix[i] = byte(i * 7)
	}
	if err := r.raw(img); err != nil || r.Picture() != Loading || !reflect.DeepEqual(f.picture, img) {
		t.Fatal("another picture came out", err, r.Picture())
	}
	for _, where := range []Picture{Loading, Loaded, NotLoaded, OnCard} {
		if f.where = where; r.Picture() == where && where != Loading {
			t.Error("news without a question")
		}
		if r.Events(); r.Picture() != where {
			t.Errorf("the picture is %d, wanted %d", r.Picture(), where)
		}
	}
	f.fault = errors.New("RequestFailed (23)")
	if err := r.raw(img); err == nil || err.Error() != f.fault.Error() || r.Picture() != NotLoaded {
		t.Error("the reason is lost:", err)
	}
	f.picture, f.fault = nil, nil
	for _, q := range []question{{Width: 0, Pixels: img.Pix}, {Width: -4, Pixels: img.Pix}, {Width: 1151, Pixels: img.Pix}, {Width: 4097, Pixels: make([]byte, 4097*4)}, {Width: 1, Pixels: make([]byte, 4097*4)}, {Width: 8}} {
		q.Do = "raw"
		if _, err := r.ask(q); err == nil || f.picture != nil {
			t.Errorf("took a picture %d wide with %d bytes", q.Width, len(q.Pixels))
		}
	}
}
