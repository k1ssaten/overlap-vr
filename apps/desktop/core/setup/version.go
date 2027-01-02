package setup

import (
	"io"
	"os"
	"path/filepath"
	"regexp"
)

// Version reads just the server startup banner. Never copy the SteamVR log.
func (s SteamVR) Version() string {
	banner := regexp.MustCompile(`(?i)\b(?:vrserver(?:\.exe)?[ (]+|steamvr (?:version )?|lighthouse: version )v?([0-9]{1,2}\.[0-9]{1,3}\.[0-9]{1,4})(?:[^.0-9]|$)`)
	for _, dir := range s.list("log") {
		file, err := os.Open(filepath.Join(dir, "vrserver.txt"))
		if err != nil {
			continue
		}
		data, _ := io.ReadAll(io.LimitReader(file, 128<<10))
		file.Close()
		if m := banner.FindSubmatch(data); m != nil {
			return string(m[1])
		}
	}
	return ""
}
