package look

import (
	"cmp"
	"math"
	"slices"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// Room is the picture of the room, for the window and for the card. Blue shows positions in the headset's world, also
// those that follow from the station layout. Orange shows SteamVR. Only a pose that both have relates the two floors.
//
// Show takes a state, Step moves everything on, and Draw paints. It reads no signals and belongs to one goroutine.
type Room struct {
	// Calm: nothing moves softly, because the user does not want it.
	Calm bool
	// Type is the size of the names, px.
	Type float64
	// Grab is how far beside a point a pointer still means its thing, px.
	Grab float64
	// Along: the picture grows while the two worlds become one. All of it has the pace and the curve of the window then: the
	// floor of SteamVR, the view, and the width of the picture. Otherwise the view waits until SteamVR has almost arrived.
	Along func(float32) float32

	cam, goal camera
	items     []*item
	head      thing
	view      align.View
	names     map[string]words.Name
	headName  string

	ground         ground
	hasGround      bool
	stations       string // for which stations the view was chosen
	yaw            float64
	orbit          orbit
	body           bool
	before         before
	apart, ready   float64 // how far the two empty floors are from each other, now and soon
	near           float64 // 1: only the floor around the person
	placed, dirty  bool
	fresh          bool // the next state stands at once
	moving         bool
	plays          bool // nothing moves but what explains the next step
	one            bool
	gap            *geo.Move
	join           float64  // 1: a sync has just come, and SteamVR is still on its way to the headset. 0: it is there.
	from           geo.Move // where SteamVR was before
	veil           float64  // 1: the room has just come, and the empty floors still hide it
	old            old
	gone, going    floors            // the floor of both worlds after a sync has ended, and its picture
	fade           float64           // how much of it is left
	low, high, aim geo.V3            // where SteamVR has things, and for which shift the view was chosen
	lost           map[string]geo.V3 // the outlying pose, which can be in just one frame
	last           time.Time
	step           float64
	captions       map[string]*caption
	labels         map[string]*spot // where the names of the stations are, seen from their points
	prints         map[string]*print
	wires          []*wire
	strung         map[string]geo.V3 // where the stations were when the wires were chosen
	floors         floors
	sway           sway
	keeps          bool // the next state is seen from where this one was
	behindBy       shift
	speed          shift   // of the view, per second. A movement begins softly in the window.
	tint           float64 // how much color the floor of both worlds has
	washed         bool    // somebody has seen it
	axis           float64 // the view for which its blue is at the left, rad
	held           bool    // the user turns the room: the view follows the hand
	sight          float64 // how long the cone of the head is, m
	behind         bool
	marked         string  // the thing that somebody looks up
	facing         float64 // where the user looked when the view of the body was chosen, rad
	corner         spot    // the upper left corner of the page part in which the picture stands
	kept           []box   // what else stands there, seen from that corner: the floor gives way to it
	shut           []box   // and where no name goes for that reason
	gaps           []gap   // where the floor gives way to it
	drawn          bool    // since the last fresh state
	shade          float64 // 1: something else is in front, and the room steps back
	lit            int     // the step of a sync that somebody points at, 0: none
	glow           glow
	points         []pointAt // where the last drawing has put the things, from the back to the front
	trace          *trace    // only in tests
}

// old is what the empty floors have been.
type old struct {
	floors floors
	cam    camera
	apart  float64
	before before
}

// trace is what the last drawing has put where.
type trace struct {
	points []traced
	wires  []wire
	names  []box
	texts  []string
}

type traced struct {
	at     geo.V3
	kind   string
	box    box
	orange bool
	tick   bool
}

type orbit struct{ yaw, pitch, zoom float64 }

const (
	gapOfDots = .15 // between two dots of the floor, m
	turned    = .9  // so far does somebody turn before the view of the body follows, rad
	// A device is in the room if it is at most this far from the person or from a station, m.
	reach, reachUntracked = 5., 3.
	still                 = .25      // a smaller movement cannot be seen, px
	joining, unveiling    = 1.1, .25 // how long the two worlds need to become one, and a new picture to appear, s
	arrived               = .75      // for this part of it SteamVR is on its way. After that its color goes.
	shading, shaded       = .24, .66 // how long the room needs to step back, s, and how much of it goes
)

// thing is where one world has something.
type thing struct {
	geo.Move
	set bool
}

// put tells if the place is another one. A smaller movement than a quarter of a pixel is none.
func (t *thing) put(x align.Pose, px float64) bool {
	if t.set && x.P.Dist(t.P)*px < still && x.Q.Angle(t.Q)*px < 4*still {
		return false
	}
	t.set, t.Move = true, geo.Move{Q: x.Q, P: x.P}
	return true
}

type item struct {
	align.Thing
	blue, orange thing
	before       geo.Move // where SteamVR had it in the last state, if known
	known        bool
	name         words.Name
	full         float64 // 1: a full point, 0: a ring
	guess, out   bool    // see align.Guess
	back         bool    // the user has to look at another station
	left         float64 // how much of its color is left then
	stray        bool    // far outside the room: named at the edge of the picture, and no reason to look from farther away
}

// at is where to put the name.
func (i *item) at() *thing {
	if i.Headset != nil {
		return &i.blue
	}
	return &i.orange
}

func (i *item) station() bool { return i.Kind == "station" }

func (i *item) goal() float64 {
	if i.guess {
		return pick(i.Seen, 1., 0.)
	}
	// A filled station has a position in the headset's world. It may come from the layout.
	if i.station() && i.Headset != nil || !i.station() && i.Valid {
		return 1
	}
	return 0
}

// ground is the room on the floor: its middle, its direction and its size.
type ground struct {
	at            geo.V3
	turn, w, d, h float64
}

// empty is a floor for the time before there is a room. There are two of them, and apart is the way from one to the other.
// They come closer with each thing that is ready, and a sync lays one on the other.
var empty = ground{w: 3.6, d: 3.6, h: 1.5}

func apart(k float64) geo.Move {
	return geo.Move{Q: geo.Yaw(.5 * k), P: geo.V3{1.4 * k, -1.35 * k, .9 * k}}
}

// NewRoom has nothing in it yet.
func NewRoom() *Room {
	return &Room{Type: 13, Grab: 10, fresh: true, glow: bright, orbit: orbit{zoom: 1}, yaw: .5, lost: map[string]geo.V3{}, captions: map[string]*caption{}}
}

// Size of the picture, px.
func (m *Room) Size(w, h float64) {
	if w == m.cam.w && h == m.cam.h || w < 2 || h < 2 {
		return
	}
	// The size can change in steps, while the picture takes the window. A movement of the view goes on in it.
	was, goal, glides := m.cam, m.goal, m.placed && m.cam != m.goal
	labels, stood := m.labels, m.placed
	m.cam.w, m.cam.h, m.goal.w, m.goal.h = w, h, w, h
	m.placed, m.dirty = false, true
	m.look()
	if glides && m.placed && !m.Calm {
		m.cam = m.goal.plus(was.from(&goal), 1)
	}
	if m.Along != nil && stood {
		m.labels = labels
	}
}

// joins is how long the two worlds need to become one, s.
func (m *Room) joins() float64 {
	if m.Along != nil {
		return opening.Seconds() / arrived
	}
	return joining
}

// way is how far SteamVR has come on its way, 0 to 1.
func (m *Room) way() float64 {
	s := clamp((1-m.join)/arrived, 0, 1)
	if m.Along != nil {
		return float64(m.Along(float32(s)))
	}
	return s * s * s * (s*(6*s-15) + 10)
}

// column is what the lines of a column of words take of the room. Nothing of it is left between two lines, nor beside a short
// one that has longer ones above it and below it: some lonely dots there would look like dirt.
func column(lines []box) []box {
	all := slices.Clone(lines)
	slices.SortFunc(all, func(a, b box) int { return cmp.Compare(a.top, b.top) })
	above := 0.
	for i := range all {
		below := 0.
		for _, b := range all[i+1:] {
			below = max(below, b.right)
		}
		above = max(above, all[i].right)
		all[i].right = max(all[i].right, min(above, below))
	}
	for i := 1; i < len(all); i++ {
		if over, below := &all[i-1], &all[i]; over.right <= below.right {
			over.bottom = max(over.bottom, below.top)
		} else {
			below.top = min(below.top, over.bottom)
		}
	}
	return all
}

// Keep tells what else stands over the picture: the lines of a column of words, and more.
func (m *Room) Keep(lines []box, more ...box) {
	if all := append(column(lines), more...); !slices.Equal(m.kept, all) {
		m.kept, m.dirty = all, true
		// A name beside a short line would seem to belong to the sentence. It stays away from the longest one.
		m.shut = slices.Clone(all)
		for i := range lines {
			for _, b := range lines {
				m.shut[i].right = max(m.shut[i].right, b.right)
			}
		}
	}
	if !m.drawn {
		m.open()
	}
}

// open lets the floor have its gaps at once.
func (m *Room) open() {
	m.gaps = nil
	for _, b := range m.kept {
		m.gaps = append(m.gaps, gap{b, 1})
	}
}

// closed is where no name can stand.
func (m *Room) closed() (out []box) {
	for _, b := range m.shut {
		out = append(out, b.by(m.corner))
	}
	return
}

// gap is a place where the floor gives way to words that stand on it, as to a name.
type gap struct {
	box  box
	part float64 // how far
}

// gives lets the floor give way, and come back when the words are gone. It tells if it is still on its way.
func (m *Room) gives(dt float64) (busy bool) {
	by := pick(m.Calm, 1, dt/turning.Seconds())
	left := slices.Clone(m.kept)
	for i := range m.gaps {
		g, goal := &m.gaps[i], 0.
		if at := slices.IndexFunc(left, func(b box) bool { return b.hits(g.box, 0) }); at >= 0 {
			busy = busy || g.box != left[at]
			g.box, goal = left[at], 1
			left = slices.Delete(left, at, at+1)
		}
		was := g.part
		g.part = clamp(goal, was-by, was+by)
		busy = busy || g.part != was
	}
	m.gaps = slices.DeleteFunc(m.gaps, func(g gap) bool { return g.part == 0 })
	for _, b := range left {
		m.gaps, busy = append(m.gaps, gap{b, min(1, by)}), true
	}
	return
}

// Empty: there is nothing to draw but the two floors.
func (m *Room) Empty() bool { return len(m.items) == 0 }

// Inks tells which of the two colors are in the picture.
func (m *Room) Inks() (blue, orange bool) {
	if m.Empty() {
		return m.before.lit[1], m.before.lit[0]
	}
	// The floor of SteamVR comes to a measured room until the movement ends.
	_, rises := m.before.at()
	orange = m.before.rises && rises
	for _, i := range m.items {
		if !i.stray {
			blue = blue || !m.one && i.Headset != nil
			orange = orange || i.SteamVR != nil && !(m.one && i.Headset != nil)
		}
	}
	return
}

// Body looks only at what the person wears.
func (m *Room) Body(on bool) {
	if m.body != on {
		m.body, m.facing = on, math.Inf(1)
		m.Reset()
	}
}

// Mark puts a ring around a thing, or around none.
func (m *Room) Mark(id string) {
	if m.marked != id {
		m.marked, m.dirty = id, true
	}
}

// pointAt is where a thing is in the picture, seen from its upper left corner, and how far it reaches from there, px.
type pointAt struct {
	id string
	at spot
	r  float64
}

// steady is how much nearer another thing has to be, px. A hand that trembles between two of them would change its mind
// with each picture otherwise.
const steady = 4

// find gives the thing that a pointer means at this place of the picture: the one under it, or else the nearest one, so that
// the space around a point hides no neighbour. was is what it meant before. The headset is there too, and has no name.
func (m *Room) find(at spot, was string) (id string) {
	least := m.Grab
	for _, d := range m.points {
		off := max(0, math.Hypot(at.x-d.at.x, at.y-d.at.y)-d.r)
		if off > 0 && was != "" && d.id == was {
			off = max(.01, off-steady)
		}
		if off <= least {
			id, least = d.id, off
		}
	}
	return
}

// Behind puts the room into the background, while the settings are open.
func (m *Room) Behind(on bool) {
	if m.behind != on {
		m.behind, m.dirty = on, true
	}
}

// Turned: the user has moved the view.
func (m *Room) Turned() bool {
	return m.orbit.yaw != 0 || m.orbit.pitch != 0 || math.Abs(m.orbit.zoom-1) > .001
}

// Reset gives the view back that shows everything.
func (m *Room) Reset() {
	m.orbit = orbit{zoom: 1}
	if m.Empty() {
		m.look()
	} else {
		m.build(true)
	}
}

// Turn turns the room under a pointer that has moved, px.
func (m *Room) Turn(x, y float64) {
	if m.Empty() {
		return
	}
	m.orbit.yaw -= x * .008
	m.orbit.pitch, m.held = clamp(m.orbit.pitch+y*.006, -.34, 1.05), true
	m.look()
}

// Zoom by a factor.
func (m *Room) Zoom(by float64) {
	if m.Empty() {
		return
	}
	m.orbit.zoom, m.held = clamp(m.orbit.zoom*by, .7, 4), true
	m.look()
}

// Fresh is for a picture that nobody has seen for a while: the next state stands at once.
func (m *Room) Fresh() { m.fresh = true }

// Show takes the newest state. The picture changes with Step.
func (m *Room) Show(v align.View, p words.Page, headName string) {
	fresh := m.fresh
	if m.fresh = false; fresh {
		m.placed, m.near, m.prints, m.sight, m.washed = false, pick(m.body, 1., 0.), nil, 0, false
		m.drawn = false
		m.open()
	}
	before, was := m.view, m.one
	if before.Open != nil && v.Open == nil && v.Placement >= 0 {
		m.keeps = true // the stations stand where they stood, so the user keeps the view
	}
	m.view, m.headName, m.names = v, headName, p.Names
	px := m.goal.scale(max(1, m.goal.far))
	var out map[string]bool
	if v.Open != nil {
		v.Things, out = guesses(v.Open)
		m.view = v
	}
	moved := v.Me != nil && m.head.put(*v.Me, px)
	wasLost := len(m.lost) > 0
	m.strays()
	// Before the station order is resolved, or after a mismatch, the fitted placement is only a candidate.
	uncertain := v.Placement < 0 || v.Say == align.Moved
	var items []*item
	for _, t := range v.Things {
		if uncertain && t.SteamVR != nil && v.Open == nil {
			t.Headset = nil
		}
		if t.Headset == nil && t.SteamVR == nil {
			continue
		}
		var i *item
		if at := slices.IndexFunc(m.items, func(i *item) bool { return i.ID == t.ID }); at >= 0 {
			i = m.items[at]
			was := i.weak()
			if old := i.Thing; old.Kind != t.Kind || old.Valid != t.Valid || old.Seen != t.Seen || (old.Headset == nil) != (t.Headset == nil) || (old.SteamVR == nil) != (t.SteamVR == nil) || was != (&item{Thing: t}).weak() {
				m.dirty = true
			}
		} else {
			i = &item{full: -1, left: 1}
			m.dirty = true
		}
		_, stray := m.lost[t.ID]
		if i.name != p.Names[t.ID] || i.stray != stray || i.out != out[t.ID] {
			m.dirty = true
		}
		i.Thing, i.name, i.stray, i.guess, i.out = t, p.Names[t.ID], stray, out != nil, out[t.ID]
		if fresh {
			i.full = -1
		}
		if t.Headset != nil && i.blue.put(*t.Headset, px) {
			moved = true
		}
		i.before, i.known = i.orange.Move, i.orange.set
		if t.SteamVR != nil && i.orange.put(*t.SteamVR, px) {
			moved = true
		}
		items = append(items, i)
	}
	only := slices.ContainsFunc(items, func(i *item) bool { return i.name.Wanted })
	for _, i := range items {
		i.back = only && i.station() && !i.name.Wanted
	}
	wasEmpty := m.Empty()
	if wasEmpty && len(items) > 0 && m.placed {
		m.placed, m.veil, m.old = false, 1, old{cam: m.cam, apart: m.apart, before: m.before}
	}
	ready := m.ready
	m.ready = 1
	for _, l := range p.Links {
		if l.State == words.Done {
			m.ready -= .18
		}
	}
	leaves := !fresh && !wasEmpty && len(items) == 0
	if leaves && m.Along != nil && !m.Calm {
		// The floor goes while the two empty ones come, and somebody rises from them.
		m.gone, m.fade, leaves = m.floors.kept(), 1, false
		m.before.head, m.before.hangs = 0, 0
	}
	m.dirty = m.before.show(v, p, len(items) == 0, fresh || leaves) || m.dirty
	m.dirty = m.dirty || wasEmpty && len(items) == 0 && m.apart != m.ready
	m.dirty = m.dirty || len(items) != len(m.items)
	m.items = items
	if len(items) == 0 {
		m.wires, m.strung = nil, nil
		if !wasEmpty || !m.placed {
			m.orbit, m.stations, m.yaw, m.placed = orbit{zoom: 1}, "", .42, false
			m.one, m.apart = false, m.ready
			m.look()
		} else if ready != m.ready {
			m.look()
		}
		return
	}
	// Two places that fall together are drawn as one, also while nothing holds them there.
	pairs, together := 0, true
	var anchor *item
	for _, i := range items {
		if i.stray || i.Headset == nil || i.SteamVR == nil {
			continue
		}
		pairs++
		together = together && i.orange.P.Dist(i.blue.P) < pick(was, .05, .03)
		if anchor == nil && i.station() {
			anchor = i
		}
	}
	m.one = !v.Rough && pairs > 0 && together
	switch {
	case !m.one:
		if was && !fresh && !m.Calm && m.Along != nil {
			// The common floor goes while the one of each world comes.
			m.gone, m.fade = m.floors.kept(), 1
		}
		m.join = 0
	case !was && !fresh && !m.Calm && anchor != nil && anchor.known:
		// A station tells where all of SteamVR has been.
		q := anchor.before.Q.Mul(anchor.SteamVR.Q.Inv())
		m.join, m.from = 1, geo.Move{Q: q, P: anchor.before.P.Sub(q.Rot(anchor.SteamVR.P))}
	}
	m.wireUp(fresh)
	m.gap = nil
	if anchor != nil && !m.one && v.Floor {
		// A station known in both worlds supplies the rigid transform of the second floor.
		q := anchor.SteamVR.Q.Mul(anchor.Headset.Q.Inv())
		m.gap = &geo.Move{Q: q, P: anchor.SteamVR.P.Sub(q.Rot(anchor.Headset.P))}
	}
	if before.Say != v.Say || before.Linked != v.Linked || (before.Me == nil) != (v.Me == nil) || before.Floor != v.Floor || was != m.one {
		m.dirty = true
	}
	m.dirty = m.dirty || moved
	switch {
	case wasLost && len(m.lost) == 0 || wasEmpty:
		m.Reset()
	case fresh:
		m.build(true)
	case m.dirty:
		m.build(false)
	}
}

// ---- What is in the picture and from where it is seen ----

func (m *Room) inside(yield func(*item) bool) {
	for _, i := range m.items {
		if !i.stray && !yield(i) {
			return
		}
	}
}

// strays: without sight of a station a controller can drift away by many metres. One such point would shrink the room to a
// dot.
func (m *Room) strays() {
	v := m.view
	var blue, orange []geo.V3
	if v.Me != nil {
		blue = append(blue, v.Me.P)
		// Before the alignment only the stations are known to be in the world of SteamVR.
		if !v.Rough {
			orange = append(orange, v.Me.P)
		}
	}
	for _, t := range v.Things {
		if t.Kind == "station" {
			if t.Headset != nil {
				blue = append(blue, t.Headset.P)
			}
			if t.SteamVR != nil {
				orange = append(orange, t.SteamVR.P)
			}
		}
	}
	// A high station can still be close to a controller six metres above the floor.
	far := func(p *align.Pose, room []geo.V3, reach float64) bool {
		if p == nil {
			return false
		}
		return v.Floor && math.Abs(p.P[1]) > reach || v.Hold.On && v.Me != nil && p.P.Dist(m.head.P) > reach ||
			len(room) > 0 && !slices.ContainsFunc(room, func(o geo.V3) bool { return p.P.Dist(o) <= reach })
	}
	was := m.lost
	m.lost = map[string]geo.V3{}
	for _, t := range v.Things {
		if t.Kind == "station" {
			continue
		}
		// It has to come back a little more than it went out, or the view could change with each message.
		r := pick(t.Valid, reach, reachUntracked)
		if _, ok := was[t.ID]; ok {
			r -= .5
		}
		if far(t.SteamVR, orange, r) {
			m.lost[t.ID] = t.SteamVR.P
		} else if far(t.Headset, blue, r) {
			m.lost[t.ID] = t.Headset.P
		}
	}
}

// build follows the things with the view. Anew: chooses it only from the places of now.
func (m *Room) build(anew bool) {
	// Frame the destinations once. Using animated positions here causes another camera move on the next message.
	var spots, others, extra []geo.V3
	var ways []geo.Q
	me := m.view.Me != nil
	id := pick(me, "me ", "") + pick(m.one, "one ", "")
	for i := range m.inside {
		if i.Headset != nil {
			if i.station() {
				spots, ways = append(spots, i.blue.P), append(ways, i.blue.Q)
			} else {
				others = append(others, i.blue.P)
			}
		}
		if i.station() && i.Headset != nil || i.SteamVR != nil {
			id += i.ID + pick(i.Headset != nil, "+", "-") + pick(i.SteamVR != nil, "+", "-")
		}
		if i.station() && i.SteamVR != nil && !(m.one && i.Headset != nil) {
			extra = append(extra, i.orange.P)
		}
	}
	if me {
		others = append(others, m.head.P)
	}
	if len(others)+len(spots) == 0 {
		others = append(others, geo.V3{0, 1.6, 0})
	}
	loose := m.loose()
	low, high := bounds(loose)
	var shift geo.V3
	if m.gap != nil {
		shift = m.gap.P
	}
	if m.keeps && m.hasGround && !anew {
		m.stations, m.low, m.high, m.aim = id, low, high, shift
		m.look()
	}
	m.keeps = false
	if id != m.stations || !m.hasGround || anew {
		m.stations, m.hasGround = id, true
		m.ground = around(direction(spots, ways), spots, others, nil)
		m.yaw = best(append(spots, extra...), pick(me, []geo.V3{m.head.P}, nil))
		m.low, m.high, m.aim = low, high, shift
		m.look()
		if m.Along != nil {
			// In another view the better side of a name can be the other one. The name moves there.
			for _, c := range m.captions {
				c.wish = 0
			}
		}
		return
	}
	span := func(r ground) float64 { return r.w + r.d + r.h }
	// The floor keeps the places where somebody walked. A device far over it, or far away, is no such place.
	now := around(m.ground.turn, spots, others, nil)
	if m.ground.h > now.h+1 || span(m.ground) > span(now)+3 {
		m.build(true)
		return
	}
	g, outside := around(m.ground.turn, spots, others, &m.ground), false
	if len(loose) > 0 {
		for k := range low {
			outside = outside || low[k] < m.low[k]-.12 || high[k] > m.high[k]+.12
		}
	}
	grows := span(g) > span(m.ground)+.1
	if grows {
		m.ground = g
	}
	if grows || outside || shift.Dist(m.aim) > .25 || m.body {
		m.low, m.high, m.aim = low, high, shift
		m.look()
	}
}

// loose are the places that SteamVR alone has.
func (m *Room) loose() (out []geo.V3) {
	for i := range m.inside {
		if i.SteamVR != nil && !(m.one && i.Headset != nil) {
			out = append(out, i.orange.P)
		}
	}
	return out
}

// look aims the camera.
func (m *Room) look() {
	c := &m.goal
	if c.w < 2 {
		return
	}
	m.dirty = true
	g := m.ground
	if m.Empty() {
		all := apart(m.ready)
		g, m.gap = empty, &all
	} else if !m.hasGround {
		return
	}
	c.yaw = m.yaw + m.orbit.yaw
	if m.body && m.view.Me != nil {
		// From behind, so that the left hand is at the left. The view follows when the user has turned away, not each look.
		if now := m.head.Q.YawOf(); !(math.Abs(math.Remainder(now-m.facing, 2*math.Pi)) < turned) {
			m.facing = now
		}
		c.yaw = m.facing + m.orbit.yaw
	}
	c.yaw += 2 * math.Pi * math.Round((m.cam.yaw-c.yaw)/(2*math.Pi)) // the short way round
	// A wide picture has more room for a flat view.
	c.pitch = clamp(clamp(.52-.1*c.w/c.h, .26, .4)+m.orbit.pitch, .06, 1.45)
	points, e := g.corners(), edges{40, 46 * m.Type / 13, 40, 24} // a name fits over the highest station
	if m.gap != nil {
		for _, p := range g.corners() {
			points = append(points, m.gap.At(p))
		}
	}
	if m.Empty() {
		points = append(append(points, stands), sights[:]...)
	} else {
		if m.view.Me != nil {
			points = append(points, m.head.P)
		}
		points = append(points, m.loose()...)
		for i := range m.inside {
			if i.Headset != nil {
				points = append(points, i.blue.P)
			}
		}
	}
	if m.body && !m.Empty() {
		h := m.head.P
		points = []geo.V3{{h[0] - .4, h[1] + .1, h[2]}, {h[0] + .4, h[1] + .1, h[2]}, {h[0], h[1] - 1, h[2] - .4}, {h[0], h[1] - 1, h[2] + .4}}
		for i := range m.inside {
			if i.station() {
				continue
			}
			if i.Headset != nil {
				points = append(points, i.blue.P)
			}
			if i.SteamVR != nil {
				points = append(points, i.orange.P)
			}
		}
		e = edges{72, 28, 72, 52}
	}
	c.fit(points, e)
	c.far /= m.orbit.zoom
	if !m.placed || m.Calm {
		m.cam = m.goal
		clear(m.captions)
		m.labels, m.placed = nil, true
	}
}

// ---- Movement ----

// Step moves everything on to now. It tells if the picture is another one than before.
func (m *Room) Step(now time.Time) bool {
	dt := min(.05, now.Sub(m.last).Seconds())
	if !m.moving {
		dt = .016 // the first step after a rest
	}
	m.last = now
	// Sample on the frame clock. Status updates can keep arriving while
	// the window is idle, all with the same previous frame time.
	m.follow(m.view)
	if !m.placed || dt < 0 {
		return false
	}
	busy := m.join > 0 || m.veil > 0 || m.fade > 0
	busy = m.glows(dt) || busy
	busy = m.gives(dt) || busy
	if goal := pick(m.behind, 1., 0.); goal != m.shade {
		m.shade, busy = pick(m.Calm, goal, clamp(goal, m.shade-dt/shading, m.shade+dt/shading)), true
	}
	if m.join == 1 {
		m.behindBy = m.cam.from(&m.goal)
	}
	m.join = pick(m.Calm, 0, max(0, m.join-dt/m.joins()))
	m.veil = pick(m.Calm, 0, max(0, m.veil-dt/unveiling))
	m.fade = pick(m.Calm, 0, max(0, m.fade-dt/turning.Seconds()))
	for _, i := range m.items {
		goal, was := i.goal(), i.full
		if was < 0 || m.Calm {
			i.full = goal
		} else {
			i.full = clamp(was+sign(goal-was)*dt*3, 0, 1)
		}
		// What has just come stands there at once. That is no movement.
		busy = busy || was >= 0 && i.full != was
		if left := pick(i.out, aside, pick(i.back, .3, 1)); left != i.left {
			by := pick(m.Calm, 1, dt/.45)
			i.left, busy = clamp(left, i.left-by, i.left+by), true
		}
	}
	busy = m.pull(dt) || busy
	busy = m.tints(dt) || busy
	if was, long := m.sight, m.long(); was != long {
		if m.sight = mix(m.sight, long, 1-math.Exp(-14*dt)); m.Along == nil || m.Calm || was == 0 || math.Abs(m.sight-long) < .005 {
			m.sight = long
		} else {
			busy = true
		}
	}
	if m.Empty() && m.apart != m.ready {
		if m.apart = mix(m.apart, m.ready, pick(m.Calm, 1, 1-math.Exp(-5*dt))); math.Abs(m.apart-m.ready) < .002 {
			m.apart = m.ready
		}
		busy = true
	}
	moves, plays := m.before.turn(dt, m.Calm, m.Empty())
	switch {
	case m.Along != nil && m.join > 0:
		m.cam, m.speed = m.goal.plus(m.behindBy, 1-m.way()), shift{}
	case m.join < .3:
		busy = m.glide(dt) || busy
	}
	busy = busy || moves
	changed := busy || plays || m.dirty
	m.moving, m.plays, m.dirty, m.step = busy || plays, plays && !busy, false, dt
	return changed
}

// long is how long the cone of the head is: longer while the user has to find the stations.
func (m *Room) long() float64 {
	switch v := m.view; v.Say {
	case align.Look, align.Looking, align.Slept, align.Relook, align.Glance, align.Moved, align.Which, align.StepFarther, align.CarryDevice:
		if v.Linked && !v.Kept {
			return 1.5
		}
	}
	return .75
}

// Rest ends all movements.
func (m *Room) Rest() {
	calm := m.Calm
	m.Calm, m.join, m.veil, m.fade = true, 0, 0, 0
	m.look()
	m.Step(m.last)
	m.Calm = calm
}

// Moving: another step is needed. A name can still be on its way after a drawing.
func (m *Room) Moving() bool { return m.moving || m.dirty }

func (m *Room) glide(dt float64) bool {
	c, g, k := &m.cam, &m.goal, pick(m.Calm, 1, 1-math.Exp(-7*dt))
	goal, was := pick(m.body, 1., 0.), m.near
	if m.near = mix(was, goal, k); math.Abs(m.near-goal) < .004 {
		m.near = goal
	}
	if c.way(g) < still {
		moved := *c != *g
		*c, m.speed, m.held = *g, shift{}, false
		return moved || was != m.near
	}
	if m.Along != nil && !m.held && !m.Calm {
		// A spring that does not swing. Another goal on the way turns the movement and does not stop it.
		const pull = 12.
		d, left := c.from(g), math.Exp(-pull*dt)
		move := func(x, v *float64) {
			by := *v + pull**x
			*x, *v = (*x+by*dt)*left, (*v-by*pull*dt)*left
		}
		for i := range d.at {
			move(&d.at[i], &m.speed.at[i])
		}
		move(&d.yaw, &m.speed.yaw)
		move(&d.pitch, &m.speed.pitch)
		move(&d.far, &m.speed.far)
		at := g.plus(d, 1)
		c.at, c.yaw, c.pitch, c.far = at.at, at.yaw, at.pitch, at.far
		return true
	}
	c.at, c.yaw, c.pitch, c.far = c.at.Mix(g.at, k), mix(c.yaw, g.yaw, k), mix(c.pitch, g.pitch, k), mix(c.far, g.far, k)
	return true
}

// ---- The room around the things ----

func axes(a float64) (x, z geo.V3) {
	return geo.V3{math.Cos(a), 0, -math.Sin(a)}, geo.V3{math.Sin(a), 0, math.Cos(a)}
}

func (r ground) corners() []geo.V3 {
	x, z := axes(r.turn)
	x, z = x.Mul(r.w/2), z.Mul(r.d/2)
	return []geo.V3{r.at.Sub(x).Sub(z), r.at.Add(x).Sub(z), r.at.Add(x).Add(z), r.at.Sub(x).Add(z)}
}

// around is the smallest floor under all things. Stations hang on the walls, people stay away from them.
func around(turn float64, stations, others []geo.V3, old *ground) ground {
	x, z := axes(turn)
	inf := math.Inf(1)
	u, v := [2]float64{inf, -inf}, [2]float64{inf, -inf}
	h := 1.8
	put := func(all []geo.V3, free float64) {
		for _, p := range all {
			u[0], u[1] = min(u[0], p.Dot(x)-free), max(u[1], p.Dot(x)+free)
			v[0], v[1] = min(v[0], p.Dot(z)-free), max(v[1], p.Dot(z)+free)
			h = max(h, p[1])
		}
	}
	put(stations, .16)
	put(others, .5)
	if old != nil {
		put(old.corners(), 0)
		h = max(h, old.h)
	}
	if u[0] > u[1] {
		return ground{turn: turn, w: 2.6, d: 2.6, h: h}
	}
	at := x.Mul((u[0] + u[1]) / 2).Add(z.Mul((v[0] + v[1]) / 2))
	return ground{geo.V3{at[0], 0, at[2]}, turn, max(2.6, u[1]-u[0]), max(2.6, v[1]-v[0]), h}
}

// direction is which way the walls run. Nobody measures them, but the stations tell: they hang in corners or on walls.
func direction(spots []geo.V3, ways []geo.Q) float64 {
	if len(spots) < 2 {
		return 0
	}
	if p, q := spots[0], spots[1]; len(spots) == 2 {
		along := math.Atan2(p[2]-q[2], q[0]-p[0])
		flat := func(q geo.Q) geo.V3 {
			v := q.Rot(geo.V3{0, 0, -1})
			v[1] = 0
			return v.Mul(1 / max(1e-9, v.Len()))
		}
		if flat(ways[0]).Dot(flat(ways[1])) < -.3 {
			return along - math.Pi/4
		}
		return along
	}
	least, found := math.Inf(1), 0.
	for i := range 45 {
		if g := around(float64(i)*math.Pi/90, spots, nil, nil); g.w*g.d < least-.05 {
			least, found = g.w*g.d, g.turn
		}
	}
	return found
}

// best is the side from which the stations are farthest from each other in the picture.
func best(spots, me []geo.V3) float64 {
	all := append(slices.Clone(spots), me...)
	most, found := -1., .5
	if len(all) < 2 {
		return found
	}
	for i := -12; i < 12; i++ {
		yaw := float64(i) * math.Pi / 12
		r, o := axes(yaw)
		gap := math.Inf(1)
		for a := range all {
			for b := range a {
				d := all[a].Sub(all[b])
				gap = min(gap, math.Hypot(d.Dot(r), .39*d.Dot(o)-.92*d[1]))
			}
		}
		// A little better from behind the place where the person started: left is then on the left.
		if score := gap + .25*math.Cos(yaw); score > most {
			most, found = score, yaw
		}
	}
	return found
}

func bounds(all []geo.V3) (low, high geo.V3) {
	for i, p := range all {
		if i == 0 {
			low, high = p, p
		}
		for k := range p {
			low[k], high[k] = min(low[k], p[k]), max(high[k], p[k])
		}
	}
	return
}

func mix(a, b, k float64) float64        { return a + (b-a)*k }
func clamp(v, low, high float64) float64 { return min(high, max(low, v)) }
func sign(v float64) float64 {
	switch {
	case v > 0:
		return 1
	case v < 0:
		return -1
	}
	return 0
}
func pick[T any](first bool, a, b T) T {
	if first {
		return a
	}
	return b
}
