package align

import (
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

func (a *headsetInput) outsideMeasurement() bool {
	switch a.state.Step {
	case "", link.StepIdle, link.StepDone, link.StepCheck:
	default:
		return false
	}
	return a.state.Awake && !a.recheck
}

// The headset can finish a measurement with its last list before SteamVR starts.
// Wait for the full list if the first live station could be either of two mounts.
func (a *headsetInput) firstStation(s room.Station) (geo.Move, bool) {
	if a.answer == nil || a.answer.From != "camera" ||
		a.answer.Room == "" || a.answer.Room != a.room || a.lookError() >= movedLimit {
		return geo.Still, false
	}
	if m := a.answer.Margin; m != nil && *m < plain || m == nil && len(a.answer.Others) > 0 {
		return geo.Still, false
	}
	var one geo.Move
	measured := 0
	for _, p := range a.answer.Stations {
		if p.Seen <= 0 {
			continue
		}
		measured++
		// Compare gravity in the two station frames. This is independent of yaw.
		q := p.Q.Unit().Mul(s.Pose.Q.Inv())
		if p.ID != s.ID {
			if q.Tilt() < geo.Rad(3) {
				return geo.Still, false
			}
			continue
		}
		if q.Tilt() > geo.Rad(2) || p.Kind != 0 && s.Kind != 0 && p.Kind != s.Kind ||
			p.Channel != 0 && s.Channel != 0 && p.Channel != s.Channel {
			return geo.Still, false
		}
		// Use the direction from the fitted list, not the shell used for drawing.
		// A single mount must never tilt the player's whole world.
		one.Q = geo.Yaw(q.YawOf())
		one.P = p.P.Sub(one.Q.Rot(s.Pose.P))
	}
	return one, measured >= 2 && one.Q != (geo.Q{})
}
