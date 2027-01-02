package power

import (
	"context"
	"errors"
	"slices"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

type command struct {
	op      operation
	serials []string
	done    chan error
}

var (
	unavailable    = errors.New("station control not available now")
	outside        = errors.New("station outside the saved room")
	noAnswer       = errors.New("base station did not answer")
	refused        = errors.New("base station refused the change")
	bluetoothOff   = errors.New("Bluetooth is off")
	noAdapter      = errors.New("no Bluetooth adapter")
	denied         = errors.New("Bluetooth access denied")
	ambiguousName  = errors.New("ambiguous base station name")
	noConfirmation = errors.New("base station did not confirm the change")
)

// CheckAdapter lets the tray use the last result while a new one is pending.
func (c *Controller) CheckAdapter() { c.requestCheck(probe) }

func (c *Controller) CheckStations() { c.requestCheck(read) }

func (c *Controller) requestCheck(op operation) {
	select {
	case c.check <- op:
	default:
	}
}

func (c *Controller) SwitchStations(on bool, serials ...string) error {
	if !c.Status().Manual || len(serials) == 0 {
		return unavailable
	}
	op := turnOff
	if on {
		op = turnOn
	}
	cmd := command{op, serials, make(chan error, 1)}
	select {
	case <-c.stopped:
		return unavailable
	case c.commands <- cmd:
		return <-cmd.done
	}
}

func (c *Controller) enqueue(cmd command, stations room.PowerRoom) bool {
	s := c.Status()
	if !s.Manual {
		cmd.done <- unavailable
		return false
	}
	for _, id := range cmd.serials {
		if _, ok := stations[id]; !ok {
			cmd.done <- outside
			return false
		}
	}
	// The menu may have opened before a previous press became visible.
	// Queue reversals, but do not send a second copy of a pending command.
	cmd.serials = slices.DeleteFunc(slices.Clone(cmd.serials), func(id string) bool {
		return slices.ContainsFunc(s.Stations, func(st Station) bool {
			return st.Serial == id && st.Busy && (st.State == "waking") == cmd.op.on()
		})
	})
	if len(cmd.serials) == 0 {
		cmd.done <- nil
		return false
	}
	c.mu.Lock()
	c.byHand(cmd)
	c.queue = append(c.queue, cmd)
	c.mu.Unlock()
	return true
}

func (c *Controller) queued(id string) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return slices.ContainsFunc(c.queue, func(cmd command) bool { return slices.Contains(cmd.serials, id) })
}

func (s *Status) mark(cmd command) {
	s.State = "switching"
	for i := range s.Stations {
		st := &s.Stations[i]
		if slices.Contains(cmd.serials, st.Serial) {
			st.Busy, st.LastKnown, st.State, st.Failure = true, st.State, "sleeping", ""
			if cmd.op == turnOn {
				st.State = "waking"
			}
		}
	}
}

// Include presses made during discovery in the same scan. A later press
// or a change of direction waits for the next job with its row already busy.
func (c *Controller) admit(op operation, s *Status) {
	c.mu.Lock()
	defer c.mu.Unlock()
	for len(c.queue) > 0 && c.queue[0].op == op {
		cmd := c.queue[0]
		c.queue = c.queue[1:]
		c.batch = append(c.batch, cmd)
		s.mark(cmd)
	}
	c.status = *s
	c.status.Stations = slices.Clone(s.Stations)
}

// A retained pose can neither undo a manual result nor authorize a
// second wake. The next SteamVR start gets its own set of poses.
func (c *Controller) byHand(cmd command) {
	if c.seen != nil {
		for _, id := range cmd.serials {
			c.seen[id] = 0
		}
	}
}

func (c *Controller) abortPending() {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.allowed = false
	for _, cmd := range c.queue {
		cmd.done <- unavailable
	}
	c.queue = nil
}

// Each press gets the result of its own stations, even after a shared scan.
func (cmd command) result(stations []Station) error {
	for _, st := range stations {
		if st.Failure == "" || !slices.Contains(cmd.serials, st.Serial) {
			continue
		}
		switch st.Failure {
		case "bluetooth-off":
			return bluetoothOff
		case "no-bluetooth":
			return noAdapter
		case "denied":
			return denied
		case "refused":
			return refused
		case "ambiguous":
			return ambiguousName
		case "unconfirmed":
			return noConfirmation
		default:
			return noAnswer
		}
	}
	return nil
}

func (c *Controller) complete(err error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if err == context.Canceled {
		c.allowed = false
		for i := range c.status.Stations {
			c.status.Stations[i].cancelSwitch()
		}
	}
	for _, cmd := range c.batch {
		if err == context.Canceled {
			cmd.done <- unavailable
		} else {
			cmd.done <- cmd.result(c.status.Stations)
		}
	}
	c.batch = nil
}
