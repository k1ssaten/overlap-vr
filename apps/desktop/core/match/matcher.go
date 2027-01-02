package match

import (
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

const (
	recent = 0.6  // s, the look for a jump
	jumpP  = 0.05 // m
	jumpR  = 0.05 // rad

	// So many pairs over so many seconds show that a world is still the old one.
	sameLeast = 20
	sameTime  = 0.4   // s
	sameError = 0.008 // m, median at the head; an angle counts at 0.6 m
)

// Matcher keeps the poses of both sides and solves them again and again. When one of the worlds jumps, for example
// because the user recenters, it forgets what was before.
type Matcher struct {
	SteamVR, Headset *Track
	// Jumps since the last reset.
	Jumps int
	start *Offset
	last  Result
	old   *Result // the last good one before the poses were dropped
}

// New makes a matcher. start is the offset of an earlier session, or nil.
func New(start *Offset) *Matcher {
	return &Matcher{SteamVR: NewTrack(Window + 2), Headset: NewTrack(Window + 2), start: start, last: Result{State: NoPoses}}
}

// Forget drops all poses: one of the worlds is another one now. The offset belongs to the headset and the streamer: it
// stays.
func (m *Matcher) Forget() {
	m.keep()
	m.SteamVR.Clear()
	m.Headset.Clear()
	m.Jumps = 0
	m.last = Result{State: NoPoses}
}

// Result is the last one.
func (m *Matcher) Result() Result { return m.last }

// Step solves with the poses that have arrived.
func (m *Matcher) Step() Result {
	if at, ok := m.last.jumped(m.SteamVR, m.Headset); ok {
		m.Restart(at)
	}
	r := fit(m.SteamVR, m.Headset, m.start)
	if r.State == Good {
		m.old = nil
	} else if r.State == NoPoses && m.last.State == Good && m.old != nil {
		// A slow stream can confirm the fit before it can supply a new one.
		end, _ := m.SteamVR.Last()
		if _, world, _ := m.CheckFrame(end.T-recent, nil); world >= 2 {
			r = m.last
		}
	} else if r.State == NeedMove {
		if old, ok := m.unchanged(); ok {
			r = old
		}
	}
	// A first or recovered fit can describe the majority of the window
	// perfectly even though the newest pairs already rule it out.
	if at, ok := r.jumped(m.SteamVR, m.Headset); ok {
		m.Restart(at)
		r = Solve(m.SteamVR, m.Headset, m.start)
	}
	if r.PriorRejected {
		m.start = nil
	}
	m.last = r
	return r
}

func (m *Matcher) keep() {
	if m.last.State == Good {
		r := m.last
		m.start, m.old = &r.Offset, &r
	}
}

// Resume tests the old fit against new predictions only.
func (m *Matcher) Resume() {
	m.keep()
	m.SteamVR.Clear()
}

// unchanged tests the last good result with the poses that came after it. Most pauses and tracking glitches leave both
// worlds where they were. A match from nothing needs a turn of the head; a complete match that is known needs only
// poses that agree with it in place and direction.
func (m *Matcher) unchanged() (Result, bool) {
	if m.old == nil {
		return Result{}, false
	}
	r := *m.old
	point := Move{P: r.Offset.P, Q: geo.FromVec(r.Offset.Turn)}
	var all, rest, turn []float64
	var t0, t1 float64
	var before Pose
	for _, e := range m.SteamVR.v {
		if e.P == before.P && e.Q == before.Q {
			continue
		}
		before = e
		h, v, w, ok := m.Headset.At(e.T + r.Offset.Lead)
		if !ok || v.Len() > useP || w.Len() > useR {
			continue
		}
		at := r.World.Of(Move{P: h.P, Q: h.Q}).Of(point)
		p, q := at.P.Dist(e.P), at.Q.Angle(e.Q)
		if len(all) == 0 {
			t0 = e.T
		}
		t1 = e.T
		all, rest, turn = append(all, p+.6*q), append(rest, p), append(turn, q)
	}
	if len(all) < sameLeast || t1-t0 < sameTime || geo.Median(all) > sameError {
		return Result{}, false
	}
	r.Samples, r.Seconds = len(all), t1-t0
	r.RestP, r.RestR = geo.Median(rest), geo.Median(turn)
	return r, true
}

// Restart keeps only the poses after a jump. The head offset stays.
func (m *Matcher) Restart(at float64) {
	m.Jumps++
	m.keep()
	m.SteamVR.After(at)
	m.Headset.After(at)
	m.last = Result{State: NoPoses}
}

// jumped tells if the newest poses do not fit the last result any more, all in the same way, and since when.
func (r Result) jumped(vr, own *Track) (float64, bool) {
	if r.State != Good {
		return 0, false
	}
	end, ok := vr.Last()
	if !ok {
		return 0, false
	}
	off, tilt := r.Offset, geo.FromVec(r.Offset.Turn)
	n, latest, since := 0, end.T, end.T
	far := true
	for i := len(vr.v) - 1; i >= 0; i-- {
		e := vr.v[i]
		if e.T < end.T-Window || n > 0 && since-e.T > PairGap {
			break
		}
		h, v, w, ok := own.At(e.T + off.Lead)
		if !ok {
			continue
		}
		p := r.World.At(h.P.Add(h.Q.Rot(off.P)))
		q := r.World.Q.Mul(h.Q).Mul(tilt)
		// A small, persistent shift matters too. Only trust it in the
		// speed range of the fit, where prediction errors are small.
		dist := p.Dist(e.P)
		wrong := dist > jumpP || q.Angle(e.Q) > jumpR
		slow := v.Len() < useP && w.Len() < useR
		if !wrong && slow {
			wrong = dist > 0.012 || math.Abs(e.Q.Mul(q.Inv()).YawOf()) > 0.012
		}
		if !wrong {
			break
		}
		if n == 0 {
			latest = e.T
		}
		// A run of fresh, slow poses outside even the rough fit cannot
		// confirm a new match. Copies and fast predictions need the full check.
		far = far && slow && dist > roughP && (i == 0 || e.P != vr.v[i-1].P || e.Q != vr.v[i-1].Q)
		n++
		since = e.T
	}
	// The same number of frames covers different times at 72 and 120 Hz.
	return since - 0.001, n >= 20 && latest-since >= recent || far && latest-since >= PairGap
}
