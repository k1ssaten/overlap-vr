// Package store keeps the settings and what was learned, in one file of the user.
package store

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"sync"
	"syscall"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/internal/filewait"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

// Settings that the user can change.
type Settings struct {
	CheckUpdates bool `json:"checkUpdates"`
	StationPower bool `json:"stationPower"`
	KeepRunning  bool `json:"keepRunning"`
	// WithSteamVR: the driver starts the app when SteamVR starts.
	WithSteamVR bool `json:"withSteamVR"`
	// Together: use LHSync and OpenHouse when they run.
	Together bool   `json:"together"`
	Address  string `json:"address"`
	// Appearance is Light or Dark, or empty for that of the system.
	Appearance string `json:"appearance,omitempty"`
}

const (
	Light = "light"
	Dark  = "dark"
)

type data struct {
	// Only power control needs the full serials to wake a sleeping room. Earlier versions read them with the generation
	// alone. Another shape would make the whole file unreadable for them, and a return to one would lose the pairing.
	PowerRoom  map[string]int  `json:"powerRoom,omitempty"`
	PowerNames room.PowerRoom  `json:"powerNames,omitempty"`
	PowerSleep map[string]bool `json:"powerSleep,omitempty"`

	Replaced uint64                     `json:"replaced,omitempty"`
	ID       string                     `json:"id"`
	Settings Settings                   `json:"settings"`
	Headsets []link.Known               `json:"headsets"`
	Offsets  map[string]match.Offset    `json:"offsets"`
	Local    map[string]map[string]bool `json:"local,omitempty"`
	Rooms    map[string]string          `json:"rooms"`
	Heights  map[string]room.Heights    `json:"heights,omitempty"`
	Numbers  map[string]int             `json:"numbers,omitempty"`
	Parts    map[string]string          `json:"parts,omitempty"`

	ChosenParts  map[string]string `json:"chosenParts,omitempty"`
	Provisional  uint64            `json:"provisional,omitempty"`
	LastStreamer string            `json:"lastStreamer,omitempty"`
	Elevated     bool              `json:"steamVRElevated,omitempty"`
	ListedOff    bool              `json:"listedOff,omitempty"`
}

// Store is safe for use from several goroutines.
type Store struct {
	path    string
	mu      sync.Mutex
	writer  sync.Mutex
	d       data
	readErr error
	// Failed hears about errors when the file is written.
	Failed func(error)
}

func fresh() Settings {
	return Settings{CheckUpdates: true, KeepRunning: true, WithSteamVR: true, Together: true}
}

var errPending = errors.New("settings not loaded")

// Pending lets the window start before any disk access. Wait loads the first snapshot.
func Pending(path string) *Store {
	return &Store{path: path, readErr: errPending, Failed: func(error) {}}
}

// Open reads the file. A missing or broken file gives the defaults; a broken one is kept with another name.
func Open(path string) *Store {
	s := &Store{path: path, Failed: func(error) {}}
	s.d.Settings = fresh()
	var b []byte
	err := filewait.Retry(func() error {
		var err error
		b, err = os.ReadFile(path)
		return err
	})
	if err == nil {
		if bytes.Equal(bytes.TrimSpace(b), []byte("null")) || json.Unmarshal(b, &s.d) != nil {
			backup := path + ".broken"
			if _, err := os.Stat(backup); !errors.Is(err, os.ErrNotExist) {
				backup += "-" + link.NewSecret(8)
			}
			s.readErr = filewait.Rename(path, backup)
			s.d = data{Settings: fresh()}
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		// A temporarily locked file must not be replaced with defaults later.
		s.readErr = err
	}
	s.d.Headsets = slices.DeleteFunc(s.d.Headsets, func(k link.Known) bool { return !k.Paired() })
	if s.d.ID == "" {
		s.d.ID = link.NewSecret(8)
	}
	if s.d.Offsets == nil {
		s.d.Offsets = map[string]match.Offset{}
	}
	if s.d.Local == nil {
		s.d.Local = map[string]map[string]bool{}
	}
	if s.d.Rooms == nil {
		s.d.Rooms = map[string]string{}
	}
	return s
}

// Loaded never starts a read or waits for the disk.
func (s *Store) Loaded() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.readErr == nil
}

// Folder is available even if the settings file and the log could not be opened.
func (s *Store) Folder() string { return filepath.Dir(s.path) }

// ReadFailure reports only the kind of a pending read error. The error itself
// can contain a user name or a private path.
func (s *Store) ReadFailure() string {
	s.mu.Lock()
	err := s.readErr
	s.mu.Unlock()
	var code syscall.Errno
	switch {
	case err == nil:
		return ""
	case err == errPending:
		return "pending"
	case errors.Is(err, os.ErrPermission):
		return "permission"
	case errors.Is(err, syscall.EISDIR):
		return "directory"
	case errors.As(err, &code):
		return "os-" + strconv.FormatUint(uint64(code), 10)
	default:
		return "io"
	}
}

// Wait runs on a worker before any consumer takes its first snapshot.
// A lock that outlasts the short Windows retries can still clear later.
func (s *Store) Wait(ctx context.Context) bool {
	for ctx.Err() == nil {
		if s.Loaded() || s.Ready() {
			return ctx.Err() == nil
		}
		select {
		case <-ctx.Done():
			return false
		case <-time.After(time.Second):
		}
	}
	return false
}

// Ready makes one attempt to open a pending or previously unreadable file.
func (s *Store) Ready() bool {
	s.begin()
	defer s.end()
	return s.readErr == nil
}

// One writer owns the full change through commit or rollback.
func (s *Store) begin() {
	s.writer.Lock()
	// A lock that outlasted startup must not lose the old state or make
	// the rest of this run read-only. Load it before applying any edit.
	if s.readErr != nil {
		next := Open(s.path)
		s.mu.Lock()
		s.readErr = next.readErr
		if next.readErr == nil {
			s.d = next.d
		}
		return
	}
	s.mu.Lock()
}

func (s *Store) end() {
	s.mu.Unlock()
	s.writer.Unlock()
}

func (s *Store) save() error { return s.saveData(s.d) }

// The writer owns the snapshot. Let the frame loop and window read
// while Windows waits for the previous file to be released.
func (s *Store) saveData(d data) error {
	s.mu.Unlock()
	defer s.mu.Lock()
	err := s.readErr
	if err == nil {
		info, statErr := os.Stat(s.path)
		if statErr == nil && info.Mode().Perm()&0o222 == 0 {
			err = os.ErrPermission
		} else if statErr != nil && !errors.Is(statErr, os.ErrNotExist) {
			err = statErr
		}
	}
	var b []byte
	if err == nil {
		b, err = json.MarshalIndent(d, "", "  ")
	}
	if err == nil {
		err = os.MkdirAll(filepath.Dir(s.path), 0o700)
	}
	if err == nil {
		var tmp *os.File
		tmp, err = os.CreateTemp(filepath.Dir(s.path), "state-*.new")
		if err == nil {
			defer os.Remove(tmp.Name())
			_, err = tmp.Write(b)
			if err = errors.Join(err, tmp.Close()); err == nil {
				err = filewait.Rename(tmp.Name(), s.path)
			}
		}
	}
	if err != nil {
		s.Failed(err)
	}
	return err
}

// LastStreamer is the OpenVR driver of the last headset, even if SteamVR
// has since started with that driver blocked.
func (s *Store) LastStreamer() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.d.LastStreamer
}

func (s *Store) KeepStreamer(name string) {
	s.begin()
	defer s.end()
	if name != "" && name != s.d.LastStreamer {
		s.d.LastStreamer = name
		s.save()
	}
}

// SteamVRElevated: the last SteamVR had more rights than this app and did not let it in.
func (s *Store) SteamVRElevated() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.d.Elevated
}

func (s *Store) KeepSteamVRElevated(elevated bool) {
	if s.SteamVRElevated() == elevated {
		return
	}
	s.begin()
	defer s.end()
	s.d.Elevated = elevated
	s.save()
}

// ListedOff: it was this app that has switched its start off in SteamVR's list, not the user.
func (s *Store) ListedOff() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.d.ListedOff
}

func (s *Store) KeepListedOff(off bool) {
	if s.ListedOff() == off {
		return
	}
	s.begin()
	defer s.end()
	s.d.ListedOff = off
	s.save()
}

// SteamVRStartup reads the startup choice and whether the last SteamVR refused the app. It never writes.
func SteamVRStartup(path string) (on, elevated bool) {
	b, err := os.ReadFile(path)
	d := data{Settings: fresh()}
	if err != nil || json.Unmarshal(b, &d) != nil {
		return false, false
	}
	return d.Settings.WithSteamVR, d.Elevated
}

// ProvisionalSession identifies a driver that last received an approximate placement.
func (s *Store) ProvisionalSession() uint64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.d.Provisional
}

func (s *Store) KeepProvisionalSession(session uint64) {
	s.begin()
	defer s.end()
	s.d.Provisional = session
	s.save()
}

// Replaced is the SteamVR session that still has the previous driver loaded.
// A new session makes the reminder obsolete without another settings write.
func (s *Store) Replaced() uint64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.d.Replaced
}

func (s *Store) KeepReplacement(session uint64) error {
	s.begin()
	defer s.end()
	s.d.Replaced = session
	return s.save()
}

// ID of this PC: random, made at the first start.
func (s *Store) ID() string { s.mu.Lock(); defer s.mu.Unlock(); return s.d.ID }

func (s *Store) Settings() Settings { s.mu.Lock(); defer s.mu.Unlock(); return s.d.Settings }

func (s *Store) SetSettings(v Settings) error {
	_, _, err := s.UpdateSettings(func(next *Settings) { *next = v })
	return err
}

// UpdateSettings applies one edit to the latest settings under the writer
// lock. The two snapshots describe only the changes made by this edit.
func (s *Store) UpdateSettings(edit func(*Settings)) (Settings, Settings, error) {
	s.begin()
	defer s.end()
	previous := s.d.Settings
	next := previous
	edit(&next)
	pending := s.d
	pending.Settings = next
	if err := s.saveData(pending); err != nil {
		return previous, previous, err
	}
	s.d.Settings = next
	return previous, next, nil
}

// Headsets that were connected before, the last one first.
func (s *Store) Headsets() []link.Known {
	s.mu.Lock()
	defer s.mu.Unlock()
	return slices.Clone(s.d.Headsets)
}

func (s *Store) Keep(k link.Known) {
	s.begin()
	defer s.end()
	rest := slices.DeleteFunc(s.d.Headsets, func(o link.Known) bool { return o.ID == k.ID })
	s.d.Headsets = append([]link.Known{k}, rest...)
	s.save()
}

// Forget a headset; it must ask for permission again.
func (s *Store) Forget(id string) error {
	s.begin()
	defer s.end()
	previous := s.d.Headsets
	room, known := s.d.Rooms[id]
	delete(s.d.Rooms, id)
	local := s.d.Local[id]
	delete(s.d.Local, id)
	heights, recorded := s.d.Heights[id]
	delete(s.d.Heights, id)
	numbers := s.d.Numbers
	s.d.Numbers = nil
	s.d.Headsets = slices.DeleteFunc(slices.Clone(previous), func(o link.Known) bool { return o.ID == id })
	if err := s.save(); err != nil {
		s.d.Headsets = previous
		if known {
			s.d.Rooms[id] = room
		}
		if local != nil {
			s.d.Local[id] = local
		}
		if recorded {
			s.d.Heights[id] = heights
		}
		s.d.Numbers = numbers
		return err
	}
	return nil
}

func (s *Store) Offset(key string) *match.Offset {
	s.mu.Lock()
	defer s.mu.Unlock()
	if o, ok := s.d.Offsets[key]; ok {
		return &o
	}
	return nil
}

func (s *Store) KeepOffset(key string, o match.Offset) {
	s.begin()
	defer s.end()
	s.d.Offsets[key] = o
	s.save()
}

// Local reports whether the last observed recovery followed local tracking space.
func (s *Store) Local(headset, streamer string) (bool, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	follows, known := s.d.Local[headset][streamer]
	return follows, known
}

func (s *Store) KeepLocal(headset, streamer string, follows bool) {
	s.begin()
	defer s.end()
	if s.d.Local[headset] == nil {
		s.d.Local[headset] = map[string]bool{}
	}
	if old, known := s.d.Local[headset][streamer]; !known || old != follows {
		s.d.Local[headset][streamer] = follows
		s.save()
	}
}

func (s *Store) Room(headset string) string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.d.Rooms[headset]
}

func (s *Store) KeepRoom(headset, room string) {
	s.begin()
	defer s.end()
	if s.d.Rooms[headset] != room {
		s.d.Rooms[headset] = room
		s.save()
	}
}

// Numbers are what the last headset has called the stations, by their hashed IDs.
func (s *Store) Numbers() map[string]int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return maps.Clone(s.d.Numbers)
}

func (s *Store) KeepNumbers(numbers map[string]int) {
	s.begin()
	defer s.end()
	if !maps.Equal(s.d.Numbers, numbers) {
		s.d.Numbers = maps.Clone(numbers)
		s.save()
	}
}

// Parts returns automatic and manual assignments by hashed tracker ID.
// Earlier versions read only the automatic assignments.
func (s *Store) Parts() (automatic, chosen map[string]string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return maps.Clone(s.d.Parts), maps.Clone(s.d.ChosenParts)
}

// KeepParts saves both sides of a swap together.
func (s *Store) KeepParts(automatic, chosen map[string]string) error {
	s.begin()
	defer s.end()
	old, manual := s.d.Parts, s.d.ChosenParts
	s.d.Parts, s.d.ChosenParts = maps.Clone(automatic), maps.Clone(chosen)
	if err := s.save(); err != nil {
		s.d.Parts, s.d.ChosenParts = old, manual
		return err
	}
	return nil
}

// Heights returns a read-only snapshot. Writers replace the entire record.
func (s *Store) Heights(headset string) room.Heights {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.d.Heights[headset]
}

// ReplaceHeights takes ownership of the new measurement and returns the previous one.
func (s *Store) ReplaceHeights(headset string, next room.Heights) room.Heights {
	s.begin()
	defer s.end()
	if s.d.Heights == nil {
		s.d.Heights = map[string]room.Heights{}
	}
	prev, known := s.d.Heights[headset]
	s.d.Heights[headset] = next
	if err := s.save(); err != nil {
		if known {
			s.d.Heights[headset] = prev
		} else {
			delete(s.d.Heights, headset)
		}
		return room.Heights{}
	}
	return prev
}

// PowerRoom holds the stations last placed by SteamVR. Sleeping
// stations may be absent from the next session until the PC wakes them.
func (s *Store) PowerRoom() room.PowerRoom {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.powerRoom()
}

func (s *Store) powerRoom() room.PowerRoom {
	stations := room.PowerRoom{}
	for id, generation := range s.d.PowerRoom {
		st := s.d.PowerNames[id]
		if st.Generation != generation {
			st = room.PowerStation{Generation: generation} // written by an earlier version
		}
		stations[id] = st
	}
	return stations
}

func (s *Store) KeepPowerRoom(stations room.PowerRoom) error {
	s.begin()
	defer s.end()
	if maps.Equal(s.powerRoom(), stations) {
		return nil
	}
	old, names, asleep := s.d.PowerRoom, s.d.PowerNames, s.d.PowerSleep
	s.d.PowerSleep = maps.Clone(asleep)
	for id := range asleep {
		if old[id] != stations[id].Generation {
			delete(s.d.PowerSleep, id)
		}
	}
	s.d.PowerRoom, s.d.PowerNames = map[string]int{}, maps.Clone(stations)
	for id, st := range stations {
		s.d.PowerRoom[id] = st.Generation
	}
	if err := s.save(); err != nil {
		s.d.PowerRoom, s.d.PowerNames, s.d.PowerSleep = old, names, asleep
		return err
	}
	return nil
}

// StationSleepRequested remembers only our own successful sleep commands. A missing
// entry tells us nothing about the motor.
func (s *Store) StationSleepRequested(id string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.d.PowerSleep[id]
}

func (s *Store) KeepStationSleep(id string, asleep bool) {
	s.begin()
	defer s.end()
	if s.d.PowerRoom[id] == 0 || s.d.PowerSleep[id] == asleep {
		return
	}
	if asleep {
		if s.d.PowerSleep == nil {
			s.d.PowerSleep = make(map[string]bool)
		}
		s.d.PowerSleep[id] = true
	} else {
		delete(s.d.PowerSleep, id)
	}
	s.save()
}
