package align

import (
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

// The user presses the button on the panel in SteamVR. The headset does the work, the PC only shows it.
func TestALookThatTheUserAsksFor(t *testing.T) {
	b := aligned(t, 7)
	asked := 0
	tell := b.a.Send
	b.a.Send = func(v any) {
		if m, ok := v.(link.Find); ok && m.T == "look" {
			asked++
		}
		tell(v)
	}
	hear := func(look *link.Look, step string) View {
		b.a.Hear(link.State{Room: b.a.room, Awake: true, Step: step, Look: look})
		b.run(.1, nil)
		return b.a.View()
	}

	if v := hear(nil, link.StepHold); v.CanLook || b.a.Look() == nil {
		t.Fatal("a look during a measurement")
	}
	if v := hear(nil, link.StepIdle); !v.CanLook || b.a.Look() != nil || asked != 1 {
		t.Fatalf("the headset was asked %d times", asked)
	}

	v := hear(&link.Look{On: true, Seen: 1}, link.StepQuiet)
	if !v.Look.On || v.Look.Seen != 1 || v.Look.Ended != "" {
		t.Fatalf("%+v while the headset looks", v.Look)
	}
	now := 0.0
	b.a.Hear(link.State{Room: b.a.room, Awake: true, Step: link.StepIdle, Checked: &now, Look: &link.Look{Seen: 1, Ended: link.LookDone}})
	b.run(1, nil)
	if v = b.a.View(); v.Look.On || v.Look.Ended != link.LookDone || v.CheckedS < .5 || v.CheckedS > 2 || v.Say != Aligned {
		t.Fatalf("%s, %+v, seen %.1f s ago", v.Say, v.Look, v.CheckedS)
	}
	b.run(lookShown, nil)
	if v = b.a.View(); v.Look != (link.Look{}) {
		t.Fatalf("%+v is still shown", v.Look)
	}
	// The same end again, as after each state message, is no news. After a new link it is none either.
	if v = hear(&link.Look{Seen: 1, Ended: link.LookDone}, link.StepIdle); v.Look != (link.Look{}) {
		t.Fatalf("%+v came back", v.Look)
	}
	b.a.Hear(link.Closed{})
	b.run(.1, nil)
	if v = b.a.View(); v.CanLook || v.CheckedS != -1 {
		t.Fatal("a look without a headset")
	}
}

// A search in the background opens the cameras for about a second at a time. A state that followed them changed five
// times in 15 s on a real headset, on the page and on the headset itself.
func TestTheStateStaysBetweenTwoLooks(t *testing.T) {
	for _, c := range []struct {
		name string
		set  func(b *bench)
		want Say
	}{
		{"SteamVR does not run", func(b *bench) { b.room.SetSteamVR(false) }, NoSteamVR},
		{"nobody streams", func(b *bench) { b.room.Hang(true) }, NoHead},
		{"the PC has the stations", func(*bench) {}, Slept},
	} {
		t.Run(c.name, func(t *testing.T) {
			b := newBench(t, 71)
			c.set(b)
			b.connect()
			state := link.State{Room: "world-1", Awake: true, Known: true}
			b.a.Hear(state)
			b.run(4, nil)
			b.seen = nil
			for range 5 {
				for _, step := range []string{link.StepQuiet, link.StepIdle} {
					state.Step = step
					b.a.Hear(state)
					b.run(1, func() {
						if !b.a.View().Recalls {
							t.Fatal("the headset still looks for the room")
						}
					})
				}
			}
			if len(b.seen) != 1 || b.seen[0] != c.want {
				t.Fatalf("%v, want %s all the time", b.seen, c.want)
			}

			// One station brings the whole room back.
			b.a.Hear(link.Answer{Room: "world-1", SD: .02, Stations: []link.Placed{{ID: "a", Q: geo.One, Seen: 14}, {ID: "b", Q: geo.One, P: geo.V3{3}}}})
			state.Locked = 1
			b.a.Hear(state)
			b.run(.1, nil)
			if v := b.a.View(); v.Recalls || v.Locked != 2 {
				t.Fatalf("after the look: %+v", v)
			}
		})
	}
	// A headset that knows no room, or that has given up, does not look for one.
	h := headsetInput{linked: true, state: link.State{Awake: true, Step: link.StepQuiet}}
	if h.recalls() {
		t.Fatal("looks for a room that it does not know")
	}
}
