package feedback

import (
	"bytes"
	"cmp"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
)

// Counts cover the retained logs. Failure times are in UTC.
type Summary struct {
	Schema         int            `json:"schema"`
	Version        string         `json:"version"`
	System         string         `json:"system"`
	SteamVR        string         `json:"steamVR"`
	GPU            string         `json:"gpu"`
	AtExport       exportState    `json:"atExport"`
	LastSession    *sessionEvent  `json:"lastSession"`
	ThisRun        runHistory     `json:"thisPCRun"`
	Headset        string         `json:"headset"`
	HeadsetVersion string         `json:"headsetVersion"`
	HeadsetSystem  string         `json:"headsetSystem"`
	HeadsetModel   string         `json:"headsetModel"`
	PCState        string         `json:"lastShownPCPage"`
	HeadsetState   string         `json:"lastShownHeadsetPage"`
	Update         string         `json:"lastLoggedPCUpdate"`
	HeadsetUpdate  string         `json:"lastLoggedHeadsetUpdate"`
	Failure        string         `json:"failure"`
	Recent         []issue        `json:"recentFailures"`
	Failures       map[string]int `json:"failures"`
	HeadsetCounts  *headsetCounts `json:"headsetLogCounts"`
	Crashes        []string       `json:"crashRecords"`
}

type headsetCounts struct {
	MeasurementStarts    int `json:"measurementStarts"`
	MeasurementsAccepted int `json:"measurementsAccepted"`
	RecoveriesAccepted   int `json:"recoveriesAccepted"`
}

type issue struct {
	At   string `json:"at"`
	Code string `json:"code"`
}

type runHistory struct {
	Seen  bool `json:"OpenHouseSeen"`
	Ready bool `json:"OpenHouseLayoutWasReady"`
}

type runtimeState struct {
	Driver   bool   `json:"driverActive"`
	Config   string `json:"driverConfig"`
	House    bool   `json:"OpenHouseActive"`
	Ready    bool   `json:"OpenHouseLayoutReady"`
	Stations int    `json:"stationsInLayout"`
	Gen1     int    `json:"stationsV1"`
	Gen2     int    `json:"stationsV2"`
	Streamer string `json:"streamer"`
	// yes, no, unknown; SteamVR also unreadable, when Windows does not let the app look
	SteamVRElevated string `json:"steamVRElevated"`
	AppElevated     string `json:"appElevated"`
}

type exportState struct {
	runtimeState
	PCState        string `json:"pcState"`
	PCUpdate       string `json:"pcUpdate"`
	SteamVRRunning bool   `json:"steamVRRunning"`
	Restart        bool   `json:"driverRestartRequired"`
}

type sessionEvent struct {
	At    string `json:"eventTime"`
	Phase string `json:"event"`
	runtimeState
}

// Accept earlier records that can still be in a rotated log.
var sessionLine = regexp.MustCompile(`^steam_session (start|change|last_sample_before_steamvr_stopped|last_sample_before_pc_exit) driver_active=(true|false) OpenHouse_active=(true|false) OpenHouse_layout_ready=(true|false) stations_in_layout=([0-9]{1,3}) stations_v1=([0-9]{1,3}) stations_v2=([0-9]{1,3}) streamer=([a-z]{1,24}) driver_config=([a-z_]{1,32})(?: steamvr_elevated=(yes|no|unreadable|unknown) app_elevated=(yes|no))?$`)
var delayed = regexp.MustCompile(`^[0-9]+ s ago: `)
var diagnosticCode = regexp.MustCompile(`^(?:pc|hs)\.[a-z0-9_.-]{1,44}$`)
var finishedMeasurement = regexp.MustCompile(`^measurement ends \(finished (?:by user|after pause|automatically)\)(?: |$)`)

const headsetTag = " Overlap: "

// Remove a forwarded note only if the same text is present in the received logs.
// An interrupted collection can contain only part of the headset history.
func distinctLogs(logs map[string][]byte) {
	notes := map[string]int{}
	for _, name := range []string{"headset/log.txt", "headset/log.txt.old"} {
		for line := range bytes.Lines(logs[name]) {
			if _, msg, ok := strings.Cut(string(line), headsetTag); ok {
				notes[strings.Join(strings.Fields(msg), " ")]++
			}
		}
	}
	if len(notes) == 0 {
		return
	}
	for _, name := range []string{"pc/log.txt", "pc/log.txt.old"} {
		raw, ok := logs[name]
		if !ok {
			continue
		}
		var kept bytes.Buffer
		for line := range bytes.Lines(raw) {
			if _, msg, ok := strings.Cut(string(line), ` msg="headset: `); ok {
				msg = delayed.ReplaceAllString(strings.TrimSuffix(msg, "\"\n"), "")
				if notes[msg] > 0 {
					notes[msg]--
					continue
				}
			}
			kept.Write(line)
		}
		logs[name] = kept.Bytes()
	}
}

func (s *Summary) fault(at, code string) {
	if len(s.Failures) >= 64 && s.Failures[code] == 0 {
		return
	}
	s.Failures[code]++
	s.Recent = append(s.Recent, issue{at, code})
	slices.SortStableFunc(s.Recent, func(a, b issue) int { return strings.Compare(b.At, a.At) })
	s.Recent = s.Recent[:min(len(s.Recent), 8)]
	s.Failure = s.Recent[0].Code
}

func (s *Summary) events(logs map[string][]byte) []sessionEvent {
	var history []sessionEvent
	s.Failures = map[string]int{}
	s.Recent = []issue{}
	var accepted bool
	var reconnect time.Time
	const utcStamp = "2006-01-02T15:04:05.000Z"
	// The PC can restart during an update. Only a prompt return to a connected page clears it.
	endReconnect := func(when time.Time, page string) {
		if reconnect.IsZero() {
			return
		}
		connected := page == "hs.window_check_pc" || page == "hs.window_stream" || page == "hs.aligned_title"
		if elapsed := when.Sub(reconnect); !connected || elapsed < 0 || elapsed > 2*time.Second {
			s.fault(reconnect.UTC().Format(utcStamp), "hs.window_reconnect")
		}
		reconnect = time.Time{}
	}
	for _, name := range []string{"pc/log.txt.old", "pc/log.txt", "headset/log.txt.old", "headset/log.txt"} {
		for line := range bytes.Lines(logs[name]) {
			raw := string(bytes.TrimSpace(line))
			var when time.Time
			var msg string
			fromHeadset := false
			if stamp, body, ok := strings.Cut(raw, headsetTag); ok {
				fromHeadset = true
				const localStamp = "2006-01-02 15:04:05.000"
				if len(stamp) == len(localStamp) {
					when, _ = time.ParseInLocation(localStamp, stamp, time.Local)
				} else {
					when, _ = time.Parse(localStamp+"Z07:00", stamp)
				}
				msg = body
			} else if stamp, body, ok := strings.Cut(raw, " msg="); ok {
				ts, _, _ := strings.Cut(strings.TrimPrefix(stamp, "time="), " ")
				when, _ = time.Parse(time.RFC3339Nano, ts)
				msg, _, _ = strings.Cut(strings.TrimPrefix(body, `"`), `"`)
				if strings.HasPrefix(msg, "headset: ") {
					fromHeadset = true
					msg = delayed.ReplaceAllString(strings.TrimPrefix(msg, "headset: "), "")
				}
			}
			if when.IsZero() {
				continue
			}
			at := when.UTC().Format(utcStamp)
			if !fromHeadset && strings.HasPrefix(msg, "steam_session ") {
				m := sessionLine.FindStringSubmatch(msg)
				if m == nil {
					continue
				}
				n, _ := strconv.Atoi(m[5])
				one, _ := strconv.Atoi(m[6])
				two, _ := strconv.Atoi(m[7])
				event := sessionEvent{At: at, Phase: m[1], runtimeState: runtimeState{
					Driver: m[2] == "true", Config: m[9], House: m[3] == "true", Ready: m[4] == "true",
					Stations: n, Gen1: one, Gen2: two, Streamer: m[8],
					SteamVRElevated: cmp.Or(m[10], "unknown"), AppElevated: cmp.Or(m[11], "unknown"),
				}}
				history = append(history, event)
				if len(history) > 32 {
					history = history[1:]
				}
				s.LastSession = &history[len(history)-1]
				continue
			}
			// A forwarded note can be delayed, repeated or missing. Count only originals.
			if fromHeadset && strings.HasPrefix(name, "headset/") {
				if s.HeadsetCounts == nil {
					s.HeadsetCounts = &headsetCounts{}
				}
				switch {
				case strings.HasPrefix(msg, "measurement begins "), strings.HasPrefix(msg, "measurement begins,"):
					s.HeadsetCounts.MeasurementStarts++
					accepted = false
				case msg == "measurement accepted", finishedMeasurement.MatchString(msg):
					// The PC list can arrive before or after the guide finishes.
					if !accepted {
						s.HeadsetCounts.MeasurementsAccepted++
						accepted = true
					}
				case msg == "recovery accepted":
					s.HeadsetCounts.RecoveriesAccepted++
				}
			}
			if msg == "previous run crashed" {
				if _, stamp, ok := strings.Cut(raw, " time_of_crash="); ok {
					if crashTime, err := time.Parse(time.RFC3339Nano, stamp); err == nil {
						s.fault(crashTime.UTC().Format(utcStamp), "pc.crash")
					}
				}
			}
			kind, value, _ := strings.Cut(msg, " ")
			code, _, _ := strings.Cut(value, " ")
			if kind == "shown" {
				code = strings.TrimPrefix(code, "page=")
			}
			if !diagnosticCode.MatchString(code) || fromHeadset != strings.HasPrefix(code, "hs.") {
				continue
			}
			switch kind {
			case "shown", "page", "panel":
				if strings.HasPrefix(code, "hs.") {
					s.HeadsetState = code
					if code == "hs.window_reconnect" {
						if reconnect.IsZero() {
							reconnect = when
						}
					} else {
						endReconnect(when, code)
					}
				} else {
					s.PCState = code
				}
				switch code {
				case "pc.steam_missing", "pc.driver_other", "pc.driver_missing", "pc.driver_disabled", "pc.headset_blocked", "pc.headset_app_unlinked", "pc.headset_busy", "pc.driver_hidden", "pc.driver_tap", "pc.driver_restart", "pc.repeat_failed", "pc.check_failed", "pc.floor_change", "pc.stream_lost", "pc.denied", "pc.conflict", "pc.moved", "pc.update_headset", "pc.update_pc", "pc.remeasure", "pc.no_stations",
					"hs.check_failed", "hs.broken", "hs.unsure", "hs.apart", "hs.camera_title", "hs.window_camera", "hs.window_unsynced", "hs.lost", "hs.moved_title", "hs.remeasure_title", "hs.one_station_title":
					s.fault(at, code)
				}
			case "fault":
				s.fault(at, code)
			case "update":
				if strings.HasPrefix(code, "hs.") {
					s.HeadsetUpdate = code
				} else {
					s.Update = code
				}
			}
		}
	}
	endReconnect(time.Time{}, "")
	return history
}
