package look

import (
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// The page of the devices has the base stations of the room, and each can be switched off and on by hand. While SteamVR is
// closed they are all that it has.

// stationsAgain is how long what the page says about the stations is good enough. Each reading uses Bluetooth.
const stationsAgain = 30 * time.Second

// reads asks for the states of the stations when the page opens. While SteamVR is closed it keeps them fresh. During play
// the radio is for the trackers, and SteamVR tells what it sees.
func (w *Window) reads() {
	v := w.visit
	var next, cancel func()
	next = func() {
		if w.mark.front {
			w.check()
		} else {
			v.old = true
		}
		cancel = v.c.After(stationsAgain, next)
	}
	// A reading changes what there is to switch off, and a question that is already there would be gone.
	if !w.page.Peek().Power.ByHand && !v.asking {
		w.do.CheckStations()
	}
	v.asking = false
	w.check()
	cancel = v.c.After(stationsAgain, next)
	ui.OnCleanup(func() { cancel() })
}

func (w *Window) check() {
	w.old = false
	if w.devices.Peek() && w.page.Peek().Power.ByHand {
		w.do.CheckStations()
	}
}

// offOne is in front of the ID of a station that the next press switches off.
const offOne = "off "

// switchable: this station has a switch. Nobody reaches the others.
func switchable(d words.Device) bool { return d.Switch != "" || d.To != "" }

// standing is where the switch of a station is: 0 off, 1 on, and in the middle while nobody can read its state.
func standing(d words.Device) float32 {
	switch {
	case d.To != "":
		return pick[float32](d.To == "on", 1, 0)
	case d.Switch == "both":
		return .5
	}
	return pick[float32](d.Switch == "off", 1, 0)
}

// flipOf is the switch of a station.
func (w *Window) flipOf(l deviceText, id string) *flip {
	now := func() words.Device { return deviceNow(w, id) }
	return &flip{
		name: func() string { return now().Name }, on: l.start, off: l.off, side: ui.NewSignal(0),
		at:    func() float32 { return standing(now()) },
		busy:  func() bool { return now().To != "" },
		armed: func() bool { return w.sure.Get() == offOne+id && now().Switch != "" && now().Switch != "on" },
		asks:  func() string { return l.againFor([]string{id}, w.page.Get().Devices, w.page.Get().Power.ByHand) },
		press: func(on bool) { w.switchTo(on, id) },
		arm: func(on bool) {
			if on {
				w.armed.Set(nil)
				w.sure.Set(offOne + id)
			} else if w.sure.Peek() == offOne+id {
				w.sure.Set("")
			}
		},
	}
}

// flipAll is the switch of all stations of the room. It is in the middle while some of them are on.
func (w *Window) flipAll(l deviceText) *flip {
	all := func() []words.Device { return w.page.Get().Devices }
	set := func() []string { return switches(all(), false) }
	return &flip{
		name: func() string { return l.stations }, on: l.allOn, off: l.allOff, side: ui.NewSignal(0),
		at: func() float32 {
			// It stands where all rows stand. A press can still reach more of them than the rows show: a state without a
			// readback is only likely.
			at := float32(-1)
			for _, d := range all() {
				if d.GroupSwitch == "" {
					continue
				}
				row := pick(switchable(d), standing(d), .5)
				if at >= 0 && row != at {
					return .5
				}
				at = row
			}
			return max(at, 0)
		},
		busy:  func() bool { return len(set())+len(switches(all(), true)) == 0 },
		armed: func() bool { return w.arms(set) },
		asks:  func() string { return l.againFor(set(), all(), w.page.Get().Power.ByHand) },
		press: func(on bool) {
			if ids := ui.Untrack(func() []string { return switches(all(), on) }); len(ids) > 0 {
				w.switchTo(on, ids...)
			}
		},
		arm: func(on bool) {
			w.sure.Set("")
			w.armed.Set(pick(on, ui.Untrack(set), nil))
		},
	}
}

// AskStationsOff is for the menu of the tray, which cannot ask: the page of the devices waits for the second press that
// switches off all stations.
func (w *Window) AskStationsOff() {
	w.soon(func() {
		v := w.visit
		v.asking = !v.devices.Peek()
		w.showDevices()
		if set := switches(w.page.Peek().Devices, false); len(set) > 0 {
			v.sure.Set("")
			v.armed.Set(set)
			// Nobody has to be at the window. The question does not wait there for a press that means something else.
			v.c.After(stationsAgain, func() {
				if sameSet(v.armed.Peek(), set) {
					v.armed.Set(nil)
				}
			})
		}
	})
}

// StationsFailed shows why the stations have not been switched from the menu of the tray.
func (w *Window) StationsFailed(why string) {
	w.soon(func() {
		w.showDevices()
		w.wrong.Set(trouble{"stations", why})
	})
}

// soon does something on the page. A window that has just opened makes its page a little later.
func (w *Window) soon(do func()) {
	if w.visit.c != nil {
		do()
	} else {
		w.first = do
	}
}

// switchTo does not hold up anything: each station takes some seconds, and its line tells what it does.
func (w *Window) switchTo(on bool, ids ...string) {
	v := w.visit
	v.wrong.Set(trouble{})
	w.away(func() {
		if err := w.do.SwitchStations(on, ids...); err != nil {
			v.c.Post(func() { v.wrong.Set(trouble{"stations", err.Error()}) })
		}
	})
}
