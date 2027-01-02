package link

import (
	"math"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// Whatever stands in a line, the program goes on and never passes on a
// place or a time that cannot be computed with.
func FuzzTake(f *testing.F) {
	for _, s := range []string{
		`{"t":"p","room":"r","s":[[1,0,0,0,0,0,0,1]],"since":1,"local":[0,0,0,0,0,0,1]}`,
		`{"t":"p","room":"r","s":[[1,1e200,0,0,0,0,0,1],[2,0,-1e308,0,1,0,0,0]]}`,
		`{"t":"p","room":"r","s":[null,[1]],"local":[1]}`,
		`{"t":"c","pc":1,"hs":1e308}`,
		`{"t":"s","sd":1e308,"checked":1e308}`,
		`{"t":"a","room":"r","sd":0.01,"st":[{"id":"a","p":[0,2,0],"q":[0,0,0,1]},{"id":"b","p":[1e308,2,0],"q":[0,0,0,1]}],"others":[[]]}`,
		`{"t":"n","text":"x"}`,
	} {
		for _, k := range "cpsan" {
			f.Add(string(k), []byte(s))
		}
	}
	f.Fuzz(func(t *testing.T, kind string, b []byte) {
		good := func(p geo.V3, q geo.Q) {
			if l := p.Len(); math.IsNaN(l) || math.IsInf(l, 0) || math.Abs(q.Unit()[3]) > 1.0001 {
				t.Fatal("passed on a place that cannot be computed with", p, q)
			}
		}
		c := Client{Tell: func(v any) {
			switch m := v.(type) {
			case Heads:
				for i, s := range m.Poses {
					good(s.P, s.Q)
					if math.IsNaN(s.T) || math.IsInf(s.T, 0) || i > 0 && s.T < m.Poses[i-1].T {
						t.Fatal("time", s.T)
					}
				}
				if m.Local != nil {
					good(m.Local.P, m.Local.Q)
				}
			case Answer:
				for _, s := range m.Stations {
					good(s.P, s.Q)
				}
				if math.IsNaN(m.SD) || m.SD < 0 || m.TrackingSD < 0 {
					t.Fatal("spread", m.SD, m.TrackingSD)
				}
			}
		}}
		for i := range 5 {
			c.at.add(float64(i), float64(i), float64(i))
		}
		c.take(kind, b)
		c.take("p", []byte(`{"t":"p","room":"r","s":[[9,0,0,0,0,0,0,1]]}`))
	})
}
