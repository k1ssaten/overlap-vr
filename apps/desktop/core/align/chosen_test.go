package align

import (
	"bytes"
	"encoding/json"
	"maps"
	"os"
	"path/filepath"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	storage "github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

func checkPart(t *testing.T, a *Aligner, id, part string, chosen bool) {
	t.Helper()
	for _, d := range a.View().Things {
		if d.ID == id {
			if d.Part != part || d.Chosen != chosen {
				t.Fatalf("part %q (chosen %t), want %q (chosen %t)", d.Part, d.Chosen, part, chosen)
			}
			return
		}
	}
	t.Fatal("tracker missing from view")
}

func TestSetPartWhileWalking(t *testing.T) {
	b := newBench(t, 7)
	b.room.Pace()
	b.connect()
	b.run(1, nil)
	b.look()
	b.a.Hear(link.State{Awake: true, Floor: new(b.room.Floor())})
	b.run(16, nil)
	ids := map[string]string{}
	for _, d := range b.a.View().Things {
		if d.Kind == "tracker" {
			ids[d.Part] = d.ID
		}
	}
	left, right := ids[PartLeftFoot], ids[PartRightFoot]
	if left == "" || right == "" || ids[PartWaist] == "" {
		t.Fatal("walk did not identify all trackers")
	}
	if err := b.a.SetPart(left, PartRightFoot); err != nil {
		t.Fatal(err)
	}
	// The walk continually contradicts the choice. Both feet must stay pinned.
	b.run(60, func() {
		checkPart(t, b.a, left, PartRightFoot, true)
		checkPart(t, b.a, right, PartLeftFoot, true)
	})
	if err := b.a.SetPart(left, PartAuto); err != nil {
		t.Fatal(err)
	}
	// The released tracker cannot reclaim the other one's manual assignment.
	b.run(16, func() {
		checkPart(t, b.a, left, "", false)
		checkPart(t, b.a, right, PartLeftFoot, true)
	})
	if err := b.a.SetPart(right, PartAuto); err != nil {
		t.Fatal(err)
	}
	b.run(2, nil)
	checkPart(t, b.a, left, "", false)
	checkPart(t, b.a, right, "", false)
	b.run(10, nil)
	checkPart(t, b.a, left, PartLeftFoot, false)
	checkPart(t, b.a, right, PartRightFoot, false)
}

func TestSetPartAndRestart(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	legacy := struct {
		Parts map[string]string `json:"parts"`
	}{map[string]string{hashed("first"): PartLeftFoot, hashed("second"): PartRightFoot, hashed("third"): PartWaist}}
	raw, err := json.Marshal(legacy)
	if err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(path, raw, 0600); err != nil {
		t.Fatal(err)
	}
	open := func() *Aligner {
		a := New()
		a.Store, a.now = storage.Open(path), 10
		for _, id := range []string{"first", "second", "third", "fourth"} {
			a.frame.Devices = append(a.frame.Devices, vr.Device{Kind: vr.Tracker, Serial: id, Valid: true, T: a.now})
		}
		a.identifyTrackers()
		return a
	}
	a := open()
	checkPart(t, a, "first", PartLeftFoot, false)
	if err := a.SetPart("first", PartRightFoot); err != nil {
		t.Fatal(err)
	}
	a = open()
	checkPart(t, a, "first", PartRightFoot, true)
	checkPart(t, a, "second", PartLeftFoot, true)
	checkPart(t, a, "third", PartWaist, false)
	raw, err = os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{"first", "second", "third"} {
		if bytes.Contains(raw, []byte(id)) {
			t.Fatal("plain tracker ID on disk")
		}
	}
	legacy.Parts = nil
	if err := json.Unmarshal(raw, &legacy); err != nil || !maps.Equal(legacy.Parts, map[string]string{hashed("third"): PartWaist}) {
		t.Fatal("an old reader must see only the automatic assignments")
	}
	// A tracker without a label takes a manual part, then an automatic one.
	if err := a.SetPart("fourth", PartLeftFoot); err != nil {
		t.Fatal(err)
	}
	checkPart(t, a, "second", "", false)
	checkPart(t, a, "fourth", PartLeftFoot, true)
	if err := a.SetPart("fourth", PartWaist); err != nil {
		t.Fatal(err)
	}
	checkPart(t, a, "third", PartLeftFoot, true)
	checkPart(t, a, "fourth", PartWaist, true)
	for _, part := range []string{PartChest, PartLeftElbow, PartRightElbow, PartLeftKnee, PartRightKnee, PartAuto} {
		if err := a.SetPart("first", part); err != nil {
			t.Fatal(err)
		}
		a = open()
		checkPart(t, a, "first", part, part != PartAuto)
	}
}

func TestSetPartWithoutTracking(t *testing.T) {
	a := New()
	a.now, a.Store = 10, &store{}
	a.frame.Devices = []vr.Device{
		{Kind: vr.Tracker, Serial: "lost", T: 10},
		{Kind: vr.Tracker, Serial: "stale", Valid: true, T: 9},
		{Kind: vr.Tracker, Serial: "new"},
	}
	if err := a.SetPart("lost", PartLeftFoot); err != nil {
		t.Fatal(err)
	}
	if err := a.SetPart("stale", PartRightFoot); err != nil {
		t.Fatal(err)
	}
	if err := a.SetPart("lost", PartRightFoot); err != nil {
		t.Fatal(err)
	}
	checkPart(t, a, "lost", PartRightFoot, true)
	checkPart(t, a, "stale", PartLeftFoot, true)
	// A listed device can receive its first pose after the user names it.
	if err := a.SetPart("new", PartChest); err != nil {
		t.Fatal(err)
	}
	a.frame.Devices[2].T = a.now
	checkPart(t, a, "new", PartChest, true)
}

func TestSetPartRejectsUnavailableTrackers(t *testing.T) {
	a := New()
	s := &store{parts: map[string]string{hashed("online"): PartWaist}, chosen: map[string]string{hashed("offline"): PartChest}}
	a.now, a.Store = 10, s
	a.frame.Devices = []vr.Device{
		{Kind: vr.Tracker, Serial: "online", Valid: true, T: 10},
		{Kind: vr.Tracker, T: 10},
		{Kind: vr.Controller, Serial: "hand", Valid: true, T: 10},
		{Kind: vr.Station, Serial: "station", Valid: true, T: 10},
	}
	a.identifyTrackers()
	for _, id := range []string{"", "missing", "offline", "hand", "station"} {
		if a.SetPart(id, PartWaist) == nil {
			t.Error("accepted unavailable tracker")
		}
	}
	if a.SetPart("online", "head") == nil {
		t.Error("accepted unknown part")
	}
	checkPart(t, a, "online", PartWaist, false)
	if len(s.parts) != 1 || len(s.chosen) != 1 || s.chosen[hashed("offline")] != PartChest {
		t.Fatal("rejected request changed stored assignments")
	}
	// A remembered owner can be absent during a swap.
	if err := a.SetPart("online", PartChest); err != nil {
		t.Fatal(err)
	}
	checkPart(t, a, "online", PartChest, true)
	if s.chosen[hashed("offline")] != PartWaist {
		t.Fatal("lost the offline owner's new part")
	}
}

func TestSetPartFailedWrite(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	a := New()
	a.Store, a.now = storage.Open(path), 10
	a.frame.Devices = []vr.Device{{Kind: vr.Tracker, Serial: "one", Valid: true, T: 10}}
	if err := a.SetPart("one", PartChest); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(path, 0400); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(path, 0600)
	if err := a.SetPart("one", PartWaist); err == nil {
		t.Fatal("missing write error")
	}
	checkPart(t, a, "one", PartChest, true)
	_, chosen := a.Store.Parts()
	if chosen[hashed("one")] != PartChest {
		t.Fatal("failed choice can leak into a later save")
	}
}
