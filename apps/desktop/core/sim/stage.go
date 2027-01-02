package sim

import (
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// Stage sets the physical inputs before the first poll.
func (r *Room) Stage(scene string) {
	switch scene {
	case "stations":
		r.Alike(4, 0, 0)
	case "still":
		h := r.move(r.now())
		r.move = func(t float64) match.Pose { h.T = t; return h }
	case "one":
		r.stations = r.stations[:1]
	case "three", "four", "ambiguous":
		n := map[string]int{"three": 3, "four": 4, "ambiguous": 2}[scene]
		r.Alike(n, 0, 0)
		for i := range r.stations {
			if i > 0 && scene != "ambiguous" {
				r.stations[i].Pose.P[0] += float64(i) * 0.14
			}
		}
	case "alike":
		r.Alike(4, 1, 1)
	case "corner":
		r.Corner()
	case "gen1":
		for i := range r.stations {
			r.stations[i].Generation, r.stations[i].Channel = 1, 0
		}
	case "desk":
		r.Desk(3)
	case "seated", "lying":
		down, tilt := 0.52, 0.0
		if scene == "lying" {
			down, tilt = 1.26, math.Pi/2
		}
		move := r.move
		r.move = func(t float64) match.Pose {
			h := move(t)
			h.P[1] -= down
			h.Q = h.Q.Mul(geo.FromVec(geo.V3{tilt}))
			return h
		}
		for i := range r.devices {
			p := &r.devices[i].Pose.P
			if scene == "lying" {
				p[1], p[2] = -p[2], p[1]
			} else {
				p[1] *= (1.5 - down) / 1.5
			}
		}
	case "empty":
		r.devices = nil
	}
	// A streamer starts on the floor. The lighthouse origin can be a station.
	r.steam = geo.Still
	for i := range r.stations {
		p := &r.stations[i].Pose.P
		if scene == "ambiguous" || scene == "alike" || i == 0 {
			k := 2.4 / math.Hypot(p[0], p[2])
			*p = geo.V3{p[0] * k, 2.57, p[2] * k}
		}
	}
	at := r.stations[0].Pose.P
	if scene == "none" {
		r.stations = nil
	}
	switch scene {
	case "floor":
		at[1] = 0
	case "far":
		at = geo.V3{3, 0, -4}
	}
	q := geo.Yaw(geo.Rad(116))
	r.light = geo.Move{Q: q, P: q.Rot(at).Mul(-1)}
}

// Pace makes the wearer walk back and forth with alternating steps.
func (r *Room) Pace() {
	r.mu.Lock()
	defer r.mu.Unlock()
	move, start := r.move, r.now()
	r.pacing = true
	r.move = func(t float64) match.Pose {
		h := move(t)
		h.P[2] += .55 * math.Sin(t-start)
		return h
	}
}

// Each foot stays planted for half a cycle, then swings to the next support point.
func (r *Room) foot(now float64, d vr.Device) geo.V3 {
	phase := float64(d.Index-6) * .5
	land := math.Floor(now-phase) + phase
	x := max(0, 2*(now-land)-1)
	p := r.move(land+.25).P.Mix(r.move(land+1.25).P, x*x*(3-2*x)).Add(d.Pose.P)
	p[1] = .12 + .08*math.Sin(math.Pi*x)
	return p
}

// Corner puts three stations into corners of a room. The headset has seen the two in opposite corners, which can change
// places. The third one tells which is which, but nobody has looked at it.
func (r *Room) Corner() {
	r.Alike(2, 1, 1)
	third := r.stations[0]
	third.Index, third.Channel, third.Serial = 22, 3, "LHB-5B000002"
	third.Pose = geo.Move{Q: geo.Yaw(geo.Rad(75))}.Of(third.Pose)
	r.stations, r.half = append(r.stations, third), true
}

func (r *Room) Stream(on bool) { r.shows = on }

// Unlisted returns sightings before SteamVR can supply any station IDs.
func (r *Room) Unlisted() []link.Placed {
	var sightings []link.Placed
	for _, station := range r.stations {
		m := r.headset.Of(station.Pose)
		sightings = append(sightings, link.Placed{P: m.P, Q: m.Q})
	}
	return sightings
}
