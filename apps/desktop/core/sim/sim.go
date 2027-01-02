// Package sim is a room with a person in it, as the headset, the lighthouse and SteamVR see it. The tests and the demo
// use it in place of real devices.
package sim

import (
	"fmt"
	"math"
	"math/rand/v2"
	"slices"
	"sync"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

const headHz = 90.0

// Room is the truth. All methods may be called from different goroutines.
type Room struct {
	mu  sync.Mutex
	rng *rand.Rand
	now func() float64

	// The worlds: each carries the real room into the world of one side.
	headset, steam, light geo.Move
	offset                match.Offset
	name                  int // of the headset's world

	stations []vr.Device // in the real room
	devices  []vr.Device
	move     func(t float64) match.Pose

	awake  bool
	shows  bool // SteamVR has the headset
	runs   bool
	start  uint64
	read   float64
	moved  geo.Move
	on     bool
	sd     float64
	answer geo.Move // error of the headset's answer

	hang   float64          // SteamVR shows the head of this time, 0: the one of now
	margin float64          // of the headset's first placement
	first  int              // the placement that the headset takes for the best; 0 is right
	steps  []step           // of the person
	pacing bool             // the feet take turns supporting the body
	desk   map[int]geo.Move // devices that nobody wears
	half   bool             // only the first two stations are seen, and the room fits also after a half turn
	last   match.Pose
}

type step struct {
	from, long float64
	by         geo.V3
}

// New makes a room with two stations 2.0 and five devices.
func New(seed uint64, now func() float64) *Room {
	rng := rand.New(rand.NewPCG(seed, 11))
	r := &Room{rng: rng, now: now, awake: true, shows: true, runs: true, start: 1, sd: 0.004, moved: geo.Still, answer: geo.Still, margin: 700, desk: map[int]geo.Move{}}
	r.headset, r.steam, r.light = r.headWorld(), r.floorWorld(), r.lightWorld()
	r.name = 1
	r.offset = match.Offset{P: geo.V3{0, -0.003, -0.051}, Turn: geo.V3{0.01}, Lead: 0.042}
	at := func(x, y, z, yaw, pitch float64) geo.Move {
		return geo.Move{Q: geo.Yaw(yaw).Mul(geo.FromVec(geo.V3{pitch})), P: geo.V3{x, y, z}}
	}
	r.stations = []vr.Device{
		{Index: 1, Kind: vr.Station, Generation: 2, Channel: 3, Serial: "LHB-5A000001", Valid: true, Pose: at(-1.9, 2.35, -1.55, geo.Rad(-130), geo.Rad(-32))},
		{Index: 2, Kind: vr.Station, Generation: 2, Channel: 7, Serial: "LHB-5A000002", Valid: true, Pose: at(1.75, 2.4, 1.6, geo.Rad(48), geo.Rad(-30))},
	}
	r.devices = []vr.Device{
		{Index: 3, Kind: vr.Controller, Role: 1, Serial: "LHR-5A000003", Valid: true, Pose: at(-0.33, -0.55, -0.38, 0.2, -0.4)},
		{Index: 4, Kind: vr.Controller, Role: 2, Serial: "LHR-5A000004", Valid: true, Pose: at(0.35, -0.5, -0.34, -0.25, -0.4)},
		{Index: 5, Kind: vr.Tracker, Serial: "LHR-5A000005", Valid: true, Pose: at(0, -0.68, 0.14, 0, 0)},
		{Index: 6, Kind: vr.Tracker, Serial: "LHR-5A000006", Valid: true, Pose: at(-0.14, -1.42, 0.02, 0.15, 0)},
		{Index: 7, Kind: vr.Tracker, Serial: "LHR-5A000007", Valid: true, Pose: at(0.15, -1.42, 0.06, -0.2, 0)},
	}
	r.stand(person(rng))
	r.read = now()
	return r
}

// stand lets a person move; the steps come on top.
func (r *Room) stand(still func(t float64) match.Pose) {
	r.move = func(t float64) match.Pose {
		p := still(t)
		for _, s := range r.steps {
			x := max(0, min(1, (t-s.from)/s.long))
			p.P = p.P.Add(s.by.Mul(x * x * (3 - 2*x)))
		}
		return p
	}
}

// Walk lets the person go, beginning now.
func (r *Room) Walk(by geo.V3, seconds float64) {
	r.mu.Lock()
	r.steps = append(r.steps, step{r.now(), seconds, by})
	r.mu.Unlock()
}

// Desk puts devices on a desk.
func (r *Room) Desk(index ...int) {
	r.mu.Lock()
	for k, i := range index {
		r.desk[i] = geo.Move{Q: geo.One, P: geo.V3{0.9, 0.75, 0.2 * float64(k)}}
	}
	r.mu.Unlock()
}

// Only leaves one device in the room.
func (r *Room) Only(index int) {
	r.mu.Lock()
	r.devices = slices.DeleteFunc(r.devices, func(d vr.Device) bool { return d.Index != index })
	r.mu.Unlock()
}

// Alike puts 2 or 4 stations so that they look the same from everywhere when they change places. The headset takes the
// placement first for the best one, 0 is right, and gives its margin.
func (r *Room) Alike(stations, first int, margin float64) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.stations = nil
	for i := range stations {
		a := 2 * math.Pi * float64(i) / float64(stations)
		q := geo.Yaw(a)
		r.stations = append(r.stations, vr.Device{Index: 20 + i, Kind: vr.Station, Generation: 2, Channel: i + 1, Serial: fmt.Sprintf("LHB-5B%06d", i), Valid: true,
			Pose: geo.Move{Q: q.Mul(geo.FromVec(geo.V3{geo.Rad(-30)})), P: q.Rot(geo.V3{0, 2.3, 2.4})}})
	}
	r.first, r.margin = first, margin
}

// placements are the orders of the stations that fit the same places: the right one and its turns.
func (r *Room) placements() [][]int {
	n := len(r.stations)
	var out [][]int
	for k := range n {
		var order []int
		var a, b []geo.Move
		for i := range n {
			order = append(order, (i+k)%n)
			a, b = append(a, r.stations[i].Pose), append(b, r.stations[(i+k)%n].Pose)
		}
		if m, miss := geo.FitPoses(a, b); miss < 0.03 && m.Q.Tilt() < 0.05 {
			out = append(out, order)
		}
	}
	return out
}

// world begins somewhere in the room, at this height over the floor.
func (r *Room) world(height float64) geo.Move {
	u := func(s float64) float64 { return (r.rng.Float64()*2 - 1) * s }
	return geo.Move{Q: geo.Yaw(u(math.Pi)), P: geo.V3{u(1.5), -height, u(1.5)}}
}

// headWorld begins where the head was when the headset was switched on: in the hand, on a sitting or a standing person.
func (r *Room) headWorld() geo.Move { return r.world(0.6 + 1.1*r.rng.Float64()) }

// floorWorld is the one of a streamer.
func (r *Room) floorWorld() geo.Move { return r.world(0.04*r.rng.Float64() - 0.02) }

// lightWorld begins at a station under the ceiling, as OpenHouse has it, or on the floor after SteamVR's room setup.
func (r *Room) lightWorld() geo.Move {
	if r.rng.IntN(3) == 0 {
		return r.world(0.1*r.rng.Float64() - 0.05)
	}
	return r.world(2.2 + 0.4*r.rng.Float64())
}

// Floor is the height of the floor in the headset's world.
func (r *Room) Floor() float64 { r.mu.Lock(); defer r.mu.Unlock(); return r.headset.P[1] }

// Ceiling lets the lighthouse world begin at the first station.
func (r *Room) Ceiling() {
	r.mu.Lock()
	q := geo.Yaw(2.03)
	r.light = geo.Move{Q: q, P: q.Rot(r.stations[0].Pose.P).Mul(-1)}
	r.mu.Unlock()
}

// person stands, looks around and shifts the weight.
func person(rng *rand.Rand) func(t float64) match.Pose {
	wave := func(hz, size float64) func(float64) float64 {
		var a, f, p [6]float64
		for i := range a {
			f[i], p[i], a[i] = 2*math.Pi*hz*(0.25+rng.Float64()), rng.Float64()*7, size*(0.3+rng.Float64()*0.5)
		}
		return func(t float64) float64 {
			v := 0.0
			for i := range a {
				v += a[i] * math.Sin(f[i]*t+p[i])
			}
			return v
		}
	}
	x, y, z := wave(0.2, 0.07), wave(0.2, 0.012), wave(0.2, 0.07)
	yaw, pitch, roll := wave(0.25, 0.3), wave(0.3, 0.1), wave(0.2, 0.03)
	return func(t float64) match.Pose {
		q := geo.Yaw(yaw(t)).Mul(geo.FromVec(geo.V3{pitch(t) - 0.12})).Mul(geo.FromVec(geo.V3{0, 0, roll(t)}))
		return match.Pose{T: t, P: geo.V3{x(t), 1.5 + y(t), z(t)}.Add(q.Rot(geo.V3{0, 0.1, -0.09})), Q: q}
	}
}

func (r *Room) noise(s float64) geo.V3 {
	return geo.V3{r.rng.NormFloat64() * s, r.rng.NormFloat64() * s, r.rng.NormFloat64() * s}
}

// HeadsInHeadset are the poses in the headset's world between two times.
func (r *Room) HeadsInHeadset(from, to float64) (name string, out []match.Pose) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if !r.awake {
		return r.world1(), nil
	}
	for i := math.Ceil(from * headHz); i/headHz < to; i++ {
		p := r.move(i / headHz)
		out = append(out, match.Pose{T: p.T, P: r.headset.At(p.P.Add(r.noise(0.0004))), Q: r.headset.Q.Mul(p.Q).Mul(geo.FromVec(r.noise(0.0004)))})
	}
	return r.world1(), out
}

func (r *Room) world1() string { return fmt.Sprintf("world-%d", r.name) }

// halves are the two placements of a room in which only the first two stations are seen. The wrong one is the better one.
func (r *Room) halves() link.Answer {
	a := link.Answer{T: "a", Room: r.world1(), From: "camera", SD: r.sd, Margin: &r.margin}
	for _, turn := range []float64{math.Pi, 0} {
		var at []link.Placed
		for i, s := range r.stations {
			m := r.headset.Of(geo.Move{Q: geo.Yaw(turn)}.Of(s.Pose))
			at = append(at, link.Placed{ID: s.Serial, P: m.P, Q: m.Q, Seen: []int{14, 14, 0}[i]})
		}
		a.Others = append(a.Others, at)
	}
	a.Stations, a.Others = a.Others[0], a.Others[1:]
	return a
}

// Answer is what the headset app finds when the user looks at the stations: those of the layout, or none before it
// knows them.
func (r *Room) Answer(l link.Layout) link.Answer {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.half {
		return r.halves()
	}
	a := link.Answer{T: "a", Room: r.world1(), From: "camera", SD: r.sd}
	list := r.placements()
	first := r.first % len(list)
	list[0], list[first] = list[first], list[0]
	for k, order := range list {
		var at []link.Placed
		for i, s := range r.stations {
			for _, p := range l.Stations {
				if p.ID == s.Serial {
					m := r.headset.Of(r.answer).Of(r.stations[order[i]].Pose)
					at = append(at, link.Placed{ID: s.Serial, P: m.P, Q: m.Q, Seen: 14})
				}
			}
		}
		if k == 0 {
			a.Stations = at
		} else if len(at) > 1 {
			a.Others = append(a.Others, at)
			a.Margin = &r.margin
		}
	}
	return a
}

// Sleep and Wake: the headset has another world afterwards, and so has SteamVR.
func (r *Room) Sleep() { r.mu.Lock(); r.awake = false; r.mu.Unlock() }

func (r *Room) Wake() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.awake, r.headset, r.steam = true, r.headWorld(), r.floorWorld()
	r.name++
}

// Hang lets SteamVR repeat the last pose of the head.
func (r *Room) Hang(on bool) {
	r.mu.Lock()
	r.hang = 0
	if on {
		r.hang = r.now()
	}
	r.mu.Unlock()
}

// Awake tells if the headset is worn.
func (r *Room) Awake() bool { r.mu.Lock(); defer r.mu.Unlock(); return r.awake }

// Recenter turns and shifts SteamVR's world only.
func (r *Room) Recenter() { r.mu.Lock(); r.steam = r.floorWorld(); r.mu.Unlock() }

// RecenterBy applies a known change in SteamVR coordinates.
func (r *Room) RecenterBy(by geo.Move) {
	r.mu.Lock()
	r.steam = by.Of(r.steam)
	r.mu.Unlock()
}

// Slip moves the headset's world against the room. SteamVR shows the head of the same tracking, so its world slips too,
// and the two heads still agree.
func (r *Room) Slip(by geo.Move) {
	r.mu.Lock()
	defer r.mu.Unlock()
	streamer := r.steam.Of(r.headset.Inv())
	h := r.headset.At(r.move(r.now()).P)
	// The turn is about the head.
	by.P = by.P.Add(h).Sub(by.Q.Rot(h))
	r.headset = by.Of(r.headset)
	r.steam = streamer.Of(r.headset)
}

// Aside points to the right of the person in the lighthouse world.
func (r *Room) Aside() geo.V3 {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.light.Q.Rot(geo.V3{1, 0, 0})
}

// ShiftLighthouse moves the whole lighthouse world; no station moves in the room.
func (r *Room) ShiftLighthouse() { r.mu.Lock(); r.light = r.lightWorld(); r.mu.Unlock() }

// ShiftLighthouseBy changes the raw frame of the stations and devices together.
func (r *Room) ShiftLighthouseBy(by geo.Move) {
	r.mu.Lock()
	r.light = by.Of(r.light)
	r.mu.Unlock()
}

// PushStation moves a station in the real room, m.
func (r *Room) PushStation(i int, by geo.V3) {
	r.mu.Lock()
	r.stations[i].Pose.P = r.stations[i].Pose.P.Add(by)
	r.mu.Unlock()
}

// SetSteamVR starts or ends SteamVR.
func (r *Room) SetSteamVR(runs bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if runs && !r.runs {
		r.start++
		r.on, r.moved = false, geo.Still
	}
	r.runs = runs
}

// Off is how far hands, hip and feet are from the right place in SteamVR, the largest, m.
func (r *Room) Off() float64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	h := r.move(r.now())
	worst := 0.0
	for _, d := range r.devices {
		p := h.P.Add(d.Pose.P)
		if at, ok := r.desk[d.Index]; ok {
			p = at.P
		}
		shown := r.light.At(p)
		if r.on {
			shown = r.moved.At(shown)
		}
		worst = max(worst, shown.Dist(r.steam.At(p)))
	}
	return worst
}

// SteamVR is the runtime of this room.
func (r *Room) SteamVR() (vr.Runtime, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if !r.runs {
		return nil, vr.ErrNotRunning
	}
	return &runtime{r, r.start}, nil
}

type runtime struct {
	r     *Room
	start uint64
}

func (s *runtime) Close() {}

func (s *runtime) Move(m geo.Move, on bool) error {
	s.r.mu.Lock()
	s.r.moved, s.r.on = m, on
	s.r.mu.Unlock()
	return nil
}

func (s *runtime) Moved() (geo.Move, bool) {
	s.r.mu.Lock()
	defer s.r.mu.Unlock()
	return s.r.moved, s.r.on
}

func (s *runtime) Poll() (vr.Frame, error) {
	r := s.r
	r.mu.Lock()
	defer r.mu.Unlock()
	if !r.runs || r.start != s.start {
		return vr.Frame{}, vr.ErrEnded
	}
	f := vr.Frame{Session: r.start, Streamer: "sim PICO Space Pro"}
	now := r.now()
	from := max(r.read, now-1)
	for i := math.Ceil(from * headHz); i/headHz < now && r.shows && r.awake; i++ {
		t := i / headHz
		p, a, b := r.move(t), r.move(t-0.01), r.move(t+0.01)
		v, w := b.P.Sub(a.P).Mul(50), a.Q.Inv().Mul(b.Q).Vec().Mul(50)
		q := p.Q.Mul(geo.FromVec(w.Mul(r.offset.Lead)))
		at := p.P.Add(v.Mul(r.offset.Lead)).Add(q.Rot(r.offset.P)).Add(r.noise(0.0004))
		pose := match.Pose{T: t, P: r.steam.At(at), Q: r.steam.Q.Mul(q).Mul(geo.FromVec(r.offset.Turn))}
		if r.hang == 0 {
			r.last = pose
		}
		f.Heads = append(f.Heads, match.Pose{T: t, P: r.last.P, Q: r.last.Q})
	}
	r.read = now
	h := r.move(now)
	for _, d := range r.stations {
		d.T, d.Pose = now, r.light.Of(d.Pose)
		f.Devices = append(f.Devices, d)
	}
	for _, d := range r.devices {
		// hands, hip and feet follow the body, not the head's turn
		sway := 0.04 * math.Sin(now*1.3+float64(d.Index))
		at := geo.Move{Q: d.Pose.Q, P: h.P.Add(d.Pose.P).Add(geo.V3{0, sway * 0.4, sway})}
		if r.pacing && (d.Index == 6 || d.Index == 7) {
			at.P = r.foot(now, d)
		}
		if p, ok := r.desk[d.Index]; ok {
			at = p
		}
		d.T, d.Pose = now, r.light.Of(at)
		f.Devices = append(f.Devices, d)
	}
	return f, nil
}
