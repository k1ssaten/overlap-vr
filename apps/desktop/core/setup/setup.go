// Package setup puts our driver into SteamVR and finds other drivers that move the same devices.
package setup

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/internal/filewait"
)

// Name of our driver in SteamVR.
const Name = "overlap"

const (
	manifest = "driver.vrdrivermanifest"
	// stamp has the version of an installed driver.
	stamp = "version.txt"
)

var driverFiles = []string{manifest, "bin/win64/driver_" + Name + ".dll"}

// ErrNoSteamVR: SteamVR was never started on this PC.
var ErrNoSteamVR = errors.New("SteamVR was not found")

// ErrFileHeld identifies a sharing conflict after the short wait.
var ErrFileHeld = errors.New("pc.file_held")

// ErrDriverCheck leaves the loaded session undecided until both files can be read.
var ErrDriverCheck = errors.New("cannot compare SteamVR driver files")

var ErrExitToReplace = errors.New("exit SteamVR before replacing this driver")

// SteamVR's files.
type SteamVR struct {
	// Paths is openvrpaths.vrpath.
	Paths string
	// Home is where our driver is installed.
	Home string

	// Packed is the driver shipped with the running app.
	Packed fs.FS
	// LastStreamer is the tracking system of the last headset.
	LastStreamer string
}

// Driver in SteamVR.
type Driver struct {
	Name string
	Path string
	On   bool
}

type object = map[string]any

func readJSON(path string) (object, error) {
	o, _, err := snapshot(path)
	return o, err
}

func snapshot(path string) (object, []byte, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, nil, err
	}
	var o object
	body := bytes.TrimPrefix(b, []byte("\ufeff"))
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.UseNumber() // leave unrelated 64-bit identifiers intact
	if err := decoder.Decode(&o); err != nil {
		return nil, nil, err
	}
	if o == nil || len(bytes.TrimSpace(body[decoder.InputOffset():])) != 0 {
		return nil, nil, errors.New("expected a SteamVR settings object")
	}
	return o, b, nil
}

// Keep the first file and reject a stale edit if SteamVR saved its own changes.
func writeJSON(path string, o object, original []byte) error {
	b, err := json.MarshalIndent(o, "", "\t")
	if err != nil {
		return err
	}
	return replaceFile(path, append(b, '\n'), original)
}

func replaceFile(path string, b, original []byte) error {
	info, err := os.Stat(path)
	if err != nil {
		return err
	}
	if info.Mode().Perm()&0o222 == 0 {
		return fs.ErrPermission
	}
	tmp, err := os.CreateTemp(filepath.Dir(path), filepath.Base(path)+".new-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	_, err = tmp.Write(b)
	if err = errors.Join(err, tmp.Close()); err != nil {
		return err
	}
	backup, err := os.OpenFile(path+".before-"+Name, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err == nil {
		_, err = backup.Write(original)
		if err = errors.Join(err, backup.Close()); err != nil {
			return err
		}
	} else if !errors.Is(err, fs.ErrExist) {
		return err
	}
	// SteamVR can write its own changes while we wait for a lock.
	return replacementError(filewait.Retry(func() error {
		current, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		if !bytes.Equal(current, original) {
			return errors.New("SteamVR changed the file during the update")
		}
		return os.Rename(tmp.Name(), path)
	}))
}

func (s SteamVR) list(key string) []string {
	o, err := readJSON(s.Paths)
	if err != nil {
		return nil
	}
	return paths(o, key)
}

func paths(o object, key string) []string {
	var out []string
	list, _ := o[key].([]any)
	for _, v := range list {
		if t, ok := v.(string); ok && t != "" {
			out = append(out, t)
		}
	}
	return out
}

// Found tells if SteamVR is on this PC.
func (s SteamVR) Found() bool {
	return slices.ContainsFunc(s.list("runtime"), func(p string) bool { _, err := os.Stat(p); return err == nil })
}

// Runtime is the folder of SteamVR, or empty.
func (s SteamVR) Runtime() string {
	for _, d := range s.list("runtime") {
		if _, err := os.Stat(filepath.Join(d, "bin", "win64", "openvr_api.dll")); err == nil {
			return d
		}
	}
	return ""
}

func (s SteamVR) settings() string {
	p, _ := settingsPath(s.list("config"))
	return p
}

func settingsPath(dirs []string) (string, error) {
	for _, d := range dirs {
		p := filepath.Join(d, "steamvr.vrsettings")
		if _, err := os.Stat(p); err == nil {
			return p, nil
		} else if !errors.Is(err, fs.ErrNotExist) {
			return "", err
		}
	}
	return "", nil
}

func nameOf(dir string) (string, error) {
	o, err := readJSON(filepath.Join(dir, manifest))
	if err != nil {
		return "", err
	}
	if n, _ := o["name"].(string); n != "" {
		return n, nil
	}
	return filepath.Base(dir), nil
}

// Inventory describes one reading of the registry and driver settings.
type Inventory struct {
	Recovery
	DriverConfig     string // Registration and settings for our driver, independent of its running state.
	Found, Installed bool
	Old              string // Enabled add-on that can move the same devices.
	Upgrade          bool   // Our enabled registration has different files.
	OtherDriver      string
	Drivers          []Driver
	Movers           []string
	external         []string // Registered driver names, without built-ins.
}

// Scan returns an error if a driver could not be identified. Only a complete
// scan can tell us that a previously active rival is gone.
func (s SteamVR) Scan(version string) (Inventory, error) {
	var out Inventory
	registry, err := readJSON(s.Paths)
	if err != nil {
		return out, err
	}
	dirs := paths(registry, "external_drivers")
	external := len(dirs)
	for _, r := range paths(registry, "runtime") {
		if _, err := os.Stat(r); err == nil {
			out.Found = true
		} else if !errors.Is(err, fs.ErrNotExist) {
			return out, err
		}
		in, err := os.ReadDir(filepath.Join(r, "drivers"))
		if err != nil && !errors.Is(err, fs.ErrNotExist) {
			return out, err
		}
		for _, e := range in {
			if e.IsDir() || e.Type()&fs.ModeSymlink != 0 {
				path := filepath.Join(r, "drivers", e.Name())
				if !slices.Contains(dirs, path) {
					dirs = append(dirs, path)
				}
			}
		}
	}
	var settings object
	path, err := settingsPath(paths(registry, "config"))
	if err != nil {
		return out, err
	}
	if path != "" {
		settings, err = readJSON(path)
		if err != nil {
			return out, err
		}
	}
	var checkErr error
	out.DriverConfig = "not_installed"
	for i, dir := range dirs {
		name, err := nameOf(dir)
		if errors.Is(err, fs.ErrNotExist) {
			continue
		}
		if err != nil {
			return out, err
		}
		// An update can replace our own registrations only. A later
		// external copy would become the first entry after that removal.
		if name == Name && out.OtherDriver == "" {
			ours, err := s.registeredHere(dir)
			if err != nil {
				return out, err
			}
			if !ours || i >= external {
				out.OtherDriver = dir
			}
		}
		if slices.ContainsFunc(out.Drivers, func(d Driver) bool { return d.Name == name }) {
			continue
		}
		part, _ := settings["driver_"+name].(object)
		enabled, known := part["enable"].(bool)
		blocked, _ := part["blocked_by_safe_mode"].(bool)
		on := (!known || enabled) && !blocked
		out.Drivers = append(out.Drivers, Driver{name, dir, on})
		if i < external && name != Name {
			out.external = append(out.external, name)
		}
		if name == Name {
			switch {
			case known && !enabled:
				out.DriverConfig = "disabled_in_steamvr"
			case blocked:
				out.DriverConfig = "blocked_by_safe_mode"
			case out.OtherDriver != "":
				out.DriverConfig = "other_installation"
			default:
				out.DriverConfig = "enabled"
			}
		}
		if name == Name && version != "" {
			// A driver that is switched off counts too: SteamVR can switch the old files on again without us.
			same, err := complete(dir, version, s.Packed)
			if errors.Is(err, ErrDriverIncomplete) {
				return out, err
			}
			if err != nil {
				// Finish the inventory. The registration, settings and other
				// active drivers remain known while this file is held.
				checkErr = errors.Join(ErrDriverCheck, err)
				continue
			}
			out.Upgrade = i < external && !same && out.OtherDriver == ""
			if out.Installed = same && on; on && out.Upgrade {
				out.DriverConfig = "incomplete_or_wrong_version"
			}
		}
		if !on {
			continue
		}
		if strings.EqualFold(name, "lhsync") {
			out.Old = name
		}
		// Most calibration drivers use "space" in their name. Calcium does not.
		if strings.Contains(strings.ToLower(name), "space") || strings.EqualFold(name, "01calcium") {
			out.Movers = append(out.Movers, name)
		}
	}
	out.Recovery = recovery(settings, out.external, s.LastStreamer)
	return out, checkErr
}

// Follow lets our driver start the app when SteamVR starts. The driver finds the path of the app in this file. An
// empty path ends that.
func (s SteamVR) Follow(app string) error {
	p := filepath.Join(s.Home, "app.txt")
	if app == "" {
		if err := os.Remove(p); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
		return nil
	}
	if b, err := os.ReadFile(p); err == nil && string(b) == app {
		return nil
	}
	if err := os.MkdirAll(s.Home, 0o700); err != nil {
		return err
	}
	return os.WriteFile(p, []byte(app), 0o600)
}

// Installed tells if the driver of this version is in SteamVR and switched on.
func (s SteamVR) Installed(version string) bool {
	scan, err := s.Scan(version)
	return err == nil && scan.Installed
}

func digest(source fs.FS, name string) ([]byte, error) {
	f, err := source.Open(name)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	h := sha256.New()
	_, err = io.Copy(h, f)
	return h.Sum(nil), err
}

// DriverDigest identifies the same two files as complete. Hash the two
// fixed-length digests in order so the publisher can reproduce this value.
func DriverDigest(driver fs.FS) (string, error) {
	h := sha256.New()
	for _, name := range driverFiles {
		sum, err := digest(driver, name)
		if err != nil {
			return "", err
		}
		h.Write(sum)
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

// complete tells if a folder holds our driver. The packed files decide when they are there: most releases of the app
// bring the same driver, and then the user must not install it again.
// A missing installed file proves an incomplete installation. A sharing
// violation tells us nothing about the file that SteamVR has loaded.
func complete(dir, version string, packed fs.FS) (bool, error) {
	localResult := func(err error) (bool, error) {
		if errors.Is(err, fs.ErrNotExist) {
			return false, nil
		}
		return false, err
	}
	v, err := os.ReadFile(filepath.Join(dir, stamp))
	if err != nil || packed == nil && string(v) != version {
		return localResult(err)
	}
	if name, err := nameOf(dir); err != nil || name != Name {
		return localResult(err)
	}
	local := os.DirFS(dir)
	for _, name := range driverFiles {
		file, err := fs.Stat(local, name)
		if err != nil || !file.Mode().IsRegular() || file.Size() == 0 {
			return localResult(err)
		}
		if packed != nil {
			want, err := digest(packed, name)
			if errors.Is(err, fs.ErrNotExist) {
				return false, ErrDriverIncomplete
			}
			if err != nil {
				return false, err
			}
			got, err := digest(local, name)
			if err != nil || !bytes.Equal(got, want) {
				return localResult(err)
			}
		}
	}
	return true, nil
}

// Install stages a changed driver in its own folder and switches it on. SteamVR loads it on the next start.
func (s SteamVR) Install(driver fs.FS, version string) error {
	running, known := ServerRunning()
	return s.install(driver, version, running || !known)
}

func (s SteamVR) install(driver fs.FS, version string, running bool) error {
	scan, err := s.beforePlace(version)
	if err != nil {
		return err
	}
	if scan.Blocked || scan.HeadsetBlocked != "" {
		if running {
			return errExitToEnable
		}
		// A blocked driver is still registered. Leave the registry and
		// driver files alone when only the settings need to change.
		if !scan.Upgrade && scan.DriverConfig != "not_installed" {
			return s.switchDriver(Name, true, scan.external)
		}
	}
	to, err := s.place(driver, version, running)
	if err != nil {
		return err
	}
	if running {
		// Leave the active DLL and the server's in-memory settings alone.
		if !s.Installed(version) {
			return errExitToEnable
		}
		return nil
	}
	if s.settings() != "" {
		if err := s.switchDriver(Name, true, scan.external); err != nil {
			return err
		}
	}
	return s.sweep(to)
}

// Renew puts this version in the place of our installed driver. One that is switched off stays off.
func (s SteamVR) Renew(driver fs.FS, version string) error {
	running, known := ServerRunning()
	return s.renew(driver, version, running || !known)
}

func (s SteamVR) renew(driver fs.FS, version string, running bool) error {
	if _, err := s.beforePlace(""); err != nil {
		return err
	}
	to, err := s.place(driver, version, running)
	if err != nil || running {
		return err
	}
	// SteamVR could have started with the old registration while we waited.
	if up, known := ServerRunning(); up || !known {
		return nil
	}
	return s.sweep(to)
}

func (s SteamVR) beforePlace(version string) (Inventory, error) {
	scan, err := s.Scan(version)
	if err == nil && scan.OtherDriver != "" {
		return scan, errOther
	} else if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return scan, err
	}
	return scan, nil
}

// ErrDriverIncomplete means the application package cannot supply the driver.
var ErrDriverIncomplete = errors.New("pc.driver_incomplete")

// place copies the driver into the folder of its version and registers that folder.
func (s SteamVR) place(driver fs.FS, version string, running bool) (string, error) {
	if driver == nil {
		return "", ErrDriverIncomplete
	}
	if !s.Found() {
		return "", ErrNoSteamVR
	}
	for _, name := range driverFiles {
		info, err := fs.Stat(driver, name)
		if errors.Is(err, fs.ErrNotExist) {
			return "", ErrDriverIncomplete
		}
		if err != nil {
			return "", err
		}
		if !info.Mode().IsRegular() || info.Size() == 0 {
			return "", ErrDriverIncomplete
		}
	}
	to := filepath.Join(s.Home, "driver-"+version)
	same, err := complete(to, version, driver)
	if err != nil {
		return "", err
	}
	if !same {
		_, existing := os.Lstat(to)
		if existing == nil {
			if running {
				return "", ErrExitToReplace
			}
			ours, err := owned(to)
			if err != nil {
				return "", err
			}
			if !ours {
				return "", errors.New("the driver folder belongs to another installation")
			}
		} else if !errors.Is(existing, fs.ErrNotExist) {
			return "", existing
		}
		if err := os.MkdirAll(s.Home, 0o700); err != nil {
			return "", err
		}
		tmp, err := os.MkdirTemp(s.Home, ".install-*")
		if err != nil {
			return "", err
		}
		defer os.RemoveAll(tmp)
		if err := os.CopyFS(tmp, driver); err != nil {
			return "", err
		}
		if err := os.WriteFile(filepath.Join(tmp, stamp), []byte(version), 0o600); err != nil {
			return "", err
		}
		if ok, err := complete(tmp, version, driver); err != nil {
			return "", err
		} else if !ok {
			return "", ErrDriverIncomplete
		}
		if existing == nil {
			if err := repairDriver(tmp, to); err != nil {
				return "", err
			}
		} else if err := filewait.Rename(tmp, to); err != nil {
			return "", err
		}
	}
	return to, s.register(to)
}

// register puts our folder in SteamVR's list in place of older ones; "" only removes them.
func (s SteamVR) register(dir string) error {
	o, original, err := snapshot(s.Paths)
	if err != nil {
		return err
	}
	list, ok := o["external_drivers"].([]any)
	if !ok && o["external_drivers"] != nil {
		return errors.New("invalid external_drivers list")
	}
	kept := make([]any, 0, len(list))
	for _, v := range list {
		p, _ := v.(string)
		ours, err := s.registeredHere(p)
		if err != nil {
			return err
		}
		if ours {
			continue
		}
		// SteamVR uses the first registration for each name. An installer
		// cannot remove another copy or report success behind it.
		if dir != "" && p != "" {
			name, err := nameOf(p)
			if err != nil && !errors.Is(err, fs.ErrNotExist) {
				return err
			}
			if name == Name {
				return errOther
			}
		}
		kept = append(kept, v)
	}
	if dir != "" {
		kept = append(kept, dir)
	}
	o["external_drivers"] = kept
	return writeJSON(s.Paths, o, original)
}

func (s SteamVR) registeredHere(dir string) (bool, error) {
	if dir == "" {
		return false, nil
	}
	inside, err := filepath.Rel(s.Home, dir)
	if err != nil || filepath.Base(inside) != inside || inside == "." || inside == ".." {
		return false, nil
	}
	return owned(dir)
}

// A missing stamp belongs to another installation. An unreadable one
// must stop the update before it can leave a dangling registration.
func owned(dir string) (bool, error) {
	name := filepath.Base(dir)
	if !strings.HasPrefix(name, "driver-") {
		return false, nil
	}
	info, err := os.Lstat(dir)
	if errors.Is(err, fs.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if !info.IsDir() || info.Mode()&fs.ModeSymlink != 0 {
		return false, nil
	}
	version, err := os.ReadFile(filepath.Join(dir, stamp))
	if errors.Is(err, fs.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if len(version) == 0 || name != "driver-"+string(version) {
		return false, nil
	}
	// A partial removal can leave just the stamp and a locked file.
	n, err := nameOf(dir)
	if errors.Is(err, fs.ErrNotExist) {
		return true, nil
	}
	return n == Name, err
}

// An unreadable stamp cannot prove there is nothing to remove.
func (s SteamVR) hasDriver() (bool, error) {
	entries, err := os.ReadDir(s.Home)
	if err != nil {
		return false, err
	}
	for _, entry := range entries {
		if ok, err := owned(filepath.Join(s.Home, entry.Name())); ok || err != nil {
			return ok, err
		}
	}
	return false, nil
}

// sweep only removes directories marked by this installer.
func (s SteamVR) sweep(keep string) error {
	in, err := os.ReadDir(s.Home)
	if err != nil {
		return err
	}
	for _, e := range in {
		p := filepath.Join(s.Home, e.Name())
		if !e.IsDir() || p == keep {
			continue
		}
		ours, err := owned(p)
		if err != nil {
			return err
		}
		if ours {
			if err := clearDriver(p); err != nil {
				return err
			}
		}
	}
	return nil
}

// ErrInUse: a running SteamVR would write its list of drivers back.
var ErrInUse = errors.New("exit SteamVR before removing the driver")

// Remove takes our driver out of SteamVR.
func (s SteamVR) Remove() error {
	return s.remove(ServerRunning())
}

func (s SteamVR) remove(running, known bool) error {
	installed, err := s.hasDriver()
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	if running || !known {
		// A previous uninstall can leave an empty home or unrelated files.
		// Do not touch the live registry if there is no driver to remove.
		if !installed {
			return nil
		}
		return ErrInUse
	}
	if installed {
		if err := s.Follow(""); err != nil {
			return err
		}
	}
	if _, err := os.Stat(s.Paths); !errors.Is(err, fs.ErrNotExist) {
		if err := s.register(""); err != nil {
			return err
		}
	}
	return s.sweep("")
}

// Switch turns a driver on or off in SteamVR's settings. SteamVR must not run: it writes the file when it ends.
func (s SteamVR) Switch(name string, on bool) error {
	return s.switchDriver(name, on, nil)
}

func (s SteamVR) switchDriver(name string, on bool, external []string) error {
	p := s.settings()
	if p == "" {
		return ErrNoSteamVR
	}
	o, original, err := snapshot(p)
	if err != nil {
		return err
	}
	part, ok := o["driver_"+name].(object)
	if _, exists := o["driver_"+name]; exists && !ok {
		return errors.New("invalid SteamVR driver settings")
	}
	if name == Name && on {
		plan := recovery(o, external, s.LastStreamer)
		if plan.Blocked || plan.HeadsetBlocked != "" {
			// The press asks for our driver, so it goes on even if the user had switched it off in SteamVR.
			// The switch of the headset driver is not ours: only its block goes.
			if ok {
				delete(part, "blocked_by_safe_mode")
				if part["enable"] == false {
					part["enable"] = true
				}
			}
			if plan.HeadsetBlocked != "" {
				delete(o["driver_"+plan.HeadsetBlocked].(object), "blocked_by_safe_mode")
			}
			return saveSettings(p, o, original)
		}
	}
	if !ok {
		if on {
			return nil // on is what SteamVR does without a word
		}
		part = object{}
	}
	if blocked, _ := part["blocked_by_safe_mode"].(bool); on == (part["enable"] != false) && !(on && blocked) {
		return nil
	}
	part["enable"] = on
	if on {
		delete(part, "blocked_by_safe_mode")
	}
	o["driver_"+name] = part
	return saveSettings(p, o, original)
}

var errExitToEnable = errors.New("exit SteamVR before enabling the driver")

func saveSettings(path string, o object, original []byte) error {
	if running, known := ServerRunning(); running || !known {
		return errors.New("exit SteamVR before changing driver settings")
	}
	return writeJSON(path, o, original)
}

var errOther = errors.New("another Overlap driver is registered. Remove the old registration and try again")

// Replace only package files in a damaged installation. Leave the stamp in
// place throughout, so a locked file or an interruption still permits repair.
func repairDriver(tmp, to string) error {
	return fs.WalkDir(os.DirFS(tmp), ".", func(name string, entry fs.DirEntry, err error) error {
		if err != nil || name == "." || name == stamp {
			return err
		}
		dst := filepath.Join(to, filepath.FromSlash(name))
		if !entry.IsDir() {
			src := filepath.Join(tmp, filepath.FromSlash(name))
			return replacementError(filewait.Retry(func() error {
				// This folder is already registered. Check again after a lock.
				if up, known := ServerRunning(); up || !known {
					return ErrExitToReplace
				}
				return os.Rename(src, dst)
			}))
		}
		if err := os.Mkdir(dst, 0700); !errors.Is(err, fs.ErrExist) {
			return err
		}
		info, err := os.Lstat(dst)
		if err != nil {
			return err
		}
		if !info.IsDir() || info.Mode()&fs.ModeSymlink != 0 {
			return errors.New("unexpected driver subfolder")
		}
		return nil
	})
}

// Only remove files that the packages install. An extra document in a
// stamped folder belongs to the user. Keep the stamp on a sharing violation.
func clearDriver(dir string) error {
	for _, file := range []string{driverFiles[1], "licenses/lhsync.txt", "licenses/openvr.txt", "THIRD_PARTY_NOTICES.md", manifest} {
		path := filepath.Join(dir, filepath.FromSlash(file))
		for parent := filepath.Dir(path); parent != dir; parent = filepath.Dir(parent) {
			info, err := os.Lstat(parent)
			if errors.Is(err, fs.ErrNotExist) {
				break
			}
			if err != nil {
				return err
			}
			if !info.IsDir() || info.Mode()&fs.ModeSymlink != 0 {
				return errors.New("unexpected driver subfolder")
			}
		}
		if err := os.Remove(path); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
	}
	if err := os.Remove(filepath.Join(dir, stamp)); err != nil {
		return err
	}
	for _, folder := range []string{"bin/win64", "bin", "licenses", "."} {
		d := filepath.Join(dir, folder)
		entries, err := os.ReadDir(d)
		if errors.Is(err, fs.ErrNotExist) {
			continue
		}
		if err != nil {
			return err
		}
		if len(entries) == 0 {
			if err := os.Remove(d); err != nil {
				return err
			}
		}
	}
	return nil
}
