package sim

import (
	"context"
	"encoding/json"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

// App plays the headset app: it finds the two stations one after the other, and then sends poses for ever.
func (r *Room) App(ctx context.Context, send func(any) error, in <-chan link.Line) {
	var layout link.Layout
	step, since, from := link.StepIdle, r.now(), r.now()
	told := 0.0
	answered := false
	var look *link.Look
	lookAt := 0.0
	for ctx.Err() == nil {
		for more := true; more; {
			select {
			case l, ok := <-in:
				if more = ok; ok && l.T == "layout" {
					json.Unmarshal(l.Data, &layout)
					answered = false
				} else if ok && l.T == "look" {
					look, lookAt, told = &link.Look{On: true}, r.now(), 0
				}
			default:
				more = false
			}
		}
		now := r.now()
		name, poses := r.HeadsInHeadset(from, now)
		from = now
		if len(poses) > 0 {
			m := link.Poses{T: "p", Room: name}
			for _, p := range poses {
				m.S = append(m.S, [8]float64{p.T, p.P[0], p.P[1], p.P[2], p.Q[0], p.Q[1], p.Q[2], p.Q[3]})
			}
			if send(m) != nil {
				return
			}
		}
		next := map[string]struct {
			to   string
			long float64
		}{
			link.StepIdle: {link.StepFind, 3}, link.StepFind: {link.StepHold, 2}, link.StepHold: {link.StepWalk, 3},
			link.StepWalk: {link.StepOther, 2}, link.StepOther: {link.StepDone, 3},
		}[step]
		if next.to != "" && now-since > next.long && len(layout.Stations) > 0 {
			step, since, told = next.to, now, 0
		}
		if step == link.StepDone && !answered {
			answered = true
			if send(r.Answer(layout)) != nil {
				return
			}
		}
		if look != nil && look.On {
			// The user needs a moment to look up at a station.
			look = &link.Look{On: true}
			if now-lookAt > 2 {
				look.Seen = 1
			}
			if now-lookAt > 4 {
				look.On, look.Ended = false, link.LookDone
			}
		}
		if now-told > 0.25 {
			told = now
			s := link.State{T: "s", Room: name, Awake: r.Awake(), Step: step, Look: look}
			for i, p := range layout.Stations {
				part := 0.0
				switch {
				case step == link.StepDone || i == 0 && (step == link.StepWalk || step == link.StepOther):
					part = 1
				case i == 0 && step == link.StepHold || i == 1 && step == link.StepOther:
					part = min(1, (now-since)/3)
				}
				s.Stations = append(s.Stations, link.Part{ID: p.ID, Part: part})
			}
			if send(s) != nil {
				return
			}
		}
		time.Sleep(40 * time.Millisecond)
	}
}
