package setup

import (
	"bytes"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

// ServerEvents tells the recent failures of SteamVR and reads a bounded tail of its log. Only times, fixed categories and
// the names of drivers and modules may leave this function.
func (s SteamVR) ServerEvents() []byte {
	var failures []byte
	if local := os.Getenv("LOCALAPPDATA"); local != "" {
		failures = crashes(filepath.Join(local, "CrashDumps"), time.Now())
	}
	return append(failures, s.serverLog()...)
}

func (s SteamVR) serverLog() []byte {
	for _, dir := range s.list("log") {
		path := filepath.Join(dir, "vrserver.txt")
		stat, err := os.Lstat(path)
		if err != nil || !stat.Mode().IsRegular() {
			continue
		}
		f, err := os.Open(path)
		if err != nil {
			continue
		}
		tail, err := io.ReadAll(io.NewSectionReader(f, max(0, stat.Size()-(1<<20)), 1<<20))
		f.Close()
		if err == nil {
			return serverEvents(tail)
		}
	}
	return nil
}

// The names stand in the manifests of the drivers, not in free text.
var loadedDriver = regexp.MustCompile(`\bloaded server driver ([a-z0-9_.-]{1,40}) \(`)
var skippedDriver = regexp.MustCompile(`\bnot loading driver ([a-z0-9_.-]{1,40}) because it (is disabled|was blocked)`)
var driverHook = regexp.MustCompile(`- ([a-z0-9_.-]{1,40}): enabled hook for (ivr[a-z0-9_]{1,40})`)
var nativeFault = regexp.MustCompile(`\bexception [0-9a-f]{8}\b`)
var serverTime = regexp.MustCompile(`\b(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]\b`)

func serverEvents(tail []byte) []byte {
	var lines []string
	for line := range bytes.Lines(tail) {
		if len(line) > 8192 {
			continue
		}
		text := strings.ToLower(string(line))
		has := func(part string) bool { return strings.Contains(text, part) }
		event := ""
		loaded, skipped, hook := loadedDriver.FindStringSubmatch(text), skippedDriver.FindStringSubmatch(text), driverHook.FindStringSubmatch(text)
		switch {
		case nativeFault.MatchString(text) || has("unhandled exception") || has("fatal error") || has("crash dump"):
			event = "server.crash_signal"
		case has("[vrserver] graceful exit"):
			event = "server.ended"
		case has("using safe mode"):
			event = "server.safe_mode"
		case loaded != nil:
			event = "driver." + loaded[1] + ".loaded"
		case skipped != nil:
			event = "driver." + skipped[1] + map[string]string{"is disabled": ".disabled", "was blocked": ".blocked"}[skipped[2]]
		case hook != nil:
			event = "driver." + hook[1] + ".hook." + hook[2]
		case has("load") && has("driver") && (has("fail") || has("unable") || has("could not")):
			event = "driver." + DriverCategory(text) + ".load_failed"
		case has("base station") || has("basestation") || has("tracking reference"):
			event = "station.mentioned"
			if has("lost") || has("disconnect") {
				event = "station.lost"
			} else if has("found") || has("connected") {
				event = "station.found"
			}
		}
		if event != "" {
			stamp := serverTime.FindString(text)
			if stamp == "" {
				stamp = "unknown"
			}
			lines = append(lines, fmt.Sprintf("%s %s\n", stamp, event))
		}
	}
	return []byte(strings.Join(lines[max(0, len(lines)-300):], ""))
}

// DriverCategory keeps free-form add-on names and server log text out of diagnostics.
func DriverCategory(text string) string {
	lower := strings.ToLower(text)
	if strings.Contains(lower, "space calibrator") {
		return "spacecalibrator"
	}
	for _, known := range []string{"spacecalibrator", Name, "lhsync", "lighthouse", "openvr-inputemulator"} {
		if strings.Contains(lower, known) {
			return known
		}
	}
	return "other"
}
