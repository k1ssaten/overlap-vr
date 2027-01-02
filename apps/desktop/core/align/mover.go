package align

import "github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"

const (
	// A larger step is done at once: the devices are in a wrong place anyway.
	leapP, leapR = 0.06, 0.05
	// A smaller one goes slowly, so that nobody feels it.
	slowP, slowR = 0.010, 0.006 // m/s, rad/s
	// Differences below this are only noise.
	restP, restR = 0.0015, 0.001
)

// mover carries the devices from the old place to the new one.
type mover struct {
	now, goal geo.Move
	body      geo.V3
	on, going bool
	inherited bool    // the driver still has a placement from an earlier run
	early     bool    // only one of the measured stations has reported its pose
	room      string  // the world of the headset that the goal belongs to; empty: not known
	revision  uint64  // the answer on the current link that supplied this goal
	rough     bool    // another look can improve this command
	sd        float64 // the estimate of the headset for the goal, m
	at        float64
}

func (m *mover) apply(to target) {
	if !to.early && (to.snap || m.inherited || m.early) {
		*m = mover{}
	}
	m.aim(to.goal, to.body)
	m.early = to.early && m.on
	if m.on && !to.early {
		m.room, m.revision, m.sd, m.rough = to.room, to.revision, to.sd, to.rough
	}
}

// aim at a new goal. body is where the errors matter, in SteamVR's world.
func (m *mover) aim(goal geo.Move, body geo.V3) {
	if !goal.Finite() {
		return
	}
	m.goal, m.body = goal, body
	if !m.on {
		m.now, m.on, m.going = goal, true, false
		return
	}
	p, r := m.left()
	switch {
	case p > leapP || r > leapR:
		m.now, m.going = goal, false
	case p > restP || r > restR:
		m.going = true
	}
}

// roughly: the devices stand by an answer that is not good enough to call them aligned.
func (m *mover) roughly() bool { return m.on && m.rough }

// left is what is missing to the goal, at the body.
func (m *mover) left() (p, r float64) {
	at := m.goal.Inv().At(m.body)
	return m.now.At(at).Dist(m.body), m.now.Q.Angle(m.goal.Q)
}

// Include the turn at one metre from the body, where a hand or foot can be.
func (m *mover) remaining() float64 {
	if !m.going {
		return 0
	}
	p, r := m.left()
	return p + r
}

func (m *mover) step(now float64) (geo.Move, bool) {
	dt := min(0.1, now-m.at)
	m.at = now
	if !m.on || !m.going || dt <= 0 {
		return m.now, m.on
	}
	p, r := m.left()
	long := max(p/slowP, r/slowR) // s
	if long <= dt {
		m.now, m.going = m.goal, false
		return m.now, true
	}
	m.now = m.now.Mix(m.goal, dt/long, m.goal.Inv().At(m.body))
	return m.now, true
}

// shown carries what the lighthouse reports to where SteamVR shows it, in the headset's world.
func (m *mover) shown(w geo.Move) geo.Move {
	if !m.on {
		return w.Inv()
	}
	return w.Inv().Of(m.now)
}
