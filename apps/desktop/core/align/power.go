package align

import (
	"context"
	"errors"
	"maps"
	"slices"
	"strings"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

const (
	powerRefresh = 2 * time.Second
	powerCheck   = 250 * time.Millisecond
	powerWait    = 5 * time.Second
)

type powerState struct {
	session  uint64
	devices  map[string]steamvr.PowerDevice
	next     time.Time
	queue    []*offRequest
	draining <-chan bool     // a cancelled child still owns the console
	redact   map[string]bool // receiver IDs for feedback, including devices now disconnected
}

type offRequest struct {
	session uint64
	target  steamvr.PowerDevice
	done    chan struct{}
	err     error
	result  <-chan bool
	cancel  context.CancelFunc
	until   time.Time // after acceptance, wait for a disconnect before sending the next request
}

func matchesPowerDevice(d vr.Device, info steamvr.PowerDevice) bool {
	return (d.Kind == vr.Tracker || d.Kind == vr.Controller) && d.Kind == info.Kind &&
		d.Index == info.Index && d.Serial != "" && d.Serial == info.Serial && d.T > 0
}

func (a *Aligner) canSend(target steamvr.PowerDevice) bool {
	return a.power.session == a.frame.Session && target.Connected && target.CanPowerOff &&
		slices.ContainsFunc(a.frame.Devices, func(d vr.Device) bool { return matchesPowerDevice(d, target) })
}

// PowerOff runs on an action goroutine. Check the whole selection before
// queuing anything. Repeated clicks share the original driver's reply.
func (a *Aligner) PowerOff(ids ...string) error {
	if len(ids) == 0 {
		return errors.New("no device selected")
	}
	a.mu.Lock()
	p := &a.power
	var requests []*offRequest
	for _, id := range ids {
		target := p.devices[id]
		if target.Serial != id || !a.canSend(target) {
			a.mu.Unlock()
			return errors.New("device cannot be powered off")
		}
		find := func(r *offRequest) bool { return r.target.Serial == id }
		if slices.ContainsFunc(requests, find) {
			continue
		}
		if i := slices.IndexFunc(p.queue, find); i >= 0 {
			if p.queue[i].session != p.session || p.queue[i].target != target {
				a.mu.Unlock()
				return errors.New("device connection changed")
			}
			requests = append(requests, p.queue[i])
		} else {
			requests = append(requests, &offRequest{session: p.session, target: target, done: make(chan struct{})})
		}
	}
	for _, r := range requests {
		if !slices.Contains(p.queue, r) {
			p.queue = append(p.queue, r)
			if p.redact == nil {
				p.redact = make(map[string]bool)
			}
			p.redact[r.target.Receiver] = true
		}
	}
	a.mu.Unlock()

	var first error
	for _, r := range requests {
		<-r.done
		if first == nil {
			first = r.err
		}
	}
	return first
}

// FeedbackSerials includes the last frame even if the driver is stalled.
func (a *Aligner) FeedbackSerials() []string {
	a.mu.Lock()
	defer a.mu.Unlock()
	ids := slices.Collect(maps.Keys(a.power.redact))
	for _, device := range a.frame.Devices {
		ids = append(ids, device.Serial)
	}
	return ids
}

// A missing slot is not a disconnect. A queued command has no reply yet.
func (a *Aligner) connectionChanged(r *offRequest, s steamvr.PowerSession) bool {
	devices := a.power.devices
	t := r.target
	d, ok := devices[t.Serial]
	if !ok || d.Serial != t.Serial || d.Kind != t.Kind || d.Index != t.Index {
		return true
	}
	if d.Connected {
		if d != t || !a.canSend(d) {
			return true
		}
	} else {
		if r.result == nil && r.until.IsZero() || d.Receiver != "" && !strings.EqualFold(d.Receiver, t.Receiver) {
			return true
		}
		// The live scan also includes headsets, stations and unnamed slots.
		if scan, ok := s.(interface{ ReceiverInUse(string) bool }); ok {
			return scan.ReceiverInUse(t.Receiver)
		}
	}
	for _, other := range devices {
		if other.Index != t.Index && (strings.EqualFold(other.Serial, t.Receiver) ||
			other.Connected && strings.EqualFold(other.Receiver, t.Receiver)) {
			return true
		}
	}
	return false
}

// PollPower and EndPower have a single owner, the OpenVR thread. A poll
// makes at most one request. No driver call or timer holds the frame lock.
func (a *Aligner) PollPower(s steamvr.PowerSession, now time.Time) {
	a.mu.Lock()
	p := &a.power
	due := !now.Before(p.next) || len(p.queue) > 0 && p.queue[0].until.IsZero() && p.queue[0].result == nil
	frame := a.frame.Session
	a.mu.Unlock()
	if !due {
		return
	}
	devices := s.PowerDevices()
	a.mu.Lock()
	p.session, p.devices, p.next = frame, devices, now.Add(powerRefresh)
	// Reject a changed binding even if it comes back before its turn.
	p.queue = slices.DeleteFunc(p.queue, func(r *offRequest) bool {
		if frame == r.session && a.frame.Session == r.session && !a.connectionChanged(r, s) {
			return false
		}
		if r.cancel != nil {
			r.cancel()
			p.draining = r.result
		}
		r.err = errors.New("device connection changed")
		close(r.done)
		return true
	})
	if len(p.queue) == 0 {
		a.mu.Unlock()
		return
	}
	p.next = now.Add(powerCheck)
	if p.draining != nil {
		select {
		case <-p.draining:
			p.draining = nil
		default:
			a.mu.Unlock()
			return
		}
	}
	r := p.queue[0]
	current := devices[r.target.Serial]
	if r.result != nil {
		select {
		case accepted := <-r.result:
			r.cancel()
			r.result, r.cancel = nil, nil
			if !accepted {
				p.queue = p.queue[1:]
				r.err = errors.New("power-off request was not accepted")
				close(r.done)
				a.mu.Unlock()
				return
			}
			r.until = now.Add(powerWait)
		default:
			a.mu.Unlock()
			return
		}
	}
	if !r.until.IsZero() {
		if !current.Connected || !now.Before(r.until) {
			p.queue = p.queue[1:]
			if current.Connected {
				r.err = errors.New("device did not disconnect")
			}
			close(r.done)
		}
		a.mu.Unlock()
		return
	}
	a.mu.Unlock()
	if r.target.ViaConsole && r.startConsole(s) {
		return
	}
	accepted := !r.target.ViaConsole && s.RequestOff(r.target)
	a.mu.Lock()
	if accepted {
		r.until = now.Add(powerWait)
	} else {
		if r.target.ViaConsole {
			r.err = errors.New("device connection changed")
		} else {
			r.err = errors.New("power-off request was not accepted")
		}
		p.queue = p.queue[1:]
		close(r.done)
	}
	a.mu.Unlock()
}

// Only the session thread touches result and cancel. The worker owns
// no OpenVR pointers and cannot hold up shutdown or write to the next queue.
func (r *offRequest) startConsole(s steamvr.PowerSession) bool {
	console, ok := s.(steamvr.ConsoleSession)
	if !ok {
		return false
	}
	command := console.PrepareConsoleOff(r.target)
	if command == nil {
		return false
	}
	ctx, cancel := context.WithCancel(context.Background())
	result := make(chan bool, 1)
	r.result, r.cancel = result, cancel
	go func() { result <- command(ctx) }()
	return true
}

// EndPower retires all targets and wakes every caller still waiting for a reply.
func (a *Aligner) EndPower() {
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, r := range a.power.queue {
		if r.cancel != nil {
			r.cancel()
		}
		r.err = errors.New("SteamVR session ended")
		close(r.done)
	}
	a.power = powerState{redact: a.power.redact}
}
