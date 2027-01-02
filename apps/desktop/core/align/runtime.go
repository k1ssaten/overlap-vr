package align

import (
	"errors"
	"slices"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

type steamInput struct {
	runtime  vr.Runtime
	openAt   float64
	old      bool
	frame    vr.Frame
	waiting  bool // no new driver frame
	resuming bool // wait for fresh head pairs before moving
	streamer string
	layout   room.Layout
	survey   survey

	houseActive, houseReady bool
	houseSeen, houseSettled bool // cumulative, even across SteamVR restarts

	provisional bool // this session has a driver command from one station
	streamed    bool // SteamVR has had the head since it started
}

// OpenHouseHistory includes a live source even when its list was not selected.
func (a *Aligner) OpenHouseHistory() (seen, settled bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.houseSeen, a.houseSettled
}

// The driver retains unseen stations and retires reused slots.
// The survey needs the raw poses even when the selected layout does not change.
func (s *Aligner) stations(source room.Source, now float64) (room.Layout, bool) {
	steam := room.OfDevices(s.frame.Devices)
	house, ok := source.Layout()
	s.houseActive, s.houseReady = ok, ok && house.Ready
	s.houseSeen = s.houseSeen || ok
	s.houseSettled = s.houseSettled || s.houseReady
	next := room.Best(steam, house, ok)
	pending := s.survey.pending()
	s.survey.observe(now, next.Ready, steam.Stations, s.misplaced())
	if !pending && s.survey.pending() {
		s.survey.before = s.layout.Stations
	}
	if !next.Ready && len(house.Stations) != len(steam.Stations) {
		s.survey.before = nil // A station can join either source first.
	}
	return next, next.Ready != s.layout.Ready || next.From != s.layout.From || !slices.Equal(next.Stations, s.layout.Stations)
}

func (a *Aligner) poll() (poses int) {
	wasWaiting := a.waiting
	a.waiting = false
	if a.runtime == nil {
		if a.now-a.openAt < openEvery {
			return
		}
		a.openAt = a.now
		r, err := a.Open()
		a.old = errors.Is(err, vr.ErrVersion)
		if err != nil {
			return
		}
		a.log("SteamVR connected")
		a.runtime = r
		// What an earlier run has set stays until there is something better.
		if m, on := r.Moved(); on {
			a.mover = mover{now: m, goal: m, on: true, at: a.now, inherited: true, room: a.lastRoom}
		}
	}
	f, err := a.runtime.Poll()
	if err != nil {
		a.closeRuntime(err)
		return
	}
	if f.Session != a.frame.Session {
		a.provisional = f.Session != 0 && f.Session == a.Store.ProvisionalSession()
	}
	if f.Stalled || f.Beat != 0 && f.Beat == a.frame.Beat {
		a.waiting = true
		if f.Stalled {
			a.frame.Session, a.frame.Beat, a.frame.Stalled = f.Session, f.Beat, true
		}
		return
	}
	if a.frame.Stalled {
		a.resume()
	}
	if f.Streamer != "" && f.Streamer != a.streamer {
		// Do not fit two streamers together or keep the old match marked good.
		if a.streamer != "" {
			// The first move in the new world must not glide from the old one.
			a.mover = mover{}
			a.floor = floorCheck{}
		}
		a.match.SteamVR.Clear()
		a.silent = silent{}
		a.streamer = f.Streamer
		// Only the tracking system identifies the driver. The same headset
		// model can be supplied by several different streaming programs.
		name, _, _ := strings.Cut(f.Streamer, " ")
		a.saves.pending = append(a.saves.pending, func() { a.Store.KeepStreamer(name) })
		a.log("SteamVR head source (tracking system and model): %q", a.streamer)
		a.learned(a.Store.Offset(a.key()))
	}
	poses = len(f.Heads)
	a.streamed = a.streamed || poses > 0
	for _, p := range f.Heads {
		if a.resuming && a.recovery.since == 0 && a.sure && a.headsetNow() && a.match.Result().State == match.Good {
			// Compare fresh pairs before resuming any correction.
			a.match.Resume()
			a.silent = silent{rate: a.silent.rate}
			a.recovery.since, a.recovery.gap = p.T, p.T
		}
		if shift, stop := a.follow(p, a.now, a.linked, a.log); stop {
			a.mover.going = false
		} else if shift != nil && a.headset.ID == "" && a.mover.on {
			a.mover.aim(shift.Of(a.mover.goal), p.P)
		}
		a.match.SteamVR.Add(p)
	}
	f.Heads = nil
	previous := a.frame.Devices
	a.frame = f
	next, changed := a.stations(a.House, a.now)
	if changed {
		if sigma := a.stationSigma(next); sigma >= room.MaxMiss && a.stationSigma(a.layout) < room.MaxMiss {
			a.log("%s station uncertainty %.1f mm", next.From, sigma*1000)
		}
		a.reframe(next, previous)
		a.layout = next
	}
	if changed || wasWaiting && a.pending {
		// A change of raw origin affects the very next device pose.
		a.fitStations(a.answer, a.layout)
	}
	if a.survey.pending() && deviceJumped(previous, f.Devices) {
		a.survey.before = nil
	}
	a.picker.worn.add(f.Devices)
	return poses
}

func (a *Aligner) resume() {
	gap := a.now - a.frame.Beat
	a.log("SteamVR stalled for %.2f s", gap)
	if s := &a.survey; len(s.bases) != 0 {
		// No evidence of stillness or controller height during the gap.
		pause := a.now - s.last
		s.start, s.still, s.last, s.waist = s.start+pause, s.still+pause, a.now, 0
	}
	a.mover.going = false
	a.resuming = true
}

// A new origin can turn an earlier walk into evidence for the opposite
// station order. A single station can move on its own, so require agreement.
func (a *Aligner) reframe(next room.Layout, previous []vr.Device) {
	old, w := a.layout, &a.picker.worn
	if w.tracks == nil {
		return
	}
	var from, to []geo.Move
	for i, station := range old.Stations {
		if station.ID == a.misplaced() {
			continue
		}
		if i > 0 && station.ID == old.Stations[i-1].ID {
			continue
		}
		for _, b := range next.Stations {
			if station.ID == b.ID {
				from, to = append(from, station.Pose), append(to, b.Pose)
				break
			}
		}
	}
	if len(from) > 0 && slices.Equal(from, to) {
		return // the list changed but the common stations did not
	}
	by, miss := geo.FitPoses(from, to)
	if len(from) < 2 || !(miss < movedLimit) {
		w.clear()
		return
	}

	// A rigid update to the raw frame also moves the next hand pose.
	// Preserve any glide already in progress in the headset's world.
	if a.mover.on && a.placed && old.From == room.SteamVR && next.From == room.SteamVR &&
		old.Ready && next.Ready && len(from) == len(old.Stations) && len(to) == len(next.Stations) &&
		miss < restP && w.followed(previous, a.frame.Devices, by) {
		back := by.Inv()
		a.mover.now = a.mover.now.Of(back)
		a.mover.goal = a.mover.goal.Of(back)
	}
	w.raw = by.Of(w.raw)
}

// RetireDriver handles a file comparison that finished after the first frame.
// SteamVR may have restarted during the comparison.
func (a *Aligner) RetireDriver(session uint64) {
	a.mu.Lock()
	defer a.finish()
	if a.runtime != nil && a.frame.Session == session {
		a.closeRuntime(vr.ErrVersion)
	}
}

func (a *Aligner) closeRuntime(err error) {
	a.log("SteamVR: %v", err)
	a.old = errors.Is(err, vr.ErrVersion)
	a.runtime.Close()
	a.runtime, a.frame, a.streamed = nil, vr.Frame{}, false
	a.waiting, a.resuming = false, false
	a.dropLayout()
	a.layout, a.silent = room.Layout{}, silent{}
	a.survey = survey{}
	a.tracking.forget()
	a.picker.worn.clear()
	a.placed = false
	a.pending = false
	a.mover = mover{}
	a.floor = floorCheck{}
	a.openAt = a.now
}

// SteamStations lists only the tracking references that SteamVR placed in
// the room. A nil list means no Lighthouse device has appeared yet. Its
// controllers and trackers can be registered before their first valid pose.
func (a *Aligner) SteamStations() room.PowerRoom {
	a.mu.Lock()
	defer a.mu.Unlock()
	var stations room.PowerRoom
	numbers := map[string]int{}
	var ids []string
	for _, d := range a.frame.Devices {
		if stations == nil && (d.Kind == vr.Station || d.Kind == vr.Controller || d.Kind == vr.Tracker) {
			stations = room.PowerRoom{}
		}
		if d.Kind == vr.Station && d.Valid {
			stations[d.Serial] = room.PowerStation{Generation: d.Generation, Channel: d.Channel}
			ids = append(ids, d.Serial)
			if len(a.numbers) > 0 {
				numbers[d.Serial] = a.numbers[hashed(d.Serial)]
			}
		}
	}
	room.NumberStations(ids, numbers)
	for id, st := range stations {
		st.Number = numbers[id]
		stations[id] = st
	}
	return stations
}

// RuntimeSummary reads only the current frame and list. The caller records no station IDs.
func (a *Aligner) RuntimeSummary() (s struct {
	Driver, House, Ready bool
	Count, One, Two      int
	Streamer             string
}) {
	a.mu.Lock()
	defer a.mu.Unlock()
	s.Driver = a.runtime != nil
	if !s.Driver {
		return
	}
	s.House, s.Ready, s.Streamer = a.houseActive, a.houseReady, a.frame.Streamer
	s.Count = len(a.layout.Stations)
	for _, v := range a.layout.Stations {
		switch v.Kind {
		case 1:
			s.One++
		case 2:
			s.Two++
		}
	}
	return
}
