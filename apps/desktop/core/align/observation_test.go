package align

import (
	"encoding/json"
	"slices"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

func TestSupplementalObservationChangesOnlyThePicture(t *testing.T) {
	b := aligned(t, 31)
	m := *b.a.answer
	m.Stations = slices.Clone(m.Stations)
	s := &m.Stations[1]
	s.Seen = 0
	b.a.Hear(m)
	b.run(1, nil)
	before := b.a.View()
	if before.Found != 1 {
		t.Fatal("the second place comes from the list")
	}
	for _, mark := range []string{"confirmed", "mismatched", ""} {
		wire := map[string]any{"t": "s", "room": m.Room, "revision": m.Revision, "awake": true}
		if mark != "" {
			wire[mark] = []string{s.ID, s.ID, "unknown"}
		}
		data, err := json.Marshal(wire)
		if err != nil {
			t.Fatal(err)
		}
		var state link.State
		if err := json.Unmarshal(data, &state); err != nil {
			t.Fatal(err)
		}
		b.a.Hear(state)
		v := b.a.View()
		want := 1
		if mark == "confirmed" {
			want++
		}
		if v.Found != want || b.a.answer.Stations[1].Seen != 0 || b.a.misplaced() != "" || v.Say != before.Say {
			t.Fatalf("%q: found %d, expected %d, placement %s", mark, v.Found, want, v.Say)
		}
		var shown bool
		for _, d := range v.Things {
			if d.ID == s.ID {
				shown = true
				if d.Misplaced != (mark == "mismatched") || d.Seen != (mark == "confirmed") {
					t.Fatalf("%q: seen=%t mismatch=%t", mark, d.Seen, d.Misplaced)
				}
			}
		}
		if !shown {
			t.Fatal("missing station in picture")
		}
	}
}
