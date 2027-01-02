package steamvr

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"time"
)

func consolePath(root string) string {
	if !filepath.IsAbs(root) {
		return ""
	}
	path := filepath.Join(root, "tools", "lighthouse", "bin", "win64", "lighthouse_console.exe")
	if info, err := os.Stat(path); err == nil && info.Mode().IsRegular() {
		return path
	}
	return ""
}

// Only a single receiver ID can follow /serial. Doorman IDs belong to OpenHouse.
func validReceiver(id string) bool {
	if len(id) == 0 || len(id) > 64 || strings.HasPrefix(strings.ToUpper(id), "OHDG-") {
		return false
	}
	for i, c := range id {
		if !(c >= '0' && c <= '9' || c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || i > 0 && (c == '-' || c == '_')) {
			return false
		}
	}
	return true
}

// A new OpenVR session can start before its predecessor's child exits.
// Do not queue a second process with an already checked slot.
var consoleBusy atomic.Bool

func runConsole(ctx context.Context, path, receiver string) bool {
	if path == "" || !validReceiver(receiver) || ctx.Err() != nil || !consoleBusy.CompareAndSwap(false, true) {
		return false
	}
	defer consoleBusy.Store(false)
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	return runTool(ctx, path, []string{"/serial", receiver, "poweroff"})
}
