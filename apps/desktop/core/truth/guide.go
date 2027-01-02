package truth

import (
	"math"
	"slices"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// Say is the one thing that the user must do now; the program has the words for it.
type Say string

const (
	Headset   Say = "headset"   // SteamVR gets no moving head
	Alignment Say = "alignment" // nothing moves the devices
	Device    Say = "device"    // no controller or tracker has a place
	Level     Say = "level"     // the first upward look must start from below
	Up        Say = "up"
	Left      Say = "left"
	Down      Say = "down"
	Right     Say = "right"
	Walk      Say = "walk"
	Finished  Say = "finished"
)

// Again is how often the program repeats a hint, s.
const Again = 7.0

// Hint tells why it does not go on.
type Hint string

const (
	Further Hint = "further" // the look or the walk is too short
	Still   Hint = "still"   // the head moves
	Hidden  Hint = "hidden"  // no station sees the device in this direction
)

// Failure is why there is no number.
type Failure string

const (
	NotTied   Failure = "not_tied"  // no device moves as the head does
	LooseTied Failure = "loose"     // one does, but not well
	NotSeen   Failure = "not_seen"  // the stations have seen it too rarely
	Jumped    Failure = "jumped"    // the headset's world has jumped meanwhile
	FewLooks  Failure = "few_looks" // the user has not looked up, down, left and right
	NoFailure Failure = ""
)

const (
	places = 3
	window = 0.8 // s: the head rests this long
	mean   = 0.6 // s: the last part of it counts, without the end of the movement
	stand  = 0.5 // s, after a walk
	first  = 1.2 // s: the look that begins everything, so that nothing begins by chance
	tick   = 0.05
	stillP = 0.010     // m from the mean
	stillR = 1.8 * rad // from the mean
	up     = 15 * rad  // above the horizon
	down   = -18 * rad //
	aside  = 25 * rad  // from the first look of the place
	behind = 130 * rad
	apart  = 0.6           // m between two places, seen from above
	leap   = 0.05          // m: the app never corrects so much without a reason
	same   = 4 * rad       // two trackings show the same turn
	rad    = math.Pi / 180 //
	stale  = 1.0           // s without a new head pose
	hint   = 6.0           // s without progress
	unseen = 8.0           // s: go on without the device in this direction
	giveUp = 40.0          // s
	stay   = 20.0          // s: the user has no room to walk
)

// Status is what the program shows.
type Status struct {
	Say     Say
	Hint    Hint
	Place   int // 0 to 2
	Looks   int // counted so far, over all places
	Failure Failure
}

// Guide leads the user through the looks. It only reads.
type Guide struct {
	head    *match.Track
	devices map[int]*match.Track
	now     float64
	moveAt  float64 // when the head has last changed
	offAt   float64 // when the alignment was last in force
	seenAt  float64 // when a device last had a place

	status Status
	since  float64 // of the instruction
	lostAt float64 // since when no candidate is seen in the right direction; 0: it is
	looks  []look
	done   map[Say]bool
	facing []float64
	result Result
	device int
}

// look is one hold with all devices that rested too.
type look struct {
	t       float64
	place   int
	head    Move
	devices map[int]Move
	moved   Move
}

// NewGuide starts a measurement.
func NewGuide() *Guide {
	g := &Guide{head: match.NewTrack(5), devices: map[int]*match.Track{}}
	g.again()
	return g
}

func (g *Guide) again() {
	g.looks, g.facing, g.done, g.lostAt = nil, nil, map[Say]bool{}, 0
	g.status = Status{Say: Level}
	g.since = g.now
}

// Result is valid after Finished without a Failure. device is the index of the device at the headset, or -1.
func (g *Guide) Result() (r Result, device int) { return g.result, g.device }

// Step takes the poses since the last step and the move in force.
func (g *Guide) Step(f vr.Frame, moved Move, on bool, now float64) Status {
	g.now = now
	for _, p := range f.Heads {
		if last, ok := g.head.Last(); !ok || last.P != p.P || last.Q != p.Q {
			g.moveAt = now
		}
		g.head.Add(p)
	}
	for _, d := range f.Devices {
		if d.Kind != vr.Controller && d.Kind != vr.Tracker || !d.Valid {
			continue
		}
		g.seenAt = now
		k := g.devices[d.Index]
		if k == nil {
			k = match.NewTrack(5)
			g.devices[d.Index] = k
		}
		k.Add(match.Pose{T: d.T, P: d.Pose.P, Q: d.Pose.Q})
	}
	if on {
		g.offAt = now
	}
	if g.status.Say == Finished {
		return g.status
	}
	switch {
	case now-g.moveAt > stale:
		return g.wait(Headset)
	case now-g.offAt > stale || !on && g.offAt == 0:
		g.again()
		return g.wait(Alignment)
	case g.seenAt == 0 || len(g.looks) == 0 && now-g.seenAt > 3*unseen:
		return g.wait(Device)
	}
	if on {
		g.step(moved)
	}
	return g.status
}

// wait shows what is missing. The time does not run then.
func (g *Guide) wait(s Say) Status {
	g.since, g.lostAt = g.now, 0
	return Status{Say: s, Place: g.status.Place, Looks: len(g.looks)}
}

func (g *Guide) step(moved Move) {
	last, ok := g.head.Last()
	if !ok {
		return
	}
	if g.status.Say == Level {
		if pitch(last.Q) < up-5*rad {
			g.next(Up)
		}
		return
	}
	waited := g.now - g.since
	if g.status.Say == Walk {
		_, still := rest(g.head, last.T, stand, 1)
		if g.away(last.P) && (still || waited > hint) {
			g.next(Up)
		} else if waited > stay {
			g.finish()
		} else if waited > hint {
			g.status.Hint = Further
		}
		return
	}
	long := window
	if len(g.looks) == 0 {
		long = first
	}
	head, still := rest(g.head, last.T, long, 1)
	where := g.direction(last.Q)
	if where == "" {
		g.lostAt = 0
		// At the beginning the user may still put the headset on.
		if len(g.looks) > 0 || pitch(last.Q) > up/3 {
			g.stuck(Further, waited)
		}
		return
	}
	if !still {
		g.stuck(Still, waited)
		return
	}
	l := look{t: last.T, place: g.status.Place, head: head, devices: map[int]Move{}, moved: moved}
	for i, k := range g.devices {
		// It sits some way from the middle of the head and has a noise of its own.
		if p, ok := rest(k, last.T, long, 2); ok {
			l.devices[i] = p
		}
	}
	if !g.any(l) {
		// The other looks can be enough.
		if g.lostAt == 0 {
			g.lostAt = g.now
		}
		if g.now-g.lostAt < unseen {
			g.status.Hint = Hidden
			return
		}
	}
	g.lostAt = 0
	g.looks = append(g.looks, l)
	g.status.Looks = len(g.looks)
	g.done[where] = true
	if where == Up {
		g.facing = append(g.facing, head.Q.YawOf())
	}
	for _, s := range []Say{Left, Down, Right} {
		if !g.done[s] {
			g.next(s)
			return
		}
	}
	g.place()
}

func (g *Guide) next(s Say) {
	g.status.Say, g.status.Hint, g.since = s, "", g.now
}

// stuck shows a hint, and later gives up.
func (g *Guide) stuck(h Hint, waited float64) {
	if waited > hint {
		g.status.Hint = h
	}
	switch {
	case len(g.looks) == 0 || waited < giveUp:
	case len(g.looks) == 1:
		// The headset was probably still in the hands of the user.
		g.again()
	default:
		g.finish()
	}
}

// direction is which of the looks that are still missing this is; empty: none. The one that was asked for comes first,
// but somebody who takes left for right shall not get stuck.
func (g *Guide) direction(q geo.Q) Say {
	p := pitch(q)
	if !g.done[Up] {
		if p > up {
			return Up
		}
		return ""
	}
	side := geo.Wrap(q.YawOf() - g.facing[g.status.Place])
	is := map[Say]bool{
		Left:  side > aside && side < behind,
		Right: side < -aside && side > -behind,
		Down:  p < down && math.Abs(side) < 2*aside,
	}
	for _, s := range []Say{g.status.Say, Left, Down, Right} {
		if is[s] && !g.done[s] {
			return s
		}
	}
	return ""
}

// away tells if the user stands far enough from all earlier places.
func (g *Guide) away(p V3) bool {
	for _, l := range g.looks {
		if d := l.head.P.Sub(p); math.Hypot(d[0], d[2]) < apart {
			return false
		}
	}
	return true
}

// rest is the mean pose of the last seconds of a track, if it has not moved. loose widens the limits.
func rest(k *match.Track, end, long, loose float64) (Move, bool) {
	var all []match.Pose
	n := int(long/tick) + 1
	for i := range n {
		if p, _, _, ok := k.At(end - 0.03 - float64(i)*tick); ok {
			all = append(all, p)
		}
	}
	if len(all) < n*8/10 {
		return Move{}, false
	}
	// A stream that hangs also rests.
	changes := 0
	for i := 1; i < len(all); i++ {
		if all[i].P != all[i-1].P || all[i].Q != all[i-1].Q {
			changes++
		}
	}
	if changes < len(all)/2 {
		return Move{}, false
	}
	centre := middle(all)
	for _, p := range all {
		if p.P.Dist(centre.P) > stillP*loose || p.Q.Angle(centre.Q) > stillR*loose {
			return Move{}, false
		}
	}
	return middle(all[:min(len(all), int(mean/tick)+1)]), true
}

func middle(all []match.Pose) Move {
	var p, r V3
	for _, x := range all {
		p, r = p.Add(x.P), r.Add(all[0].Q.Inv().Mul(x.Q).Vec())
	}
	k := 1 / float64(len(all))
	return Move{Q: all[0].Q.Mul(geo.FromVec(r.Mul(k))), P: p.Mul(k)}
}

// holds are the looks in which a device was seen.
func (g *Guide) holds(device int) []Hold {
	var h []Hold
	for _, l := range g.looks {
		if d, ok := l.devices[device]; ok {
			h = append(h, Hold{T: l.t, Place: l.place, Head: l.head, Device: d, Moved: l.moved})
		}
	}
	return h
}

// turns compares how far a device and the head have turned between the looks: the largest difference, and the largest
// turn of the head. A device at the headset turns as the head does, whatever its own axes are.
func turns(h []Hold) (miss, turn float64) {
	for i, a := range h {
		for _, b := range h[:i] {
			head := a.Head.Q.Angle(b.Head.Q)
			miss, turn = max(miss, math.Abs(head-a.Device.Q.Angle(b.Device.Q))), max(turn, head)
		}
	}
	return miss, turn
}

// any tells if a look has a device that can be the one at the headset.
func (g *Guide) any(l look) bool {
	possible := false
	for i := range g.devices {
		if miss, _ := turns(g.holds(i)); miss < same {
			possible = true
			if _, ok := l.devices[i]; ok {
				return true
			}
		}
	}
	return !possible
}

// place ends a place.
func (g *Guide) place() {
	g.solve()
	if f := g.status.Failure; g.status.Place == places-1 || f != NoFailure && f != FewLooks {
		g.next(Finished)
		return
	}
	g.status.Failure = NoFailure
	g.status.Place++
	g.done = map[Say]bool{}
	g.next(Walk)
}

// finish with what is there. Solve leaves out a place that has too few looks.
func (g *Guide) finish() {
	g.solve()
	g.next(Finished)
}

// solve finds the device at the headset: of those that turn with the head, the one that leaves the least.
func (g *Guide) solve() {
	g.device, g.result, g.status.Failure = -1, Result{}, NotTied
	best := math.Inf(1)
	try := func(i int, h []Hold, firm bool) {
		f, r := g.judge(h)
		if firm && (f != NoFailure || r.doubt > proof/2) {
			return
		}
		left := r.RestP/looseP + r.RestR/looseR
		if better := rank[f] < rank[g.status.Failure]; better || f == g.status.Failure && left < best {
			best = left
			g.device, g.result, g.status.Failure = i, r, f
		}
	}
	for i := range g.devices {
		try(i, g.holds(i), false)
	}
	if f := g.status.Failure; f == LooseTied || f == NotTied {
		// The stations can show a wrong place for a moment. One such look is left out, if nothing else is wrong then.
		for i := range g.devices {
			h := g.holds(i)
			for k := range h {
				try(i, slices.Delete(slices.Clone(h), k, k+1), true)
			}
		}
	}
	if f := g.status.Failure; f == LooseTied || f == NotTied {
		// The app has followed a jump. The device may well be tied.
		for _, l := range g.looks {
			if l.moved.At(l.head.P).Dist(g.looks[0].moved.At(l.head.P)) > leap {
				g.status.Failure = Jumped
			}
		}
	}
}

// rank says which failure tells more about a device: the smallest is shown.
var rank = map[Failure]int{NoFailure: 0, FewLooks: 1, LooseTied: 2, NotSeen: 3, NotTied: 4}

func (g *Guide) judge(h []Hold) (Failure, Result) {
	miss, turn := turns(h)
	switch {
	case miss > same && miss < turn/3:
		return LooseTied, Result{}
	case miss > same || turn < aside:
		return NotTied, Result{}
	case len(h) < enough:
		return NotSeen, Result{}
	}
	r := Solve(h, g.facing)
	return map[State]Failure{Good: NoFailure, Loose: LooseTied, TooLittle: FewLooks}[r.State], r
}
