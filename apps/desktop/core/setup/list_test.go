package setup

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func listed(t *testing.T) (s SteamVR, list, entry string) {
	dir := t.TempDir()
	config := filepath.Join(dir, "config")
	s = SteamVR{Paths: filepath.Join(dir, "openvrpaths.vrpath")}
	write(t, s.Paths, `{"config":["`+filepath.ToSlash(config)+`"]}`)
	write(t, filepath.Join(config, "steamvr.vrsettings"), "{}")
	return s, filepath.Join(config, "appconfig.json"), filepath.Join(config, "vrappconfig", "io.test.vrappconfig")
}

func TestTheChoiceOfTheUserInSteamVRStays(t *testing.T) {
	const on, off = `{"autolaunch":true,"last_launch_time":"1767110400"}`, `{"autolaunch":false,"last_launch_time":"1767110400"}`
	for _, c := range []struct {
		name, before string
		want, mine   bool
		is, changed  bool
	}{
		{"never entered", "", true, false, true, true},
		{"on stays on", on, true, false, true, false},
		{"the user has switched it off", off, true, false, false, false},
		{"this app has switched it off", off, true, true, true, true},
		{"the app ends", on, false, false, false, true},
		{"it was off already", off, false, false, false, false},
		{"never entered and not wanted", "", false, false, false, false},
	} {
		s, _, entry := listed(t)
		if c.before != "" {
			write(t, entry, c.before)
		}
		is, changed, err := s.enter(`C:\新\app.vrmanifest`, "io.test", c.want, c.mine)
		if err != nil || is != c.is || changed != c.changed {
			t.Errorf("%s: %v, %v, %v", c.name, is, changed, err)
		}
		if c.before == "" && !c.want {
			if _, err := os.Stat(entry); !os.IsNotExist(err) {
				t.Errorf("%s: an entry that nobody wants", c.name)
			}
			continue
		}
		o, err := readJSON(entry)
		if err != nil || o["autolaunch"] != c.is {
			t.Errorf("%s: %v, %v", c.name, o, err)
		}
		if c.before != "" && o["last_launch_time"] != "1767110400" {
			t.Errorf("%s: SteamVR's own value is lost: %v", c.name, o)
		}
	}
}

func TestOnlyOurEntryChangesInTheListOfSteamVR(t *testing.T) {
	const ours = `C:\Users\新\app.vrmanifest`
	for _, c := range []struct{ before, with string }{
		{"{\n   \"manifest_paths\" : [\n      \"D:\\\\a.vrmanifest\",\n      \"D:\\\\b.vrmanifest\"\n   ],\n   \"x\" : 12345678901234567890\n}\n",
			"{\n   \"manifest_paths\" : [\n      \"D:\\\\a.vrmanifest\",\n      \"D:\\\\b.vrmanifest\", @\n   ],\n   \"x\" : 12345678901234567890\n}\n"},
		{`{"manifest_paths":[]}`, `{"manifest_paths":[@]}`},
		{"{\"z\":{\"manifest_paths\":[1]},\r\n\"manifest_paths\":[ \"D:\\\\a.vrmanifest\" ]}", "{\"z\":{\"manifest_paths\":[1]},\r\n\"manifest_paths\":[ \"D:\\\\a.vrmanifest\", @ ]}"},
	} {
		s, list, entry := listed(t)
		write(t, list, c.before)
		quotedOurs, _ := json.Marshal(ours)
		with := strings.Replace(c.with, "@", string(quotedOurs), 1)
		for range 2 { // the second time there is nothing to do
			if _, _, err := s.enter(ours, "io.test", true, false); err != nil {
				t.Fatal(err)
			}
			if b, _ := os.ReadFile(list); string(b) != with {
				t.Errorf("got %s\nwanted %s", b, with)
			}
		}
		if err := s.leave(strings.ToUpper(ours), "io.test"); err != nil {
			t.Fatal(err)
		}
		if b, _ := os.ReadFile(list); string(b) != c.before {
			t.Errorf("after leaving: %s\nwanted %s", b, c.before)
		}
		if _, err := os.Stat(entry); !os.IsNotExist(err) {
			t.Error("our own file is still there")
		}
	}
	// The first and the middle one of several.
	for before, after := range map[string]string{`["C:\\x", "a", "b"]`: `[ "a", "b"]`, `["a", "C:\\x" , "b"]`: `["a" , "b"]`, `["C:\\x"]`: `[]`} {
		b, err := spliceList([]byte(`{"manifest_paths":`+before+`}`), `C:\x`, false)
		if err != nil || string(b) != `{"manifest_paths":`+after+`}` {
			t.Errorf("%s: %s, %v", before, b, err)
		}
	}
}

func TestAnUnknownListIsLeftAlone(t *testing.T) {
	for _, bad := range []string{"{broken", `[]`, `{}`, `{"manifest_paths":{}}`, `{"manifest_paths":["a",7]}`} {
		s, list, entry := listed(t)
		write(t, list, bad)
		if _, _, err := s.enter("ours", "io.test", true, false); err == nil {
			t.Errorf("accepted %s", bad)
		}
		if b, _ := os.ReadFile(list); string(b) != bad {
			t.Errorf("changed %s to %s", bad, b)
		}
		if _, err := os.Stat(entry); !os.IsNotExist(err) {
			t.Errorf("%s: half an entry", bad)
		}
	}
	s, list, entry := listed(t)
	write(t, entry, `{"autolaunch":"yes"}`)
	if _, _, err := s.enter("ours", "io.test", true, true); err == nil {
		t.Error("accepted an unknown entry")
	}
	if _, err := os.Stat(list); !os.IsNotExist(err) {
		t.Error("half an entry")
	}
}
