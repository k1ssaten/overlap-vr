package align

import (
	"context"
	"slices"
	"testing"
	"testing/synctest"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

// unlit is a room whose stations have no power. SteamVR has no pose for
// anything there, or keeps the last ones if the power went during play.
type unlit struct {
	vr.Runtime
	dark bool
	last float64 // time of the last poses, 0: none
}

func (u *unlit) Poll() (vr.Frame, error) {
	f, err := u.Runtime.Poll()
	if err != nil || !u.dark {
		return f, err
	}
	f.Devices = slices.Clone(f.Devices)
	for i := range f.Devices {
		if d := &f.Devices[i]; d.Kind != vr.Head {
			d.T, d.Valid = u.last, u.last != 0
		}
	}
	return f, err
}

// The headset measures stations by their shape, so it can finish before they have power.
func TestPowerAfterTheMeasurement(t *testing.T) {
	b := newBench(t, 31)
	b.connect()
	b.run(2, nil)
	answer := b.room.Answer(*b.layout)
	b.a.closeRuntime(nil)
	b.run(3, nil)
	r := &unlit{Runtime: b.a.runtime, dark: true}
	b.a.runtime = r
	b.a.Hear(answer)
	b.run(1, nil)
	b.seen = nil
	b.run(60, nil)
	if v := b.a.View(); !slices.Equal(b.seen, []Say{NoStations}) || v.Hold.On || v.Stations != 0 {
		t.Fatalf("no power: %v, %+v", b.seen, v)
	}
	r.dark = false
	b.run(5, nil)
	b.want(Aligned, 5) // without another measurement
}

func TestPowerFailureKeepsThePlaces(t *testing.T) {
	b := aligned(t, 32)
	r := &unlit{Runtime: b.a.runtime, dark: true, last: b.now}
	b.a.runtime = r
	b.run(60, nil)
	if v := b.a.View(); v.Devices != 0 || v.StaleDevices == 0 {
		t.Fatalf("the page cannot tell that nothing is tracked: %+v", v)
	}
	r.dark = false
	b.run(1, nil)
	b.want(Aligned, 5)
}

func TestStaggeredWakeAfterServerExitKeepsTheMeasurement(t *testing.T) {
	b := aligned(t, 32)
	answer := b.a.answer
	if n := len(b.a.SteamStations()); n != 2 {
		t.Fatalf("SteamVR listed %d stations", n)
	}
	b.room.SetSteamVR(false)
	b.run(3, nil)
	b.want(NoSteamVR, 1e9)
	b.room.SetSteamVR(true)
	var one *starting
	var dark *unlit
	b.a.Open = func() (vr.Runtime, error) {
		r, err := b.room.SteamVR()
		one = &starting{Runtime: r, one: true, yaw: 1}
		dark = &unlit{Runtime: one, dark: true}
		return dark, err
	}
	b.seen = nil
	b.run(15, nil)
	if len(b.a.SteamStations()) != 0 {
		t.Fatal("unplaced stations entered the room")
	}
	dark.dark = false
	b.run(5, nil)
	if len(b.a.SteamStations()) != 1 {
		t.Fatal("first station missing")
	}
	one.one = false
	b.run(6, nil)
	if b.a.answer != answer {
		t.Fatal("lost the saved answer")
	}
	for _, s := range b.seen {
		switch s {
		case StationWait, Moved, Look, Looking, Relook, Remeasure:
			t.Fatalf("asked for a new measurement during wake: %v", b.seen)
		}
	}
	b.want(Aligned, 6)
}

type consoleSession struct {
	*offSession
	started []string
	run     func(context.Context) bool
}

func (s *consoleSession) PrepareConsoleOff(d steamvr.PowerDevice) func(context.Context) bool {
	s.started = append(s.started, d.Serial)
	return s.run
}

func stockRoom() (*Aligner, *consoleSession) {
	a, base := powerRoom()
	s := &consoleSession{offSession: base, run: func(context.Context) bool { return true }}
	for _, key := range []string{"hand", "foot"} {
		d := s.devices[key]
		d.ViaConsole = true
		d.Receiver = "RX-" + key
		s.devices[key] = d
	}
	time.Sleep(powerRefresh)
	a.PollPower(s, time.Now())
	return a, s
}

func TestConsoleWaitsForDisconnect(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, s := stockRoom()
		poll := func() { time.Sleep(powerCheck); a.PollPower(s, time.Now()); synctest.Wait() }
		done := clickOff(a, "hand", "foot")
		poll()
		poll()
		a.frame.Devices[0].Valid = false
		time.Sleep(powerWait - powerCheck)
		a.PollPower(s, time.Now())
		if !slices.Equal(s.started, []string{"hand"}) {
			t.Fatal("started second command before disconnect")
		}
		d := s.devices["hand"]
		d.Connected = false
		s.devices["hand"] = d
		poll()
		poll()
		poll()
		if len(s.sent) != 0 || !slices.Equal(s.started, []string{"hand", "foot"}) {
			t.Fatal("wrong route or order")
		}
		select {
		case <-done:
			t.Fatal("exit zero counted as a disconnect")
		default:
		}
		time.Sleep(powerWait)
		a.PollPower(s, time.Now())
		if <-done == nil {
			t.Fatal("still connected after timeout")
		}
		poll()
		a.EndPower()
		if len(s.started) != 2 || !slices.Contains(a.FeedbackSerials(), "RX-foot") {
			t.Fatal("retry or missing feedback redaction")
		}
	})
}

func TestConsoleCancelAndRecheck(t *testing.T) {
	for _, mode := range []string{"rejected", "changed", "reassigned", "quit", "disconnected"} {
		t.Run(mode, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				a, s := stockRoom()
				cancelled := make(chan struct{})
				s.run = func(ctx context.Context) bool {
					if mode == "quit" || mode == "reassigned" {
						<-ctx.Done()
						close(cancelled)
					}
					return mode == "disconnected"
				}
				ids := []string{"hand"}
				if mode == "quit" {
					ids = append(ids, "foot")
				}
				done := clickOff(a, ids...)
				d := s.devices["hand"]
				if mode == "changed" {
					d.Receiver = "another"
					s.devices["hand"] = d
				}
				a.PollPower(s, time.Now())
				synctest.Wait()
				if mode == "quit" {
					a.EndPower()
					<-cancelled
				} else {
					if mode == "reassigned" {
						d.Receiver = "another"
						s.devices["hand"] = d
						time.Sleep(powerCheck)
						a.PollPower(s, time.Now())
						<-cancelled
						synctest.Wait()
					}
					if mode == "disconnected" {
						d.Connected = false
						s.devices["hand"] = d
					}
					time.Sleep(powerCheck)
					a.PollPower(s, time.Now())
				}
				if err := <-done; (err == nil) != (mode == "disconnected") {
					t.Fatalf("unexpected result: %v", err)
				}
				if len(s.sent) != 0 || (mode == "changed" && len(s.started) != 0) || len(s.started) > 1 {
					t.Fatal("stale or duplicate command")
				}
			})
		})
	}
}

func TestReceiverChangeCancelsAtFirstPoll(t *testing.T) {
	for _, stage := range []string{"queued", "running", "accepted", "debug"} {
		for _, change := range []string{"new owner", "gone", "gone and new owner", "wrong slot", "wrong class"} {
			t.Run(stage+"/"+change, func(t *testing.T) {
				synctest.Test(t, func(t *testing.T) {
					a, s := stockRoom()
					release := make(chan struct{})
					var acted bool
					if stage == "debug" {
						v := s.devices["hand"]
						v.ViaConsole = false
						s.devices["hand"] = v
						time.Sleep(powerRefresh)
						a.PollPower(s, time.Now())
					}
					if stage == "running" || stage == "queued" {
						s.run = func(ctx context.Context) bool {
							select {
							case <-ctx.Done():
								return false
							case <-release:
								acted = ctx.Err() == nil
								return acted
							}
						}
					}
					poll := func() { time.Sleep(powerCheck); a.PollPower(s, time.Now()); synctest.Wait() }
					if stage == "queued" {
						clickOff(a, "foot")
					}
					done := clickOff(a, "hand")
					poll()
					if stage == "accepted" {
						poll()
					}
					d := s.devices["hand"]
					d.Connected, d.CanPowerOff, d.ViaConsole, d.Receiver = false, false, false, ""
					s.devices["hand"] = d
					switch change {
					case "wrong slot":
						d.Index++
						s.devices["hand"] = d
					case "wrong class":
						d.Kind = vr.Tracker
						s.devices["hand"] = d
					case "gone", "gone and new owner":
						delete(s.devices, "hand")
					}
					if change == "new owner" || change == "gone and new owner" {
						v := s.devices["other"]
						v.Receiver = "rx-HAND"
						s.devices["other"] = v
					}
					poll()
					select {
					case err := <-done:
						if err == nil || err.Error() != "device connection changed" {
							t.Errorf("wrong result: %v", err)
						}
					default:
						t.Error("still waiting after the change")
					}
					close(release)
					synctest.Wait()
					if stage == "running" && acted {
						t.Error("worker could still act on reassigned receiver")
					}
					a.EndPower()
				})
			})
		}
	}
}

func TestStationObservationStartsWithLighthouseDevices(t *testing.T) {
	a := New()
	a.frame.Devices = []vr.Device{{Kind: vr.Head}}
	if a.SteamStations() != nil {
		t.Fatal("a streaming headset does not prove Lighthouse is running")
	}
	a.frame.Devices = append(a.frame.Devices, vr.Device{Kind: vr.Controller})
	if list := a.SteamStations(); list == nil || len(list) != 0 {
		t.Fatal("an untracked Lighthouse controller starts the observation window")
	}
}
