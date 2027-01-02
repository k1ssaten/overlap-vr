package align

import (
	"fmt"
	"math"
	"slices"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// Open is what the room looks like while nothing has told which station is which. The places are measured, so they stand.
// Only what follows from an order of the stations is there once for each order.
type Open struct {
	// Stations are all places where one can stand. One that is not Seen can be there in some of the orders only.
	Stations []Guess `json:"stations"`
	// Device is one device of the user, where it is in each of the orders.
	Device []Guess `json:"device"`
}

// Guess is a place that belongs to some of the orders. Out: the movement of the user has contradicted all of them.
type Guess struct {
	Thing
	Out bool `json:"out"`
}

// order is a placement that can still be right.
type order struct {
	light geo.Move
	out   bool
}

// orders are those that neither the pictures nor the user nor a device has told apart. None: the question is not open.
func (a *Aligner) orders() (out []order) {
	if !a.unsure() {
		return nil
	}
	rest, k := a.picker.worn.rest, 0
	for i, w := range a.picker.ways {
		if !w.usable() {
			continue
		}
		if !a.picker.refused(i) {
			out = append(out, order{w.light, k < len(rest) && rest[k] >= strays})
		}
		k++
	}
	return out
}

// openNow draws the room of all orders. pose gives a place of the headset's world to a window.
func (a *picture) openNow(pose func(geo.Move) *Pose) *Open {
	if len(a.orders) < 2 {
		return nil
	}
	o := &Open{}
	for _, d := range a.frame.Devices {
		if d.T == 0 || d.Kind != vr.Station || a.misplaced != "" && d.Serial == a.misplaced {
			continue
		}
		for _, w := range a.orders {
			at := pose(w.light.Of(d.Pose))
			if i := slices.IndexFunc(o.Stations, func(g Guess) bool { return g.Headset.P.Dist(at.P) < samePlace }); i >= 0 {
				o.Stations[i].Out = o.Stations[i].Out && w.out
				continue
			}
			seen := slices.ContainsFunc(a.placements, func(p link.Placed) bool { return p.Seen > 0 && pose(p.Pose()).P.Dist(at.P) < samePlace })
			o.Stations = append(o.Stations, Guess{Thing{ID: fmt.Sprint("place ", len(o.Stations)), Kind: "station", Generation: d.Generation, Valid: d.Valid, Headset: at, Seen: seen}, w.out})
		}
	}
	if d := a.companion(); d != nil {
		for i, w := range a.orders {
			o.Device = append(o.Device, Guess{Thing{ID: fmt.Sprint("guess ", i), Kind: nameOf(*d), SteamVR: pose(w.light.Of(d.Pose))}, w.out})
		}
	}
	return o
}

// companion is the device that the user has with them in one of the orders. A controller is easier to understand than a
// foot, and the first one stays the first one.
func (a *picture) companion() (found *vr.Device) {
	least := math.Inf(1)
	for _, d := range a.frame.Devices {
		if d.T == 0 || !d.Valid || d.Kind != vr.Controller && d.Kind != vr.Tracker {
			continue
		}
		away := math.Inf(1)
		for _, w := range a.orders {
			away = min(away, math.Sqrt(flat(w.light.At(d.Pose.P).Sub(a.own.P))))
		}
		if away < beside {
			away = 0
		}
		if d.Kind == vr.Tracker {
			away += .01
		}
		if away < least {
			least, found = away, &d
		}
	}
	return found
}
