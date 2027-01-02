package store

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

func TestRecoverStateBeforeTheNextEdit(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	// Keep the path unreadable for the whole startup, even on systems without mandatory locks.
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	s := Open(path)
	edit := func(v *Settings) { v.Appearance = Dark }
	if _, _, err := s.UpdateSettings(edit); err == nil {
		t.Fatal("saved over an unreadable path")
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	old := Open(path)
	old.Keep(link.Known{ID: "first", Key: "v3:" + link.NewSecret(32)})
	if _, _, err := s.UpdateSettings(edit); err != nil {
		t.Fatal(err)
	}
	s.Keep(link.Known{ID: "second", Key: "v3:" + link.NewSecret(32)})
	saved := Open(path)
	if h := saved.Headsets(); saved.ID() != old.ID() || saved.Settings().Appearance != Dark || len(h) != 2 || h[0].ID != "second" || h[1].ID != "first" {
		t.Fatal("recovery lost the identity, a pairing or the new setting")
	}
}

func TestOnlyCurrentPairingsSurviveRestart(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	s := Open(path)
	s.Keep(link.Known{ID: "old", Key: "v2:" + link.NewSecret(32)})
	if _, _, err := s.UpdateSettings(func(v *Settings) { v.Appearance = Dark }); err != nil {
		t.Fatal(err)
	}
	fresh := Open(path)
	if len(fresh.Headsets()) != 0 || fresh.ID() != s.ID() || fresh.Settings().Appearance != Dark {
		t.Fatal("an obsolete pairing survived or the profile was reset")
	}
	paired := link.Known{ID: "new", Key: "v3:" + link.NewSecret(32)}
	fresh.Keep(paired)
	if got := Open(path).Headsets(); len(got) != 1 || got[0] != paired {
		t.Fatal("lost the new pairing")
	}
}
