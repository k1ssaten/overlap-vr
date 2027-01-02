package align

import (
	"maps"
	"slices"
	"testing"
	"testing/synctest"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

type offSession struct {
	devices map[string]steamvr.PowerDevice
	sent    []string
	reject  bool
}

func (s *offSession) PowerDevices() map[string]steamvr.PowerDevice { return maps.Clone(s.devices) }
func (s *offSession) RequestOff(d steamvr.PowerDevice) bool {
	s.sent = append(s.sent, d.Serial)
	return !s.reject
}

func powerRoom() (*Aligner, *offSession) {
	a := New()
	a.frame = vr.Frame{Session: 1, Devices: []vr.Device{
		{Kind: vr.Controller, Index: 1, Serial: "hand", Valid: true, T: 1},
		{Kind: vr.Tracker, Index: 2, Serial: "foot", Valid: true, T: 1},
		{Kind: vr.Station, Index: 3, Serial: "base", Valid: true, T: 1},
		{Kind: vr.Tracker, Index: 4, Serial: "other", Valid: true, T: 1},
	}}
	s := &offSession{devices: map[string]steamvr.PowerDevice{}}
	for _, d := range a.frame.Devices {
		s.devices[d.Serial] = steamvr.PowerDevice{Serial: d.Serial, Kind: d.Kind, Index: d.Index, Receiver: "receiver/" + d.Serial, Connected: true, CanPowerOff: d.Serial != "other"}
	}
	a.PollPower(s, time.Now())
	return a, s
}

func clickOff(a *Aligner, ids ...string) <-chan error {
	done := make(chan error, 1)
	go func() { done <- a.PowerOff(ids...) }()
	synctest.Wait()
	return done
}

func TestPowerOffOrder(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, s := powerRoom()
		things := a.View().Things
		if !things[0].CanPowerOff || !things[1].CanPowerOff || things[2].CanPowerOff || things[2].Connected != nil || things[3].CanPowerOff {
			t.Fatal("wrong power controls")
		}
		batch := clickOff(a, "foot", "hand", "foot")
		again := clickOff(a, "foot")
		a.PollPower(s, time.Now())
		repeat := clickOff(a, "foot")
		select {
		case <-again:
			t.Fatal("driver acceptance alone counted as a disconnect")
		default:
		}
		// Tracking can stop while the radio still reports a connection.
		a.frame.Devices[1].Valid = false
		time.Sleep(time.Second)
		a.PollPower(s, time.Now())
		if !slices.Equal(s.sent, []string{"foot"}) || !*a.View().Things[1].Connected {
			t.Fatal("repeated request or lost pose mistaken for disconnect")
		}
		d := s.devices["foot"]
		d.Connected = false
		s.devices["foot"] = d
		time.Sleep(time.Second)
		a.PollPower(s, time.Now())
		foot := a.View().Things[1]
		if foot.CanPowerOff || foot.Connected == nil || *foot.Connected {
			t.Fatal("missing disconnect")
		}
		if <-again != nil || <-repeat != nil {
			t.Fatal("duplicate requests did not share the result")
		}
		a.PollPower(s, time.Now())
		d = s.devices["hand"]
		d.Connected = false
		s.devices["hand"] = d
		time.Sleep(powerCheck)
		a.PollPower(s, time.Now())
		if err := <-batch; err != nil || !slices.Equal(s.sent, []string{"foot", "hand"}) {
			t.Fatal("wrong order or duplicate send")
		}
		a.EndPower()
		if a.View().Things[0].Connected != nil || a.View().Things[0].CanPowerOff {
			t.Fatal("session state survived close")
		}
	})
}

func TestPowerOffTimeout(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, s := powerRoom()
		done := clickOff(a, "hand", "foot")
		a.PollPower(s, time.Now())
		time.Sleep(powerWait - time.Second)
		a.PollPower(s, time.Now())
		if len(s.sent) != 1 || !*a.View().Things[0].Connected {
			t.Fatal("sent another request before the timeout")
		}
		time.Sleep(time.Second)
		a.PollPower(s, time.Now())
		a.PollPower(s, time.Now())
		d := s.devices["foot"]
		d.Connected = false
		s.devices["foot"] = d
		time.Sleep(powerCheck)
		a.PollPower(s, time.Now())
		if err := <-done; err == nil || err.Error() != "device did not disconnect" || !slices.Equal(s.sent, []string{"hand", "foot"}) {
			t.Fatal("timeout did not release the next device")
		}
	})
}

func TestPowerOffRechecksBeforeSending(t *testing.T) {
	for _, change := range []string{"index", "reused", "class", "disconnected", "receiver", "unsupported", "driver-restart", "shared-slot"} {
		t.Run(change, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				a, s := powerRoom()
				done := clickOff(a, "foot")
				d := s.devices["foot"]
				switch change {
				case "index":
					d.Index++
				case "reused":
					d.Serial = "replacement"
				case "class":
					d.Kind = vr.Controller
				case "disconnected":
					d.Connected = false
				case "receiver":
					d.Receiver = "another"
				case "unsupported":
					d.CanPowerOff = false
				case "driver-restart":
					a.frame.Session++
				case "shared-slot":
					a.frame.Devices[1].Serial = "another"
				}
				s.devices["foot"] = d
				a.PollPower(s, time.Now())
				if <-done == nil || len(s.sent) != 0 {
					t.Fatal("sent to a changed device")
				}
			})
		})
	}
}

func TestPowerOffRejectionAndClose(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, s := powerRoom()
		for _, ids := range [][]string{nil, {"hand", "base"}, {"foot", "other"}, {"unknown"}, {""}} {
			if a.PowerOff(ids...) == nil {
				t.Fatal("accepted an unsupported batch")
			}
		}
		s.reject = true
		rejected := clickOff(a, "foot")
		a.PollPower(s, time.Now())
		if <-rejected == nil || !slices.Equal(s.sent, []string{"foot"}) {
			t.Fatal("wrong result for rejected request")
		}
		s.reject = false
		batch := clickOff(a, "hand", "foot")
		a.PollPower(s, time.Now())
		waiter := clickOff(a, "foot")
		a.EndPower()
		if <-batch == nil || <-waiter == nil || a.PowerOff("foot") == nil {
			t.Fatal("closed session accepted a pending request")
		}
		a.PollPower(s, time.Now())
		if !slices.Equal(s.sent, []string{"foot", "hand"}) {
			t.Fatal("replayed requests after reconnect")
		}
	})
}
