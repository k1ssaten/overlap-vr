// Package link is the connection to the headset app: docs/development/protocol.md.
package link

import (
	"crypto/rand"
	"encoding/hex"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

const (
	Port      = 47290
	Version   = 3
	discovery = 1
)

// Steps of the headset app.
const (
	StepIdle  = "idle"
	StepFind  = "find"
	StepHold  = "hold"
	StepWalk  = "walk"
	StepOther = "other"
	StepCheck = "check"
	StepDone  = "done"
	StepMore  = "more"  // no list yet: some stations are locked, more may follow
	StepQuiet = "quiet" // the headset looks for the stations by itself after a sleep
)

// Who is the UDP discovery request or reply.
type Who struct {
	Proto int    `json:"overlap"`
	Ask   string `json:"ask,omitempty"`
	ID    string `json:"id,omitempty"`
	Name  string `json:"name,omitempty"`
	Port  int    `json:"port,omitempty"`
}

// Hello opens a link, in both directions.
type Hello struct {
	T      string `json:"t"`
	V      int    `json:"v"`
	ID     string `json:"id"`
	Name   string `json:"name"`
	Model  string `json:"model,omitempty"`
	App    string `json:"app,omitempty"`
	Public string `json:"pub,omitempty"`
	Known  bool   `json:"known,omitempty"`

	Busy bool `json:"busy,omitempty"` // PC understands the anonymous busy reply
}

type step struct {
	T     string `json:"t"`
	Value []byte `json:"value,omitempty"`
	Mac   string `json:"mac,omitempty"`
	Why   string `json:"why,omitempty"`
}

// Clock asks for the headset's time, and answers.
type Clock struct {
	T  string  `json:"t"`
	N  int     `json:"n"`
	PC float64 `json:"pc"`
	HS float64 `json:"hs,omitempty"`
}

// Poses of the head on the headset's clock: time, place, rotation.
type Poses struct {
	T    string       `json:"t"`
	Room string       `json:"room"`
	S    [][8]float64 `json:"s"`
}

// Part of a station that is measured.
type Part struct {
	ID   string  `json:"id"`
	Part float64 `json:"part"`
}

// State of the headset app.
type State struct {
	T        string `json:"t"`
	Room     string `json:"room"`
	Revision uint64 `json:"revision,omitempty"` // the answer whose uncertainty this updates
	Awake    bool   `json:"awake"`
	Step     string `json:"step"`
	Stations []Part `json:"stations"`
	Hint     string `json:"hint,omitempty"`
	// Locked is how many stations are measured in this world of the headset.
	Locked int `json:"locked,omitempty"`
	// Sweep changes for a fresh user measurement, never for Resume or a background look.
	Sweep uint64 `json:"sweep,omitempty"`
	// RejectedList echoes the list whose completed sweep could not be matched.
	RejectedList uint64 `json:"rejectedList,omitempty"`
	// Known: the headset remembers a measured room. One look at a station can bring the places back.
	Known bool `json:"known,omitempty"`
	// RecallSight is recent finder evidence during recovery. It never confirms a placement.
	RecallSight string `json:"recallSight,omitempty"`
	// Floor is the height of the floor in the headset's world, m. Missing: not known. That world begins where the head
	// was at the start, so its zero is no floor.
	Floor *float64 `json:"floor,omitempty"`
	// Places are the stations that are measured so far, for a picture. The id is empty while nobody knows it.
	Places []Placed `json:"places,omitempty"`
	// Pauses: the headset's system stops the app soon after the user has left it.
	Pauses bool `json:"pauses,omitempty"`
	// SD is the expected error of the places of the stations by now, m. It grows until the headset has seen one of them
	// again. 0: the headset does not tell.
	SD float64 `json:"sd,omitempty"`
	// PlacementSD excludes the original survey. Zero is a valid fresh placement.
	PlacementSD *float64 `json:"placementSD,omitempty"`
	Confirmed   []string `json:"confirmed,omitempty"` // Display only. Never used for placement.
	Mismatched  []string `json:"mismatched,omitempty"`
	// Display estimates in metres. The PC adds the list and device errors.
	StationError float64 `json:"stationError,omitempty"`
	HandError    float64 `json:"handError,omitempty"`
	// Checked is how long ago that was, s. Missing: the headset does not tell.
	Checked *float64 `json:"checked,omitempty"`
	// Unseen are the stations that no look has shown for a while, although another one was in view. A look at one of
	// them helps most. Missing: any station is as good.
	Unseen []string `json:"unseen,omitempty"`
	// Look is the search for the stations in the background, or the last one.
	Look *Look `json:"look,omitempty"`
}

// How a search in the background ends.
const (
	LookDone = "done" // the places are checked
	LookNone = "none" // no station was seen in time
	LookOff  = "off"  // the stations are seen clearly, but not where SteamVR has them
)

// Look is a search for the stations while another program is in front.
type Look struct {
	On bool `json:"on"`
	// Seen counts the stations that were really seen since it began.
	Seen  int    `json:"seen"`
	Ended string `json:"ended"`
}

func (l *Look) valid() bool {
	return l == nil || l.Seen >= 0 && (l.Ended == "" || l.Ended == LookDone || l.Ended == LookNone || l.Ended == LookOff)
}

// Find asks the headset to look for the stations now, without its window.
type Find struct {
	T string `json:"t"` // look
}

// Placed is a station in a world.
type Placed struct {
	ID      string `json:"id"`
	Kind    int    `json:"kind,omitempty"`
	Channel int    `json:"channel,omitempty"`
	P       geo.V3 `json:"p"`
	Q       geo.Q  `json:"q"`
	Seen    int    `json:"seen,omitempty"`
	// N is the number that the headset shows beside the station while the user measures it. 0: it has none.
	N int `json:"n,omitempty"`
}

// Pose of the station.
func (p Placed) Pose() geo.Move { return geo.Move{Q: p.Q.Unit(), P: p.P} }

// Answer has the stations that the headset has found, in its own world.
type Answer struct {
	T        string  `json:"t"`
	Room     string  `json:"room"`
	Revision uint64  `json:"revision,omitempty"` // publication order on this link, including withdrawals
	From     string  `json:"from"`
	SD       float64 `json:"sd"`
	// TrackingSD includes subsequent drift. Rollback restores the last agreed placement
	// after a displaced mount invalidates a correction. It cannot confirm the answer.
	TrackingSD float64 `json:"trackingSD,omitempty"`
	// SurveySD is the fixed part of TrackingSD for this revision.
	SurveySD     float64  `json:"surveySD,omitempty"`
	PlacementSD  *float64 `json:"placementSD,omitempty"`
	StationError float64  `json:"stationError,omitempty"`
	HandError    float64  `json:"handError,omitempty"`
	Rollback     bool     `json:"rollback,omitempty"`
	Stations     []Placed `json:"stations"`
	// Misplaced is a station excluded from every placement by this survey.
	Misplaced string `json:"misplaced,omitempty"`
	// Others are placements of the same stations that look the same: the ids have changed their places. At most 3.
	Others [][]Placed `json:"others,omitempty"`
	// Margin is how much better Stations fits the pictures than Others. Missing: the headset is sure.
	Margin *float64 `json:"margin,omitempty"`
	// Age is how long ago the stations were measured, s.
	Age float64 `json:"age,omitempty"`
}

// Note is a line of the headset for the log of the PC.
type Note struct {
	T    string `json:"t"`
	Text string `json:"text"`
}

// Layout has the stations in the lighthouse world.
type Layout struct {
	T        string   `json:"t"`
	From     string   `json:"from"`
	Stations []Placed `json:"stations"`
	// A live, unlevelled survey can change before the last station appears.
	Provisional bool   `json:"provisional,omitempty"`
	ListID      uint64 `json:"listID,omitempty"`
}

// PCState is what the PC says to the user.
type PCState struct {
	T                string  `json:"t"`
	Say              string  `json:"say"`
	NoLayout         bool    `json:"noLayout,omitempty"`
	CheckingStations bool    `json:"checkingStations,omitempty"`
	FailedChecks     bool    `json:"failedChecks,omitempty"`
	MeasuredAgain    bool    `json:"measuredAgain,omitempty"`
	Waking           bool    `json:"waking,omitempty"`
	Power            bool    `json:"power,omitempty"`
	Near             float64 `json:"near,omitempty"`
	Revision         uint64  `json:"revision,omitempty"` // the answer used by the PC
	StationError     float64 `json:"stationError,omitempty"`
	HandError        float64 `json:"handError,omitempty"`
	// Placement in force: 0 is Stations of the answer, 1 to 3 is one of Others, -1: not told yet.
	Placement int `json:"placement"`
}

// Device is a controller or tracker in the headset's world.
type Device struct {
	At   float64 `json:"at"` // sample time on the headset clock
	N    int     `json:"n"`
	Kind string  `json:"kind"`
	P    geo.V3  `json:"p"`
	Q    geo.Q   `json:"q"`
}

// Devices at a time on the headset's clock.
type Devices struct {
	T  string   `json:"t"`
	At float64  `json:"at"`
	D  []Device `json:"d"`
}

// NewSecret makes n random bytes in hexadecimal.
func NewSecret(n int) string {
	b := make([]byte, n)
	rand.Read(b)
	return hex.EncodeToString(b)
}
