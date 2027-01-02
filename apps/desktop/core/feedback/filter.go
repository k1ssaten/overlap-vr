package feedback

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"unicode/utf8"
)

// Build the filters only for the duration of an export.
type filter struct {
	sensitive, address, fieldChars *regexp.Regexp
	numbersRow, version            *regexp.Regexp
	logLine, roomID                *regexp.Regexp
	goFrame, goFunc, androidFrame  *regexp.Regexp
}

func newFilter(serials []string) filter {
	host, _ := os.Hostname()
	home, _ := os.UserHomeDir()
	private := []string{
		`\\|[a-z]:/|/(users|home|data|storage|sdcard)/`,
		`\.(png|jpg|jpeg|bmp|gif|webp|heic)\b|\b(state\.json|memory\.json|room\.bin|vrserver\.txt)\b`,
		`\b(ipv?[46]?|host(name)?|computer(name)?|username|user name|pc name|serial( number)?|s/n|sn|key|secret|token|password|pairing code)\b`,
		`\b(LHB|LHR|HTC|VIVE|HMD|WVR|DESKTOP|LAPTOP)[_-]|[0-9a-f]{16,}|[a-z0-9+/]{42,}={0,2}`,
		`\b[a-z0-9]*[a-z][0-9]{6,}[a-z0-9]*\b|[[:cntrl:]]`,
	}
	for _, v := range append([]string{host, os.Getenv("COMPUTERNAME"), os.Getenv("USERNAME"), os.Getenv("USER"), filepath.Base(home)}, serials...) {
		if v != "" && v != "." && v != "/" && utf8.ValidString(v) {
			private = append(private, `(?:^|[^\pL\pN])`+regexp.QuoteMeta(v)+`(?:$|[^\pL\pN])`)
		}
	}
	return filter{
		sensitive:    regexp.MustCompile("(?i)" + strings.Join(private, "|")),
		address:      regexp.MustCompile(`(?i)(?:[0-9]{1,3}\.){3}[0-9]{1,3}|(?:[0-9a-f]{0,4}:){2,}[0-9a-f:]*:[0-9a-f:]*|::[0-9a-f]*`),
		fieldChars:   regexp.MustCompile(`^[\pL\pN +_.()@,-]{1,160}$`),
		numbersRow:   regexp.MustCompile(`^[FLTARO] [-+0-9.eE ;]+$`),
		version:      regexp.MustCompile(`^# [0-9]+\.[0-9]+\.[0-9]+[a-z]? [a-zA-Z0-9 _+.,@()-]{1,192}$`),
		logLine:      regexp.MustCompile(`^(time=[0-9TZ.+:-]+ level=(INFO|ERROR|WARN|DEBUG) msg=|[0-9-]{10} [0-9:.]{12}(?:Z|[+-][0-9]{2}:[0-9]{2})? Overlap: )`),
		roomID:       regexp.MustCompile(`\b[0-9a-f]{16}-([0-9]+)\b`),
		goFrame:      regexp.MustCompile(`^\s+.*[\\/]([\w.-]+\.go:[0-9]+)(?: \+0x[0-9a-f]+)?.*$`),
		goFunc:       regexp.MustCompile(`^(?:github\.com/k1ssaten/overlap-vr/apps/desktop/)?([a-zA-Z0-9_.*()\[\]-]+\.[\w]+)\(.*\)$`),
		androidFrame: regexp.MustCompile(`^(?:[0-9TZ.:+-]+ (?:main|pose|anchors)(?: native| ANR)?|(?:at )?[\w.$<>]+(?:\([\w.$ :+-]*\))?|pc [0-9a-f]+ [\w.+-]+|trace unavailable)$`),
	}
}

func (f filter) safe(s string) bool {
	return !f.sensitive.MatchString(s) && !f.address.MatchString(s)
}

func (f filter) field(s string) string {
	if f.fieldChars.MatchString(s) && f.safe(s) {
		return s
	}
	return ""
}

// Match the entire final attribute. Even a known error can be wrapped with a path or a name.
func knownError(value string) bool {
	switch value {
	case "pc.driver_incomplete", "pc.log_unavailable", "<nil>", "no-bluetooth", "bluetooth-off", "denied", "not-found", "scan",
		"ambiguous", "unconfirmed", "timeout", "communication", "no-stations",
		`"SteamVR was not found"`, `"SteamVR is in use"`, `"SteamVR has ended"`,
		`"the driver does not run"`, `"the driver has another version"`,
		`"no packaged SteamVR driver"`, `"the packaged SteamVR driver is incomplete"`,
		`"exit SteamVR before replacing this driver"`, `"exit SteamVR before enabling the driver"`,
		`"exit SteamVR before removing the driver"`, `"the driver folder belongs to another installation"`,
		`"another Overlap driver is registered. Remove the old registration and try again"`,
		`"invalid SteamVR driver settings"`, `"invalid external_drivers list"`,
		`"SteamVR changed the file during the update"`, `"the headset cannot look for the stations now"`:
		return true
	}
	return openError.MatchString(value)
}

// The number of OpenVR alone tells why SteamVR did not take the card.
var openError = regexp.MustCompile(`^"SteamVR does not answer: [0-9]{1,4}"$`)

// Trace writes only numeric rows and these fixed comments. Do not rewrite a measurement.
func (f filter) numbers(raw []byte) bool {
	if len(raw) == 0 || !utf8.Valid(raw) {
		return false
	}
	rows := 0
	for line := range bytes.Lines(raw) {
		line = bytes.TrimSuffix(line, []byte("\n"))
		if len(line) > 32768 || len(line) == 0 {
			return false
		}
		if line[0] != '#' {
			if !f.numbersRow.Match(line) || f.address.Match(line) || bytes.Contains(line, []byte("..")) {
				return false
			}
			for token := range bytes.FieldsSeq(line) {
				if len(token) > 24 {
					return false
				}
			}
			rows++
			continue
		}
		switch string(line) {
		case "# F picture, pose (s, m, turn w x y z, m/s, rad/s), score, points",
			"# L lens of the answer: 33 numbers, size bias, skew (s), see Rig",
			"# T station of the list, from the first one: place, turn w x y z",
			"# A cost, readings, left out, answer of the solver",
			"# R station picture shape, pose",
			"# O eye, points of the shape (m), seen at, across, spread (px)",
			"# Last fit before the restart. No current fit.":
		default:
			if !f.version.Match(line) || !f.safe(string(line)) {
				return false
			}
		}
	}
	return rows > 0
}

func (f filter) text(name string, raw []byte) []byte {
	var out bytes.Buffer
	omitted := 0
	for line := range bytes.Lines(raw) {
		if len(line) > 8192 || !utf8.Valid(line) {
			omitted++
			continue
		}
		s := strings.TrimRight(string(line), "\r\n")
		switch {
		case strings.HasPrefix(name, "log."):
			prefix := f.logLine.FindString(s)
			if prefix == "" {
				omitted++
				continue
			}
			// The logger escapes a quote. Only a path has another backslash.
			s = strings.ReplaceAll(s, `\"`, `'`)
			s = f.roomID.ReplaceAllString(s, "room-$1")
			if before, value, ok := strings.Cut(s, " error="); ok && !knownError(value) {
				s = before + " error=[omitted]"
			}
		case strings.HasPrefix(name, "crash.txt"):
			// Panic messages, arguments and paths can all contain user data.
			switch {
			case strings.HasPrefix(s, "panic:"):
				s = "panic"
			case strings.HasPrefix(s, "fatal error:"):
				s = "fatal error"
			default:
				if m := f.goFrame.FindStringSubmatch(s); m != nil {
					s = m[1]
				} else if m := f.goFunc.FindStringSubmatch(s); m != nil {
					s = m[1]
				} else {
					continue
				}
			}
		default:
			s = strings.TrimSpace(s)
			if !f.androidFrame.MatchString(s) {
				continue
			}
		}
		if !f.safe(s) {
			omitted++
			continue
		}
		out.WriteString(s)
		out.WriteByte('\n')
	}
	// A missing line must not look like something that did not happen.
	if omitted > 0 && strings.HasPrefix(name, "log.") {
		fmt.Fprintf(&out, "# %d lines left out\n", omitted)
	}
	return out.Bytes()
}
