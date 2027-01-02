package store

import (
	"errors"
	"os"
	"path/filepath"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

func TestWriteFailureDoesNotChangeTheNextRoomComparison(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	s := Open(path)
	s.Keep(link.Known{ID: "one", Key: "v3:" + link.NewSecret(32)})
	s.KeepRoom("one", "room")
	s.KeepLocal("one", "stream", true)
	base := room.Heights{ByStation: map[string]float64{"a": 2}}
	s.ReplaceHeights("one", base)
	if err := os.Chmod(path, 0400); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(path, 0600)
	if err := s.Forget("one"); !errors.Is(err, os.ErrPermission) {
		t.Fatalf("forget: %v", err)
	}
	failed := room.Heights{ByStation: map[string]float64{"a": 1.5}}
	for _, id := range []string{"one", "new"} {
		if old := s.ReplaceHeights(id, failed); len(old.ByStation) != 0 {
			t.Fatal("compared against an unsaved floor")
		}
	}
	if err := os.Chmod(path, 0600); err != nil {
		t.Fatal(err)
	}
	// An unrelated successful save must not make the failed writes permanent.
	s.KeepRoom("other", "elsewhere")
	saved := Open(path)
	if local, known := saved.Local("one", "stream"); !known || !local || saved.Room("one") != "room" || len(saved.Headsets()) != 1 {
		t.Fatal("partial removal after a failed forget")
	}
	if old := saved.ReplaceHeights("one", base); old.ByStation["a"] != 2 {
		t.Fatal("lost previous floor")
	}
	if old := saved.ReplaceHeights("new", base); len(old.ByStation) > 0 {
		t.Fatal("new headset inherited the failed measurement")
	}
}
