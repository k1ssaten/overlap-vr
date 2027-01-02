package align

import (
	"maps"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

// The headset has found the stations in the other order than SteamVR lists them.
func TestNumbersOfTheHeadset(t *testing.T) {
	b := newBench(t, 41)
	b.connect()
	b.run(3, nil)
	answer := b.room.Answer(*b.layout)
	first, second := answer.Stations[1], answer.Stations[0]
	place := func(s link.Placed, n int) link.Placed { return link.Placed{P: s.P, Q: s.Q, N: n} }
	numbers := func() map[string]int {
		out := map[string]int{}
		for _, x := range b.a.View().Things {
			if x.Kind == "station" && x.Headset != nil {
				out[x.ID] = x.Number
			}
		}
		return out
	}
	// The one that was found first is the second one to be complete.
	b.a.Hear(link.State{Awake: true, Room: answer.Room, Step: link.StepHold, Locked: 1, Places: []link.Placed{place(second, 2)}})
	b.run(.2, nil)
	if got := numbers(); !maps.Equal(got, map[string]int{"seen 1": 2}) {
		t.Fatalf("before the answer: %v", got)
	}
	b.a.Hear(link.State{Awake: true, Room: answer.Room, Step: link.StepDone, Locked: 2, Places: []link.Placed{place(second, 2), place(first, 1)}})
	b.a.Hear(answer)
	b.run(3, nil)
	want := map[string]int{first.ID: 1, second.ID: 2}
	if got := numbers(); !maps.Equal(got, want) || !maps.Equal(b.store.numbers, map[string]int{hashed(first.ID): 1, hashed(second.ID): 2}) {
		t.Fatalf("%v, stored %v, want %v", got, b.store.numbers, want)
	}
	stations := b.a.SteamStations()
	for _, d := range b.a.View().Things {
		if d.Kind == "station" {
			if st := stations[d.ID]; st.Number != want[d.ID] || st.Channel != d.Channel || st.Generation != d.Generation {
				t.Fatalf("power controls disagree with the picture: %+v, %+v", st, d)
			}
		}
	}
	// They stay when the headset forgets its places, and after a start of the app.
	b.a.Hear(link.State{Awake: true, Room: answer.Room, Step: link.StepIdle})
	b.run(1, nil)
	if got := numbers(); !maps.Equal(got, want) {
		t.Fatalf("after the visit: %v", got)
	}
	b.start()
	b.connect()
	b.run(3, nil)
	b.look()
	b.run(3, nil)
	if got := numbers(); !maps.Equal(got, want) {
		t.Fatalf("after a start: %v", got)
	}
	// The next visit begins with the other one.
	b.a.Hear(link.State{Awake: true, Room: answer.Room, Step: link.StepHold, Locked: 1, Places: []link.Placed{place(second, 1)}})
	b.run(1, nil)
	if got := numbers(); got[second.ID] != 1 || got[first.ID] == 1 {
		t.Fatalf("in the next visit: %v", got)
	}
}
