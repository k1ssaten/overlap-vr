package words

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"regexp"
	"slices"
	"strings"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
)

// asked reads from the English page what the user is to do.
func asked(p Page) string {
	if p.Synced {
		return "ok"
	}
	if strings.HasPrefix(p.Title, "Move sideways") {
		return "walk"
	}
	text := p.Title + "\n" + p.Lead + "\n" + strings.Join(p.Do, "\n")
	for _, b := range p.Buttons {
		text += "\n" + b.Text
	}
	var out []string
	for _, x := range [][2]string{
		{"again", `[Mm]easure again`}, {"feedback", `[Ss]end feedback`}, {"update", `update Overlap on the headset`}, {"power", `are on`},
		{"wear", `put on the headset`}, {"waist", `waist height`}, {"turn", `turn your head`}, {"stream", `Stream to|[Ss]tart the stream|connected to`},
		{"look", `[Ll]ook (at|around)`}, {"measure", `Measure the base stations`}, {"pc", `SteamVR restart|Restart SteamVR|Quit LHSync|Turn off`},
	} {
		if regexp.MustCompile(x[1]).MatchString(text) {
			out = append(out, x[0])
		}
	}
	if strings.Contains(p.Then, "still measure") {
		out = append(out, "measure")
	}
	if len(out) == 0 {
		return "wait"
	}
	return strings.Join(out, "+")
}

func TestPassthroughPage(t *testing.T) {
	frames, err := stories.Film(t.TempDir(), 7, "paused")
	if err != nil {
		t.Fatal(err)
	}
	for _, f := range frames {
		if f.Name != "paused/passthrough" {
			continue
		}
		s := f.Status
		if s.PageEvent() != "paused" || s.View.Rough || s.View.Away || s.View.Hold.On {
			t.Fatalf("unexpected room on %s", s.PageEvent())
		}
		for _, l := range All {
			p, card := For(l, s), ForCard(l, s)
			if p.Title != StreamPaused(l) || p.Lead == "" || p.Title != card.Title || p.Lead != card.Lead ||
				len(p.Buttons)+len(card.Buttons)+len(p.Do)+len(card.Do) != 0 || p.Synced || card.Synced {
				t.Errorf("%v: expected the same pause notice in the window and on the card", l)
			}
		}
		return
	}
	t.Fatal("missing passthrough story")
}

// The headset has the same table. Without it one end told the user to wait, and the other one to measure again.
func TestBothEndsAskForTheSame(t *testing.T) {
	b, err := os.ReadFile("../../../pages.txt")
	if err != nil {
		t.Fatal(err)
	}
	seen := map[align.Say]bool{}
	for line := range strings.Lines(string(b)) {
		f := strings.Fields(line)
		if len(f) == 0 || f[0] == "#" {
			continue
		}
		if len(f) != 4 {
			t.Fatalf("%q", line)
		}
		when := strings.Split(f[1], "+")
		is := func(s string) bool { return slices.Contains(when, s) }
		v := align.View{Say: align.Say(f[0]), Stations: 2, Devices: 1, Rival: "driver_spacecalibrator"}
		if is("measured") {
			v.Found, v.Locked, v.Located = 2, 2, true
		}
		if is("short") {
			v.Locked = 4
		}
		if is("one") {
			v.Stations = 1
		} else if v.Say == align.NoStations {
			v.Stations = 0
		}
		if is("openhouse") {
			v.From = "openhouse"
		}
		v.Matching, v.Kept = is("checking"), is("map")
		v.FailedAgain = is("again")
		v.FailedChecks = is("failed") || v.FailedAgain
		v.LowAccuracy = is("weak")
		s := with(v)
		if v.Say == align.NoSteamVR || v.Say == align.NoHead {
			s.View.Head, s.View.SteamVR, s.Setup.Running = false, v.Say == align.NoHead, v.Say == align.NoHead
		}
		if is("waking") {
			s.StationPower.State = "waking"
		}
		seen[v.Say] = true
		if got := asked(For(English, s)); got != f[2] {
			t.Errorf("%s %s: the PC asks for %s, not %s: %+v", f[0], f[1], got, f[2], For(English, s).Title)
		}
		if f[2] != "wear" && f[3] != "pc" && !slices.Contains(strings.Split(f[2], "+"), f[3]) {
			t.Errorf("%s %s: the PC says %s, the headset %s", f[0], f[1], f[2], f[3])
		}
	}
	for _, s := range states(t) {
		// Paused is sent as Joining. The other exceptions have no link.
		if !seen[s] && s != align.Paused && s != align.NoHeadset && s != align.Allow && s != align.Denied {
			t.Errorf("%s has no line", s)
		}
	}
}

// A user can do nothing with the reason that the code gives when a device stays on.
func TestPowerOffFailuresAreTranslated(t *testing.T) {
	source, err := os.ReadFile("../align/power.go")
	if err != nil {
		t.Fatal(err)
	}
	found := regexp.MustCompile(`errors\.New\("([^"]+)"\)`).FindAllStringSubmatch(string(source), -1)
	for _, x := range found {
		if x[1] == "no device selected" {
			continue // no button does that
		}
		if s := Failure(English, errors.New(x[1])); strings.Contains(s, x[1]) {
			t.Errorf("the user sees %q", s)
		}
	}
	if len(found) < 5 {
		t.Errorf("only %d were found", len(found))
	}
}

func TestStationFailuresAreTranslated(t *testing.T) {
	source, err := os.ReadFile("../power/manual.go")
	if err != nil {
		t.Fatal(err)
	}
	found := regexp.MustCompile(`errors\.New\("([^"]+)"\)`).FindAllStringSubmatch(string(source), -1)
	for _, l := range All {
		unknown := Failure(l, errors.New("something else"))
		for _, x := range found {
			if Failure(l, errors.New(x[1])) == unknown {
				t.Errorf("%v: %q has no words", l, x[1])
			}
		}
	}
	if len(found) < 9 {
		t.Errorf("only %d were found", len(found))
	}
}

// No language of the system stands in a text of ours, whatever has failed.
func TestFailuresAreInTheWordsOfTheUser(t *testing.T) {
	refused := &fs.PathError{Op: "open", Path: `C:\\x`, Err: fs.ErrPermission}
	for _, l := range All {
		unknown := Failure(l, errors.New("Das System kann die Datei nicht finden."))
		if strings.Contains(unknown, "Datei") || unknown == "" {
			t.Errorf("%v: %q", l, unknown)
		}
		if s := Failure(l, refused); s == unknown || strings.Contains(s, "open") {
			t.Errorf("%v: %q does not tell that Windows refuses it", l, s)
		}
	}
}

// These have a reason that the user can do something about. The first ones can hold an error of the file system, and its
// words would hide the reason.
func TestKnownFailuresHaveWords(t *testing.T) {
	for _, l := range All {
		unknown, denied := Failure(l, errors.New("something else")), Failure(l, fs.ErrPermission)
		for _, x := range []string{"pc.driver_incomplete", "no packaged SteamVR driver", "pc.log_unavailable"} {
			if said := Failure(l, fmt.Errorf("%s: %w", x, fs.ErrPermission)); said == unknown || said == denied {
				t.Errorf("%v: %q says %q", l, x, said)
			}
		}
		if Failure(l, errors.New("base station refused the change")) == unknown {
			t.Errorf("%v: a station that refuses has no words", l)
		}
	}
}

// The headset answers, but it serves another PC. The user is not sent to the network or to the headset for that.
func TestHeadsetOfAnotherPC(t *testing.T) {
	for _, l := range All {
		for _, head := range []bool{false, true} {
			s := engine.Status{Setup: engine.Setup{Found: true, Driver: true}, View: align.View{Say: align.NoHeadset, Head: head}}
			lost := For(l, s)
			s.HeadsetBusy = true
			p := For(l, s)
			if p.Title == lost.Title || p.Lead == lost.Lead || len(p.Do) != 0 || p.Then != "" || !strings.Contains(p.Lead, "Overlap") {
				t.Errorf("%v, streaming %v: %+v", l, head, p)
			}
		}
	}
}

// The app waits for its settings. The page says that they are safe, names no certain reason, and has a way to look.
func TestUnreadableSettings(t *testing.T) {
	for _, l := range All {
		s := engine.Status{Setup: engine.Setup{Unknown: true}}
		starting := For(l, s)
		s.SettingsUnreadable = true
		p, card := For(l, s), ForCard(l, s)
		if p.Title == starting.Title || p.Lead == "" || p.Then == "" || len(p.Do) != 0 || p.Synced {
			t.Errorf("%v: %+v", l, p)
		}
		if len(p.Buttons) != 1 || p.Buttons[0].Deed != SettingsFolder || p.Buttons[0].Main || len(card.Buttons) != 0 {
			t.Errorf("%v: buttons %+v, on the card %+v", l, p.Buttons, card.Buttons)
		}
		s.SettingsUnreadable = false
		if For(l, s).Title != starting.Title {
			t.Errorf("%v: the page stays after the settings are there", l)
		}
	}
}

// SteamVR has the headset, but its Overlap app does not answer. It has to be opened there, and stay open. That is not the way
// to connect a headset for the first time.
func TestHeadsetAppClosedInAStream(t *testing.T) {
	for _, l := range All {
		for name, words := range map[string]func(Lang, engine.Status) Page{"window": For, "card": ForCard} {
			s := engine.Status{Setup: engine.Setup{Found: true, Driver: true, Running: true}, View: align.View{Say: align.NoHeadset}}
			first := words(l, s)
			s.View.Head = true
			p := words(l, s)
			if p.Title == first.Title || p.Lead == first.Lead || len(p.Do) == 0 || slices.Equal(p.Do, first.Do) {
				t.Errorf("%v, %s: %+v", l, name, p)
			}
		}
	}
}

// Nobody has looked yet: the page asks for nothing, and nothing is called missing.
func TestUnknownSetupBlamesNothing(t *testing.T) {
	for _, l := range All {
		p, missing := For(l, engine.Status{Setup: engine.Setup{Unknown: true}}), For(l, engine.Status{})
		if p.Title == "" || p.Title == missing.Title || len(p.Do)+len(p.Buttons) != 0 || p.Note != nil {
			t.Errorf("%v: %+v", l, p)
		}
		for _, x := range p.Links {
			if x.State == Bad || x.State == Done || x.Text == missing.Links[0].Text {
				t.Errorf("%v: %+v", l, x)
			}
		}
	}
}

// Controllers and trackers without a position: none is known, tracking is lost, the position is old, or they are away.
func TestAbsentDevicesTellWhatIsKnown(t *testing.T) {
	is := func(on bool) *bool { return &on }
	thing := func(connected *bool) align.Thing { return align.Thing{ID: "a", Kind: "left", Connected: connected} }
	for _, l := range All {
		seen := map[string]string{}
		for name, v := range map[string]align.View{
			"none":        {},
			"unknown":     {Things: []align.Thing{thing(nil)}},
			"lost":        {Things: []align.Thing{thing(is(true)), thing(is(false))}},
			"old":         {Things: []align.Thing{thing(is(true))}, StaleDevices: 1},
			"disconnects": {Things: []align.Thing{thing(is(false))}, StaleDevices: 1},
		} {
			for _, say := range []align.Say{align.Which, align.CarryDevice, align.Aligned} {
				v.Say = say
				p := For(l, with(v))
				if name == "unknown" {
					name = "none" // nobody knows if it is on
				}
				key := name + " " + string(say)
				if old, ok := seen[key]; ok && old != p.Title+p.Lead {
					t.Errorf("%v %s: %q and %q", l, key, old, p.Title+p.Lead)
				}
				seen[key] = p.Title + p.Lead
				if p.Lead == "" {
					t.Errorf("%v %s has no advice", l, key)
				}
			}
		}
		texts := map[string]bool{}
		for _, x := range seen {
			texts[x] = true
		}
		// Which and CarryDevice say the same.
		if len(texts) != 8 {
			t.Errorf("%v: %d different texts: %v", l, len(texts), seen)
		}
	}
}

// Who reads the card wears the headset and is in SteamVR: it never asks for either.
func TestCardKnowsWhereItIsRead(t *testing.T) {
	outside := regexp.MustCompile(`(?i)put on the headset|If you are in SteamVR|, stream to SteamVR\.|^Stream to SteamVR|streaming to SteamVR\.$`)
	for _, say := range states(t) {
		for _, n := range []int{0, 2} {
			for _, recalls := range []bool{false, true} {
				v := align.View{Say: say, Linked: say != align.NoHeadset, Locked: n, Found: n, Stations: n, Devices: 1, Recalls: recalls && n == 0}
				if say == align.NoSteamVR || say == align.Asleep {
					continue // nobody sees the card then
				}
				s := with(v)
				s.View.Head = say != align.NoHead
				p := ForCard(English, s)
				lines := append([]string{p.Title, p.Lead, p.Then}, p.Do...)
				if p.Help != nil {
					lines = append(lines, p.Help.Do...)
				}
				for _, x := range lines {
					if outside.MatchString(x) && !strings.Contains(x, "After the measurement") {
						t.Errorf("%s, %d measured: %q", say, n, x)
					}
				}
				// Every step in the headset app comes after the way there.
				for i, x := range p.Do {
					if strings.Contains(x, "headset app") && (i == 0 || !strings.Contains(p.Do[0], "stop the SteamVR stream") && !strings.Contains(p.Do[0], "Stop the SteamVR stream")) {
						t.Errorf("%s, %d measured: no way to the headset app: %q", say, n, p.Do)
					}
				}
			}
		}
	}
}

// The window of the headset app cannot be seen in SteamVR. The PC knows only that SteamVR has the head, so the window
// says it with a condition. The card is read in SteamVR.
func TestLeavesSteamVRForTheHeadsetApp(t *testing.T) {
	for _, head := range []bool{false, true} {
		for _, v := range []align.View{{Say: align.Look, Found: 2, Locked: 2, Stations: 2, FailedChecks: true}, {Say: align.Look}} {
			s := with(v)
			s.View.Head = head
			p := For(English, s)
			if strings.HasPrefix(p.Do[0], "If you are in SteamVR") != head {
				t.Errorf("%s with a stream %v: %q", p.Title, head, p.Do)
			}
			if c := ForCard(English, s); c.Do[0] != "Stop the SteamVR stream" {
				t.Errorf("%s on the card: %q", c.Title, c.Do)
			}
		}
	}
}

// TestSight: while positions come back, the page tells what the headset sees. Only the line above the step and the step
// change, so nothing moves. No other page takes it for its own.
func TestSight(t *testing.T) {
	for _, l := range []Lang{Chinese, English, Japanese, Korean, Hant} {
		for _, say := range []align.Say{align.Slept, align.Relook} {
			for _, card := range []bool{false, true} {
				page := func(sight string) Page {
					st := engine.Status{View: align.View{Say: say, Linked: true, Head: true, Stations: 2, Recalls: true, Me: &align.Pose{}}, Setup: engine.Setup{Found: true, Driver: true, Running: true}, RecallSight: sight}
					if card {
						return ForCard(l, st)
					}
					return For(l, st)
				}
				quiet, none, seen := page(""), page("none"), page("seen")
				if none.Where == quiet.Where || none.Where == seen.Where || none.Do[0] == seen.Do[0] || len(none.Do) != 1 || len(seen.Do) != 1 || none.Idle || seen.Idle {
					t.Errorf("%v %s card %t: %+v, %+v", l, say, card, none, seen)
				}
				if none.Title != quiet.Title || seen.Title != quiet.Title || none.Then != quiet.Then || none.Lead != quiet.Lead || none.Place != Worn {
					t.Errorf("%v %s card %t: more than the two lines has changed: %+v, %+v", l, say, card, quiet, none)
				}
			}
		}
	}
}

func TestDriverFailureOnTheInstallPage(t *testing.T) {
	for _, l := range All {
		s := engine.Status{Setup: engine.Setup{Found: true}}
		before := For(l, s)
		held := Failure(l, setup.ErrFileHeld)
		if held == Failure(l, fs.ErrPermission) || held == Failure(l, errors.New("unknown")) {
			t.Errorf("%v: missing file-in-use message", l)
		}
		for _, reason := range []error{setup.ErrFileHeld, fs.ErrPermission} {
			s.Setup.DriverFailure = reason
			p := For(l, s)
			if p.Lead != Failure(l, reason) || p.Title != before.Title || !slices.Equal(p.Buttons, before.Buttons) {
				t.Errorf("%v: reason or retry button missing on the install page", l)
			}
		}
	}
}
