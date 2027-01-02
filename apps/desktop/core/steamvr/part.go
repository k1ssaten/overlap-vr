package steamvr

import (
	"context"
	"encoding/json"
	"errors"
	"image"
	"io"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// A SteamVR that runs as administrator takes only programs with the same rights. The app keeps its own rights. A second process
// of this program, the part, joins that SteamVR and has the session, and the app does all the rest: it draws the card, knows the
// devices and keeps the settings.
//
// One question after the other goes from the app to the part. All that the app sends is data: numbers, a serial number, a switch,
// and a picture when the graphics card has no room for it.
// The part takes no path and no command from it.
type question struct {
	Do      string       `json:"do"`
	Version string       `json:"version,omitempty"`
	On      bool         `json:"on,omitempty"`
	Texture uint64       `json:"texture,omitempty"`
	Width   int          `json:"width,omitempty"`
	Pixels  []byte       `json:"pixels,omitempty"`
	Index   int          `json:"index,omitempty"`
	Serial  string       `json:"serial,omitempty"`
	Device  *PowerDevice `json:"device,omitempty"`
}

type answer struct {
	Error     string                 `json:"error,omitempty"`
	Yes       bool                   `json:"yes,omitempty"`
	Visible   bool                   `json:"visible,omitempty"`
	Picture   Picture                `json:"picture,omitempty"`
	Text      string                 `json:"text,omitempty"`
	Adapter   int32                  `json:"adapter,omitempty"`
	Pointers  []Pointer              `json:"pointers,omitempty"`
	Batteries map[string]Battery     `json:"batteries,omitempty"`
	Devices   map[string]PowerDevice `json:"devices,omitempty"`
	Claims    map[string]int         `json:"claims,omitempty"`
}

// direct is a session in this process.
type direct interface {
	Session
	// adapter is the number of the graphics card that SteamVR draws with.
	adapter() int32
	// bind puts a shared texture on the panel. Zero takes it away.
	bind(texture uintptr) error
	raw(*image.RGBA) error
	// receivers in use, from the last PowerDevices.
	receivers() map[string]int
}

var (
	errNoPart  = errors.New("no part of this app runs in SteamVR")
	errVersion = errors.New("another version of this app runs in SteamVR")
	errGone    = errors.New("the part in SteamVR has ended")
	errPicture = errors.New("no picture of this size")
)

// serve answers one app until it leaves or SteamVR ends. It must run on the thread that OpenVR is called from. The results tell if
// there was a session, and if SteamVR ends. Without a session the app tries again: SteamVR may still be starting.
func serve(conn io.ReadWriter, version string, open func() (direct, error)) (had, quit bool) {
	in, out := json.NewDecoder(conn), json.NewEncoder(conn)
	var q question
	if in.Decode(&q) != nil || q.Do != "open" {
		return false, false
	}
	if q.Version != version {
		out.Encode(answer{Error: errVersion.Error()})
		return false, false
	}
	s, err := open()
	if err != nil {
		out.Encode(answer{Error: err.Error()})
		return false, false
	}
	defer s.Close()
	a := answer{Adapter: s.adapter()}
	for out.Encode(a) == nil && !quit {
		q, a = question{}, answer{}
		if in.Decode(&q) != nil {
			break
		}
		switch {
		case q.Do == "events":
			a.Pointers, quit = s.Events()
			a.Yes, a.Visible, a.Picture = quit, !quit && s.Visible(), s.Picture()
		case q.Do == "bind":
			err = s.bind(uintptr(q.Texture))
		case q.Do == "raw":
			if n := q.Width * 4; q.Width <= 0 || q.Width > 4096 || len(q.Pixels) == 0 || len(q.Pixels)%n != 0 || len(q.Pixels)/n > 4096 {
				err = errPicture
			} else {
				err = s.raw(&image.RGBA{Pix: q.Pixels, Stride: n, Rect: image.Rect(0, 0, q.Width, len(q.Pixels)/n)})
			}
		case q.Do == "role":
			a.Text = s.TrackerRole(vr.Device{Kind: vr.Tracker, Index: q.Index, Serial: q.Serial})
		case q.Do == "batteries":
			a.Batteries = s.Batteries()
		case q.Do == "devices":
			a.Devices, a.Claims = s.PowerDevices(), s.receivers()
		case q.Do == "off" && q.Device != nil:
			a.Yes = s.RequestOff(*q.Device)
		case q.Do == "console" && q.Device != nil:
			// Only the check of the slot. The app starts the tool with its own rights.
			c, ok := s.(ConsoleSession)
			a.Yes = ok && c.PrepareConsoleOff(*q.Device) != nil
		case q.Do == "starts":
			a.Yes = s.Starts()
		case q.Do == "start":
			err = s.SetStarts(q.On)
		}
		if err != nil {
			a.Error, err = err.Error(), nil
		}
	}
	return true, quit
}

// remote is the side of the app.
type remote struct {
	conn    io.ReadWriteCloser
	in      *json.Decoder
	out     *json.Encoder
	gone    bool
	starts  bool
	visible bool // from the last Events: the app asks for both, one after the other, for each picture
	picture Picture
	card    int32
	console string // of the installed SteamVR, as in a direct session
	claims  map[string]int
}

func dial(conn io.ReadWriteCloser, version string) (*remote, error) {
	r := &remote{conn: conn, in: json.NewDecoder(conn), out: json.NewEncoder(conn)}
	a, err := r.ask(question{Do: "open", Version: version})
	if err != nil {
		conn.Close()
		return nil, err
	}
	r.card = a.Adapter
	return r, nil
}

func (r *remote) ask(q question) (a answer, err error) {
	if r.gone || r.out.Encode(q) != nil || r.in.Decode(&a) != nil {
		r.gone = true
		return answer{}, errGone
	}
	if a.Error != "" {
		err = errors.New(a.Error)
	}
	return a, err
}

func (r *remote) Events() ([]Pointer, bool) {
	a, _ := r.ask(question{Do: "events"})
	r.visible, r.picture = a.Visible, a.Picture
	return a.Pointers, a.Yes || r.gone
}

func (r *remote) Visible() bool { return r.visible }

func (r *remote) adapter() int32 { return r.card }

func (r *remote) bind(texture uintptr) error {
	r.picture = OnCard
	_, err := r.ask(question{Do: "bind", Texture: uint64(texture)})
	return err
}

// raw sends the pixels themselves, because another process cannot read the memory of this one.
func (r *remote) raw(img *image.RGBA) error {
	r.picture = Loading
	_, err := r.ask(question{Do: "raw", Width: img.Rect.Dx(), Pixels: img.Pix})
	if err != nil {
		r.picture = NotLoaded
	}
	return err
}

func (r *remote) Picture() Picture { return r.picture }

func (r *remote) TrackerRole(d vr.Device) string {
	if d.Kind != vr.Tracker {
		return ""
	}
	a, _ := r.ask(question{Do: "role", Index: d.Index, Serial: d.Serial})
	return a.Text
}

func (r *remote) Batteries() map[string]Battery {
	a, _ := r.ask(question{Do: "batteries"})
	return a.Batteries
}

func (r *remote) PowerDevices() map[string]PowerDevice {
	a, _ := r.ask(question{Do: "devices"})
	r.claims = a.Claims
	return a.Devices
}

func (r *remote) ReceiverInUse(id string) bool { return r.claims[strings.ToUpper(id)] != 0 }

func (r *remote) RequestOff(d PowerDevice) bool {
	a, _ := r.ask(question{Do: "off", Device: &d})
	return a.Yes
}

func (r *remote) PrepareConsoleOff(d PowerDevice) func(context.Context) bool {
	if a, _ := r.ask(question{Do: "console", Device: &d}); !a.Yes {
		return nil
	}
	return func(ctx context.Context) bool { return runConsole(ctx, r.console, d.Receiver) }
}

func (r *remote) Starts() bool {
	// The app saves changes to this switch. Keep the last reading until Events reports a broken pipe.
	if a, err := r.ask(question{Do: "starts"}); err == nil {
		r.starts = a.Yes
	}
	return r.starts
}

func (r *remote) SetStarts(on bool) error {
	_, err := r.ask(question{Do: "start", On: on})
	return err
}

func (r *remote) Close() { r.conn.Close() }

// ThroughPart tells for the log which way a session goes.
func ThroughPart(s Session) bool {
	_, ok := s.(interface{ ThroughPart() })
	return ok
}

func (r *remote) ThroughPart() {}
