//go:build !windows

package steamvr

import (
	"context"
	"os/exec"
)

// No live OpenVR session on these platforms. Tests use a local stand-in.
func runTool(ctx context.Context, path string, args []string) bool {
	return exec.CommandContext(ctx, path, args...).Run() == nil
}
