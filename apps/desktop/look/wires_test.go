package look

import (
	"fmt"
	"slices"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// stationsAt is a state with stations at other places. The headset has not seen the unseen ones.
func stationsAt(st engine.Status, places []geo.V3, unseen ...int) engine.Status {
	things := slices.DeleteFunc(slices.Clone(st.View.Things), func(t align.Thing) bool { return t.Kind == "station" })
	for i, p := range places {
		at := align.Pose{P: p, Q: geo.One}
		things = append(things, align.Thing{
			ID: fmt.Sprintf("LHB-%d", i+1), Kind: "station", Generation: 2, Channel: i + 1, Valid: true,
			Headset: &at, SteamVR: &at, Seen: !slices.Contains(unseen, i),
		})
	}
	st.View.Things = things
	return st
}

var corners = []geo.V3{{2, 2.2, -1.8}, {-2, 2.3, 1.8}, {-2, 2.2, -1.8}, {2, 2.1, 1.8}, {.1, 2.6, -1.9}}

// strung is what the picture has of the wires, as "1-2 2-3*". The star means a wire to a station that was not seen.
func strung(m *Room) string {
	var out []string
	for _, w := range m.trace.wires {
		a, b := w.a[4:], w.b[4:]
		if a > b {
			a, b = b, a
		}
		out = append(out, a+"-"+b+pick(w.now < 1, "*", ""))
	}
	slices.Sort(out)
	return fmt.Sprint(out)
}

func TestWires(t *testing.T) {
	st := frame(t, "ceiling/settled").Status
	apart := st
	apart.View.Rough = true
	for _, c := range []struct {
		what string
		st   engine.Status
		want string
	}{
		{"one", stationsAt(st, corners[:1]), "[]"},
		{"two", stationsAt(st, corners[:2]), "[1-2]"},
		{"three", stationsAt(st, corners[:3]), "[1-2 1-3 2-3]"},
		{"four, no diagonal", stationsAt(st, corners[:4]), "[1-3 1-4 2-3 2-4]"},
		{"five", stationsAt(st, corners), "[1-4 1-5 2-3 2-4 3-5]"},
		{"unseen", stationsAt(st, corners[:4], 3), "[1-3 1-4* 2-3 2-4*]"},
		{"in one row", stationsAt(st, []geo.V3{{2, 2.2, -2}, {-2, 2.2, -1.9}, {.2, 2.5, -1.7}}), "[1-3 2-3]"},
		{"not synced", stationsAt(apart, corners[:4]), "[]"},
	} {
		p := play(words.English, 980, 660, true)
		p.win.room.trace = &trace{}
		card := NewCard(words.English)
		card.room.trace = &trace{}
		p.show(stories.Frame{Status: c.st})
		card.Show(c.st)
		for now := time.Unix(1_000_000, 0); card.Step(now) != Same; now = now.Add(16 * time.Millisecond) {
			ui.RenderDraw(CardWidth, CardHeight, .2, card.Draw)
		}
		if got := strung(p.win.room); got != c.want {
			t.Errorf("%s: the window has %s, want %s", c.what, got, c.want)
		}
		if got := strung(card.room); got != c.want {
			t.Errorf("%s: the card has %s, want %s", c.what, got, c.want)
		}
		p.Close()
	}
}

// TestWireChange: a station that comes or goes changes only the wires beside it, and all comes to rest.
func TestWireChange(t *testing.T) {
	p := play(words.English, 980, 660, true)
	defer p.Close()
	m := p.win.room
	m.trace = &trace{}
	st := frame(t, "ceiling/settled").Status
	p.show(stories.Frame{Status: stationsAt(st, corners[:4])})
	four := []geo.V3{corners[0], corners[1], corners[2], corners[3]}
	for _, c := range []struct {
		places []geo.V3
		want   string
	}{
		{corners, "[1-4 1-5 2-3 2-4 3-5]"},
		{four, "[1-3 1-4 2-3 2-4]"},
	} {
		p.win.Show(stationsAt(st, c.places))
		for i := range 30 {
			p.Frame()
			steady := 0
			for _, w := range m.trace.wires {
				if w.on && w.now == 1 {
					steady++
				}
			}
			if i < 10 && steady < 3 {
				t.Fatalf("%d wires have stayed", steady)
			}
		}
		p.Advance(2 * time.Second)
		if got := strung(m); got != c.want {
			t.Errorf("%s, want %s", got, c.want)
		}
		was := p.Stats().Frames
		if p.Advance(time.Second); p.Stats().Frames != was {
			t.Error("it does not come to rest")
		}
	}
}
