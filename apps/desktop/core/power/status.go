// Package power follows SteamVR's server to control the base stations of one room.
package power

import "time"

type Status struct {
	Running  bool      `json:"running"` // vrserver, even before the driver has a pose
	Manual   bool      `json:"manual"`
	State    string    `json:"state"` // "", idle, waking, sleeping, checking, switching, no-bluetooth, bluetooth-off
	Failure  string    `json:"failure,omitempty"`
	Stations []Station `json:"stations"`
}

func (s Status) adapterUnavailable() bool {
	return s.State == "no-bluetooth" || s.State == "bluetooth-off" || s.Failure == "denied"
}

type Station struct {
	Generation int    `json:"generation"`
	Number     int    `json:"number"`
	Channel    string `json:"channel"`
	Busy       bool   `json:"busy"`
	Serial     string `json:"serial"`
	LastKnown  string `json:"lastKnown,omitempty"` // retained when State is no-answer
	State      string `json:"state"`               // "", waking, sleeping, on, asleep, no-answer
	Failure    string `json:"failure,omitempty"`
	Time       int64  `json:"time"`              // Unix seconds of the last result, zero if none
	Assumed    bool   `json:"assumed,omitempty"` // inferred from a pose or command without motor readback

	readyAt time.Time // estimated spin-up after a wake without motor readback
	powerAt time.Time // last command or motor reading, not just a successful connection
}

func (st Station) onSince(exit time.Time) bool {
	return (st.State == "on" || st.LastKnown == "on") && st.powerAt.After(exit)
}
