package look

import (
	"errors"
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// stationsWith is the story of a closed SteamVR, with other states of the stations.
func stationsWith(t testing.TB, state string, stations ...string) stories.Frame {
	f := frame(t, "stations/closed")
	x := &f.Status.StationPower
	x.State, x.Stations = state, slices.Clone(x.Stations)
	for i, st := range stations {
		x.Stations[i].State, x.Stations[i].Busy = st, st == "waking" || st == "sleeping"
	}
	return f
}

// playing is a room during play whose stations have these states.
func playing(t testing.TB, trackers int, named bool, states ...string) stories.Frame {
	f := wearing(t, trackers, len(states), named)
	p := engine.StationPower{Manual: true, Running: true, State: "idle"}
	n := 0
	for i := range f.Status.View.Things {
		x := &f.Status.View.Things[i]
		if x.Kind != "station" {
			continue
		}
		x.Misplaced, x.Seen = false, true
		if x.Headset == nil {
			x.Headset = x.SteamVR
		}
		st := engine.StationState{Serial: x.ID, Number: n + 1, Generation: 2, Channel: fmt.Sprint(3 + 2*n), State: states[n], Time: 1}
		x.Number = n + 1
		if st.State != "on" {
			x.Valid = false
		}
		p.Stations = append(p.Stations, st)
		n++
	}
	f.Status.StationPower = p
	return f
}

// onFlip gives the two sides of a switch: the names that a screen reader has for them, or one name if it is on or off.
func (l deviceText) onFlip(name string, all bool) (off, on string) {
	return name + " " + pick(all, l.allOff, l.off), name + " " + pick(all, l.allOn, l.start)
}

// flips presses a switch, or a side of one. The line of a station has the same name, so the kind counts too.
func (p *player) flips(name string) bool {
	p.Advance(time.Second / 5)
	a, ok := p.AccessByRole(ui.RoleSwitch, name)
	if !ok {
		if a, ok = p.AccessByRole(ui.RoleButton, name); !ok {
			return false
		}
	}
	p.ClickAt(ui.Point{X: a.Bounds.X + a.Bounds.W/2, Y: a.Bounds.Y + a.Bounds.H/2})
	p.Advance(time.Second / 5)
	return true
}

// TestStationsDuringPlay: each station has one switch, and one more is for all of them. Nothing but the state stands in the
// lines, and what somebody wears goes another way. No word stands on another one, in every language and in the smallest
// window.
func TestStationsDuringPlay(t *testing.T) {
	for _, l := range tongues {
		text := deviceWords[l]
		p := play(l, 900, 640, false)
		p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
		var bad problems
		side := p.win.at.Peek().edge + p.win.at.Peek().side
		sound := func(where string) {
			p.Advance(time.Second / 2)
			all := p.leaves()
			for i, a := range all {
				b := boxOf(a.UnclippedBounds)
				bad.add(b.top < 50 || b.right-b.left > float64(side) || b.left > float64(side) || b.right <= float64(side)+12.5, "%s: %q ends at %.0f", where, a.Name, b.right)
				for _, o := range all[i+1:] {
					bad.add(p.overRoom(a, o) || !b.hits(boxOf(o.UnclippedBounds), -.5), "%s: %q is on %q", where, o.Name, a.Name)
				}
			}
		}
		wide := func(t string, size float32) float32 {
			return p.win.c.ShapeText(t, s.Of(face(l), s.FontSize(size)), 0).Width
		}
		press := func(name string) { bad.add(p.flips(name), "no %q", name) }
		for _, states := range [][]string{{"on", "on"}, {"on", "asleep", "on", ""}, {"", ""}, {"waking", "sleeping", "on", "no-answer"}, {"", "", "", "", "", ""}, {"asleep", "asleep", "asleep"}} {
			f := playing(t, 8, true, states...)
			p.show(f)
			p.win.showDevices()
			p.MoveTo(ui.Point{X: 700, Y: 500})
			sound(fmt.Sprint(states))
			d := p.win.page.Peek().Devices
			hands, on, off := worn(d), switches(d, true), switches(d, false)
			// A state that all have stands there once.
			if note := common(d); note != "" {
				n := 0
				for _, what := range p.Texts() {
					n += pick(what == note, 1, 0)
				}
				bad.add(n == 1, "%v: %q stands there %d times", states, note, n)
			}
			for _, what := range []string{text.off, text.start, text.allOn} {
				bad.add(!p.HasExactText(what), "%v: %q stands there without a reason", states, what)
			}

			p.app.offs, p.app.turned = nil, nil
			press(text.group(d, false) + " " + text.allOff)
			sound("what is worn, once")
			bad.add(p.HasText(text.on) && len(p.app.offs) == 0, "%v: one press is enough, or nobody tells how they come back", states)
			press(text.group(d, false) + " " + text.surely(hands))
			p.Advance(time.Second / 5)
			bad.add(slices.Equal(p.app.offs, hands) && len(p.app.turned) == 0, "%v: SteamVR switches off %v, and Bluetooth %v", states, p.app.offs, p.app.turned)

			// All of them. In the middle each side has its own name, otherwise there is one switch.
			offAll, onAll := text.onFlip(text.stations, true)
			_, mixed := p.AccessByRole(ui.RoleButton, offAll)
			bad.add(mixed == (len(on) > 0 && len(off) > 0), "%v: the switch of all is in the middle: %v", states, mixed)
			if len(off) > 0 {
				p.app.offs = nil
				press(pick(mixed, offAll, text.stations))
				sound("the stations, once")
				asks := text.againFor(off, d, false)
				bad.add(p.HasExactText(asks) && len(p.app.turned) == 0, "%v: one press is enough, or %q is not there", states, asks)
				bad.add(wide(asks, 12) <= p.win.at.Peek().side-60, "%q needs %.0f px", asks, wide(asks, 12))
				press(text.stations + " " + asks)
				p.Advance(time.Second / 5)
				bad.add(slices.Equal(p.app.turned, []string{"off " + strings.Join(off, " ")}) && len(p.app.offs) == 0, "%v: Bluetooth switches %v, and SteamVR %v", states, p.app.turned, p.app.offs)
			}
			if mixed || len(off) == 0 {
				p.app.turned = nil
				press(pick(mixed, onAll, text.stations))
				p.Advance(time.Second / 5)
				bad.add(slices.Equal(p.app.turned, []string{"on " + strings.Join(on, " ")}), "%v: %v are switched, not %v", states, p.app.turned, on)
			}

			// Each of them.
			for _, x := range d {
				if x.Kind != "station" {
					continue
				}
				off, on := text.onFlip(x.Name, false)
				a, there := p.AccessByRole(ui.RoleSwitch, pick(x.Switch == "both", on, x.Name))
				bad.add(there == switchable(x), "%s has a switch: %v", x.Name, there)
				if !there {
					continue
				}
				p.app.turned = nil
				if x.Switch == "on" || x.Switch == "both" {
					press(a.Name)
					p.Advance(time.Second / 5)
					bad.add(slices.Equal(p.app.turned, []string{"on " + x.ID}), "%s, on: %v", x.Name, p.app.turned)
				}
				if p.app.turned = nil; x.Switch == "off" || x.Switch == "both" {
					press(pick(x.Switch == "both", off, x.Name))
					sound(x.Name + ", once")
					asks := text.againFor([]string{x.ID}, d, false)
					bad.add(p.HasExactText(asks) && len(p.app.turned) == 0, "%s: one press is enough, or %q is not there", x.Name, asks)
					press(x.Name + " " + asks)
					p.Advance(time.Second / 5)
					bad.add(slices.Equal(p.app.turned, []string{"off " + x.ID}), "%s, off: %v", x.Name, p.app.turned)
				}
				bad.add(x.Switch != "both" || !x.Tracked, "%s: nobody knows its state, and it looks tracked", x.Name)
			}
			p.win.closeDevices()
		}
		report(t, bad, "%v", l)
		p.Close()
	}
}

func TestStationStopsPulsingWhenMotionReturns(t *testing.T) {
	p := play(words.English, 900, 640, false)
	defer p.Close()
	p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
	f := playing(t, 0, false, "waking", "on")
	f.Status.StationPower.Stations[0].Busy = true
	p.show(f)
	p.win.showDevices()
	p.Advance(time.Second)
	p.show(playing(t, 0, false, "on", "on"))

	// A pulse that ended at full brightness must not restart with animations.
	p.SetPreferences(ui.Preferences{TextScale: 1})
	p.Advance(time.Second)
	before := p.Stats().Frames
	p.Advance(time.Second)
	if n := p.Stats().Frames - before; n != 0 {
		t.Fatalf("%d frames after the station finished switching", n)
	}
}

// TestFlip follows one switch: what is pressed counts by its side while nobody knows the state, and by the other state
// otherwise. The second press counts everywhere, and nothing is left of the first one when the pointer goes. While the
// station works the knob is where it goes to, and a failure takes it back.
func TestFlip(t *testing.T) {
	text := deviceWords[words.English]
	p := play(words.English, 968, 643, false)
	defer p.Close()
	is := func(state string, busy bool) {
		f := playing(t, 0, false, state, "asleep")
		st := &f.Status.StationPower.Stations[0]
		if st.Busy = busy; state == "" {
			st.Time = 1
		}
		p.win.Show(f.Status)
		p.Advance(time.Second)
	}
	is("", false)
	p.win.showDevices()
	p.Advance(time.Second)
	at := func() ui.Rect {
		// Its line begins at the name of the station.
		a, ok := p.AccessByRole(ui.RoleSwitch, "Station 1")
		if !ok {
			a, _ = p.AccessByRole(ui.RoleSwitch, "Station 1 "+text.start)
		}
		r := a.Bounds
		return ui.Rect{X: r.X + r.W - flipWide, Y: r.Y + r.H/2 - flipHigh/2, W: flipWide, H: flipHigh}
	}
	box := at()
	// knob is the middle of what stands out in the switch, from its left edge.
	knob := func() float32 {
		img, paper := p.Image(), p.Image().RGBAAt(2, 300)
		y, sum, n := int(box.Y+box.H/2), 0, 0
		track := img.RGBAAt(int(box.X+box.W/2), int(box.Y)+3) // over the knob
		for x := int(box.X) + 5; x < int(box.X+box.W)-4; x++ {
			c := img.RGBAAt(x, y)
			if int(c.R)+int(c.G)+int(c.B) > 600 != (track == paper) {
				sum, n = sum+x-int(box.X), n+1
			}
		}
		return float32(sum) / float32(max(1, n))
	}
	press := func(part float32) {
		q := ui.Point{X: box.X + box.W*part, Y: box.Y + box.H/2}
		p.MoveTo(q)
		p.ClickAt(q)
		p.Advance(time.Second / 2)
	}
	done := func(want ...string) {
		t.Helper()
		var got []string
		for _, x := range p.app.turned {
			got = append(got, strings.Fields(x)[0])
		}
		if !slices.Equal(got, want) {
			t.Errorf("the station has been switched %v, not %v", got, want)
		}
		p.app.turned = nil
	}
	leave := func() { p.MoveTo(ui.Point{X: 700, Y: 500}); p.Advance(time.Second / 2) }

	if x := knob(); x < 17 || x > 21 {
		t.Errorf("nobody knows the state, and the knob is at %.0f", x)
	}
	p.MoveTo(ui.Point{X: box.X + 30, Y: box.Y + 11})
	p.Advance(time.Second / 2)
	if x := knob(); x < 21 || !p.HasExactText(text.start) {
		t.Errorf("under the pointer at the right the knob is at %.0f, and nobody tells what a press does", x)
	}
	press(.8)
	done("on")
	press(.2)
	done()
	if x := knob(); x > 13 {
		t.Errorf("the knob does not go to where the next press leads: %.0f", x)
	}
	leave()
	press(.8)
	done("on") // the first press is forgotten
	press(.2)
	press(.8)
	done("off") // anywhere
	press(.2)
	leave()
	done()

	is("on", false)
	leave()
	if x := knob(); x < 24 {
		t.Errorf("it is on, and the knob is at %.0f", x)
	}
	press(.9)
	done()
	press(.1)
	done("off")
	is("sleeping", true)
	if x := knob(); x > 13 || !p.HasExactText("Turning off") {
		t.Errorf("it goes off, and the knob is at %.0f", x)
	}
	was := p.Stats().Frames
	press(.5)
	if p.Advance(2 * time.Second); p.Stats().Frames-was < 60 {
		t.Error("nothing shows that it works")
	}
	done()
	is("asleep", false)
	leave()
	if x := knob(); x > 13 {
		t.Errorf("it is off, and the knob is at %.0f", x)
	}
	if n := func() uint64 {
		was := p.Stats().Frames
		p.Advance(3 * time.Second)
		return uint64(p.Stats().Frames - was)
	}(); n > 0 {
		t.Errorf("%d pictures at rest", n)
	}
	press(.1)
	done("on")
	is("waking", true)
	is("asleep", false) // it has not worked
	leave()
	if x := knob(); x > 13 {
		t.Errorf("it did not go on, and the knob is at %.0f", x)
	}

	// With the keyboard. Both sides have their own place while nobody knows the state.
	is("", false)
	if a, _ := p.AccessByRole(ui.RoleSwitch, "Station 1 "+text.start); !a.Mixed || a.Checked {
		t.Error("a screen reader tells a state that nobody knows")
	}
	for _, x := range []struct {
		name string
		keys int
		want string
	}{{text.start, 1, "on"}, {text.off, 2, "off"}} {
		if err := p.Focus("Station 1 " + x.name); err != nil {
			t.Fatal(err)
		}
		for range x.keys {
			done()
			p.Key(0, ui.KeySpace)
			p.Advance(time.Second / 5)
		}
		done(x.want)
	}
}

func TestStationsAreSwitchedWithoutSteamVR(t *testing.T) {
	l := deviceWords[words.English]
	p := play(words.English, 900, 640, false)
	defer p.Close()
	p.win.Front(true)
	p.show(stationsWith(t, "idle", "on", "on", "asleep", "no-answer"))
	all := p.win.page.Peek().Devices
	p.Click(l.title)
	p.Advance(time.Second)

	p.flips("Station 1")
	if len(p.app.turned) != 0 {
		t.Fatal("the first press has switched a station off")
	}
	p.flips("Station 1 " + l.again)
	p.flips("Station 3")
	p.flips("Base stations " + l.allOff)
	p.flips("Base stations " + l.againFor([]string{all[0].ID, all[1].ID, all[3].ID}, all, true))
	p.Advance(time.Second)
	want := []string{"off " + all[0].ID, "on " + all[2].ID, "off " + all[0].ID + " " + all[1].ID + " " + all[3].ID}
	if !slices.Equal(p.app.turned, want) {
		t.Fatalf("switched %q, want %q", p.app.turned, want)
	}
	if len(p.app.offs) != 0 {
		t.Fatal("SteamVR is asked to switch off a station")
	}

	// One that is busy tells it and has no button, and the others keep theirs.
	p.show(stationsWith(t, "switching", "sleeping", "on", "asleep", "on"))
	p.Advance(time.Second)
	p.app.turned = nil
	for name, there := range map[string]bool{"Station 1": false, "Station 3": true} {
		p.flips(name)
		if got := len(p.app.turned) > 0; got != there {
			t.Errorf("%q can be switched: %v", name, got)
		}
		p.app.turned = nil
	}

	// What went wrong stands there, but not beside a better reason.
	p.app.fail = errors.New("it did not work")
	p.show(stationsWith(t, "idle", "on", "on", "on", "on"))
	p.flips("Station 2")
	p.flips("Station 2 " + l.again)
	p.Advance(time.Second)
	if !p.HasText("it did not work") {
		t.Error("nothing tells that a station stayed on")
	}
	p.show(stationsWith(t, "idle", "on", "no-answer", "on", "on"))
	p.Advance(time.Second)
	if p.HasText("it did not work") || !p.HasText("Cannot reach Station 2. Check the distance and power") {
		t.Error("the page does not tell which station has no answer")
	}
}

func TestStationsWithoutBluetooth(t *testing.T) {
	l := deviceWords[words.English]
	for state, says := range map[string]string{"bluetooth-off": "Turn on Bluetooth in Windows", "denied": "Allow Bluetooth in the Windows privacy settings"} {
		p := play(words.English, 900, 640, false)
		f := stationsWith(t, "idle", "", "", "", "")
		if state == "denied" {
			f.Status.StationPower.Failure = state
		} else {
			f.Status.StationPower.State = state
		}
		p.show(f)
		p.Click(l.title)
		p.Advance(time.Second)
		if !p.HasText(says) || !p.HasText("Unknown") {
			t.Errorf("%s: the page does not say what is wrong", state)
		}
		if p.flips(l.stations) || p.flips("Station 1") {
			t.Errorf("%s: there is a button that can do nothing", state)
		}
		p.Close()
	}
}

// A neighbour can have a station with the same name. Nothing is wrong with the distance or the power then.
func TestStationsWithTheSameName(t *testing.T) {
	f := stationsWith(t, "idle", "on", "no-answer", "on", "on")
	f.Status.StationPower.Stations[1].Failure = "ambiguous"
	p := words.For(words.English, f.Status)
	if d := p.Devices[1]; d.Note != "Unknown" || d.Switch != "" || !strings.Contains(p.Power.Text, "Another base station nearby has the same name") || !strings.Contains(p.Power.Text, "Station 2") {
		t.Errorf("%+v, %q", d, p.Power.Text)
	}
}

// Windows is denied one station and reaches the others. Nobody has proven why, so the text names no reason.
func TestStationThatRefuses(t *testing.T) {
	f := stationsWith(t, "idle", "on", "no-answer", "on", "on")
	f.Status.StationPower.Stations[1].Failure = "refused"
	p := words.For(words.English, f.Status)
	if d := p.Devices[1]; d.Note != "No connection" || p.Power.Text != "Cannot connect to Station 2 to switch it. Try again later" {
		t.Errorf("%+v, %q", d, p.Power.Text)
	}
}

// silent has n stations that nobody reaches. mixed: for three different reasons.
func silent(t testing.TB, n int, mixed bool) stories.Frame {
	f := frame(t, "stations/closed")
	all := make([]engine.StationState, n)
	for i := range all {
		all[i] = engine.StationState{Serial: fmt.Sprintf("LHB-5C00000%d", i), Number: i + 1, Generation: 2, State: "no-answer"}
		if mixed {
			all[i].Failure = []string{"", "refused", "ambiguous"}[i%3]
		}
	}
	f.Status.StationPower.State, f.Status.StationPower.Stations = "idle", all
	return f
}

// However many stations do not answer, the smallest window has room for the list and the reasons in every language.
func TestManySilentStationsFit(t *testing.T) {
	for _, l := range tongues {
		var bad problems
		p := play(l, 900, 640, false)
		p.Click(deviceWords[l].title)
		for _, n := range []int{4, 6} {
			for _, mixed := range []bool{false, true} {
				f := silent(t, n, mixed)
				p.show(f)
				if n == 4 && !mixed {
					p.Click(deviceWords[l].title)
				}
				p.Advance(time.Second)
				text := p.win.page.Peek().Power.Text
				a, ok := p.AccessNamed(whole(l, text))
				b := a.UnclippedBounds
				bad.add(ok && b.Y+b.H < 640-60 && b.H <= pick[float32](mixed, 6, 2)*20+1, "%d stations, mixed %v: %.0f px, ends at %.0f: %q", n, mixed, b.H, b.Y+b.H, text)
			}
		}
		report(t, bad, "%v", l)
		p.Close()
	}
}

// Bluetooth is only used while somebody looks at the page.
func TestStationsAreReadWhileThePageIsInFront(t *testing.T) {
	p := play(words.English, 900, 640, false)
	defer p.Close()
	p.win.Front(true)
	p.show(stationsWith(t, "idle", "on", "on", "on", "on"))
	reads := func(when string, want int) {
		t.Helper()
		if p.app.checks != want {
			t.Fatalf("%s: %d readings, want %d", when, p.app.checks, want)
		}
	}
	p.Advance(2 * stationsAgain)
	reads("the page is closed", 0)
	before := p.Timers()
	p.Click(deviceWords[words.English].title)
	p.Advance(time.Second)
	reads("the page opens", 1)
	p.Advance(stationsAgain)
	reads("a while later", 2)
	p.win.Front(false)
	p.Advance(3 * stationsAgain)
	reads("behind another window", 2)
	p.win.Front(true)
	reads("in front again", 3)
	p.win.Front(false)
	p.win.Front(true)
	reads("back at once", 3)
	p.Key(0, ui.KeyEscape)
	p.Advance(time.Second)
	if n := p.Timers() - before; n > 0 {
		t.Fatalf("%d station timers left after closing the page", n)
	}
	p.Advance(3 * stationsAgain)
	reads("the page is closed again", 3)

	// With SteamVR the page follows the tracking.
	p.show(wearing(t, 2, 1, true))
	p.win.showDevices()
	p.Advance(2 * stationsAgain)
	reads("SteamVR runs: the page opens, and never again", 4)
}

// The headset can still show the stations it has seen. The page has those that can be switched.
func TestStationsAreListedAfterSteamVR(t *testing.T) {
	f := frame(t, "ceiling/stopped")
	if len(words.For(words.English, f.Status).Devices) == 0 {
		t.Fatal("the picture is empty")
	}
	f.Status.StationPower = engine.StationPower{Manual: true, State: "idle", Stations: []engine.StationState{{Serial: "LHB-1", Number: 1, Generation: 2, State: "on"}}}
	if got := words.For(words.English, f.Status); !got.Power.ByHand || len(got.Devices) != 1 || got.Devices[0].Switch != "off" {
		t.Fatalf("%+v", got.Devices)
	}
}

func TestStationLosesConfirmationWithItsSwitch(t *testing.T) {
	p := play(words.English, 900, 640, false)
	defer p.Close()
	for _, state := range []string{"no-answer", "asleep"} {
		on := playing(t, 0, false, "on", "on")
		p.show(on)
		p.win.showDevices()
		if !p.flips("Station 1") || p.win.sure.Peek() == "" {
			t.Fatal("could not arm the switch")
		}
		p.show(playing(t, 0, false, state, "on"))
		p.show(on)
		if !p.flips("Station 1") || len(p.app.turned) != 0 {
			t.Fatalf("the first press still counts after %s", state)
		}
		p.win.closeDevices()
		p.Advance(time.Second)
	}
}

func TestGroupCanReverseAPendingSleep(t *testing.T) {
	p := play(words.English, 900, 640, false)
	defer p.Close()
	f := playing(t, 0, false, "sleeping", "on")
	f.Status.StationPower.Stations[0].Busy = true
	p.show(f)
	p.win.showDevices()
	p.Advance(time.Second)
	l := deviceWords[words.English]
	_, on := l.onFlip(l.stations, true)
	if !p.flips(on) {
		t.Fatal("missing mixed switch")
	}
	if !slices.Equal(p.app.turned, []string{"on " + f.Status.StationPower.Stations[0].Serial}) {
		t.Fatal("all on must include a station on its way to sleep")
	}
	p.app.turned = nil
	p.show(playing(t, 0, false, "asleep", "on"))
	if !p.flips(on) || !slices.Equal(p.app.turned, []string{"on " + f.Status.StationPower.Stations[0].Serial}) {
		t.Fatal("the switch must work as soon as the station is asleep")
	}
}

func TestStationWaitsForDevicesToAppear(t *testing.T) {
	p := play(words.English, 900, 640, false)
	defer p.Close()
	p.show(playing(t, 0, false, "asleep", "on"))
	p.win.showDevices()
	p.Advance(time.Second)
	a, ok := p.AccessByRole(ui.RoleSwitch, "Station 1")
	if !ok {
		t.Fatal("missing station switch")
	}
	r := a.Bounds
	click := func() { p.ClickAt(ui.Point{X: r.X + r.W/2, Y: r.Y + r.H/2}) }
	p.win.open()
	p.Advance(time.Second)
	p.win.showDevices()
	p.Frame()
	click()
	if len(p.app.turned) != 0 {
		t.Fatal("an invisible station switch took a press over the settings")
	}
	p.Advance(time.Second)
	click()
	if len(p.app.turned) != 1 {
		t.Fatal("the station switch did not take the visible press")
	}
}

// TestCardStations: in SteamVR the page of a station switches it both ways, and what switches off all others leaves the
// stations alone. The page of the devices asks for their states once.
func TestCardStations(t *testing.T) {
	for _, l := range tongues {
		f, a := playing(t, 3, true, "on", "asleep", ""), newApp()
		c, now := NewCard(l), time.Unix(1_000_000, 0)
		c.room.Calm, c.Calm = true, true
		c.Show(f.Status)
		var bad problems
		press := func(id string) {
			now = c.rest(now)
			ui.RenderDraw(CardWidth, CardHeight, .2, c.Draw)
			for i, a := range c.targets {
				for _, b := range c.targets[i+1:] {
					bad.add(!boxOf(a.Rect).hits(boxOf(b.Rect), -.5), "%q is on %q", a.Text, b.Text)
				}
			}
			i := slices.IndexFunc(c.targets, func(t Target) bool { return t.id == id })
			if i < 0 {
				bad.add(false, "no %q", id)
				return
			}
			r := c.targets[i].Rect
			x, y := float64(r.X+r.W/2), float64(r.Y+r.H/2)
			c.Point("move", x, y)
			c.Point("down", x, y)
			if v, ok := c.Point("up", x, y); ok {
				c.Done(v.Act(a))
			}
		}
		press("devices")
		press("devices")
		press("devices")
		bad.add(a.checks == 2, "%d readings for two visits", a.checks)
		press(offID)
		press(offID)
		bad.add(slices.Equal(a.offs, worn(c.page.Devices)) && len(a.turned) == 0, "SteamVR switches off %v, and Bluetooth %v", a.offs, a.turned)
		var want []string
		for _, d := range c.page.Devices {
			if d.Kind != "station" {
				continue
			}
			press(deviceID + d.ID)
			if d.Switch != "off" {
				press(onID)
				want = append(want, "on "+d.ID)
			}
			if d.Switch != "on" {
				at := func() float32 {
					ui.RenderDraw(CardWidth, CardHeight, .2, c.Draw)
					return c.targets[slices.IndexFunc(c.targets, func(t Target) bool { return t.id == offID })].Rect.X
				}
				from := at()
				press(offID)
				bad.add(at() == from, "the second press is at %.0f, and the first one was at %.0f", at(), from)
				press(offID)
				want = append(want, "off "+d.ID)
			}
			press("back")
		}
		bad.add(slices.Equal(a.turned, want) && len(a.offs) == 5, "Bluetooth switches %v, not %v", a.turned, want)
		report(t, bad, "%v", l)
	}
}

// TestStationsAskedFromTheTray: a menu cannot ask twice, so the page does, also in a window that has just opened. The question
// is for the stations only, a reading does not take it away, and it does not wait for ever.
func TestStationsAskedFromTheTray(t *testing.T) {
	for _, l := range tongues {
		text := deviceWords[l]
		for _, open := range []bool{false, true} {
			f := playing(t, 3, true, "on", "", "asleep")
			var p *player
			if open {
				p = play(l, 900, 640, false)
				p.show(f)
				p.win.open() // it can be anywhere
				p.Advance(time.Second)
				p.win.AskStationsOff()
			} else {
				p = &player{app: newApp(), now: time.Unix(1_000_000, 0)}
				p.win = NewWindow(p.app, l)
				p.win.away = func(f func()) { f() }
				p.win.Show(f.Status)
				p.win.AskStationsOff()
				p.Tester = ui.NewTesterWith(p.win.View, 900, 640, ui.TesterOptions{Now: p.now})
				p.SetTitleBar(ui.TitleBar{Height: BarHeight, Right: 138, Bottom: BarHeight})
			}
			p.Advance(time.Second)
			p.win.Show(f.Status) // the state comes again and again
			p.Advance(time.Second)
			off := switches(p.win.page.Peek().Devices, false)
			asks := text.againFor(off, p.win.page.Peek().Devices, false)
			if !p.win.devices.Peek() || !p.HasExactText(asks) || len(off) != 2 || p.app.checks > 0 || len(p.app.turned)+len(p.app.offs) > 0 {
				t.Errorf("%v, window %v: no question, or something happens before the answer: %d readings, %v, %v", l, open, p.app.checks, p.app.turned, p.app.offs)
			}
			p.flips(text.stations + " " + asks)
			p.Advance(time.Second / 5)
			if want := []string{"off " + strings.Join(off, " ")}; !slices.Equal(p.app.turned, want) || len(p.app.offs) > 0 {
				t.Errorf("%v, window %v: Bluetooth switches %v, and SteamVR %v", l, open, p.app.turned, p.app.offs)
			}
			p.win.closeDevices()
			p.win.showDevices()
			p.Advance(time.Second)
			if p.app.checks != 1 {
				t.Errorf("%v, window %v: %d readings after the page has been opened as usual", l, open, p.app.checks)
			}
			p.win.AskStationsOff()
			p.Advance(stationsAgain + time.Second)
			if p.HasExactText(asks) {
				t.Errorf("%v: the question waits for ever", l)
			}
			p.Close()
		}
	}
}

// TestStationsFailedFromTheTray: the page tells why, and it can already know more than the radio said.
func TestStationsFailedFromTheTray(t *testing.T) {
	p := play(words.English, 900, 640, false)
	defer p.Close()
	p.show(stationsWith(t, "idle", "on", "on", "on", "on"))
	p.win.StationsFailed("Bluetooth is busy")
	p.Advance(time.Second)
	if !p.win.devices.Peek() || !p.HasText("Bluetooth is busy") {
		t.Error("nobody tells why")
	}
	p.show(stationsWith(t, "idle", "on", "no-answer"))
	if why := p.win.page.Peek().Power.Text; why == "" || !p.HasText(why) || p.HasText("Bluetooth is busy") {
		t.Errorf("the page does not tell what is wrong with which station: %q", why)
	}
}

// The first write-only station has replied. The other is still being
// checked, or its connection has just failed when the group is pressed.
func TestAllOnDuringTheSecondReading(t *testing.T) {
	for _, state := range []string{"", "no-answer"} {
		f := stationsWith(t, "checking", "", state)
		room := f.Status.StationPower.Stations[:2]
		f.Status.StationPower.Stations = room
		room[0].Time, room[1].Time = 1, 0
		p := play(words.English, 968, 643, false)
		p.show(f)
		p.win.showDevices()
		p.Advance(time.Second)
		l := deviceWords[words.English]
		_, on := l.onFlip(l.stations, true)
		if !p.flips(on) || !slices.Equal(p.app.turned, []string{"on " + room[0].Serial + " " + room[1].Serial}) {
			t.Error("all on did not include both saved stations")
		}
		for i := range room {
			room[i].State, room[i].Busy = "waking", true
		}
		p.show(f)
		for _, d := range p.win.page.Peek().Devices {
			if !d.Busy || d.To != "on" {
				t.Error("missing busy row")
			}
		}
		p.Close()
	}
}

// TestAllStandWithTheirRows: the switch of all is never in doubt while each row tells one and the same state, also if that
// state is only likely. A press then goes to all of them.
func TestAllStandWithTheirRows(t *testing.T) {
	for _, x := range []struct {
		states  []string
		assumed bool
		at      float32
		press   string // what one press, or two of them, ask for
	}{
		{[]string{"on", "on"}, false, 1, "off"},
		{[]string{"on", "on"}, true, 1, "off"},
		{[]string{"asleep", "asleep"}, true, 0, "on"},
		{[]string{"on", "asleep"}, true, .5, ""},
		{[]string{"", ""}, false, .5, ""},
		{[]string{"no-answer", "on"}, false, .5, ""},
	} {
		p := play(words.English, 968, 643, false)
		f := playing(t, 0, false, x.states...)
		for i := range f.Status.StationPower.Stations {
			f.Status.StationPower.Stations[i].Assumed = x.assumed
		}
		p.show(f)
		p.win.showDevices()
		p.Advance(time.Second)
		l := deviceWords[words.English]
		if at := p.win.flipAll(l).at(); at != x.at {
			t.Errorf("%v, assumed %v: it stands at %.1f, not %.1f", x.states, x.assumed, at, x.at)
		}
		if x.press != "" {
			d := p.win.page.Peek().Devices
			p.flips(l.stations)
			if x.press == "off" {
				p.flips(l.stations + " " + l.againFor(switches(d, false), d, false))
			}
			if want := []string{x.press + " " + strings.Join(switches(d, x.press == "on"), " ")}; !slices.Equal(p.app.turned, want) || len(switches(d, x.press == "on")) != 2 {
				t.Errorf("%v, assumed %v: %v, not %v", x.states, x.assumed, p.app.turned, want)
			}
		}
		p.Close()
	}
}

// The page of a station that does not answer tells what to do, as the list does, until somebody tries again.
func TestSilentStationTellsWhatToDo(t *testing.T) {
	const what = "Check the distance and power, or restart the PC"
	p := play(words.English, 900, 640, false)
	defer p.Close()
	p.show(stationsWith(t, "idle", "on", "no-answer", "on", "on"))
	open := func(i int) {
		p.win.openDevice(p.win.page.Peek().Devices[i].ID)
		p.Advance(time.Second)
	}
	open(1)
	if !p.HasText("No response") || !p.HasText(what) {
		t.Error("the page of a silent station does not tell what to do")
	}
	busy := stationsWith(t, "waking", "on", "no-answer", "on", "on")
	busy.Status.StationPower.Stations[1].State, busy.Status.StationPower.Stations[1].Busy = "waking", true
	p.show(busy)
	p.Advance(time.Second)
	if p.HasText(what) {
		t.Error("the advice stays while the station is tried again")
	}
	p.show(stationsWith(t, "idle", "on", "no-answer", "on", "on"))
	open(0)
	if p.HasText(what) {
		t.Error("a station that answers has the advice of another one")
	}
}
