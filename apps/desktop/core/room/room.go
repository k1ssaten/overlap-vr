// Package room has the base stations as the PC knows them, from one of several sources.
package room

import (
	"cmp"
	"slices"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// Names of the sources.
const (
	SteamVR   = "steamvr"
	OpenHouse = "openhouse"
	// MaxMiss is the largest acceptable miss after matching origins, in metres, as geo.FitPoses gives it.
	MaxMiss = 0.03
)

// Station at its place in the lighthouse world.
type Station struct {
	ID      string
	Kind    int // 1 or 2, 0: not known
	Channel int // 0: not known
	Pose    geo.Move
	Sigma   float64 // m, 0: not known
}

// Heights above SteamVR's floor, in metres. Pair distances distinguish a new
// layout from a change in floor height without keeping the station poses.
type Heights struct {
	ByStation map[string]float64 `json:"byStation"`
	Distances []float64          `json:"distances"`
	// A change without a headset floor needs another SteamVR session to confirm it.
	PendingCM      int    `json:"pendingCM,omitempty"`
	PendingSession uint64 `json:"pendingSession,omitempty"`
}

// Layout is a set of stations from one source.
type Layout struct {
	From     string
	Stations []Station // by ID
	// Ready is false while the source still moves the stations.
	Ready bool
}

// Source gives the stations; false when it has none now.
type Source interface{ Layout() (Layout, bool) }

// OfDevices takes the stations that SteamVR shows.
func OfDevices(list []vr.Device) Layout {
	l := Layout{From: SteamVR, Ready: true}
	for _, d := range list {
		if d.Kind == vr.Station && d.Valid && d.Serial != "" {
			l.Stations = append(l.Stations, Station{ID: d.Serial, Kind: d.Generation, Channel: d.Channel, Pose: d.Pose})
		}
	}
	l.Sort()
	return l
}

// Sort puts the stations in the order of their IDs.
func (l *Layout) Sort() {
	slices.SortFunc(l.Stations, func(a, b Station) int { return cmp.Compare(a.ID, b.ID) })
}

// Best keeps the shape from OpenHouse in the raw coordinates of the devices.
func Best(steam, other Layout, ok bool) Layout {
	if !ok {
		return steam
	}
	if !other.Ready {
		// A new station can reach either source first. If the smaller list
		// already identifies the room, the survey is still in progress.
		a, b := steam.Stations, other.Stations
		if len(a) > len(b) {
			a, b = b, a
		}
		if len(a) >= 2 {
			for _, s := range a {
				if !slices.ContainsFunc(b, func(d Station) bool { return d.ID == s.ID }) {
					return steam
				}
			}
			steam.Ready = false
		}
		return steam
	}
	if len(other.Stations) < len(steam.Stations) {
		return steam
	}
	other.Stations = slices.Clone(other.Stations)
	var from, to []geo.Move
	for i := range other.Stations {
		s := &other.Stations[i]
		for _, d := range steam.Stations {
			if d.ID == s.ID {
				from, to = append(from, s.Pose), append(to, d.Pose)
				s.Kind, s.Channel = d.Kind, d.Channel
				break
			}
		}
	}
	if len(from) == 0 || len(from) != len(steam.Stations) {
		return steam
	}
	raw, miss := geo.FitPoses(from, to)
	// A settled but stale survey can fit the headset perfectly while
	// disagreeing with the stations currently driving the controllers.
	if !(miss < MaxMiss) {
		return steam
	}
	for i := range other.Stations {
		other.Stations[i].Pose = raw.Of(other.Stations[i].Pose)
	}
	other.Sort()
	return other
}

// Same limits for Changed.
const (
	sameP = 0.003
	sameQ = 0.004
)

// Compare the same relative poses as the headset. A new origin or yaw does not
// help a failed survey, but levelling all stations changes the gravity check.
func Changed(old, now Layout) bool {
	if old.From != now.From || len(old.Stations) != len(now.Stations) {
		return true
	}
	for i, s := range old.Stations {
		n := now.Stations[i]
		if s.ID != n.ID || s.Kind != n.Kind || s.Channel != n.Channel {
			return true
		}
		if i == 0 && n.Pose.Q.Mul(s.Pose.Q.Inv()).Tilt() >= sameQ {
			return true
		}
		for j := range i {
			a := s.Pose.Inv().Of(old.Stations[j].Pose)
			b := n.Pose.Inv().Of(now.Stations[j].Pose)
			if a.P.Dist(b.P) >= sameP || a.Q.Angle(b.Q) >= sameQ {
				return true
			}
		}
	}
	return false
}
