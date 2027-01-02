package main

import (
	"time"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
	"github.com/k1ssaten/overlap-vr/apps/desktop/locales"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

// The menu of the tray switches all base stations of the room, also while nobody uses SteamVR. It takes the same stations as
// the switch of all on the page of the devices, and the last adapter result. Opening the menu does not wait for Bluetooth.

// stationsKnown is how long a state counts in the menu. With the window closed nothing reads it again, and a gray item is no
// way out if the state is wrong. A switch too many does nothing.
const stationsKnown = 10 * time.Minute

// stationMenu is what the menu offers.
type stationMenu struct {
	known   bool     // there are stations, and this PC has Bluetooth. Otherwise the menu does not name them.
	on, off []string // what each item switches. Without any it is gray.
	turning string   // on or off: some are on their way
	asks    bool     // SteamVR runs, and the tracking would stop
}

func stationsNow(l words.Lang, s engine.Status, now time.Time) stationMenu {
	p := s.StationPower
	if !p.Manual {
		return stationMenu{}
	}
	page := words.For(l, s)
	m := stationMenu{known: true, asks: !page.Power.ByHand}
	old := map[string]bool{}
	var all []string
	for _, st := range p.Stations {
		all = append(all, st.Serial)
		switch {
		case !st.Busy && st.State != p.State:
		case st.State == "waking":
			m.turning = "on"
		case st.State == "sleeping":
			m.turning = "off"
		}
		// SteamVR tells itself what it sees.
		seen := p.Running && st.State == "on"
		old[st.Serial] = !st.Busy && st.State != "waking" && st.State != "sleeping" && !seen && now.Sub(time.Unix(st.Time, 0)) > stationsKnown
	}
	for i := range page.Devices {
		if d := &page.Devices[i]; d.GroupSwitch != "" && old[d.ID] {
			d.GroupSwitch = "both"
		}
	}
	m.on, m.off = look.Switches(page.Devices, true), look.Switches(page.Devices, false)
	if m.turning == "on" && len(m.on) != 0 || m.turning == "off" && len(m.off) != 0 {
		m.turning = ""
	}
	if len(m.on)+len(m.off) == 0 && m.turning == "" {
		// None of them has answered, or Bluetooth was off. Only another try can tell more.
		m.on, m.off = all, all
	}
	return m
}

// items are nothing at all where they could never work: gray ones would look as if something was broken.
func (m stationMenu) items(do func(on bool)) []*mygo.MenuItem {
	if !m.known {
		return nil
	}
	on, off := locales.TrayStationsOn(), locales.TrayStationsOff()
	if m.asks {
		off += "…" // the window has a question first
	}
	if m.turning == "on" {
		on = locales.TrayStationsWaking()
	} else if m.turning == "off" {
		off = locales.TrayStationsSleeping()
	}
	return []*mygo.MenuItem{
		{ID: "stations-on", Label: on, Disabled: len(m.on) == 0 || m.turning == "on", Click: func(*mygo.MenuItem, *mygo.Window) { do(true) }},
		{ID: "stations-off", Label: off, Disabled: len(m.off) == 0 || m.turning == "off", Click: func(*mygo.MenuItem, *mygo.Window) { do(false) }},
		mygo.Separator(),
	}
}

func (w *windows) stations() stationMenu {
	return stationsNow(words.Of(mygo.App.Locale()), w.engine.Status(), time.Now())
}

// switchStations: a menu cannot ask twice. While SteamVR runs the window does, and otherwise nothing is lost. What does not
// work stands on the page of the devices.
func (w *windows) switchStations(on bool, m stationMenu) {
	ids := m.off
	if on {
		ids = m.on
	}
	if !on && m.asks {
		w.show()
		w.model.AskStationsOff()
		return
	}
	if len(ids) == 0 {
		return
	}
	w.turn(map[bool]string{true: "on", false: "off"}[on])
	go func() {
		err := w.do.SwitchStations(on, ids...)
		mygo.RunOnMain(func() {
			w.turn("")
			if err != nil {
				w.show()
				w.model.StationsFailed(err.Error())
			}
		})
	}()
}

// turn tells in the tip of the tray what the menu has begun.
func (w *windows) turn(to string) {
	w.turning, w.shown = to, ""
}
