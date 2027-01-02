package setup

import (
	"os"
	"testing"
)

func TestMayJoin(t *testing.T) {
	if why := mayJoin(uint32(os.Getpid())); why != "" {
		t.Error("a process of the same rights is refused:", why)
	}
	// Windows protects its own process 4 from everybody, as it protects an elevated SteamVR from a normal app.
	if why := mayJoin(4); why != AccessDenied {
		t.Error("a protected process:", why)
	}
	if why := mayJoin(0); why != NoServer { // no program has this number
		t.Error("a process that has ended:", why)
	}
}
