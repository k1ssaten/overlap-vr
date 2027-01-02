package power

import (
	"context"
	"log/slog"
	"maps"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/power/ble"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
)

type Controller struct {
	store    *store.Store
	listed   func() room.PowerRoom
	server   func() (running, known bool)
	open     func() (ble.Radio, error)
	log      *slog.Logger
	changed  chan struct{}
	check    chan operation
	commands chan command
	stopped  chan struct{}

	// Only the wake worker and Run after joining it use these fields.
	deferred map[string]bool
	observed bool
	lastExit time.Time

	mu      sync.Mutex
	status  Status
	queue   []command
	batch   []command
	allowed bool
	seen    map[string]int64 // first SteamVR pose this session, zero when superseded by hand
}

func New(s *store.Store, listed func() room.PowerRoom, log *slog.Logger) *Controller {
	return &Controller{
		store: s, listed: listed, server: setup.ServerRunning, open: ble.New, log: log,
		changed: make(chan struct{}, 1), check: make(chan operation, 1), commands: make(chan command), stopped: make(chan struct{}),
	}
}

func (c *Controller) Changed() {
	select {
	case c.changed <- struct{}{}:
	default:
	}
}

// Switch supplies the headset with the two flags, without a station list on every frame.
func (c *Controller) Switch() (enabled, waking bool) {
	enabled = c.store.Settings().StationPower
	c.mu.Lock()
	defer c.mu.Unlock()
	return enabled, c.status.State == "waking"
}

func (c *Controller) manual() bool {
	s := c.status
	return c.allowed && len(s.Stations) > 0 && s.State != "no-bluetooth"
}

func (c *Controller) Status() Status {
	c.mu.Lock()
	defer c.mu.Unlock()
	s := c.snapshot()
	for i := range s.Stations {
		st := &s.Stations[i]
		if st.State == "on" && time.Now().Before(st.readyAt) {
			st.State, st.Busy = "waking", true
		}
	}
	for _, cmd := range c.queue {
		s.mark(cmd)
	}
	return s
}

// snapshot excludes queued commands so a worker only handles its own batch.
func (c *Controller) snapshot() Status {
	s := c.status
	s.Manual = c.manual()
	s.Running = c.seen != nil
	s.Stations = slices.Clone(s.Stations)
	// A Bluetooth job can still be waiting for other stations. Its older
	// results must not hide a station that SteamVR has since placed.
	for i := range s.Stations {
		st := &s.Stations[i]
		if at := c.seen[st.Serial]; at != 0 && !st.Busy && (st.State != "on" || st.Failure != "") {
			st.State, st.Assumed, st.Time = "on", true, at
			st.Failure, st.LastKnown = "", ""
		}
	}
	return s
}

func (c *Controller) publish(s Status) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.status = s
	c.status.Stations = slices.Clone(s.Stations)
}

// SteamVR can retain a station pose after losing sight of it. Treat it as
// evidence to skip a wake for this start, not as a motor readback.
func (c *Controller) seenStation(id string, list room.PowerRoom) bool {
	c.mu.Lock()
	_, seen := c.seen[id]
	_, listed := list[id]
	if !seen && listed {
		c.seen[id] = time.Now().Unix()
	}
	c.mu.Unlock()
	if !seen && listed && c.store.StationSleepRequested(id) {
		c.store.KeepStationSleep(id, false)
	}
	return seen || listed
}

// Run watches the server independently of the headset, driver and dashboard.
// Cancel and join the last job before creating another WinRT apartment.
func (c *Controller) Run(ctx context.Context) {
	defer close(c.stopped)
	defer c.abortPending()
	if !c.store.Wait(ctx) {
		return
	}
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	var stations room.PowerRoom
	var active operation
	var cancel context.CancelFunc
	var finished chan error
	var ended bool
	var result error
	stop := func() {
		if finished == nil {
			return
		}
		cancel()
		if !ended {
			result = <-finished
		}
		if active.switching() {
			c.complete(result)
		}
		active, finished, ended = disabled, nil, false
	}
	defer stop()
	start := func(op operation) {
		c.mu.Lock()
		s := c.snapshot()
		if !op.adapterOnly() {
			s = s.next(op, stations)
		}
		if op == read {
			// Prefer the new reading to any pose already in the driver.
			for id := range c.seen {
				c.seen[id] = 0
			}
		}
		c.mu.Unlock()
		if op.switching() {
			c.admit(op, &s)
		} else if !op.adapterOnly() {
			c.publish(s)
		}
		job, done := context.WithCancel(ctx)
		reply := make(chan error)
		active, cancel, finished = op, done, reply
		targets := stations
		go func() { reply <- c.run(job, s, targets, op) }()
	}

	checkAdapter := func(enabled bool) {
		if enabled {
			start(probe)
		} else {
			start(disabled)
		}
	}

	// The exit delay belongs to the session, not to a Bluetooth job. A
	// manual job can span either edge of the session and keeps the radio.
	var began, sleepAt, observeUntil time.Time
	var needWake bool
	reset := true
	for ctx.Err() == nil {
		enabled := c.store.Settings().StationPower
		up, known := c.server()
		enter := known && up && began.IsZero()
		leave := known && !up && !began.IsZero()
		if reset || enter || leave {
			if !active.switching() {
				stop()
			}
			if reset {
				stations = validRoom(c.store.PowerRoom())
			}
			c.deferred = nil
			if enter || leave {
				observeUntil, c.observed = time.Time{}, false
			}
			sleepAt = time.Time{}
			needWake = enabled && known && up
			if enter {
				began = time.Now()
			}
			if leave {
				if enabled {
					delay := exitDelay
					if time.Since(began) < shortSession {
						delay = restartDelay
					}
					sleepAt = time.Now().Add(delay)
				}
				began = time.Time{}
			}
			c.session(stations, enter, leave, enabled)
		}

		// Check the process before releasing the batch. SteamVR can have
		// started during the last write, before the next clock tick.
		if ended {
			stop()
		}
		if known && up {
			raw := c.listed()
			if raw != nil && observeUntil.IsZero() {
				observeUntil = time.Now().Add(25 * time.Second)
			}
			list := validRoom(raw)
			// A partial list cannot retire a sleeper. A new room invalidates
			// the targets and the name checks of the previous discovery.
			changed := !subset(list, stations)
			if changed {
				stop()
				c.abortPending()
			}
			if changed || finished == nil && len(list) == len(stations) && !maps.Equal(stations, list) {
				if err := c.store.KeepPowerRoom(list); err != nil {
					c.log.Warn("station list not saved")
					if changed {
						stations = nil // Neither the old room nor an unsaved room is a target.
					}
				} else {
					stations = list
				}
				c.refresh(stations)
			}
			allSeen := true
			for id := range stations {
				if !c.seenStation(id, list) {
					allSeen = false
				}
			}
			// Do not hold the radio during the observation window. Only
			// the stations deferred by the first pass get a second look.
			if finished == nil && !c.observed && !observeUntil.IsZero() && !time.Now().Before(observeUntil) {
				c.observed = true
				if enabled && len(c.deferred) > 0 {
					needWake = true
				}
			}
			if allSeen {
				needWake = false
				if active == wake {
					stop()
					c.refresh(stations)
				}
			}
		}

		c.mu.Lock()
		c.allowed = known
		var next operation
		if len(c.queue) > 0 {
			next = c.queue[0].op
		}
		c.mu.Unlock()
		due := known && !up && !sleepAt.IsZero() && !time.Now().Before(sleepAt)
		if due && active == read {
			stop()
		}
		if finished == nil {
			switch {
			case next.switching():
				start(next)
			case needWake && known && up:
				needWake = false
				start(wake)
			case due:
				sleepAt = time.Time{}
				start(sleep)
			case reset || enter:
				checkAdapter(enabled)
			}
		}
		reset = false
		select {
		case <-ctx.Done():
			return
		case <-c.changed:
			reset = true
		case <-tick.C:
		case result = <-finished:
			ended = true
		case op := <-c.check:
			if finished == nil {
				if s := c.Status(); op == read && s.Manual && !s.adapterUnavailable() {
					start(read)
				} else {
					checkAdapter(enabled)
				}
			}
		case cmd := <-c.commands:
			if c.enqueue(cmd, stations) {
				if cmd.op == turnOn {
					sleepAt = time.Time{}
				}
				if active == read {
					stop()
				}
			}
		}
	}
}

func (c *Controller) session(stations room.PowerRoom, enter, leave, enabled bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	s := c.snapshot()
	if enter {
		c.seen = make(map[string]int64)
		for _, cmd := range c.batch {
			c.byHand(cmd)
		}
		for _, cmd := range c.queue {
			c.byHand(cmd)
		}
	} else if leave {
		c.seen = nil
		// Other controllers can put the stations to sleep on exit.
		c.lastExit = time.Now()
	}
	if len(c.batch) != 0 {
		return
	}
	if enter {
		s.Stations = slices.DeleteFunc(s.Stations, func(st Station) bool {
			return !st.onSince(c.lastExit)
		})
	}
	c.status = s.next(disabled, stations)
	if enabled {
		c.status.State = "idle"
	}
	if s.adapterUnavailable() {
		c.status.State, c.status.Failure = s.State, s.Failure
	}
}

func (c *Controller) refresh(stations room.PowerRoom) {
	c.mu.Lock()
	defer c.mu.Unlock()
	s := c.snapshot()
	if s.State == "waking" || s.State == "checking" || s.State == "switching" {
		s.State = "idle"
	}
	s.Stations = s.next(read, stations).Stations
	c.status = s
}

func validRoom(list room.PowerRoom) room.PowerRoom {
	stations := make(room.PowerRoom)
	for id, st := range list {
		serial := strings.ToUpper(id)
		if len(serial) != 12 || !strings.HasPrefix(serial, "LHB-") || !hexDigits(serial[4:]) {
			continue
		}
		if serial != "LHB-00000000" && serial != "LHB-FFFFFFFF" && (st.Generation == 1 || st.Generation == 2) {
			stations[id] = st
		}
	}
	return stations
}

func subset(list, stations room.PowerRoom) bool {
	for id, st := range list {
		if stations[id].Generation != st.Generation {
			return false
		}
	}
	return true
}

func (c *Controller) current(ctx context.Context, op operation) bool {
	if op.manual() {
		return ctx.Err() == nil
	}
	if ctx.Err() != nil || !c.store.Settings().StationPower {
		return false
	}
	up, known := c.server()
	return known && up == (op == wake) && ctx.Err() == nil
}

func (s Status) next(op operation, stations room.PowerRoom) Status {
	next := Status{State: op.state()}
	ids := slices.Sorted(maps.Keys(stations))
	numbers := map[string]int{}
	for id, st := range stations {
		numbers[id] = st.Number
	}
	room.NumberStations(ids, numbers)
	for _, id := range ids {
		info := stations[id]
		st := Station{Serial: id}
		for _, old := range s.Stations {
			if old.Serial != id || old.Generation != info.Generation {
				continue
			}
			st = old
			if !op.manual() {
				// A settings change can interrupt the wait after a successful wake.
				if st.State == "waking" && st.Assumed && !st.Busy {
					st.State, st.readyAt = "on", st.powerAt.Add(spinUp)
				}
				if st.State == "no-answer" || st.Busy {
					st.State = st.LastKnown
				}
				st.LastKnown, st.Failure, st.Busy = "", "", false
			}
			break
		}
		st.Generation, st.Number, st.Channel = info.Generation, numbers[id], ""
		if info.Channel > 0 {
			st.Channel = strconv.Itoa(info.Channel)
		}
		next.Stations = append(next.Stations, st)
	}
	return next
}
