package power

import (
	"context"
	"encoding/binary"
	"errors"
	"strconv"
	"strings"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/power/ble"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

var ambiguous = errors.New("ambiguous")
var unreadable = errors.New("unreadable power state")

func hexDigits(s string) bool {
	for _, c := range s {
		if !(c >= '0' && c <= '9' || c >= 'A' && c <= 'F') {
			return false
		}
	}
	return true
}

// 1.0 advertises only the last four digits of its ID reliably. Require
// uniqueness in both directions, including on a second discovery pass.
func address(id string, room room.PowerRoom, ads []ble.Advertisement) (uint64, error) {
	if room[id].Generation == 1 {
		for other, st := range room {
			if st.Generation == 1 && other != id && strings.EqualFold(other[8:], id[8:]) {
				return 0, ambiguous
			}
		}
	}
	var found uint64
	for _, a := range ads {
		name := strings.ToUpper(a.Name)
		match := strings.EqualFold(name, id)
		if room[id].Generation == 1 {
			match = len(name) == 13 && strings.HasPrefix(name, "HTC BS ") && hexDigits(name[7:]) && name != "HTC BS 000000" && strings.EqualFold(name[9:], id[8:])
		}
		if !match || a.Address == 0 {
			continue
		}
		if found != 0 && a.Address != found {
			return 0, ambiguous
		}
		found = a.Address
	}
	if found == 0 {
		return 0, ble.NotFound
	}
	return found, nil
}

// A 1.0 wake disables the timer. Enable it again before setting the
// one-second timeout. The timeout is big-endian and the full ID little-endian.
func commands(id string, gen int, wake, readable bool) [][]byte {
	if gen == 2 {
		switch {
		case !wake:
			return [][]byte{{0}}
		case !readable:
			return [][]byte{{9}} // legacy firmware
		default:
			return [][]byte{{1}}
		}
	}
	n, _ := strconv.ParseUint(id[4:], 16, 32) // validated by validRoom
	packet := func(mode byte, seconds uint16) []byte {
		b := make([]byte, 20)
		b[0], b[1] = 0x12, mode
		binary.BigEndian.PutUint16(b[2:], seconds)
		binary.LittleEndian.PutUint32(b[4:], uint32(n))
		return b
	}
	if wake {
		return [][]byte{packet(0, 0)}
	}
	return [][]byte{packet(1, 0), packet(2, 1)}
}

func powerState(data []byte) string {
	if len(data) == 1 {
		switch data[0] {
		case 0:
			return "asleep"
		// Every other known value means power to the motor. Some stations
		// report 9 for hours after a wake from sleep, and never 11.
		case 1, 3, 8, 9, 10, 11:
			return "on"
		}
	}
	return ""
}

type reply struct {
	Station
	connected, readable bool
	skipped             bool
	verify              bool
	sentAt              time.Time
}

func (c *Controller) send(ctx context.Context, r ble.Radio, addr uint64, st Station, op operation, requireAsleep bool) (reply, error) {
	id, gen, on := st.Serial, st.Generation, op.on()
	s := reply{Station: Station{Serial: id, Generation: gen, Channel: st.Channel, Number: st.Number}}
	readable, err := r.Connect(ctx, addr, gen)
	if err != nil {
		return s, err
	}
	defer r.Disconnect()
	s.connected, s.readable = true, readable
	if readable {
		data, err := r.Read(ctx)
		if err != nil {
			return s, err
		}
		s.powerAt = time.Now()
		if gen == 2 {
			s.State = powerState(data)
			if op == read && s.State == "" {
				return s, unreadable
			}
			if op == read || on && s.State == "on" || !on && s.State == "asleep" {
				return s, nil
			}
		} else if on && len(data) == 20 && data[0] == 0 && data[1] == 0x12 && binary.BigEndian.Uint16(data[2:]) == 0 {
			// Timer disabled. 1.0 does not report the motor state.
			s.State, s.Assumed = "on", true
			return s, nil
		}
	}
	if op == read {
		// A successful connection proves reachability. A 1.0 timer or
		// write-only 2.0 cannot tell us whether the motor is running.
		if st.Assumed {
			s.State, s.Assumed, s.readyAt, s.powerAt = st.State, true, st.readyAt, st.powerAt
			if st.State == "no-answer" {
				s.State = st.LastKnown
			}
		}
		return s, nil
	}
	// A refused wake can race another controller. Only a fresh motor
	// reading can authorize a retry, never a cached state or write-only firmware.
	if requireAsleep && s.State != "asleep" {
		return s, unreadable
	}
	// A wake can restart an already spinning write-only motor. Give
	// SteamVR time to place it unless we put it to sleep ourselves.
	if !readable && on && !c.store.StationSleepRequested(id) {
		if op == wake && !c.observed {
			if c.deferred == nil {
				c.deferred = make(map[string]bool)
			}
			c.deferred[id] = true
			s.skipped = true
			return s, nil
		}
		if op == turnOn {
			if up, known := c.server(); known && up {
				if _, visible := c.listed()[id]; visible {
					s.State, s.Assumed = "on", true
					return s, nil
				}
			}
		}
	}
	for i, data := range commands(id, gen, on, readable) {
		// The station can appear while connecting or reading.
		if op == wake && c.seenStation(id, c.listed()) {
			s.State, s.Assumed = "on", true
			return s, nil
		}
		if !c.current(ctx, op) {
			if ctx.Err() != nil {
				return s, ctx.Err()
			}
			return s, context.Canceled
		}
		// A manual press during Connect or Read owns this station. Never
		// interrupt the two packets of a 1.0 sleep for that press.
		if op == sleep && i == 0 && c.queued(id) {
			s.skipped = true
			return s, nil
		}
		if err := r.Write(ctx, data); err != nil {
			return s, err
		}
	}
	s.sentAt = time.Now()
	s.powerAt = s.sentAt
	s.verify = gen == 2 && readable
	s.Assumed = true
	s.State = "asleep"
	if on {
		s.State = "waking"
	}
	return s, nil
}

var unconfirmed = errors.New("unconfirmed")

// Read back on a new connection. A power change can invalidate the handle.
func confirm(ctx context.Context, r ble.Radio, addr uint64, wake bool) (string, error) {
	readable, err := r.Connect(ctx, addr, 2)
	if err != nil {
		return "", err
	}
	defer r.Disconnect()
	if !readable {
		return "", unconfirmed
	}
	data, err := r.Read(ctx)
	if err != nil {
		return "", err
	}
	state := powerState(data)
	if wake && state != "on" || !wake && state != "asleep" {
		return state, unconfirmed
	}
	return state, nil
}
