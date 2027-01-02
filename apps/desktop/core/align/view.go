package align

import (
	"fmt"
	"maps"
	"math"
	"slices"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// eyes is how high the head of a standing person is, m. It only counts until the headset has told the floor.
const eyes = 1.6

// Pose is a place in the headset's world, m, y is up from the floor, and the rotation w x y z. The front is -z.
type Pose struct {
	P geo.V3 `json:"p"`
	Q geo.Q  `json:"q"`
}

// Thing is a device in the picture of the room. Headset is where the headset's world has it, SteamVR where SteamVR
// shows it; when both are the same, the alignment is right.
type Thing struct {
	ID         string `json:"id"`
	Kind       string `json:"kind"`       // station, left, right, controller, tracker
	Generation int    `json:"generation"` // of a station
	Channel    int    `json:"channel"`    // of a station 2.0, 0: not known
	Valid      bool   `json:"valid"`      // SteamVR tracks it now
	Headset    *Pose  `json:"headset"`
	SteamVR    *Pose  `json:"steamvr"`
	// Part is the local tracker assignment. It is absent if unknown.
	// Chosen distinguishes a manual choice from an automatic estimate.
	// Neither changes the SteamVR role.
	Part   string `json:"part,omitempty"`
	Chosen bool   `json:"chosen,omitempty"`
	// Battery is the charge in percent (0 to 100). A missing value is unknown.
	Battery *int `json:"battery,omitempty"`
	// Charging is independent of Battery. A missing value is unknown.
	Charging *bool `json:"charging,omitempty"`
	// Connected is SteamVR's connection state, independent of tracking.
	// A disconnect does not establish why the device went away.
	Connected *bool `json:"connected,omitempty"`
	// CanPowerOff requires a connected controller or tracker with a supported driver.
	CanPowerOff bool `json:"canPowerOff,omitempty"`
	// Seen: the headset has seen this station. Others have their place in the headset's world only from the list.
	Seen bool `json:"seen"`
	// Wanted: the looks have shown another station, but not this one for a while. It is the one to look at.
	Wanted bool `json:"wanted,omitempty"`
	// Misplaced: the headset excluded this station from the fit.
	Misplaced bool `json:"misplaced,omitempty"`
	// Number is what the headset calls the station. 0: it has not told.
	Number int `json:"number,omitempty"`
	// OffMM is how far the two places of a station are from each other, 0: not known.
	OffMM float64 `json:"offMM"`
}

// Hold tells if the devices are kept in their places now, also without the headset app.
type Hold struct {
	On     bool    `json:"on"`
	NearMM int     `json:"nearMM"` // the last expected error, 0: not known
	Age    float64 `json:"age"`    // since the stations were measured or seen again, s; -1: not known
}

// View is what a window shows.
type View struct {
	Pairing *link.Pairing `json:"pairing"`
	Say     Say           `json:"say"`
	// NearMM is the expected error of hands, hip and feet; 0: not known.
	NearMM int `json:"nearMM"`

	Linked  bool   `json:"linked"`
	Headset string `json:"headset"`
	Step    string `json:"step"`

	SteamVR   bool `json:"steamvr"`
	TapFailed bool `json:"tapFailed,omitempty"`
	Head      bool `json:"head"`
	// Away: SteamVR had the head since it started and does not get it now. The headset is off, or the stream has ended.
	Away         bool `json:"away,omitempty"`
	Devices      int  `json:"devices"`
	StaleDevices int  `json:"staleDevices,omitempty"`

	// Locked counts known positions. One observation can restore a whole layout.
	Locked int `json:"locked"`
	// Kept: the headset stands by the places from before a sleep. It checks them by itself when it sees a station.
	Kept bool `json:"kept,omitempty"`
	// Recalls: the headset looks for the room that it remembers. One look at a station can be enough.
	Recalls bool `json:"recalls"`
	// A previous measurement belongs to a different headset world. The
	// background search can start only after SteamVR supplies its list.
	ChangedRoom bool `json:"-"`
	// Located: the headset still stands by the places of the stations. The sync needs no look at them after a restart of
	// SteamVR.
	Located bool `json:"-"`
	// Carry the observation with the same snapshot as the recovery state.
	RecallSight string `json:"-"`
	// Pauses: the user has not allowed the headset app to go on in the background.
	Pauses bool `json:"pauses"`

	Stations          int    `json:"stations"` // stations in the selected PC layout
	ProvisionalLayout bool   `json:"provisionalLayout,omitempty"`
	Found             int    `json:"found"` // stations with headset observations
	From              string `json:"from"`
	// Matching distinguishes a late list from a head match or a large reported error.
	Matching      bool `json:"matching,omitempty"`
	SurveyDelayed bool `json:"surveyDelayed,omitempty"`
	FailedChecks  bool `json:"failedChecks,omitempty"`
	LowAccuracy   bool `json:"lowAccuracy,omitempty"`
	MeasuredAgain bool `json:"measuredAgain,omitempty"`
	FailedAgain   bool `json:"failedAgain,omitempty"`

	Rival string `json:"rival"`

	// Ways is how many placements of the stations are possible, Placement the one in force, -1: not told yet.
	Ways      int `json:"ways"`
	Placement int `json:"placement"`
	// Doubtful: the placement in force can be wrong, because only one walk speaks for it. The user can refuse it.
	Doubtful bool `json:"doubtful"`
	// Refused: the user has done that and can take it back.
	Refused bool `json:"refused"`

	Hold Hold `json:"hold"`
	// CanLook: the headset can look for the stations now, without its window.
	CanLook bool      `json:"canLook"`
	Look    link.Look `json:"look"`
	// CheckedS is how long ago the headset has seen a station, s. -1: it does not tell.
	CheckedS float64 `json:"checkedS"`
	// Floor: the height of the floor is known. If not, it is guessed from the height of the head.
	Floor bool `json:"floor"`
	// FloorChangeCM compares SteamVR's floor to the last alignment. Positive is higher.
	FloorChangeCM int `json:"floorChangeCM"`
	// FloorComparedToHeadset: the number is against the floor that the headset has measured, not the last alignment.
	FloorComparedToHeadset bool `json:"floorComparedToHeadset"`
	// Rough: the head match or the station placement is still provisional.
	Rough bool `json:"rough"`
	// Lower is how much too low SteamVR has the devices, m, and Turned how far they are turned about the vertical,
	// degrees. Both are 0 until a station is known on both sides.
	Lower  float64 `json:"lower"`
	Turned float64 `json:"turned"`
	Me     *Pose   `json:"me"`
	Things []Thing `json:"things"`
	// Open is set while Placement is not told. nil: nothing is measured, or it is told.
	Open *Open `json:"open,omitempty"`

	// StationError is how exact the places of the stations are, and HandError those of the controllers and trackers, m.
	// Nil: not known.
	StationError *float64 `json:"stationError,omitempty"`
	HandError    *float64 `json:"handError,omitempty"`

	// Parts of the error in mm, 0: not known. The user gets no numbers of them, only what makes the largest one smaller.
	MatchMM float64 `json:"matchMM"`
	LookMM  float64 `json:"lookMM"`
	MissMM  float64 `json:"missMM"`
}

// worldNow is the best known way from the headset's world to SteamVR's; from the two newest heads if there is no
// better one, which is only good for a picture.
func (a *tracking) worldNow(v, h match.Pose, paired bool) (geo.Move, bool) {
	if a.sure {
		return a.world, true
	}
	if r := a.match.Result(); r.State == match.NeedMove && r.Near < pictureNear {
		return r.World, true
	}
	if !paired || math.Abs(v.T-h.T) > fresh {
		return geo.Still, false
	}
	q := geo.Yaw(v.Q.Mul(h.Q.Inv()).YawOf())
	return geo.Move{Q: q, P: v.P.Sub(q.Rot(h.P))}, true
}

// Slices are borrowed only while the caller holds the lock. No tracks,
// runtime or store are needed to draw the room.
type picture struct {
	decision
	frame                          vr.Frame
	model, from                    string
	state                          link.State
	placements                     []link.Placed
	locked                         int
	ways                           int
	doubtful, refused              bool
	heldNear, age, near, miss, top float64
	now                            float64
	floor                          floorNote
	canLook                        bool
	background                     link.Look
	checked                        float64
	head, own                      match.Pose
	world, shown, place            geo.Move
	known, streamed                bool
	orders                         []order
	numbers                        map[string]int
	parts, chosen                  map[string]string
	batteries                      map[string]steamvr.Battery
	power                          map[string]steamvr.PowerDevice
	misplaced                      string
}

// floorNow is the height of the floor in the headset's world, which begins where the head was at the start.
func (a *picture) floorNow() (y float64, known bool) {
	if a.state.Floor != nil {
		return *a.state.Floor, true
	}
	// A streamer puts the head above the floor of SteamVR. One that begins at the head would show no person's height.
	if h := a.head; a.known && h.P[1] > .7 && h.P[1] < 2.3 {
		return a.world.Inv().At(geo.V3{h.P[0], 0, h.P[2]})[1], true
	}
	if math.IsInf(a.top, 0) {
		return 0, false
	}
	return a.top - eyes, false
}

// DriverSession identifies the loaded driver even if installation precedes
// the first Step. A separate reader leaves the alignment tracks untouched.
func (a *Aligner) DriverSession() uint64 {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.runtime != nil {
		return a.frame.Session
	}
	r, err := a.Open()
	if err != nil {
		return 0
	}
	defer r.Close()
	f, err := r.Poll()
	if err != nil {
		return 0
	}
	return f.Session
}

// Say reads just the tray state without building the room view.
func (a *Aligner) Say() Say {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.say != Aligned && a.say != Holding {
		return a.say
	}
	return currentSay(a.decision())
}

// Kept: the devices stand where they stood before the sleep, and can be used.
func (a *Aligner) Kept() bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.say == Relook && a.decision().kept
}

// SetBatteries takes ownership of the latest readings. A closed session sends nil.
func (a *Aligner) SetBatteries(b map[string]steamvr.Battery) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.batteries = b
}

// View copies the state for a window.
func (a *Aligner) View() View {
	v, _, _ := a.Snapshot()
	return v
}

// Snapshot includes the driver session and its request to restart SteamVR.
func (a *Aligner) Snapshot() (View, uint64, bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	head, hasHead := a.match.SteamVR.Last()
	own, hasOwn := a.match.Headset.Last()
	world, known := a.worldNow(head, own, hasHead && hasOwn)
	p := picture{
		decision: a.decision(), frame: a.frame, model: a.headset.Model, from: a.layout.From, state: a.state,
		locked: a.state.Locked, ways: a.picker.count(), doubtful: a.placed && a.picker.doubtful(a.margin()), refused: len(a.picker.wrong) != 0,
		now: a.now, heldNear: a.heldNear, age: -1, near: a.near, miss: a.miss, top: a.top, floor: a.floor.floorNote,
		head: head, own: own, world: world, known: known, streamed: a.streamed, shown: a.mover.shown(world), place: a.place,
		numbers: a.numbers, misplaced: a.misplaced(), parts: a.parts.automatic(), chosen: a.parts.chosen, batteries: a.batteries,
	}
	if a.frame.Session == a.power.session {
		p.power = a.power.devices
	}
	p.canLook, p.background, p.checked = a.canLook(), a.headsetInput.look(a.now), -1
	// A closed session can retain its orders for a restart. An empty set of
	// SteamVR guesses would replace the headset's own picture in the window.
	if a.placed {
		p.orders = a.orders()
	}
	if a.answer != nil {
		p.placements = a.answer.Stations
		if !a.linked || a.state.Revision != a.answer.Revision || a.state.Room != a.answer.Room || a.picker.at != 0 {
			p.state.Confirmed, p.state.Mismatched = nil, nil
		}
		p.locked = max(p.locked, len(p.placements))
	}
	if a.measured != nil {
		p.age = a.now - max(a.measuredAt, a.checkedAt)
	}
	if a.linked && !math.IsInf(a.checkedAt, 0) {
		p.checked = a.now - a.checkedAt
	}
	if a.placed && a.picker.at != 0 {
		// Only the primary order carries picture counts. The marks belong to places.
		p.placements = slices.Clone(a.picker.ways[a.picker.at].list)
		for _, s := range a.answer.Stations {
			if s.Seen == 0 {
				continue
			}
			best, distance := -1, samePlace
			for i, at := range p.placements {
				if d := s.P.Dist(at.P); d < distance {
					best, distance = i, d
				}
			}
			if best >= 0 {
				p.placements[best].Seen = s.Seen
			}
		}
	}
	v, session, restart := snapshot(p)
	if (v.Say == Slept || v.Say == Relook) && v.Linked && v.Head && p.stream == "" &&
		a.state.Awake && a.state.Room != "" && a.state.Room == a.room {
		switch a.state.RecallSight {
		case "none", "seen":
			v.RecallSight = a.state.RecallSight
		}
	}
	v.Matching = p.matching && (v.Say == Joining || v.Say == StationWait)
	v.SurveyDelayed = v.Say == Early && p.surveyAge >= solvingTime
	v.ProvisionalLayout = v.Stations > 0 && !a.layout.Ready
	v.FailedChecks = a.stationChecksFailed()
	v.LowAccuracy = v.FailedChecks && a.rejectedList() && a.state.Hint == "accuracy"
	v.MeasuredAgain = a.measuredAgain
	v.FailedAgain = v.FailedChecks && v.MeasuredAgain
	station, hand := a.shownAccuracy(v.Say)
	if station > 0 {
		v.StationError = &station
	}
	if hand > 0 {
		v.HandError = &hand
	}
	return v, session, restart
}

func snapshot(a picture) (View, uint64, bool) {
	v := View{
		Say: currentSay(a.decision), Linked: a.linked, Headset: a.model, Step: a.state.Step, SteamVR: a.running, TapFailed: a.frame.TapFailed,
		Head: a.freshHead && !a.stale, Stations: a.stations, From: a.from, Rival: a.rival.Moves + a.rival.Aligns,
		Locked: a.locked, Recalls: a.recalls, ChangedRoom: a.changedRoom, Located: a.located, Pauses: a.state.Pauses, Things: []Thing{},
		Ways: a.ways, Placement: a.placement, Doubtful: a.doubtful, Refused: a.refused,
		CanLook: a.canLook, Look: a.background, CheckedS: a.checked,
	}
	v.Kept = v.Say == Relook && a.kept
	// After a restart of this app the driver still has the move of the stream.
	v.Away = a.running && !v.Head && (a.streamed || a.on)
	fits := !a.pending && !a.recheck && (v.Say == Holding || a.sure && a.placed && a.placement >= 0 && !a.needsLook && !a.remeasure && a.miss < movedLimit &&
		v.Say != NoHead && v.Say != Paused && v.Say != Slept && v.Say != Relook && v.Say != Asleep)
	v.Hold = Hold{On: a.running && a.on && a.settled && fits, NearMM: int(math.Round(a.heldNear * 1000)), Age: a.age}
	if v.Say == Aligned {
		v.NearMM = int(math.Round(a.expected * 1000))
		v.FloorChangeCM, v.FloorComparedToHeadset = a.floor.changeCM, a.floor.byHeadset
	}
	if a.sure {
		v.MatchMM = a.near * 1000
	}
	if a.answered {
		v.LookMM, v.MissMM = a.look*1000, a.miss*1000
	}
	floor, known := a.floorNow()
	v.Floor, v.Rough = known, !a.sure || a.early || a.surveying && !a.settled || a.stationWait || a.remeasure || a.needsLook && a.roughly
	pose := func(m geo.Move) *Pose { return &Pose{geo.V3{m.P[0], m.P[1] - floor, m.P[2]}, m.Q} }

	v.Open = a.openNow(pose)
	if h := a.own; a.freshHeadset {
		v.Me = pose(geo.Move{Q: h.Q, P: h.P})
	} else if h := a.head; a.sure && a.freshHead {
		v.Me = pose(a.world.Inv().Of(geo.Move{Q: h.Q, P: h.P})) // the headset app is silent
	}
	looked := map[string]bool{}
	// The guide can fill every bar after a fit. Only the answer and independent
	// observations tell which of its listed stations were actually seen.
	if a.answered {
		for _, s := range a.placements {
			looked[s.ID] = s.Seen > 0 || slices.Contains(a.state.Confirmed, s.ID)
			if looked[s.ID] {
				v.Found++
			}
		}
	} else if len(a.state.Stations) == 0 {
		// Before the PC sends a list the headset can only give a count.
		v.Found = max(a.locked, len(a.state.Places))
	} else {
		for _, p := range a.state.Stations {
			if p.Part >= 1 {
				v.Found++
			}
		}
	}
	seen := map[string]geo.Move{} // what the headset has measured before there is an answer
	numbers := map[string]int{}
	if !a.placed && a.linked {
		for i, p := range a.state.Places {
			if p.ID == "" {
				p.ID = fmt.Sprintf("seen %d", i+1)
			}
			seen[p.ID], numbers[p.ID] = p.Pose(), p.N
		}
	}
	for _, d := range a.frame.Devices {
		kind := nameOf(d)
		if d.Kind == vr.Station {
			kind = "station"
		}
		if kind == "" || d.T == 0 {
			continue
		}
		// Stations can report only once. Retain the last pose of a lost
		// controller or tracker but stop counting it as tracked.
		if kind != "station" {
			if d.Valid && a.now-d.T > deviceFresh {
				d.Valid = false
				v.StaleDevices++
			} else if d.Valid {
				v.Devices++
			}
		}
		t := Thing{ID: d.Serial, Kind: kind, Generation: d.Generation, Channel: d.Channel, Valid: d.Valid}
		if info, ok := a.power[d.Serial]; ok && matchesPowerDevice(d, info) {
			t.Connected = new(info.Connected)
			t.CanPowerOff = info.Connected && info.CanPowerOff
		}
		if d.Kind == vr.Tracker && d.Serial != "" && (len(a.parts) != 0 || len(a.chosen) != 0) {
			key := hashed(d.Serial)
			t.Part, t.Chosen = a.chosen[key]
			if !t.Chosen {
				t.Part = a.parts[key]
			}
		}
		if kind == "station" {
			seenByHeadset, listed := looked[d.Serial]
			t.Misplaced = a.misplaced != "" && a.misplaced == d.Serial ||
				listed && !seenByHeadset && slices.Contains(a.state.Mismatched, d.Serial)
			if len(a.numbers) > 0 {
				t.Number = a.numbers[hashed(d.Serial)]
			}
			if n := numbers[d.Serial]; n > 0 {
				t.Number = n
			}
		} else if b, ok := a.batteries[d.Serial]; ok {
			if b.Percent != nil {
				t.Battery = new(*b.Percent)
			}
			if b.Charging != nil {
				t.Charging = new(*b.Charging)
			}
		}
		// A station can have pictures before SteamVR reports the second one.
		t.Seen = kind == "station" && looked[d.Serial]
		t.Wanted = kind == "station" && a.linked && a.placed && slices.Contains(a.state.Unseen, d.Serial)
		if a.known {
			t.SteamVR = pose(a.shown.Of(d.Pose))
		}
		if t.Misplaced {
			// Projecting the disputed SteamVR pose would invent a headset sighting.
			t.Seen, t.Wanted = false, false
			delete(seen, d.Serial)
		} else if a.placed {
			t.Headset = pose(a.place.Of(d.Pose))
		} else if m, ok := seen[d.Serial]; ok {
			t.Headset, t.Seen = pose(m), true
			delete(seen, d.Serial)
		}
		if kind == "station" && t.SteamVR != nil && t.Headset != nil {
			t.OffMM = t.SteamVR.P.Sub(t.Headset.P).Len() * 1000
			v.Lower = t.Headset.P[1] - t.SteamVR.P[1]
			v.Turned = t.SteamVR.Q.Mul(t.Headset.Q.Inv()).YawOf() * 180 / math.Pi
		}
		v.Things = append(v.Things, t)
	}
	for _, id := range slices.Sorted(maps.Keys(seen)) {
		v.Things = append(v.Things, Thing{ID: id, Kind: "station", Headset: pose(seen[id]), Seen: true, Number: numbers[id]})
	}
	return v, a.frame.Session, a.frame.Restart && !a.frame.Stalled
}
