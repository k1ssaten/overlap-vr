package setup

import (
	"encoding/json"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"testing/fstest"
)

var files = fstest.MapFS{
	"driver.vrdrivermanifest":      {Data: []byte(`{"name":"overlap","alwaysActivate":true}`)},
	"bin/win64/driver_overlap.dll": {Data: []byte("x")},
}

func write(t *testing.T, path, text string) {
	t.Helper()
	os.MkdirAll(filepath.Dir(path), 0o700)
	if err := os.WriteFile(path, []byte(text), 0o600); err != nil {
		t.Fatal(err)
	}
}

func quoted(p string) string { return `"` + filepath.ToSlash(p) + `"` }

func inventory(t *testing.T, s SteamVR) Inventory {
	t.Helper()
	scan, err := s.Scan("")
	if err != nil {
		t.Fatal(err)
	}
	return scan
}

func TestTheDriverIsInstalledUpdatedAndRemoved(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "利用者 例")
	run, conf, sc := filepath.Join(dir, "SteamVR"), filepath.Join(dir, "config"), filepath.Join(dir, "01spacecalibrator")
	s := SteamVR{Paths: filepath.Join(dir, "openvr", "openvrpaths.vrpath"), Home: filepath.Join(dir, "Overlap")}
	if err := s.Install(files, "1"); err != ErrNoSteamVR {
		t.Errorf("without SteamVR: %v", err)
	}
	write(t, filepath.Join(run, "drivers", "lighthouse", manifest), `{"name":"lighthouse"}`)
	write(t, filepath.Join(sc, manifest), `{"name":"01spacecalibrator"}`)
	write(t, filepath.Join(conf, "steamvr.vrsettings"), "\ufeff"+`{"steamvr":{"x":1.5},"driver_overlap":{"blocked_by_safe_mode":true,"enable":true}}`)
	write(t, s.Paths, `{"config":[`+quoted(conf)+`],"external_drivers":[`+quoted(sc)+`],"jsonid":"vrpathreg","runtime":[`+quoted(run)+`],"version":1}`)

	if s.Installed("1") {
		t.Error("installed before the installation")
	}
	for _, v := range []string{"1", "2", "2"} {
		if err := s.Install(files, v); err != nil {
			t.Fatal(err)
		}
		if !s.Installed(v) {
			t.Errorf("version %s is not installed: %+v", v, inventory(t, s).Drivers)
		}
	}
	if s.Installed("1") {
		t.Error("the old version is still there")
	}
	if inventory(t, s).Old != "" {
		t.Error("LHSync without LHSync")
	}
	app := filepath.Join(dir, "프로그램", "app.exe")
	if err := s.Follow(app); err != nil {
		t.Error(err)
	}
	if b, _ := os.ReadFile(filepath.Join(s.Home, "app.txt")); string(b) != app {
		t.Errorf("%q", b)
	}
	if err := errors.Join(s.Follow(""), s.Follow("")); err != nil {
		t.Error(err)
	}
	if in, _ := os.ReadDir(s.Home); len(in) != 1 {
		t.Errorf("%d folders", len(in))
	}
	if d := inventory(t, s).Drivers; len(d) != 3 {
		t.Errorf("%+v", d)
	}
	o, _ := readJSON(s.Paths)
	if o["jsonid"] != "vrpathreg" || len(o["external_drivers"].([]any)) != 2 {
		t.Errorf("%+v", o)
	}

	if m := inventory(t, s).Movers; len(m) != 1 || m[0] != "01spacecalibrator" {
		t.Errorf("%+v", m)
	}
	if err := s.Switch("01spacecalibrator", false); err != nil || len(inventory(t, s).Movers) != 0 {
		t.Errorf("%v %+v", err, inventory(t, s).Movers)
	}
	other := filepath.Join(run, "drivers", "spaceoverride")
	write(t, filepath.Join(other, manifest), `{"name":"spaceoverride"}`)
	if m := inventory(t, s).Movers; len(m) != 1 || m[0] != "spaceoverride" {
		t.Errorf("another calibration driver: %+v", m)
	}
	if err := os.RemoveAll(other); err != nil {
		t.Fatal(err)
	}
	write(t, filepath.Join(run, "drivers", "lhsync", manifest), `{"name":"lhsync"}`)
	if inventory(t, s).Old != "lhsync" || len(inventory(t, s).Movers) != 0 {
		t.Errorf("LHSync: %+v", inventory(t, s).Drivers)
	}
	if err := s.Switch("lhsync", false); err != nil || inventory(t, s).Old != "" || !s.Installed("2") {
		t.Errorf("%v %+v", err, inventory(t, s).Drivers)
	}
	set, _ := readJSON(s.settings())
	if set["steamvr"].(object)["x"] != json.Number("1.5") {
		t.Errorf("%+v", set)
	}

	if err := s.Remove(); err != nil || s.Installed("2") {
		t.Errorf("%v", err)
	}
	if o, _ := readJSON(s.Paths); len(o["external_drivers"].([]any)) != 1 {
		t.Errorf("%+v", o)
	}
}

func TestFailedRemovalKeepsTheRegisteredDriver(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "ユーザー")
	s := SteamVR{Paths: filepath.Join(dir, "openvrpaths.vrpath"), Home: filepath.Join(dir, "driver")}
	dll := filepath.Join(s.Home, "driver-1", "bin", "win64", "driver.dll")
	write(t, dll, "in use")
	app := filepath.Join(s.Home, "app.txt")
	write(t, app, "app")
	for _, bad := range []string{"{", "null", "{}{}", `{"external_drivers":"broken"}`} {
		write(t, s.Paths, bad)
		if err := s.Remove(); err == nil {
			t.Errorf("accepted %q", bad)
		}
	}
	write(t, s.Paths, `{"external_drivers":[]}`)
	if err := os.Chmod(s.Paths, 0o400); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(s.Paths, 0o600)
	if err := s.Remove(); !errors.Is(err, os.ErrPermission) {
		t.Fatalf("read-only: %v", err)
	}
	for _, path := range []string{dll, app} {
		if _, err := os.Stat(path); err != nil {
			t.Fatal(err)
		}
	}
}

func TestConcurrentSteamVRSaveWins(t *testing.T) {
	path := filepath.Join(t.TempDir(), "openvrpaths.vrpath")
	write(t, path, `{"external_drivers":[]}`)
	o, original, err := snapshot(path)
	if err != nil {
		t.Fatal(err)
	}
	o["external_drivers"] = []string{"ours"}
	const newer = `{"external_drivers":["another"]}`
	write(t, path, newer)
	if err := writeJSON(path, o, original); err == nil {
		t.Fatal("stale edit accepted")
	}
	if got, err := os.ReadFile(path); err != nil || string(got) != newer {
		t.Fatalf("SteamVR save: %q, %v", got, err)
	}
}

func TestLiveUpdateKeepsTheLoadedDriverAndSettings(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "使用者")
	s := SteamVR{Paths: filepath.Join(dir, "openvrpaths.vrpath"), Home: filepath.Join(dir, "驱动")}
	conf := filepath.Join(dir, "steamvr.vrsettings")
	const settings = `{"steamvr":{"setting":1}}`
	write(t, conf, settings)
	write(t, s.Paths, `{"runtime":[`+quoted(dir)+`],"config":[`+quoted(dir)+`]}`)
	if err := s.install(files, "1", true); err != nil {
		t.Fatal(err)
	}
	if !s.Installed("1") {
		t.Fatal("first installation while SteamVR runs")
	}
	if err := s.install(files, "2", true); err != nil {
		t.Fatal(err)
	}
	if !s.Installed("2") || len(s.list("external_drivers")) != 1 {
		t.Fatal("new driver must replace the registration")
	}
	if _, err := os.Stat(filepath.Join(s.Home, "driver-1", manifest)); err != nil {
		t.Fatal(err)
	}
	if b, err := os.ReadFile(conf); err != nil || string(b) != settings {
		t.Fatalf("live settings: %s, %v", b, err)
	}
}

func TestLiveRemovalOnlyBlocksOurDriver(t *testing.T) {
	dir := t.TempDir()
	s := SteamVR{Paths: filepath.Join(dir, "paths.json"), Home: filepath.Join(dir, "home")}
	original := `{"runtime":[` + quoted(dir) + `],"external_drivers":[]}`
	write(t, s.Paths, original)
	if err := os.Mkdir(s.Home, 0700); err != nil {
		t.Fatal(err)
	}
	if err := s.remove(true, true); err != nil {
		t.Fatal("empty home:", err)
	}
	write(t, filepath.Join(s.Home, "driver-backup", "notes"), "keep")
	if err := s.remove(true, true); err != nil {
		t.Fatal("foreign folder:", err)
	}
	if b, err := os.ReadFile(s.Paths); err != nil || string(b) != original {
		t.Fatalf("rewrote the registry without a driver: %s, %v", b, err)
	}
	if err := s.install(files, "1", true); err != nil {
		t.Fatal(err)
	}
	if err := s.Follow("app"); err != nil {
		t.Fatal(err)
	}
	for _, state := range []struct{ running, known bool }{{true, true}, {false, false}} {
		if err := s.remove(state.running, state.known); err == nil || !s.Installed("1") {
			t.Fatalf("removed a potentially loaded driver (%+v)", state)
		}
		if b, err := os.ReadFile(filepath.Join(s.Home, "app.txt")); err != nil || string(b) != "app" {
			t.Fatal("changed the startup file on refusal")
		}
	}
	if err := s.remove(false, true); err != nil || s.Installed("1") {
		t.Fatalf("retry after SteamVR stopped: %v", err)
	}
}

func TestRegistrationPreservesUnrelatedNumbers(t *testing.T) {
	dir := t.TempDir()
	s := SteamVR{Paths: filepath.Join(dir, "openvrpaths.vrpath"), Home: filepath.Join(dir, "driver")}
	write(t, s.Paths, `{"unrelated":9007199254740993}`)
	if err := s.register(s.Home); err != nil {
		t.Fatal(err)
	}
	b, err := os.ReadFile(s.Paths)
	if err != nil || !strings.Contains(string(b), "9007199254740993") {
		t.Fatalf("unrelated number changed: %s", b)
	}
}

func TestAnotherReleaseWithTheSameDriverNeedsNoInstallation(t *testing.T) {
	dir := t.TempDir()
	s := SteamVR{Paths: filepath.Join(dir, "openvrpaths.vrpath"), Home: filepath.Join(dir, "home"), Packed: files}
	write(t, s.Paths, `{"runtime":[`+quoted(dir)+`]}`)
	if err := s.install(files, "1", false); err != nil {
		t.Fatal(err)
	}
	if !s.Installed("2") {
		t.Error("the same driver has to be installed again")
	}
	next := fstest.MapFS{}
	for name, f := range files {
		next[name] = f
	}
	next["bin/win64/driver_overlap.dll"] = &fstest.MapFile{Data: []byte("new")}
	s.Packed = next
	if s.Installed("2") {
		t.Error("a new driver is not offered")
	}
	if err := s.install(next, "2", false); err != nil || !s.Installed("2") {
		t.Errorf("update: %v", err)
	}
}

// SteamVR, or the user in it, can switch the add-on on again without our app. Then the old files must be gone.
func TestADriverThatIsOffGetsTheNewFilesAndStaysOff(t *testing.T) {
	next := fstest.MapFS{"bin/win64/driver_overlap.dll": {Data: []byte("new")}}
	for name, f := range files {
		if next[name] == nil {
			next[name] = f
		}
	}
	for _, off := range []string{`{"enable":false}`, `{"blocked_by_safe_mode":true}`} {
		for _, running := range []bool{false, true} {
			dir := t.TempDir()
			s := SteamVR{Paths: filepath.Join(dir, "openvrpaths.vrpath"), Home: filepath.Join(dir, "home"), Packed: files}
			conf := filepath.Join(dir, "steamvr.vrsettings")
			write(t, s.Paths, `{"runtime":[`+quoted(dir)+`],"config":[`+quoted(dir)+`]}`)
			if err := s.install(files, "1", false); err != nil {
				t.Fatal(err)
			}
			settings := `{"driver_overlap":` + off + `}`
			write(t, conf, settings)
			if scan, err := s.Scan("2"); err != nil || scan.Upgrade {
				t.Fatalf("the same driver: %+v, %v", scan, err)
			}
			s.Packed = next
			if scan, err := s.Scan("2"); err != nil || !scan.Upgrade || scan.Installed {
				t.Fatalf("a changed driver: %+v, %v", scan, err)
			}
			if err := s.renew(next, "2", running); err != nil {
				t.Fatal(err)
			}
			if b, err := os.ReadFile(conf); err != nil || string(b) != settings {
				t.Errorf("%s, running %v: settings %s, %v", off, running, b, err)
			}
			if list := s.list("external_drivers"); len(list) != 1 || filepath.Base(list[0]) != "driver-2" || s.Installed("2") {
				t.Errorf("%s, running %v: %v", off, running, list)
			}
			write(t, conf, `{"driver_overlap":{"enable":true}}`)
			if !s.Installed("2") {
				t.Errorf("%s, running %v: switched on with old files", off, running)
			}
		}
	}
}

func TestAStampAloneCannotHideAMissingDriver(t *testing.T) {
	dir := t.TempDir()
	s := SteamVR{Paths: filepath.Join(dir, "openvrpaths.vrpath"), Home: filepath.Join(dir, "用户 設定"), Packed: files}
	write(t, s.Paths, `{"runtime":[`+quoted(dir)+`]}`)
	if err := s.install(files, "1", false); err != nil {
		t.Fatal(err)
	}
	dll := filepath.Join(s.Home, "driver-1", "bin", "win64", "driver_overlap.dll")
	for _, damage := range []func() error{
		func() error { return os.Remove(dll) },
		func() error { return os.Truncate(dll, 0) },
		func() error { return os.WriteFile(dll, []byte("y"), 0o600) },
	} {
		if err := damage(); err != nil {
			t.Fatal(err)
		}
		if s.Installed("1") {
			t.Error("reported a damaged driver installed")
		}
		if err := s.install(files, "1", true); !errors.Is(err, ErrExitToReplace) {
			t.Error("attempted live replacement")
		}
		if err := s.renew(files, "1", true); !errors.Is(err, ErrExitToReplace) || s.Installed("1") {
			t.Error("renewal touched an in-use driver")
		}
		if err := s.install(files, "1", false); err != nil || !s.Installed("1") {
			t.Fatalf("repair: %v", err)
		}
	}
}

func TestUpgradeAndRemovalLeaveOtherFoldersAlone(t *testing.T) {
	dir := t.TempDir()
	s := SteamVR{Paths: filepath.Join(dir, "paths.json"), Home: filepath.Join(dir, "drivers")}
	backup := filepath.Join(s.Home, "driver-backup")
	write(t, filepath.Join(backup, "notes.txt"), "keep")
	write(t, s.Paths, `{"runtime":[`+quoted(dir)+`],"external_drivers":[`+quoted(backup)+`]}`)
	for _, v := range []string{"1", "2"} {
		if err := s.install(files, v, false); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.Remove(); err != nil {
		t.Fatal(err)
	}
	if b, err := os.ReadFile(filepath.Join(backup, "notes.txt")); err != nil || string(b) != "keep" {
		t.Fatal("removed unrelated backup")
	}
	if dirs := s.list("external_drivers"); len(dirs) != 1 || filepath.Clean(dirs[0]) != backup {
		t.Fatalf("changed other registration: %v", dirs)
	}
}

func TestBlockedStartupFileLeavesRegistrationForRetry(t *testing.T) {
	dir := t.TempDir()
	s := SteamVR{Paths: filepath.Join(dir, "paths.json"), Home: filepath.Join(dir, "app", "steamvr")}
	if err := s.Remove(); err != nil {
		t.Fatal("never installed:", err)
	}
	write(t, s.Paths, `{"runtime":[`+quoted(dir)+`]}`)
	if err := s.install(files, "1", false); err != nil {
		t.Fatal(err)
	}
	blocker := filepath.Join(s.Home, "app.txt", "busy")
	write(t, blocker, "locked")
	if err := s.Remove(); err == nil || !s.Installed("1") {
		t.Fatal("unregistered before the startup file could be removed")
	}
	if err := os.Remove(blocker); err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if err := s.Remove(); err != nil {
			t.Fatal(err)
		}
	}
	if files, err := os.ReadDir(s.Home); err != nil || len(files) != 0 {
		t.Fatalf("leftovers %v, %v", files, err)
	}
}

func TestUnreadableVersionPreservesRegistrationForRetry(t *testing.T) {
	dir := t.TempDir()
	s := SteamVR{Paths: filepath.Join(dir, "paths.json"), Home: filepath.Join(dir, "d")}
	write(t, s.Paths, `{"runtime":[`+quoted(dir)+`]}`)
	if err := s.install(files, "1", false); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(s.Home, "driver-1", stamp)
	// A directory at the stamp path fails on every platform, even as root.
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	if err := s.Remove(); err == nil {
		t.Fatal("removal reported success")
	}
	if len(s.list("external_drivers")) != 1 {
		t.Fatal("lost registration before checking ownership")
	}
	if err := s.sweep(""); err == nil {
		t.Fatal("cleanup ignored an unreadable stamp")
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	write(t, path, "1")
	if err := s.Remove(); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) || len(s.list("external_drivers")) != 0 {
		t.Fatal("retry did not remove both the directory and registration")
	}
}

func TestSecondInstallationCannotHideBehindTheFirst(t *testing.T) {
	d := t.TempDir()
	first := SteamVR{Paths: filepath.Join(d, "paths.json"), Home: filepath.Join(d, "first")}
	second := SteamVR{Paths: first.Paths, Home: filepath.Join(d, "second")}
	write(t, first.Paths, `{"runtime":[`+quoted(d)+`]}`)
	if err := first.install(files, "1", false); err != nil {
		t.Fatal(err)
	}
	if got := inventory(t, second).OtherDriver; got != filepath.Join(first.Home, "driver-1") {
		t.Fatalf("wrong external registration: %q", got)
	}
	for range 2 {
		if err := second.install(files, "2", false); err == nil {
			t.Fatal("new driver is shadowed")
		}
		if !first.Installed("1") || len(first.list("external_drivers")) != 1 {
			t.Fatal("changed the other installation")
		}
	}
	if err := first.Remove(); err != nil {
		t.Fatal(err)
	}
	if err := second.install(files, "2", false); err != nil || !second.Installed("2") {
		t.Fatalf("retry: %v", err)
	}
}

func TestDriverConfigDistinguishesRegistrationFromSettings(t *testing.T) {
	dir := t.TempDir()
	s := SteamVR{Paths: filepath.Join(dir, "paths.json"), Home: filepath.Join(dir, "home"), Packed: files}
	write(t, s.Paths, `{"runtime":[`+quoted(dir)+`],"config":[`+quoted(dir)+`]}`)
	check := func(want string) {
		t.Helper()
		got, err := s.Scan("1")
		if err != nil || got.DriverConfig != want || got.Installed != (want == "enabled") {
			t.Fatalf("want %s, got %+v (%v)", want, got, err)
		}
	}
	check("not_installed")
	if err := s.Install(files, "1"); err != nil {
		t.Fatal(err)
	}
	check("enabled")
	write(t, filepath.Join(dir, "steamvr.vrsettings"), `{"driver_overlap":{"enable":false}}`)
	check("disabled_in_steamvr")
	write(t, filepath.Join(dir, "steamvr.vrsettings"), `{"driver_overlap":{"enable":true,"blocked_by_safe_mode":true}}`)
	check("blocked_by_safe_mode")
}

func TestOnlyRemoveThisVersionsDriverFiles(t *testing.T) {
	root := t.TempDir()
	s := SteamVR{Home: filepath.Join(root, "app", "steamvr"), Paths: filepath.Join(root, "paths.json")}
	write(t, s.Paths, `{"runtime":[`+quoted(root)+`]}`)
	pointer := filepath.Join(s.Home, "app.txt")
	write(t, pointer, "unrelated")
	if err := s.Remove(); err != nil {
		t.Fatal(err)
	}
	if b, _ := os.ReadFile(pointer); string(b) != "unrelated" {
		t.Fatal("removed an unowned launch file")
	}
	if err := s.Install(files, "1"); err != nil {
		t.Fatal(err)
	}
	extra := filepath.Join(s.Home, "driver-1", "bin", "win64", "driver_other.dll")
	write(t, extra, "keep")
	if err := s.Remove(); err != nil {
		t.Fatal(err)
	}
	if b, _ := os.ReadFile(extra); string(b) != "keep" {
		t.Fatal("deleted an unrelated file")
	}
	if _, err := os.Stat(filepath.Join(s.Home, "driver-1", filepath.FromSlash(driverFiles[1]))); !os.IsNotExist(err) {
		t.Fatal("driver was not removed")
	}
}

func TestIncompletePackageKeepsTheInstalledDriver(t *testing.T) {
	dir := t.TempDir()
	s := SteamVR{Paths: filepath.Join(dir, "openvrpaths.vrpath"), Home: filepath.Join(dir, "Overlap"), Packed: files}
	write(t, s.Paths, `{"runtime":[`+quoted(dir)+`]}`)
	if err := s.install(files, "1", false); err != nil {
		t.Fatal(err)
	}
	for _, packed := range []fs.FS{nil, os.DirFS(filepath.Join(dir, "missing")), fstest.MapFS{manifest: files[manifest]}, fstest.MapFS{driverFiles[1]: files[driverFiles[1]]}} {
		s.Packed = packed
		err := s.install(packed, "2", false)
		if err == nil || err.Error() != "pc.driver_incomplete" {
			t.Errorf("incomplete package: %v", err)
		}
		s.Packed = files
		if !s.Installed("1") {
			t.Fatal("lost the installed driver")
		}
	}
}

func TestCalciumUsesTheSameSwitchAsOtherMovers(t *testing.T) {
	dir := t.TempDir()
	s := SteamVR{Paths: filepath.Join(dir, "openvrpaths.vrpath")}
	conf := filepath.Join(dir, "config")
	write(t, filepath.Join(conf, "steamvr.vrsettings"), "{}")
	var paths []string
	for _, name := range []string{"01spacecalibrator", "01calcium", "calcium-tools"} {
		folder := filepath.Join(dir, name)
		write(t, filepath.Join(folder, manifest), `{"name":"`+name+`"}`)
		paths = append(paths, quoted(folder))
	}
	write(t, s.Paths, `{"config":[`+quoted(conf)+`],"external_drivers":[`+strings.Join(paths, ",")+`]}`)
	if got := inventory(t, s).Movers; !slices.Equal(got, []string{"01spacecalibrator", "01calcium"}) {
		t.Fatalf("enabled movers %v", got)
	}
	if err := s.Switch("01calcium", false); err != nil {
		t.Fatal(err)
	}
	if got := inventory(t, s).Movers; !slices.Equal(got, []string{"01spacecalibrator"}) {
		t.Fatalf("after switching off Calcium: %v", got)
	}
}
