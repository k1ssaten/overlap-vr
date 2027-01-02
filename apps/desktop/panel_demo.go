package main

import (
	"image"
	"image/png"
	"os"
	"path/filepath"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

// demoPanel plays SteamVR for -demo: the pictures go to files, and a hand turns the room after a while.
type demoPanel struct {
	folder string
	begin  time.Time
	step   int
	shown  int
	starts bool
}

func openDemoPanel(o steamvr.Options) (steamvr.Session, error) {
	return &demoPanel{folder: filepath.Dir(o.Icon), begin: time.Now()}, nil
}

func (d *demoPanel) Events() ([]steamvr.Pointer, bool) {
	r := look.CardRoom
	at := steamvr.Pointer{X: float64(r.X + r.W/2), Y: float64(r.Y + r.H/2)}
	plan := []struct {
		after time.Duration
		kind  string
	}{{20 * time.Second, "move"}, {21 * time.Second, "down"}, {21100 * time.Millisecond, "move"}, {21200 * time.Millisecond, "up"}}
	if d.step < len(plan) && time.Since(d.begin) > plan[d.step].after {
		at.Kind = plan[d.step].kind
		if d.step >= 2 {
			at.X += 90
		}
		d.step++
		return []steamvr.Pointer{at}, false
	}
	return nil, false
}

func (*demoPanel) Batteries() map[string]steamvr.Battery        { return nil }
func (*demoPanel) TrackerRole(vr.Device) string                 { return "" }
func (*demoPanel) PowerDevices() map[string]steamvr.PowerDevice { return nil }
func (*demoPanel) RequestOff(steamvr.PowerDevice) bool          { return false }

func (d *demoPanel) Visible() bool {
	t := time.Since(d.begin)
	return t > 5*time.Second && t < 40*time.Second
}

func (d *demoPanel) Show(img *image.RGBA) error {
	d.shown++
	name := "panel.png"
	if d.step == 4 {
		name = "panel-turned.png"
		d.step++
	} else if d.shown != 1 {
		return nil
	}
	f, err := os.Create(filepath.Join(d.folder, name))
	if err != nil {
		return err
	}
	defer f.Close()
	return png.Encode(f, img)
}

func (d *demoPanel) Starts() bool            { return d.starts }
func (d *demoPanel) SetStarts(on bool) error { d.starts = on; return nil }
func (d *demoPanel) Hide() error             { return nil }
func (*demoPanel) Picture() steamvr.Picture  { return steamvr.OnCard }
func (d *demoPanel) Close()                  {}
