package setup

import (
	"bytes"
	"encoding/json"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
)

// SteamVR has a list of programs that it starts, with its own rights. The user sees it in its settings. A program usually asks
// the running SteamVR to enter it. One that runs as administrator refuses the app, so the app does it in the files while SteamVR
// is closed. manifest describes the program with this key.

var errList = errors.New("the list of programs in SteamVR has an unknown form")

// List enters the program and turns its start on or off. An entry that is off stays off, unless mine says that this app has
// switched it off: else it was the user, in SteamVR. The result tells if the entry is on now, and if this call has changed that.
func (s SteamVR) List(manifest, key string, on, mine bool) (is, changed bool, err error) {
	if running, known := ServerRunning(); running || !known {
		return false, false, ErrInUse
	}
	return s.enter(manifest, key, on, mine)
}

// Listed tells if SteamVR starts the program, and if it has an entry for it.
func (s SteamVR) Listed(key string) (on, known bool) {
	_, path, err := s.listFiles(key)
	if err != nil {
		return false, false
	}
	entry, _ := readJSON(path)
	on, known = entry["autolaunch"].(bool)
	return on, known
}

// Unlist takes the program out again.
func (s SteamVR) Unlist(manifest, key string) error {
	if running, known := ServerRunning(); running || !known {
		return ErrInUse
	}
	return s.leave(manifest, key)
}

func (s SteamVR) listFiles(key string) (list, entry string, err error) {
	settings := s.settings()
	if settings == "" {
		return "", "", ErrNoSteamVR
	}
	dir := filepath.Dir(settings)
	return filepath.Join(dir, "appconfig.json"), filepath.Join(dir, "vrappconfig", key+".vrappconfig"), nil
}

func (s SteamVR) enter(manifest, key string, on, mine bool) (is, changed bool, err error) {
	list, path, err := s.listFiles(key)
	if err != nil {
		return false, false, err
	}
	entry, original, err := snapshot(path)
	missing := errors.Is(err, fs.ErrNotExist)
	if err != nil && !missing {
		return false, false, err
	}
	is, known := entry["autolaunch"].(bool)
	if entry["autolaunch"] != nil && !known {
		return false, false, errList
	}
	if !on && !is || on && known && !is && !mine {
		return false, false, nil
	}
	if on {
		if err := editList(list, manifest, true); err != nil {
			return is, false, err
		}
	}
	if is == on {
		return is, false, nil
	}
	if missing {
		b, _ := json.MarshalIndent(object{"autolaunch": true}, "", "   ")
		err = newFile(path, append(b, '\n'))
	} else {
		entry["autolaunch"] = on
		err = writeJSON(path, entry, original)
	}
	if err != nil {
		return is, false, err
	}
	return on, true, nil
}

func (s SteamVR) leave(manifest, key string) error {
	list, entry, err := s.listFiles(key)
	if errors.Is(err, ErrNoSteamVR) {
		return nil
	}
	if err != nil {
		return err
	}
	if err := editList(list, manifest, false); err != nil {
		return err
	}
	if err := os.Remove(entry); !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	return nil
}

// editList adds a path to the list or takes it out. All other bytes of the file stay as they are.
func editList(path, manifest string, in bool) error {
	b, err := os.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		if !in {
			return nil
		}
		b, _ = json.MarshalIndent(object{"manifest_paths": []string{manifest}}, "", "   ")
		return newFile(path, append(b, '\n'))
	}
	if err != nil {
		return err
	}
	next, err := spliceList(b, manifest, in)
	if err != nil || next == nil {
		return err
	}
	return replaceFile(path, next, b)
}

// spliceList returns nil if there is nothing to do.
func spliceList(b []byte, manifest string, in bool) ([]byte, error) {
	if !json.Valid(b) {
		return nil, errList
	}
	d := json.NewDecoder(bytes.NewReader(b))
	if t, err := d.Token(); err != nil || t != json.Delim('{') {
		return nil, errList
	}
	for d.More() {
		name, _ := d.Token()
		if name != "manifest_paths" {
			var other json.RawMessage
			if d.Decode(&other) != nil {
				return nil, errList
			}
			continue
		}
		if t, err := d.Token(); err != nil || t != json.Delim('[') {
			return nil, errList
		}
		// from is the end of the path before, or of the bracket. Up to there the text stays.
		from, first := d.InputOffset(), true
		for d.More() {
			t, err := d.Token()
			p, ok := t.(string)
			if err != nil || !ok {
				return nil, errList
			}
			to := d.InputOffset()
			if strings.EqualFold(p, manifest) {
				if in {
					return nil, nil
				}
				rest := b[to:]
				if after := bytes.TrimLeft(rest, " \t\r\n"); first && after[0] == ',' {
					rest = after[1:]
				}
				return append(bytes.Clone(b[:from]), rest...), nil
			}
			from, first = to, false
		}
		if !in {
			return nil, nil
		}
		path, err := json.Marshal(manifest)
		if err != nil {
			return nil, err
		}
		if !first {
			path = append([]byte(", "), path...)
		}
		return append(append(bytes.Clone(b[:from]), path...), b[from:]...), nil
	}
	if !in {
		return nil, nil
	}
	return nil, errList
}

func newFile(path string, b []byte) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	_, err = f.Write(b)
	return errors.Join(err, f.Close())
}
