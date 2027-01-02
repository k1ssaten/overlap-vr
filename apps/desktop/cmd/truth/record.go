package main

import (
	"bufio"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/truth"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// recorder keeps the raw poses, so that the measurement can be calculated again in another way. It never sees a serial
// number: a device is only its index.
type recorder struct {
	rows  []row
	looks int
	seen  map[int]float64
	move  geo.Move
	on    bool
	begun bool
	step  truth.Status
}

type row struct {
	t     float64
	what  string
	index int
	pose  geo.Move
	note  string
}

// before is how much is kept from the time before the first look, s.
const before = 10.0

var kinds = map[vr.Kind]string{vr.Controller: "controller", vr.Tracker: "tracker"}

func (r *recorder) add(f vr.Frame, moved geo.Move, on bool, s truth.Status, now float64) {
	if r.seen == nil {
		r.seen = map[int]float64{}
	}
	if s.Looks < r.looks || s.Looks == 0 && len(r.rows) > 0 && r.rows[0].t < now-2*before {
		// Nothing has begun yet, or it has begun again.
		i := 0
		for i < len(r.rows) && r.rows[i].t < now-before {
			i++
		}
		r.rows = append([]row(nil), r.rows[i:]...)
		r.begun = false
	}
	r.looks = s.Looks
	for _, p := range f.Heads {
		r.rows = append(r.rows, row{t: p.T, what: "head", pose: geo.Move{Q: p.Q, P: p.P}})
	}
	for _, d := range f.Devices {
		if kind, ok := kinds[d.Kind]; ok && d.Valid && d.T != r.seen[d.Index] {
			r.seen[d.Index] = d.T
			r.rows = append(r.rows, row{t: d.T, what: "device", index: d.Index, pose: d.Pose, note: kind})
		}
	}
	if !r.begun || moved != r.move || on != r.on {
		r.begun, r.move, r.on = true, moved, on
		note := "on"
		if !on {
			note = "off"
		}
		r.rows = append(r.rows, row{t: now, what: "move", pose: moved, note: note})
	}
	if s != r.step {
		r.step = s
		r.rows = append(r.rows, row{t: now, what: "step", index: s.Place, pose: geo.Still, note: fmt.Sprintf("%s %s looks=%d", s.Say, s.Hint, s.Looks)})
	}
}

// save writes the raw poses and the text into the first folder that takes them. It returns the path of the text, or of
// the poses when there is no text.
func (r *recorder) save(dirs []string, at time.Time, text string) (path string, err error) {
	for _, dir := range dirs {
		base := filepath.Join(dir, "truth-"+at.Format("20060102-150405"))
		path = base + "-raw.csv"
		one := r.write(path)
		if text != "" && one == nil {
			path = base + ".txt"
			// The mark at the beginning tells old editors that this is UTF-8.
			one = os.WriteFile(path, []byte("\ufeff"+text), 0o644)
		}
		if one == nil {
			return path, nil
		}
		err = errors.Join(err, one)
	}
	return "", err
}

func (r *recorder) write(path string) error {
	f, err := os.Create(path)
	if err != nil {
		return err
	}
	b := bufio.NewWriterSize(f, 1<<16)
	fmt.Fprintln(b, "time_s,what,index,x_m,y_m,z_m,qw,qx,qy,qz,note")
	start := 0.0
	if len(r.rows) > 0 {
		start = r.rows[0].t
	}
	for _, x := range r.rows {
		p, q := x.pose.P, x.pose.Q
		fmt.Fprintf(b, "%.4f,%s,%d,%.5f,%.5f,%.5f,%.6f,%.6f,%.6f,%.6f,%s\n", x.t-start, x.what, x.index, p[0], p[1], p[2], q[0], q[1], q[2], q[3], x.note)
	}
	return errors.Join(b.Flush(), f.Close())
}
