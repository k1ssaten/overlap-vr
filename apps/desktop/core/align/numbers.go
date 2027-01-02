package align

import (
	"fmt"
	"math"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

const (
	noteEvery  = 10.0 // s, in the first minute of a state
	noteSeldom = 60.0 // s, after it
	noteSoon   = 60.0 // s
)

// note writes the numbers behind the state to the log. When a user says that the hands are off, they show which step
// was wrong: the match of the two heads, the stations that the headset has measured, or the move that the driver got.
func (a *Aligner) note(changed bool) {
	switch a.say {
	case Aligned, Turn, Rough, Moved, Which, StepFarther, CarryDevice, Glance, Remeasure:
	default:
		return
	}
	if !changed && a.now-a.notedAt < noteSeldom && (a.now-a.stateAt > noteSoon || a.now-a.notedAt < noteEvery) {
		return
	}
	a.notedAt = a.now
	r := a.match.Result()
	o := r.Offset
	a.log("heads %s: near %.1f mm, far %.1f mm, left over %.1f mm %.2f deg, %d poses in %.0f s; reported point %s mm, turn %s deg, lead %.0f ms",
		r.State, r.Near*1e3, r.Far*1e3, r.RestP*1e3, deg(r.RestR), r.Samples, r.Seconds, mm(o.P), turn(o.Turn), o.Lead*1e3)
	if a.answer != nil {
		if a.answer.SurveySD > 0 {
			a.log("survey %.1f mm, placement %.1f mm", a.answer.SurveySD*1000, a.placementError()*1000)
		}
		a.log("stations: listed by %s, headset sd %.1f mm, misfit %.1f mm;%s; %s", a.layout.From, a.lookError()*1e3, a.miss*1e3, a.pairs(), a.placement())
	}
	if station, hand := a.accuracy(a.say); station > 0 {
		a.log("error radius: stations %.1f mm, devices %.1f mm, shown %t", station*1e3, hand*1e3, accuracyShown)
	}
	if a.mover.on {
		p, q := a.mover.left()
		n := a.mover.now
		a.log("move: %s mm, yaw %.2f deg, tilt %.2f deg; still to go %.1f mm %.2f deg", mm(n.P), deg(n.Q.YawOf()), deg(geo.Yaw(n.Q.YawOf()).Angle(n.Q)), p*1e3, deg(q))
	}
	// The system can find another floor between the measurement and the stream, for example a bed.
	if gap, ok := a.floorGap(); ok {
		h, _ := a.match.SteamVR.Last()
		a.log("floor: SteamVR has it %.0f mm higher than the headset during the measurement; the head is %.2f m above it", gap*1e3, h.P[1])
	}
}

// noteMove writes when the devices begin to go to another place. The time from a loss of tracking to this line is the
// time that the user waits.
func (a *Aligner) noteMove(before mover) {
	m := a.mover
	if !before.on {
		a.log("the driver gets its first move")
		return
	}
	at := m.now.Inv().At(m.body)
	if p, r := before.now.At(at).Dist(m.body), before.now.Q.Angle(m.now.Q); p > leapP || r > leapR || !m.going && !before.going && p > restP {
		a.log("the driver moves the devices %.1f mm %.2f deg in one step", p*1e3, deg(r))
		return
	}
	if p, r := m.left(); m.going && !before.going && p > 0.005 {
		a.log("the driver moves the devices %.1f mm %.2f deg slowly", p*1e3, deg(r))
	}
}

// pairs tells for each station how far the measured place and direction are from the listed ones after the best fit.
func (a *Aligner) pairs() string {
	var b strings.Builder
	var listed, seen []geo.V3
	if a.picker.at >= len(a.picker.ways) {
		return ""
	}
	for i, s := range a.layout.Stations {
		for _, p := range a.picker.ways[a.picker.at].list {
			if p.ID != s.ID {
				continue
			}
			at := a.place.Of(s.Pose)
			fmt.Fprintf(&b, " %d (%d.0, %d pictures) at %s mm, off by %s mm %.2f deg;", i+1, s.Kind, p.Seen, mm(p.P), mm(p.P.Sub(at.P)), deg(at.Q.Angle(p.Q)))
			listed, seen = append(listed, s.Pose.P), append(seen, p.P)
		}
	}
	if len(seen) == 2 {
		fmt.Fprintf(&b, " apart %.1f mm, listed %.1f mm", seen[0].Dist(seen[1])*1e3, listed[0].Dist(listed[1])*1e3)
	}
	return b.String()
}

// placement tells which one is in force and why.
func (a *Aligner) placement() string {
	p := &a.picker
	by, margin := p.by, "none"
	if by == byHeadset {
		by = "headset"
	}
	if m := a.margin(); m != nil {
		margin = fmt.Sprintf("%.0f", *m)
	}
	return fmt.Sprintf("placement %d of %d by %s, margin %s, %d judgements for it, %d against", p.at, len(p.ways), by, margin, p.yes, p.against)
}

func deg(r float64) float64 { return r * 180 / math.Pi }
func mm(v geo.V3) string    { return fmt.Sprintf("%.1f %.1f %.1f", v[0]*1e3, v[1]*1e3, v[2]*1e3) }
func turn(v geo.V3) string  { return fmt.Sprintf("%.2f %.2f %.2f", deg(v[0]), deg(v[1]), deg(v[2])) }
