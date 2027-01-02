package words

import (
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

var ready = engine.Setup{Found: true, Driver: true, Running: true, Follows: true}

func with(v align.View) engine.Status {
	v.Linked, v.SteamVR, v.Head, v.CheckedS = true, true, true, -1
	return engine.Status{View: v, Setup: ready}
}

// states reads them from the source, so that a new one cannot be forgotten.
func states(t *testing.T) (all []align.Say) {
	b, err := os.ReadFile("../align/decision.go")
	if err != nil {
		t.Fatal(err)
	}
	for _, m := range regexp.MustCompile(`Say = "(\w+)"`).FindAllSubmatch(b, -1) {
		all = append(all, align.Say(m[1]))
	}
	if len(all) < 24 {
		t.Fatalf("only %d states", len(all))
	}
	return all
}

// The headset tells its model, which can be a code that no user has ever seen.
func TestNoPageShowsTheModelOfTheHeadset(t *testing.T) {
	for _, l := range All {
		for _, say := range states(t) {
			s := with(align.View{Say: say, Headset: "B3110", Stations: 2, Locked: 2})
			for _, p := range []Page{For(l, s), ForCard(l, s)} {
				if text := fmt.Sprintf("%+v", p); strings.Contains(text, "B3110") {
					t.Errorf("%v %s: %s %s", l, say, p.Title, p.Lead)
				}
			}
		}
	}
}

func TestTurnOffTheNamedAddonBeforeStartingSteamVR(t *testing.T) {
	s := engine.Status{Setup: engine.Setup{Found: true, Driver: true}, View: align.View{Say: align.NoHeadset}}
	s.Setup.Old = "lhsync"
	for _, l := range All {
		n := For(l, s).Note
		if n == nil || n.Button == nil || n.Button.Deed != StopOld || !strings.Contains(n.Text, "LHSync") {
			t.Fatalf("missing action for LHSync in %d: %+v", l, n)
		}
	}
}

func TestBackgroundServerNamesOnlyItsLauncher(t *testing.T) {
	const launcher = "StationTool.exe"
	for _, l := range All {
		s := engine.Status{Setup: ready}
		s.Setup.Hidden, s.Setup.Restart = true, true
		unnamed := For(l, s)
		s.Setup.Launcher = launcher
		named := For(l, s)
		if unnamed.Then != "" || !strings.Contains(named.Then, launcher) || named.Title != unnamed.Title ||
			len(named.Buttons) != 1 || named.Buttons[0].Deed != EndSteamVR || !reflect.DeepEqual(named.Buttons, unnamed.Buttons) {
			t.Errorf("%v: missing launcher or changed action: %+v", l, named)
		}
		s.Setup.Hidden = false
		visible := For(l, s)
		if strings.Contains(visible.Then, launcher) || slices.ContainsFunc(visible.Buttons, func(b Button) bool { return b.Deed == EndSteamVR }) {
			t.Errorf("%v: background action while SteamVR is visible", l)
		}
	}
}

func TestEachStateHasItsWords(t *testing.T) {
	for _, l := range All {
		wait := For(l, with(align.View{Say: align.Joining})).Title
		for _, say := range states(t) {
			p := For(l, with(align.View{Say: say}))
			if p.Title == "" || p.Title == wait && say != align.Joining && say != align.Turn {
				t.Errorf("%d %s: %q", l, say, p.Title)
			}
			// Steps that begin elsewhere tell in the step itself that the app is on the headset.
			there := p.Where != "" || strings.Contains(strings.ToLower(strings.Join(p.Do, " ")), strings.ToLower(Head(l)))
			if (len(p.Do) > 0) != there && say != align.NoStations {
				t.Errorf("%d %s: things to do without a place: %+v", l, say, p)
			}
			if p.Synced != (say == align.Aligned) {
				t.Errorf("%s: synced %t", say, p.Synced)
			}
			mains, now := 0, 0
			for _, b := range p.Buttons {
				if b.Main {
					mains++
				}
			}
			for _, x := range p.Links {
				if x.Name == "" || x.Text == "" {
					t.Errorf("%s: %+v", say, x)
				}
				if x.State == Now {
					now++
				}
			}
			if mains > 1 || now > 1 {
				t.Errorf("%s: more than one thing at a time: %+v", say, p)
			}
		}
	}
}

// The texts of one message take the same numbers and names, and each of them is there in all languages.
func TestAllLanguagesAgree(t *testing.T) {
	verbs := regexp.MustCompile(`%[.\d]*[a-z]`)
	files, _ := filepath.Glob("*.go")
	calls, used := 0, map[string]bool{}
	for _, name := range files {
		if strings.HasSuffix(name, "_test.go") {
			continue
		}
		set := token.NewFileSet()
		f, err := parser.ParseFile(set, name, nil, 0)
		if err != nil {
			t.Fatal(err)
		}
		ast.Inspect(f, func(n ast.Node) bool {
			c, ok := n.(*ast.CallExpr)
			if !ok {
				return true
			}
			if s, ok := c.Fun.(*ast.SelectorExpr); !ok || s.Sel.Name != "t" {
				return true
			}
			calls++
			var want []string
			for i, a := range c.Args[:4] {
				lit, ok := a.(*ast.BasicLit)
				if !ok {
					t.Fatalf("%s: a text is no literal", set.Position(c.Pos()))
				}
				s, _ := strconv.Unquote(lit.Value)
				got := verbs.FindAllString(s, -1)
				if i == 0 {
					want = got
				}
				if s == "" || !slices.Equal(got, want) || len(got) != len(c.Args)-4 {
					t.Errorf("%s: %q", set.Position(c.Pos()), s)
				}
				if i == 0 {
					used[s] = true
					if x := hant[s]; x == "" || !slices.Equal(verbs.FindAllString(x, -1), got) {
						t.Errorf("%s: %q has no Traditional text, or one with other numbers: %q", set.Position(c.Pos()), s, x)
					}
				}
			}
			return true
		})
	}
	if calls < 100 {
		t.Fatalf("only %d messages", calls)
	}
	for s := range hant {
		if !used[s] {
			t.Errorf("no page says %q anymore", s)
		}
	}
}

// The headset looks for a room that it knows, with or without SteamVR. The page asks for one look all the time.
func TestAKnownRoomNeedsOneLook(t *testing.T) {
	for _, l := range All {
		page := func(say align.Say, running bool) Page {
			s := with(align.View{Say: say, Recalls: true})
			s.Setup.Running = running
			return voice{Lang: l}.say(s)
		}
		off, on, next := page(align.NoSteamVR, false), page(align.NoSteamVR, true), page(align.NoHead, true)
		if len(off.Buttons) != 1 || off.Buttons[0].Deed != StartSteamVR || len(on.Buttons) != 0 {
			t.Errorf("language %d: %v, %v", l, off.Buttons, on.Buttons)
		}
		off.Buttons, on.Buttons, next.Buttons = nil, nil, nil
		if len(off.Do) == 0 || !reflect.DeepEqual(off, on) || !reflect.DeepEqual(on, next) {
			t.Errorf("language %d: %q, %q, %q", l, off.Title, on.Title, next.Title)
		}
	}
}

func TestTheFirstMissingLinkIsNow(t *testing.T) {
	names := func(s engine.Status) (out []State) {
		for _, x := range For(English, s).Links {
			out = append(out, x.State)
		}
		return out
	}
	for _, c := range []struct {
		name string
		s    engine.Status
		want []State
	}{
		{"nothing", engine.Status{View: align.View{Say: align.NoHeadset}}, []State{Now, Open, Open, Open}},
		{"no headset", engine.Status{View: align.View{Say: align.NoHeadset}, Setup: ready}, []State{Done, Now, Open, Open}},
		{"not measured", with(align.View{Say: align.Look}), []State{Done, Done, Now, Done}},
		{"moved", with(align.View{Say: align.Moved, Found: 2}), []State{Done, Done, Bad, Done}},
		{"daily", engine.Status{View: align.View{Say: align.NoSteamVR, Linked: true, Found: 2}, Setup: engine.Setup{Found: true, Driver: true}}, []State{Done, Done, Done, Now}},
		{"not found again yet", engine.Status{View: align.View{Say: align.NoSteamVR, Linked: true, Recalls: true}, Setup: engine.Setup{Found: true, Driver: true}}, []State{Done, Done, Now, Open}},
		{"synced", with(align.View{Say: align.Aligned, Found: 2}), []State{Done, Done, Done, Done}},
	} {
		if got := names(c.s); !slices.Equal(got, c.want) {
			t.Errorf("%s: %v", c.name, got)
		}
	}
}

// With a guessed place the words name no distance.
func TestARoughPlaceHasNoNumbers(t *testing.T) {
	me, far := &align.Pose{P: geo.V3{0, 1.6, 0}}, &align.Pose{P: geo.V3{0, -9, 0}}
	v := align.View{Say: align.Look, Rough: true, Floor: true, Me: me, Lower: 2.6, Turned: 90, Things: []align.Thing{
		{ID: "a", Kind: "left", Valid: true, SteamVR: far}, {ID: "b", Kind: "right", Valid: true, SteamVR: me},
	}}
	digits := regexp.MustCompile(`\d`)
	for _, rough := range []bool{true, false} {
		v.Rough = rough
		p := For(English, with(v))
		text := p.Names["a"].Note + p.Names["a"].Away + p.Inks.SteamVR
		if p.Names["a"].Note == "" || digits.MatchString(text) == rough {
			t.Errorf("rough %t: %+v %+v", rough, p.Names, p.Inks)
		}
	}
}

func TestStationRequirementsWithoutControllers(t *testing.T) {
	for _, l := range All {
		for _, n := range []int{0, 1} {
			v := align.View{Say: align.NoStations, Stations: n, Linked: true}
			second := For(l, with(align.View{Say: align.Second, Stations: 1, Devices: 1, Locked: 2}))
			all := For(l, with(align.View{Say: align.NoStations, Linked: true})).Do
			for _, devices := range []int{0, 1} {
				v.Devices, v.Locked = devices, 0
				p := For(l, with(v))
				if !strings.Contains(p.Lead+p.Then, []string{"至少需要两座", "at least two", "2 台以上", "두 대 이상", "至少需要兩個"}[l]) || !strings.Contains(p.Then, []string{"测量", "measure", "測定", "측정", "測量"}[l]) {
					t.Errorf("language %d with %d stations: %+v", l, n, p)
				}
				// Who has measured knows that. The headset shows the stations, so the PC tells that SteamVR misses them.
				v.Locked = 2
				after := For(l, with(v))
				if !strings.Contains(after.Lead, "SteamVR") || after.Then != "" {
					t.Errorf("language %d with %d stations after a measurement: %+v", l, n, after)
				}
				for _, p := range []Page{p, after} {
					if n == 1 && (p.Title != second.Title || p.Lead != second.Lead) {
						t.Errorf("language %d: one state has two texts: %q %q, %q %q", l, p.Title, p.Lead, second.Title, second.Lead)
					}
					// A device that is off cannot see a station either.
					if on := n == 1 && devices == 1; on != (len(p.Do) == 0) || !on && !slices.Equal(p.Do, all) {
						t.Errorf("language %d with %d stations and %d devices: %q", l, n, devices, p.Do)
					}
				}
			}
		}
	}
}

// After a sleep with an unchanged map the devices stand where they stood. Nobody has to look for a station then.
func TestKeptPlacesAskForNothing(t *testing.T) {
	for _, l := range All {
		v := align.View{Say: align.Relook, Stations: 2, Locked: 2, Found: 2, CanLook: true}
		lost := For(l, with(v))
		v.Kept = true
		kept := For(l, with(v))
		v.Rough = true
		early := For(l, with(v))
		if len(lost.Do) == 0 || len(kept.Do)+len(early.Do) != 0 {
			t.Errorf("language %d: %v, %v, %v", l, lost.Do, kept.Do, early.Do)
		}
		if kept.Title == lost.Title || early.Title != lost.Title || kept.Title != For(l, with(align.View{Say: align.Holding})).Title {
			t.Errorf("language %d: %q, %q, %q", l, lost.Title, kept.Title, early.Title)
		}
		// Nobody has checked it, so it is no confirmed sync. The user can ask for the check.
		if kept.Synced || kept.Lead == "" || len(kept.Buttons) != 1 || kept.Buttons[0].Deed != Look || kept.Links[2].State != Done {
			t.Errorf("language %d: %+v", l, kept)
		}
		v.Rough, v.Look.On = false, true
		if p := For(l, with(v)); len(p.Do) == 0 {
			t.Errorf("language %d: the check that the user asked for says nothing", l)
		}
	}
}

// Only the station that was in view all the time has been seen. The page tells the way to the other one, and the picture
// marks it. Nobody knows the stations by their numbers. While positions come back, a way would be a guess.
func TestTheWayToTheStation(t *testing.T) {
	at := &align.Pose{}
	for _, l := range All {
		v := align.View{Stations: 2, Locked: 2, Found: 2, CanLook: true, Things: []align.Thing{
			{ID: "a", Kind: "station", Headset: at, Seen: true, Number: 1, Wanted: true},
			{ID: "b", Kind: "station", Headset: at, Seen: true, Number: 2},
		}}
		with := func(v align.View) engine.Status {
			s := with(v)
			s.LookWay = "behind-right"
			return s
		}
		way, marked := l.to("behind-right"), l.lookAt(align.View{Say: align.Glance, Things: v.Things}, engine.Marked)
		for _, say := range []align.Say{align.Relook, align.Glance} {
			v.Say = say
			p := For(l, with(v))
			if say == align.Relook {
				s := with(v)
				s.LookWay = "" // the engine gives none
				p = For(l, s)
			}
			tells := pick(say == align.Glance, strings.Contains(p.Do[0], way), p.Do[0] == marked)
			if len(p.Do) != 1 || !tells || strings.ContainsAny(p.Do[0], "12") || !p.Names["a"].Wanted || p.Names["b"].Wanted {
				t.Errorf("language %d, %s: %v, %+v", l, say, p.Do, p.Names)
			}
			if len(p.Buttons) != 1 || p.Buttons[0].Deed != Look {
				t.Errorf("language %d, %s: %+v", l, say, p.Buttons)
			}
		}
		v.Say, v.Look.On = align.Aligned, true
		if p := For(l, with(v)); !strings.Contains(p.Do[0], way) {
			t.Errorf("language %d, the look that was asked for: %v", l, p.Do)
		}
		// Nothing is asked of a user who is in sync.
		v.Look.On = false
		if p := For(l, with(v)); len(p.Do) != 0 || p.Names["a"].Wanted {
			t.Errorf("language %d in sync: %v", l, p.Do)
		}
		// With several left each of them helps.
		v.Say = align.Relook
		v.Things = append(v.Things, align.Thing{ID: "c", Kind: "station", Headset: at, Seen: true, Number: 3, Wanted: true})
		if p := For(l, with(v)); strings.ContainsAny(p.Do[0], "123") || !p.Names["a"].Wanted || !p.Names["c"].Wanted {
			t.Errorf("language %d, three stations: %v", l, p.Do)
		}
	}
}

func TestHeadsetOffDuringAStream(t *testing.T) {
	v := align.View{Say: align.NoHead, Stations: 2, Locked: 2, Found: 2}
	never, off := with(v), with(v)
	never.View.Head, off.View.Head, off.View.Away = false, false, true
	for _, l := range All {
		if a, b := For(l, never), For(l, off); a.Title == b.Title || a.Links[3].Text == b.Links[3].Text {
			t.Errorf("language %d: %q for a stream that has begun", l, b.Title)
		}
	}
	// Without a measurement that is still the first thing to do.
	off.View.Locked, off.View.Found = 0, 0
	if p := For(Chinese, off); strings.Contains(p.Title, "头显") && !strings.Contains(p.Title+p.Lead, "基站") {
		t.Errorf("nothing is measured: %+v", p)
	}
}

func TestRestoreBeforeStreaming(t *testing.T) {
	for _, say := range []align.Say{align.NoHead, align.NoSteamVR} {
		s := with(align.View{Say: say, Recalls: true})
		s.View.Head = false
		s.Setup.Running = say != align.NoSteamVR
		p := For(Chinese, s)
		if !strings.Contains(p.Title, "位置") || !strings.Contains(p.Then, "串流") || strings.Contains(strings.Join(p.Do, ""), "抬头") {
			t.Errorf("missing next step before streaming: %+v", p)
		}
	}
}

func TestMeasuredCountIgnoresInferredPositions(t *testing.T) {
	for _, n := range []int{3, 4} {
		v := align.View{Say: align.Aligned, SteamVR: true, Stations: n, Locked: n, Found: 2, CheckedS: -1}
		p := Chinese.stations(v)
		if !strings.Contains(p.Text, "已测量 2 座") || !strings.Contains(p.Text, strconv.Itoa(n)+" 座") {
			t.Errorf("%d stations, only two observed: %s", n, p.Text)
		}
	}
}

func TestUnmatchedStationsKeepTheirOwnNumbers(t *testing.T) {
	at := &align.Pose{}
	v := align.View{Things: []align.Thing{
		{Kind: "station", ID: "pc1", SteamVR: at, Channel: 3},
		{Kind: "station", ID: "pc2", SteamVR: at, Channel: 7},
		{Kind: "station", ID: "a", Headset: at, Seen: true},
		{Kind: "station", ID: "b", Headset: at, Seen: true},
	}}
	v.Say = align.Looking
	for _, l := range All {
		names := l.names(v)
		if len(names) != 4 || !strings.HasSuffix(names["a"].Name, "1") || !strings.HasSuffix(names["b"].Name, "2") || !strings.HasSuffix(names["pc2"].Name, "7") {
			t.Errorf("language %d: %v", l, names)
		}
		// The list and the headset mean the same two stations: nobody may read that two are missing.
		if names["pc1"].Note != "" || names["pc2"].Note != "" {
			t.Errorf("language %d calls a station unseen that has no name yet: %v", l, names)
		}
		alone := l.names(align.View{Things: v.Things[2:]})
		if want := []string{"基站 1", "Station 1", "ステーション 1", "스테이션 1", "基地台 1"}[l]; alone["a"].Name != want {
			t.Errorf("language %d: %q, the headset app says %q", l, alone["a"].Name, want)
		}
	}
	v.Things[0].Channel, v.Things[1].Channel = 0, 0
	names := Chinese.names(v)
	if names["a"].Name == names["pc1"].Name || names["a"].Name != "基站 1" {
		t.Errorf("the two sources are indistinguishable: %v", names)
	}
	v.Things = v.Things[:2]
	v.Things[0].Headset, v.Things[0].Seen = at, true
	if got := Chinese.names(v); len(got) != 2 || got["pc1"].Name != "基站 1" {
		t.Errorf("paired labels: %v", got)
	} else if got["pc2"].Note == "" {
		t.Error("a station with no observation lost its note after matching")
	}
}

// The user compares the names with those in the headset, which has counted the stations as they were found.
func TestStationsHaveTheNumbersOfTheHeadset(t *testing.T) {
	at := &align.Pose{}
	v := align.View{Say: align.Aligned, Things: []align.Thing{
		{Kind: "station", ID: "x", SteamVR: at, Headset: at, Channel: 3, Number: 2, Seen: true},
		{Kind: "station", ID: "y", SteamVR: at, Headset: at, Channel: 7},
		{Kind: "station", ID: "z", SteamVR: at, Headset: at, Channel: 9, Number: 1, Seen: true},
	}}
	got := Chinese.names(v)
	for id, want := range map[string]Name{"x": {Name: "基站 2", Channel: "频道 3"}, "y": {Name: "基站 3", Channel: "频道 7"}, "z": {Name: "基站 1", Channel: "频道 9"}} {
		if got[id] != want {
			t.Errorf("%s: %+v, want %+v", id, got[id], want)
		}
	}
	// While somebody looks for the stations, the one that is left has a note. After a sleep nothing is missing.
	for say, noted := range map[align.Say]bool{align.Looking: true, align.Slept: false, align.Relook: false, align.Holding: false} {
		if v.Say = say; (Chinese.names(v)["y"].Note != "") != noted {
			t.Errorf("%s: %+v", say, Chinese.names(v)["y"])
		}
	}
}

func TestHelpOnlyWhenNothingElseIsToDo(t *testing.T) {
	v := align.View{Say: align.Aligned, Devices: 2}
	for _, l := range All {
		v.CanLook = false
		alone := For(l, with(v)).Help
		v.CanLook = true
		p := For(l, with(v))
		if alone == nil || p.Help == nil || len(p.Buttons) != 1 || alone.Do[0] == p.Help.Do[0] {
			t.Fatalf("language %d: %+v %+v", l, alone, p.Help)
		}
		// The first step names the button as it is.
		if !strings.Contains(p.Help.Do[0], p.Buttons[0].Text) {
			t.Errorf("language %d: %q does not name %q", l, p.Help.Do[0], p.Buttons[0].Text)
		}
	}
	for _, edit := range []func(*align.View){
		func(v *align.View) { v.Doubtful = true }, func(v *align.View) { v.Devices = 0 }, func(v *align.View) { v.Say = align.Joining },
		func(v *align.View) { v.Look.On = true },
	} {
		w := v
		if edit(&w); For(Chinese, with(w)).Help != nil {
			t.Errorf("two things at a time: %+v", For(Chinese, with(w)))
		}
	}
}

func TestPartialStationNamesBeforeHeadTracking(t *testing.T) {
	at := &align.Pose{}
	v := align.View{Things: []align.Thing{
		{Kind: "station", ID: "listed", Headset: at, Seen: true, Valid: true},
		{Kind: "station", ID: "seen 2", Headset: at, Seen: true},
	}}
	for _, l := range All {
		names := l.names(v)
		if names["listed"].Name == names["seen 2"].Name || !strings.HasSuffix(names["seen 2"].Name, "2") {
			t.Errorf("language %d: ambiguous headset labels: %v", l, names)
		}
	}
}

func TestStationSourcesInSettings(t *testing.T) {
	v := align.View{Say: align.Aligned, Stations: 2, Locked: 2, Found: 2, From: "openhouse", CheckedS: -1,
		Things: []align.Thing{{Kind: "station", ID: "one", Valid: true, SteamVR: &align.Pose{}}}}
	page := For(Chinese, with(v))
	if !strings.Contains(page.Lead+page.Then, "SteamVR 检测到 1 座") {
		t.Error("the card omits the source mismatch")
	}
	got := page.Links[2].Text
	for _, part := range []string{"已测量 2 座", "OpenHouse", "SteamVR 检测到 1 座"} {
		if !strings.Contains(got, part) {
			t.Errorf("missing %q in %q", part, got)
		}
	}
}

func TestExcludedStationIsNamedWithoutAskingForANewSurvey(t *testing.T) {
	for _, l := range All {
		for _, n := range []int{3, 0} {
			v := align.View{Say: align.Aligned, Found: 3, Stations: 4, Things: []align.Thing{
				{Kind: "station", ID: "bad", Misplaced: true, SteamVR: &align.Pose{}, Valid: true, Number: n, Channel: 7},
			}}
			p := For(l, with(v))
			// Without a number from the headset it has one all the same, and the page calls it as the picture does.
			name := p.Names["bad"].Name
			if name != l.station(max(n, 1)) || !p.Synced || !strings.Contains(p.Lead, name) || p.Names["bad"].Note == "" || p.Names["bad"].Wanted || len(p.Do) > 0 {
				t.Fatalf("%d: %q %v", l, p.Lead, p.Names)
			}
		}
	}
}

func TestWaitForAListBeforeRequestingAnotherSurvey(t *testing.T) {
	for _, l := range All {
		v := align.View{Say: align.Joining, Matching: true, Found: 4, Stations: 4}
		for i := range 4 {
			v.Things = append(v.Things,
				align.Thing{ID: strconv.Itoa(i), Kind: "station", SteamVR: &align.Pose{}, Valid: true, Channel: i + 1},
				align.Thing{ID: "seen " + strconv.Itoa(i), Kind: "station", Headset: &align.Pose{}, Seen: true, Number: i + 1})
		}
		start := For(l, with(v))
		if len(start.Do)+len(start.Buttons) != 0 || start.Lead == "" || start.Links[2].State != Now {
			t.Fatalf("%d: interrupted a pending solve: %q", l, start.Title)
		}
		v.Say = align.StationWait
		late := For(l, with(v))
		if len(late.Do) != 1 || late.Place != Worn || late.Title != start.Title || len(late.Buttons) != 0 {
			t.Fatalf("%d: no follow-up after an unanswered layout", l)
		}
		for i := range 4 {
			if late.Names[strconv.Itoa(i)].Note != "" {
				t.Errorf("%d: an anonymous observation was reported missing", l)
			}
		}
		// Only OpenHouse locates a station anew. With the driver of Valve a device at the waist changes nothing.
		v.From = "openhouse"
		if both := For(l, with(v)); len(both.Do) != 1 || both.Do[0] == late.Do[0] {
			t.Fatalf("%d: no way on with OpenHouse", l)
		}
		v.Say = align.Early
		house := For(l, with(v))
		v.SurveyDelayed = true
		delayed := For(l, with(v))
		if !strings.Contains(house.Lead, "OpenHouse") || house.Place != Worn || !slices.Equal(house.Do, []string{l.waist(v)}) || house.Then != "" || delayed.Then == "" {
			t.Fatalf("%d: no guidance for a pending survey", l)
		}
		v.Say, v.Matching, v.SurveyDelayed = align.Look, false, false
		if p := For(l, with(v)); p.Title != start.Title || len(p.Do) > 0 {
			t.Fatalf("%d: assumed a mismatch without proof", l)
		}
		v.FailedChecks = true
		v.LowAccuracy = true
		if p := For(l, with(v)); p.Title == start.Title || strings.Contains(p.Lead, "SteamVR") || len(p.Do) == 0 {
			t.Fatalf("%d: a weak measurement needs a new sweep: %+v", l, p)
		}
		v.FailedAgain = true
		if p := For(l, with(v)); len(p.Do) != 0 || len(p.Buttons) != 1 || p.Buttons[0].Deed != Feedback || strings.Contains(p.Lead, "SteamVR") {
			t.Fatalf("%d: a second weak measurement needs feedback: %+v", l, p)
		}
		v.LowAccuracy, v.FailedAgain = false, false
		if p := For(l, with(v)); p.Title == start.Title || len(p.Do) == 0 || p.Do[0] != (voice{Lang: l}).leave(with(v).View, false)[0] {
			t.Fatalf("%d: two mismatches need the next step", l)
		}
		// The second measurement gives the same result as the first: a third one would, too.
		v.FailedAgain, v.From = true, ""
		if p := For(l, with(v)); len(p.Do) != 0 || len(p.Buttons) != 1 || p.Buttons[0].Deed != Feedback || !p.Buttons[0].Main {
			t.Fatalf("%d: sent the user round in a circle: %+v", l, p)
		}
		v.From = "openhouse"
		if p := For(l, with(v)); !strings.Contains(p.Lead, "OpenHouse") || strings.Contains(p.Lead, "SteamVR") || len(p.Do) != 0 {
			t.Fatalf("%d: the page names the wrong list: %+v", l, p)
		}
	}
}

func TestNoCountBeforeTheListIsConfirmed(t *testing.T) {
	for _, v := range []align.View{
		{Say: align.NoSteamVR, Stations: 2},
		{Say: align.Look, SteamVR: true, Stations: 2, ProvisionalLayout: true},
	} {
		if strings.Contains(English.stations(v).Text, "in SteamVR") {
			t.Fatal("announced an unconfirmed count")
		}
	}
}

// Taiwan, Hong Kong and Macau read Traditional Chinese. The script in a tag goes before the place.
func TestOf(t *testing.T) {
	for tag, want := range map[string]Lang{
		"zh-TW": Hant, "zh-HK": Hant, "zh-MO": Hant, "zh-Hant": Hant, "zh-Hant-HK": Hant, "zh_TW": Hant, "zh-hant-tw": Hant,
		"zh": Chinese, "zh-CN": Chinese, "zh-SG": Chinese, "zh-Hans": Chinese, "zh-Hans-HK": Chinese,
		"ja-JP": Japanese, "ko": Korean, "en-GB": English, "de": English, "": English,
	} {
		if got := Of(tag); got != want {
			t.Errorf("%q: %d", tag, got)
		}
	}
}

// These signs are only in Simplified Chinese, and these words are only used in China.
var mainland = regexp.MustCompile(`[与专业东丝两严个临为举么义乌乐习书买乱争于亏云产亲仅从仓们价众优会伞传伤伪体余佣侧侦俩债倾儿关兴养兽冲决况冻净减几凤处备复头夹夺奋奖妇妈孙学宁宝实审宫宽宾对寻导寿将尔尘尝层属岁岛币师帐带帮库应庙废开异弃张弹强归当录彻径忆态总恋恶悬惊惯愿戏战户执扩扫扬扰抚抢护报担拟拥择挂挡挤损换据数断无旧时显晓暂术机杀杂权条来极构标树样桥检楼欢残毁毕气汇汉没沟泪泽洁测济浅浆浓涛涨温湾湿满滚灭灯灵灾炉点炼热爱牵状独狱现环电画畅疗监盖盘着睁矿码础确礼离种积称稳穷窃竖笔签简类粮紧红约级纪纯纲纳纵纷纸线组细织终绍经结绕绘给络绝统继绩续维绿缓编缘缩网罗罚职联聪肠肤肿胜脑脚脱脸腊舰艰节芦苏苹范茎荐荣药莲获营萧蓝虑虽蚁补装见观规视览觉触计订认讨让训议讯记讲许论设访证评识诉词译试诗话询该详语误说请诸读课调谁谅谈谋谓谢谱贝负财责败账货质贩贪购贯贱贴贵费资赖赚赛赞赵趋跃踪车轨转轮软轻载较辅辆辈输边达迁过运还这进远违连迟适选递逻遗邮邻郑释里鉴针钟钢钥钱铁铃铜银链销锁错键镇长门闪闭问闲间闻阅队阳阴阵阶际陆陈险随隐难雾静页顶项顺须顾顿预领频题颜额风飞饥饭饮饰馆驱驶驻验骗髙鱼鲜鸟鸡麦黄齐齿龄龙龟]|头显|手柄|加载项|屏幕|设置|软件|默认|激活`)

func TestTraditionalIsNotSimplified(t *testing.T) {
	for zh, s := range hant {
		// The same sign can be right in both.
		if at := mainland.FindString(s); at != "" {
			t.Errorf("%q in %q", at, s)
		}
		if strings.ContainsAny(s, "“”") || zh == "" {
			t.Errorf("the marks of another country: %q", s)
		}
	}
}

// The driver cannot be switched on before SteamVR has ended, so the button would fail then. A driver that is switched off is
// not missing, and only a crash is called one.
func TestDriverComesBack(t *testing.T) {
	for _, l := range All {
		missing := For(l, engine.Status{Setup: engine.Setup{Found: true}})
		var titles []string
		for _, blocked := range []bool{true, false} {
			for _, x := range []struct {
				running, hidden bool
				deed            Deed
			}{{false, false, Install}, {true, false, ""}, {true, true, EndSteamVR}} {
				p := For(l, engine.Status{Setup: engine.Setup{Found: true, Off: true, Blocked: blocked, Running: x.running, Hidden: x.hidden}})
				var deed Deed
				if len(p.Buttons) > 0 {
					deed = p.Buttons[0].Deed
				}
				if deed != x.deed || p.Title == missing.Title || p.Links[0].Text == missing.Links[0].Text || (deed == "") != (len(p.Do) > 0) {
					t.Errorf("%v blocked %v %+v: %+v", l, blocked, x, p)
				}
				titles = append(titles, p.Title)
			}
		}
		if titles[0] == titles[3] {
			t.Errorf("%v: a driver that the user has switched off is called a crash", l)
		}
	}
}

// The button brings back what the page names, and it is not there when it could not work.
func TestHeadsetDriverComesBack(t *testing.T) {
	for _, l := range All {
		page := func(s engine.Setup) Page { s.Found = true; return For(l, engine.Status{Setup: s}) }
		all := func(p Page) string {
			return strings.ReplaceAll(strings.Join(append([]string{p.Title, p.Lead, p.Then}, p.Do...), "\n"), "\u00a0", " ")
		}
		both := page(engine.Setup{Off: true, Blocked: true, HeadsetBlocked: "VirtualDesktop", StillBlocked: "observer"})
		if x := all(both); !strings.Contains(x, "Virtual Desktop") || !strings.Contains(x, "observer") || both.Buttons[0].Deed != Install {
			t.Errorf("%v: %s", l, x)
		}
		if one := page(engine.Setup{Driver: true, HeadsetBlocked: "pico"}); !strings.Contains(one.Title, "PICO Connect") || one.Buttons[0].Deed != Install {
			t.Errorf("%v: %+v", l, one)
		}
		if runs := page(engine.Setup{Driver: true, HeadsetBlocked: "pico", Running: true}); len(runs.Buttons) != 0 || len(runs.Do) != 3 {
			t.Errorf("%v: %+v", l, runs)
		}
		choice := page(engine.Setup{Driver: true, HeadsetChoices: "alvr_server, pico"})
		if x := all(choice); !strings.Contains(x, "ALVR") || !strings.Contains(x, "PICO Connect") || len(choice.Buttons) != 0 {
			t.Errorf("%v: %s", l, x)
		}
		// Another streaming app may be in use now.
		if quiet := page(engine.Setup{Driver: true, HeadsetDisabled: "pico"}); strings.Contains(quiet.Title, "PICO Connect") {
			t.Errorf("%v: %+v", l, quiet)
		}
	}
}

// The app only opens a page, so nothing may sound as if it did the rest.
func TestManualUpdate(t *testing.T) {
	for _, l := range All {
		with := func(u engine.Update) Page { return For(l, engine.Status{Update: u}) }
		own := with(engine.Update{PC: "1.2.3", Stage: "ready"}).Offer
		for _, u := range []engine.Update{{PC: "1.2.3", Stage: "ready", Manual: true}, {PC: "1.2.3", Stage: "failed", Failure: "files", Manual: true}} {
			o := with(u).Offer
			if o.ByHand == nil || len(o.ByHand.Do) != 4 || o.Button.Deed != UpdatePC || o.Button.Text == own.Button.Text || o.Then == own.Then || o.Version == "" {
				t.Errorf("%v: %+v", l, o)
			}
		}
		if p := with(engine.Update{Manual: true}); p.Offer != nil || p.Check.Why == "" || own.ByHand != nil || with(engine.Update{}).Check.Why != "" {
			t.Errorf("%v: %+v", l, p.Check)
		}
	}
}
