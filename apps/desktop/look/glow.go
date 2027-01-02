package look

// Somebody who points at a step of the sync sees which part of the room it is about: that part keeps its color, and all
// others step back.

// These are the parts, and glow is how much of its color each of them has.
const (
	ofSteamVR  = iota // the floor of SteamVR
	ofHeadset         // the floor of the headset
	ofPerson          // who wears it
	ofStations        // with their names
	ofDevices         // the same
	ofBoth            // the lines between the two places of one thing
	glowing
)

type glow [glowing]float64

const dimmed = .28

var (
	bright = glow{1, 1, 1, 1, 1, 1}
	// about is what the four steps are about.
	about = [...]glow{
		{ofSteamVR: 1},
		{ofHeadset: 1, ofPerson: 1},
		{ofStations: 1},
		{ofSteamVR: 1, ofHeadset: 1, ofBoth: 1},
	}
)

// Lit shows what a step is about, from 1 to 4. 0 is for none.
func (m *Room) Lit(step int) {
	if m.lit != step {
		m.lit, m.dirty = step, true
	}
}

// shows: the part of this step is in the picture. If it is not, nothing steps back for it.
func (m *Room) shows(step int) bool {
	both := m.gap != nil && m.view.Floor
	if m.Empty() {
		both = m.before.lit[0] && m.before.lit[1]
	}
	switch step {
	case 1:
		return both || m.Empty() && m.before.lit[0]
	case 2:
		if m.Empty() {
			return m.before.lit[1]
		}
		return m.view.Me != nil || m.view.Floor
	case 3:
		for i := range m.inside {
			if i.station() {
				return true
			}
		}
	case 4:
		return both
	}
	return false
}

// glows moves the colors on. It tells if they have changed.
func (m *Room) glows(dt float64) (busy bool) {
	on := m.shows(m.lit)
	for i := range m.glow {
		goal := 1.
		if on && about[m.lit-1][i] == 0 {
			goal = dimmed
		}
		if was := m.glow[i]; was != goal {
			by := pick(m.Calm, 1, dt/turning.Seconds())
			m.glow[i], busy = clamp(goal, was-by, was+by), true
		}
	}
	return
}

// of is how much color the points and the names of this kind have.
func (g *glow) of(kind string) float64 {
	switch kind {
	case "station":
		return g[ofStations]
	case "head":
		return g[ofPerson]
	}
	return g[ofDevices]
}
