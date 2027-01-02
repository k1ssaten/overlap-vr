package main

import (
	"errors"
	"fmt"
	"log/slog"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
	"github.com/k1ssaten/overlap-vr/apps/desktop/locales"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

// stationsIn has stations in these states, read a minute ago. "x!" is on its way, "x~" was read long ago.
func stationsIn(running bool, now time.Time, states ...string) engine.Status {
	s := engine.Status{StationPower: engine.StationPower{Manual: true, State: "idle", Running: running}}
	if running {
		pose := &align.Pose{}
		s.Setup = engine.Setup{Found: true, Driver: true, Running: true}
		s.View = align.View{SteamVR: true, Things: []align.Thing{{ID: "hand", Kind: "left", SteamVR: pose, Valid: true, CanPowerOff: true}}}
	}
	for i, x := range states {
		state := strings.TrimRight(x, "!~")
		st := engine.StationState{Serial: fmt.Sprint(i + 1), Number: i + 1, Generation: 2, State: state, Busy: strings.HasSuffix(x, "!"), Time: now.Add(-time.Minute).Unix()}
		if strings.HasSuffix(x, "~") {
			st.Time = now.Add(-time.Hour).Unix()
		}
		s.StationPower.Stations = append(s.StationPower.Stations, st)
	}
	return s
}

// said is what the menu shows of the stations. A gray item stands in brackets.
func said(m stationMenu) (out []string) {
	for _, it := range m.items(func(bool) {}) {
		if it.Label != "" {
			out = append(out, map[bool]string{false: it.Label, true: "(" + it.Label + ")"}[it.Disabled])
		}
	}
	return
}

func TestStationMenu(t *testing.T) {
	now := time.Now()
	const on, off, waking, sleeping = "Turn on all base stations", "Turn off all base stations", "Turning on base stations", "Turning off base stations"
	gray := func(x string) string { return "(" + x + ")" }
	auto := func(state string, s engine.Status) engine.Status { s.StationPower.State = state; return s }
	none, blind, radio := stationsIn(false, now, "on"), stationsIn(false, now, "asleep", "on"), stationsIn(false, now, "", "")
	checking := auto("checking", stationsIn(false, now, "", ""))
	checking.StationPower.Stations[1].Time = 0
	none.StationPower.Manual = false
	blind.StationPower.State, radio.StationPower.State, radio.StationPower.Failure = "bluetooth-off", "idle", "denied"
	for _, x := range []struct {
		name string
		s    engine.Status
		says []string
		on   string // the numbers of the stations that each item switches
		off  string
	}{
		{"nobody knows", stationsIn(false, now, "", ""), []string{on, off}, "12", "12"},
		{"all on", stationsIn(false, now, "on", "on"), []string{gray(on), off}, "", "12"},
		{"all asleep", stationsIn(false, now, "asleep", "asleep"), []string{on, gray(off)}, "12", ""},
		{"some on", stationsIn(false, now, "on", "asleep", ""), []string{on, off}, "23", "13"},
		{"one does not answer", stationsIn(false, now, "asleep", "no-answer"), []string{on, off}, "12", "2"},
		{"second still checking", checking, []string{on, off}, "12", "12"},
		{"none answers", stationsIn(false, now, "no-answer", "no-answer~"), []string{on, off}, "12", "12"},
		{"read long ago", stationsIn(false, now, "asleep~", "asleep~"), []string{on, off}, "12", "12"},
		{"one was read long ago", stationsIn(false, now, "on~", "on"), []string{on, off}, "1", "12"},
		{"going on", stationsIn(false, now, "waking!", "asleep"), []string{on, off}, "2", "1"},
		{"both starting", stationsIn(false, now, "waking!", "waking!"), []string{gray(waking), off}, "", "12"},
		{"going off", stationsIn(false, now, "sleeping!", "sleeping!"), []string{on, gray(sleeping)}, "12", ""},
		{"SteamVR wakes them", auto("waking", stationsIn(true, now, "waking", "asleep")), []string{on, off + "…"}, "2", "1"},
		{"they sleep after SteamVR", auto("sleeping", stationsIn(false, now, "sleeping", "sleeping")), []string{on, gray(sleeping)}, "12", ""},
		{"play", stationsIn(true, now, "on", "on~"), []string{gray(on), off + "…"}, "", "12"},
		{"play, one asleep", stationsIn(true, now, "on", "asleep"), []string{on, off + "…"}, "2", "1"},
		{"no Bluetooth, or no station yet", none, nil, "", ""},
		{"Bluetooth was off", blind, []string{on, off}, "12", "12"},
		{"Windows does not allow it", radio, []string{on, off}, "12", "12"},
	} {
		m := stationsNow(words.English, x.s, now)
		if got := said(m); !slices.Equal(got, x.says) {
			t.Errorf("%s: the menu says %q, not %q", x.name, got, x.says)
		}
		if a, b := strings.Join(m.on, ""), strings.Join(m.off, ""); a != x.on || b != x.off {
			t.Errorf("%s: it switches on %q and off %q, not %q and %q", x.name, a, b, x.on, x.off)
		}
	}
}

// TRAY_WORDS is a file for what the menu says in each state and language.
func TestTrayWords(t *testing.T) {
	file := os.Getenv("TRAY_WORDS")
	if file == "" {
		t.Skip("set TRAY_WORDS to write what the menu of the tray says")
	}
	now := time.Now()
	var out strings.Builder
	old := mygo.App.ChosenLocale()
	defer mygo.App.SetLocale(old)
	for _, tag := range []string{"zh-Hans", "zh-Hant", "en", "ja", "ko"} {
		mygo.App.SetLocale(tag)
		for locales.TrayQuit() != locales.In(tag).TrayQuit() {
			time.Sleep(time.Millisecond) // the UI thread changes it
		}
		for _, x := range []struct {
			name string
			s    engine.Status
		}{
			{"unknown", stationsIn(false, now, "", "")}, {"on", stationsIn(false, now, "on", "on")}, {"asleep", stationsIn(false, now, "asleep", "asleep")},
			{"waking", stationsIn(false, now, "waking!", "waking!")}, {"sleeping", stationsIn(false, now, "sleeping!", "sleeping!")}, {"play", stationsIn(true, now, "on", "on")},
		} {
			fmt.Fprintf(&out, "%s\t%s\t%s\n", tag, x.name, strings.Join(said(stationsNow(words.Of(tag), x.s, now)), "\t"))
		}
	}
	if err := os.WriteFile(file, []byte(out.String()), 0o644); err != nil {
		t.Fatal(err)
	}
}

// radio is the app without its Bluetooth.
type radio struct {
	*Service
	fails   error
	pressed chan string
	reads   int
}

func (r *radio) CheckStations() { r.reads++ }
func (r *radio) SwitchStations(on bool, ids ...string) error {
	r.pressed <- fmt.Sprint(on, ids)
	return r.fails
}

// TestStationsFromTheTray: without SteamVR a press is enough and no window comes, but one that fails opens the page that
// tells why. During play the window asks, and nothing goes off before.
func TestStationsFromTheTray(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	e := engine.New(engine.Options{Data: t.TempDir(), Log: log})
	r := &radio{Service: &Service{log: log, engine: e}, pressed: make(chan string, 4)}
	var w *windows
	mygo.RunOnMain(func() { w = &windows{engine: e, log: log, do: r, model: look.NewWindow(r, words.English)} })
	defer mygo.RunOnMain(func() {
		if w.win != nil {
			w.win.Destroy()
		}
	})
	is := func(what string, turning string, open bool, reads int) {
		t.Helper()
		for end := time.Now().Add(3 * time.Second); ; time.Sleep(5 * time.Millisecond) {
			var is string
			var there bool
			var n int
			mygo.RunOnMain(func() { is, there, n = w.turning, w.win != nil, r.reads })
			if is == turning && there == open && n == reads {
				return
			}
			if time.Now().After(end) {
				t.Fatalf("%s: turning %q, window %v, %d readings", what, is, there, n)
			}
		}
	}
	m := stationMenu{known: true, on: []string{"a"}, off: []string{"a", "b"}}
	press := func(on bool, m stationMenu) { mygo.RunOnMain(func() { w.switchStations(on, m) }) }

	press(false, m)
	if got := <-r.pressed; got != "false [a b]" {
		t.Errorf("the radio got %q", got)
	}
	is("off", "", false, 0)
	press(true, stationMenu{known: true})
	is("nothing to switch", "", false, 0)

	r.fails = errors.New("no answer")
	press(true, m)
	<-r.pressed
	is("a failure", "", true, 1) // the page reads the stations as it opens
	mygo.RunOnMain(func() { w.win.Destroy() })

	m.asks = true
	press(false, m)
	is("during play", "", true, 1)
	if len(r.pressed) > 0 {
		t.Error("the stations went off without a second press")
	}
}
