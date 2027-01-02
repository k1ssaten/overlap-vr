package power

import (
	"context"
	"log/slog"
	"slices"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/power/ble"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

const (
	exitDelay     = 15 * time.Second
	shortSession  = 10 * time.Minute
	restartDelay  = 5 * time.Minute
	spinUp        = 15 * time.Second
	scanTime      = 4 * time.Second
	deviceTimeout = 12 * time.Second
)

func failure(err error) string {
	switch err {
	case context.DeadlineExceeded:
		return "timeout"
	case ble.NoAdapter, ble.Disabled, ble.Denied, ble.NotFound, ble.ScanFailed, ambiguous, unconfirmed:
		return err.Error()
	default:
		return "communication"
	}
}

func adapter(ctx context.Context, r ble.Radio) error {
	check, stop := context.WithTimeout(ctx, 5*time.Second)
	defer stop()
	return r.Adapter(check)
}

// Windows can report a timeout or a missing device when the adapter
// disappears. Only a fresh adapter result can make that a PC-wide error.
func adapterFailure(ctx context.Context, r ble.Radio, err error) error {
	switch err {
	case ble.NoAdapter, ble.Disabled:
		return err
	case nil, ble.Denied, ble.GATTDenied, unconfirmed, unreadable:
		return nil
	}
	if fault := adapter(ctx, r); fault == ble.NoAdapter || fault == ble.Disabled || fault == ble.Denied {
		return fault
	}
	return nil
}

func wait(ctx context.Context, delay time.Duration) bool {
	select {
	case <-ctx.Done():
		return false
	case <-time.After(delay):
		return true
	}
}

type operation string

const (
	disabled operation = ""
	probe    operation = "idle"
	wake     operation = "waking"
	sleep    operation = "sleeping"
	read     operation = "checking"
	turnOn   operation = "on"
	turnOff  operation = "off"
)

func (op operation) adapterOnly() bool { return op == probe || op == disabled }
func (op operation) switching() bool   { return op == turnOn || op == turnOff }
func (op operation) manual() bool      { return op == read || op.switching() }
func (op operation) on() bool          { return op == wake || op == turnOn }

func (op operation) state() string {
	if op.switching() {
		return "switching"
	}
	return string(op)
}

func (c *Controller) run(ctx context.Context, s Status, stations room.PowerRoom, op operation) error {
	err := c.perform(ctx, &s, stations, op)
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if op.adapterOnly() {
		// Checking the PC must not renew a station's reading or erase a
		// failure that only that station can clear.
		s.State, s.Failure = op.state(), ""
		for i := range s.Stations {
			st := &s.Stations[i]
			switch st.Failure {
			case "no-bluetooth", "bluetooth-off", "denied":
				st.Failure = ""
			}
		}
	} else {
		s.State = "idle"
	}
	if err != nil && err != context.Canceled {
		s.Failure = failure(err)
		if !op.adapterOnly() {
			c.log.Warn("fault pc.power."+s.Failure, "wake", op.on())
		}
		if err == ble.NoAdapter || err == ble.Disabled {
			s.State = s.Failure
		}
	}
	if err != nil && !op.adapterOnly() {
		for i := range s.Stations {
			st := &s.Stations[i]
			if op.switching() && !st.Busy {
				continue
			}
			st.cancelSwitch()
			st.Failure, st.Time = s.Failure, time.Now().Unix()
			if op == read && err != context.Canceled && err != ble.NoAdapter && err != ble.Disabled && err != ble.Denied {
				st.noAnswer()
			}
		}
	}
	c.publish(s)
	return err
}

func (st *Station) noAnswer() {
	if st.State != "no-answer" {
		st.LastKnown, st.State = st.State, "no-answer"
	}
}

func (st *Station) cancelSwitch() {
	if st.Busy {
		st.State, st.LastKnown, st.Busy = st.LastKnown, "", false
	}
}

func (c *Controller) perform(ctx context.Context, s *Status, stations room.PowerRoom, op operation) error {
	if !op.adapterOnly() && !c.current(ctx, op) {
		return context.Canceled
	}
	r, err := c.open()
	if err != nil {
		return err
	}
	defer r.Close()
	if err := adapter(ctx, r); err != nil || op.adapterOnly() {
		return err
	}
	if len(stations) == 0 {
		s.Failure = "no-stations"
		return nil
	}
	return c.control(ctx, r, s, stations, op)
}

type check struct {
	index, attempt int
	addr           uint64
	verify         bool
	sentAt         time.Time
}

// Rediscover only unanswered stations. A device can refuse access even
// while the adapter, discovery and the other devices work. Never
// reuse an address that has disappeared or become ambiguous between scans.
func (c *Controller) control(ctx context.Context, r ble.Radio, s *Status, room room.PowerRoom, op operation) error {
	requested := "asleep"
	if op.on() {
		requested = "on"
	} else if op == read {
		requested = "read"
	}
	var pending []int
	for i, st := range s.Stations {
		if op == wake && st.Assumed && st.onSince(c.lastExit) {
			continue // A second command can restart its motor. One that can be read is read again.
		}
		if op == wake && c.observed && c.deferred != nil && !c.deferred[st.Serial] {
			continue
		}
		if op == sleep && st.State == "asleep" {
			continue // Already put to sleep by hand during this session or its exit delay.
		}
		pending = append(pending, i)
	}
	var seen []ble.Advertisement
	refused := make(map[int]time.Time)
	for pass := 0; len(pending) > 0; pass++ {
		if pass >= 2 && !wait(ctx, 5*time.Second) {
			return ctx.Err()
		}
		if !c.current(ctx, op) {
			return context.Canceled
		}
		if op == wake {
			list := c.listed()
			pending = slices.DeleteFunc(pending, func(i int) bool {
				return c.seenStation(s.Stations[i].Serial, list)
			})
		}
		if len(pending) == 0 {
			break // SteamVR has placed them all since the last pass.
		}
		if pass != 0 {
			if err := adapter(ctx, r); err != nil {
				return err
			}
		}
		ads, err := r.Scan(ctx, ble.Scan{Limit: scanTime, Found: func(ads []ble.Advertisement) bool {
			for _, i := range pending {
				st := s.Stations[i]
				if op.switching() && !st.Busy {
					continue
				}
				if _, err := address(st.Serial, room, ads); err == ble.NotFound {
					return false
				}
			}
			return true
		}})
		if err != nil {
			if fault := adapterFailure(ctx, r, err); fault != nil {
				return fault
			}
			return err
		}
		if pass == 0 && op.switching() {
			c.admit(op, s)
			pending = slices.DeleteFunc(pending, func(i int) bool { return !s.Stations[i].Busy })
		}
		var checks []check
		seen = append(seen, ads...)
		var retry []int
		failed := func(i, attempt int, err error) {
			st := &s.Stations[i]
			code := failure(err)
			if err == ble.Denied || err == ble.GATTDenied {
				// Only an adapter or discovery denial applies to all of Bluetooth.
				source := slog.String("hresult_hex", "80070005")
				if err == ble.GATTDenied {
					source = slog.Int("gatt_status", 3)
				}
				c.log.Warn("station access refused", "station_id", i+1, "attempt", attempt, source)
				code = "refused"
				if op == wake && st.Generation == 2 {
					if _, ok := refused[i]; !ok {
						refused[i] = time.Now().Add(time.Minute)
					}
					if pass < 3 && time.Now().Before(refused[i]) {
						retry = append(retry, i)
						return
					}
				}
			} else if pass == 0 && err != ambiguous && (op != read || err == ble.NotFound) {
				retry = append(retry, i)
				return
			}
			st.cancelSwitch()
			st.Failure, st.Time = code, time.Now().Unix()
			if err != unconfirmed && (op.manual() || err != ambiguous) {
				st.noAnswer()
			}
			if s.Failure == "" {
				s.Failure = st.Failure
			}
			c.log.Warn("fault pc.power."+st.Failure, "station_id", i+1, "generation", st.Generation, "requested_state", requested, "attempt", attempt)
			c.publish(*s)
		}
		for _, i := range pending {
			if op.manual() && !c.current(ctx, op) {
				return context.Canceled
			}
			id := s.Stations[i].Serial
			if op == wake && c.seenStation(id, c.listed()) || op == sleep && c.queued(id) {
				continue
			}
			addr, err := address(id, room, ads)
			if err == nil && pass != 0 {
				_, err = address(id, room, seen)
			}
			if err != nil {
				failed(i, pass+1, err)
				continue
			}
			began := time.Now()
			deadline := began.Add(deviceTimeout)
			until, retryWake := refused[i]
			if retryWake && until.Before(deadline) {
				if !began.Before(until) {
					failed(i, pass+1, context.DeadlineExceeded)
					continue
				}
				deadline = until
			}
			device, stop := context.WithDeadline(ctx, deadline)
			result, err := c.send(device, r, addr, s.Stations[i], op, retryWake)
			if !result.sentAt.IsZero() && !op.on() && !result.verify {
				c.store.KeepStationSleep(id, true)
			} else if (result.State == "on" || result.State == "waking") && c.store.StationSleepRequested(id) {
				c.store.KeepStationSleep(id, false)
			}
			c.log.Info("station power", "station_id", i+1, "generation", s.Stations[i].Generation, "requested_state", requested, "attempt", pass+1,
				"connected", result.connected, "readable", result.readable, "unrecognized_state", op == read && err == unreadable,
				"power_command_sent", !result.sentAt.IsZero(), "state", result.State, "state_is_assumed", result.Assumed, "operation_ms", time.Since(began).Milliseconds())
			stop()
			if ctx.Err() != nil || err == context.Canceled {
				return context.Canceled
			}
			if err != nil {
				if fault := adapterFailure(ctx, r, err); fault != nil {
					return fault
				}
				failed(i, pass+1, err)
				continue
			}
			if result.skipped {
				continue
			}
			result.Time = time.Now().Unix()
			if op != read && (result.verify || result.State == "waking") {
				checks = append(checks, check{i, pass + 1, addr, result.verify, result.sentAt})
				if op.manual() {
					if op == turnOff {
						// A failed readback cannot restore "on" after we wrote sleep.
						s.Stations[i].LastKnown = ""
					}
					continue // Keep the command busy until readback.
				}
			}
			s.Stations[i] = result.Station
			c.publish(*s)
		}
		// Let all motors start together without holding any connections.
		delay := time.Second
		if op.on() {
			delay = spinUp
			if op == turnOn && !slices.ContainsFunc(checks, func(c check) bool { return c.verify }) {
				// Nothing to read back. The row can show the motor starting
				// without holding the radio or delaying the next attempt.
				delay = 0
			}
		}
		if len(checks) > 0 {
			if !wait(ctx, delay) {
				return ctx.Err()
			}
			// The PC may have slept or lost its adapter while the motors started.
			if err := adapter(ctx, r); err != nil {
				return err
			}
		}
		for _, check := range checks {
			if op.manual() && !c.current(ctx, op) {
				return context.Canceled
			}
			st := &s.Stations[check.index]
			if op == wake && c.seenStation(st.Serial, c.listed()) {
				continue
			}
			if check.verify {
				device, stop := context.WithTimeout(ctx, deviceTimeout)
				state, err := confirm(device, r, check.addr, op.on())
				c.log.Info("station readback", "station_id", check.index+1, "generation", st.Generation, "requested_state", requested,
					"reported_state", state, "requested_state_confirmed", err == nil, "since_command_ms", time.Since(check.sentAt).Milliseconds())
				stop()
				if ctx.Err() != nil {
					return nil
				}
				if fault := adapterFailure(ctx, r, err); fault != nil {
					return fault
				}
				if state != "" {
					st.powerAt = time.Now()
					if st.Busy && err != nil {
						st.LastKnown = state
					} else {
						st.State = state
					}
					st.Assumed = false
				}
				if err != nil {
					failed(check.index, check.attempt, err)
					continue
				}
			} else {
				st.State, st.Assumed = "on", true // estimated for 1.0 and write-only 2.0
				st.powerAt = check.sentAt
				if op == turnOn {
					st.readyAt = check.sentAt.Add(spinUp)
				}
			}
			st.Busy, st.LastKnown, st.Time = false, "", time.Now().Unix()
			c.publish(*s)
		}
		pending = retry
	}
	return nil
}
