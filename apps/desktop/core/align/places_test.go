package align

import (
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

func TestRestoredPlacesWithoutSteamVR(t *testing.T) {
	b := newBench(t, 32)
	b.room.SetSteamVR(false)
	b.connect()
	b.run(.3, nil)
	state := link.State{
		Awake: true, Room: b.a.room, Step: link.StepIdle, Locked: 2,
		Places: []link.Placed{{P: geo.V3{-1, 2, 1}, Q: geo.One, N: 2}, {P: geo.V3{1, 2, 1}, Q: geo.One, N: 1}},
	}
	show := func(start string) {
		t.Helper()
		b.a.Hear(state)
		b.run(.2, nil)
		v := b.a.View()
		if v.Found != 2 || len(v.Things) != 2 || v.Hold.On || v.Say != NoSteamVR || b.a.answer != nil {
			t.Fatalf("%s: expected only the headset's two stations", start)
		}
		for i, d := range v.Things {
			if d.Kind != "station" || !d.Seen || d.Headset == nil || d.SteamVR != nil || d.Number != state.Places[i].N || d.Headset.P[0] != state.Places[i].P[0] {
				t.Fatalf("%s: station %d is not in the headset picture", start, i)
			}
		}
	}
	show("recovered")
	b.start()
	b.connect()
	show("PC started later")
	// A new head batch can arrive before the state of the new room.
	b.a.Hear(link.Heads{Room: "other"})
	if v := b.a.View(); len(v.Things) != 0 || v.Locked != 0 || v.Found != 0 {
		t.Error("positions survived a change of room")
	}
}

func TestRestoredPlacesAfterSteamVRCloses(t *testing.T) {
	b := aligned(t, 32)
	answer := b.room.Answer(*b.layout)
	answer.Revision = 1
	b.a.Hear(answer)
	b.room.SetSteamVR(false)
	b.run(1, nil)
	// The answer stays available for a restart. The picture follows only the current state.
	state := link.State{Room: answer.Room, Awake: true, Step: link.StepIdle, Revision: 1, Locked: 2, Places: answer.Stations}
	b.a.Hear(state)
	if v := b.a.View(); v.Say != NoSteamVR || v.Hold.On || len(v.Things) != 2 || v.Things[0].SteamVR != nil || v.Things[0].Headset == nil {
		t.Fatal("closing SteamVR lost the measured stations or retained an alignment")
	}
	// A removal withdraws the answer before reporting the surviving station.
	b.a.Hear(link.Answer{Room: answer.Room, Revision: 2})
	b.a.Hear(state)
	if v := b.a.View(); v.Found != 0 || v.Locked != 0 || len(v.Things) != 0 {
		t.Error("a removed station was still visible after withdrawal")
	}
	state.Revision, state.Locked, state.Places = 2, 1, state.Places[:1]
	b.a.Hear(state)
	if v := b.a.View(); v.Found != 1 || len(v.Things) != 1 || v.Things[0].ID != state.Places[0].ID {
		t.Fatal("the surviving station did not replace the old pair")
	}
	// If state wins the race, the withdrawal must leave the current preview intact.
	state.Revision = 3
	b.a.Hear(state)
	b.a.Hear(link.Answer{Room: answer.Room, Revision: 3})
	if v := b.a.View(); v.Found != 1 || len(v.Things) != 1 {
		t.Fatal("withdrawal cleared places from the same revision")
	}
}

// A SteamVR order can still be undecided when the session ends. With no devices left the
// empty set of guesses must not replace the headset picture in the window.
func TestRestoredPlacesWithoutAnOrder(t *testing.T) {
	b := inAlikeRoom(t, 2, 2, 1, 1, nil)
	b.run(.6, nil)
	if b.a.View().Open == nil {
		t.Fatal("expected two orders")
	}
	places := b.a.answer.Stations
	b.room.SetSteamVR(false)
	b.run(1, nil)
	b.a.Hear(link.State{Awake: true, Room: b.a.room, Step: link.StepIdle, Locked: 2, Places: places})
	if v := b.a.View(); v.Open != nil || len(v.Things) != 2 {
		t.Fatal("orders of a closed session hid the headset picture")
	}
}
