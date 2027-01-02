package align

import (
	"math"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	storage "github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
)

func TestFloorChangeBetweenSessions(t *testing.T) {
	b := newBench(t, 29)
	b.room.Ceiling()
	path := filepath.Join(t.TempDir(), "state.json")
	run := func(headset string, rise float64, want int) {
		t.Helper()
		if b.a.runtime != nil {
			b.room.SetSteamVR(false)
			b.run(.02, nil)
			if b.a.View().FloorChangeCM != 0 {
				t.Fatal("floor note outlived SteamVR")
			}
			b.room.SetSteamVR(true)
			b.start()
		}
		b.room.RecenterBy(geo.Move{Q: geo.Yaw(.31), P: geo.V3{0, -rise}})
		b.a.Store = storage.Open(path)
		notes := 0
		b.a.Log = func(line string) {
			if strings.Contains(line, "floor change") {
				notes++
			}
		}
		b.a.Hear(link.Connected{Hello: link.Hello{ID: headset, Model: "model"}})
		b.run(4, nil)
		b.look()
		b.run(10, nil)
		b.want(Aligned, 6)
		v := b.a.View()
		if math.Abs(float64(v.FloorChangeCM-want)) > 1 || (want == 0 && notes != 0) || (want != 0 && notes != 1) || !v.Hold.On {
			t.Fatalf("rise %.2f m: got %d cm, %d notes, hold %t; expected %d cm", rise, v.FloorChangeCM, notes, v.Hold.On, want)
		}
	}
	run("one", 0, 0)
	run("two", .61, 0) // Same model and stations. This headset has no reference yet.
	run("one", 0, 61)
	run("one", 0, 0)
	run("one", -.61, -61)
	run("one", .05, 0)
	b.room.PushStation(0, geo.V3{0, .15})
	run("one", 0, 0)
	b.room.PushStation(1, geo.V3{.35})
	run("one", .3, 0) // Different spacing, even though both heights have changed together.
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	for _, s := range b.layout.Stations {
		if strings.Contains(string(raw), s.ID) {
			t.Fatal("stored a station serial number")
		}
	}
}

func TestProvisionalAndUncertainHeightsAreNotRecorded(t *testing.T) {
	b, r, answer := startingWithOne(t, .8)
	path := filepath.Join(t.TempDir(), "state.json")
	b.a.Store = storage.Open(path)
	b.a.Hear(answer)
	b.run(5, nil)
	b.want(Second, 60)
	r.one = false
	b.a.Hear(link.State{Awake: true, SD: .04})
	b.run(6, nil)
	if len(b.a.Store.Heights(b.a.headset.ID).ByStation) != 0 {
		t.Fatal("recorded uncertain station heights")
	}
	b.a.Hear(link.State{Awake: true})
	b.run(4, nil)
	b.want(Aligned, 6)
	if len(b.a.Store.Heights(b.a.headset.ID).ByStation) != 2 || b.a.View().FloorChangeCM != 0 {
		t.Fatal("first good alignment must establish a reference quietly")
	}
}

func TestHeadsetFloorAfterRepeatedWake(t *testing.T) {
	b := newBench(t, 29)
	b.room.Stage("floor")
	path := filepath.Join(t.TempDir(), "state.json")
	b.a.Store = storage.Open(path)
	notes := 0
	b.a.Log = func(line string) {
		if strings.Contains(line, "floor change") {
			notes++
		}
	}
	b.connect()
	b.run(2, nil)
	b.look()
	tell := func(floor float64) {
		b.a.Hear(link.State{Room: b.a.room, Awake: true, Floor: &floor})
	}
	check := func(cm, count int) {
		t.Helper()
		b.want(Aligned, 6)
		v := b.a.View()
		if math.Abs(float64(v.FloorChangeCM-cm)) > 1 || v.FloorComparedToHeadset != (cm != 0) || notes != count || !v.Hold.On {
			t.Fatalf("want %d cm, %d notes; got %d cm, headset %t, %d notes, hold %t", cm, count, v.FloorChangeCM, v.FloorComparedToHeadset, notes, v.Hold.On)
		}
	}
	tell(b.room.Floor())
	b.run(10, nil)
	check(0, 0)
	base := storage.Open(path).Heights("hs")
	if len(base.ByStation) != 2 {
		t.Fatal("no reference for the two fixed mounts")
	}
	for i, drop := range []float64{.97, .99} {
		b.room.Sleep()
		b.a.Hear(link.State{Awake: false})
		b.run(3, nil)
		b.room.Wake()
		b.room.Stage("floor")
		b.room.RecenterBy(geo.Move{Q: geo.One, P: geo.V3{0, drop}})
		b.a.Hear(link.State{Awake: true})
		b.run(2, nil)
		b.look()
		tell(b.room.Floor())
		b.run(10, nil)
		check(-int(math.Round(100*drop)), i+1)
		if got := storage.Open(path).Heights("hs"); !sameHeights(base, got) || got.PendingCM != 0 {
			t.Fatal("the anomalous stream replaced the reference")
		}
		b.room.Stream(false)
		b.run(1.2, nil)
		b.want(NoHead, 6)
		b.room.Stream(true)
		b.run(5, nil)
		check(-int(math.Round(100*drop)), i+1)
		b.room.RecenterBy(geo.Move{Q: geo.One, P: geo.V3{0, -drop}})
		b.run(10, nil)
		check(0, i+1)
	}
}

func TestMeasuredFloorOverridesHistory(t *testing.T) {
	b := newBench(t, 41)
	b.room.Stage("floor")
	b.a.Store = storage.Open(filepath.Join(t.TempDir(), "state.json"))
	b.connect()
	b.run(2, nil)
	b.look()
	set := func(floor *float64, want int) {
		t.Helper()
		b.a.Hear(link.State{Room: b.a.room, Awake: true, Floor: floor})
		b.run(8, nil)
		b.want(Aligned, 6)
		if v := b.a.View(); v.FloorChangeCM != want || v.FloorComparedToHeadset != (want != 0) {
			t.Fatalf("got %d cm, headset %t; want %d cm", v.FloorChangeCM, v.FloorComparedToHeadset, want)
		}
	}
	floor := b.room.Floor()
	set(new(floor-.153), 15) // No earlier alignment on this PC.
	if len(b.a.Store.Heights("hs").ByStation) != 0 {
		t.Fatal("an incorrect first stream became the reference")
	}
	set(new(floor+.022), 0)
	base := b.a.Store.Heights("hs")
	b.room.RecenterBy(geo.Move{Q: geo.One, P: geo.V3{0, -.3}})
	set(&floor, 30)
	set(new(floor+.3), 0) // The user raised both floors.
	if floorChange(base, b.a.Store.Heights("hs")) != 30 {
		t.Fatal("the agreed floor did not become the new reference")
	}
	set(nil, 0)
}

func TestFloorWithoutHeadsetNeedsAnIndependentStream(t *testing.T) {
	b := newBench(t, 41)
	b.room.Stage("floor")
	path := filepath.Join(t.TempDir(), "state.json")
	open := func(want int) {
		t.Helper()
		b.start()
		b.a.Store = storage.Open(path)
		b.connect()
		b.run(3, nil)
		b.look()
		b.run(8, nil)
		b.want(Aligned, 6)
		if v := b.a.View(); v.FloorChangeCM != want || v.FloorComparedToHeadset {
			t.Fatalf("got %d cm, headset %t; want %d cm from history", v.FloorChangeCM, v.FloorComparedToHeadset, want)
		}
	}
	open(0)
	base := b.a.Store.Heights("hs")
	shift := func(y float64) { b.room.RecenterBy(geo.Move{Q: geo.One, P: geo.V3{0, y}}) }
	shift(.97)
	open(-97)
	open(-97) // Closing the window and starting the app again cannot confirm the floor.
	if got := storage.Open(path).Heights("hs"); !sameHeights(got, base) || got.PendingCM != -97 {
		t.Fatal("the first stream replaced the reference")
	}
	shift(-.97)
	b.run(10, nil)
	if got := b.a.Store.Heights("hs"); b.a.View().FloorChangeCM != 0 || got.PendingCM != 0 || !sameHeights(got, base) {
		t.Fatal("return to the original floor did not cancel the pending change")
	}
	shift(.97)
	open(-97)
	// A late headset measurement contradicts the candidate. It must not count in the next session.
	b.a.Hear(link.State{Room: b.a.room, Awake: true, Floor: new(b.room.Floor())})
	b.run(2, nil)
	if v := b.a.View(); v.FloorChangeCM != -97 || !v.FloorComparedToHeadset || b.a.Store.Heights("hs").PendingCM != 0 {
		t.Fatal("the measured floor did not supersede the candidate")
	}
	restart := func() {
		b.room.SetSteamVR(false)
		b.run(.04, nil)
		b.room.SetSteamVR(true)
	}
	restart()
	open(-97)
	restart()
	shift(.02)
	open(0)
	if got := storage.Open(path).Heights("hs"); got.PendingCM != 0 || floorChange(base, got) != -99 {
		t.Fatal("a second independent stream did not confirm the new floor")
	}
}

func TestFloorWriteFailureIsNotRetriedEverySecond(t *testing.T) {
	b := newBench(t, 53)
	path := filepath.Join(t.TempDir(), "state.json")
	st := storage.Open(path)
	b.a.Store = st
	b.connect()
	b.run(2, nil)
	b.look()
	if err := os.Chmod(path, 0400); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(path, 0600)
	failures := 0
	st.Failed = func(error) { failures++ }
	b.run(14, nil)
	b.want(Aligned, 6)
	if failures != 1 || len(st.Heights("hs").ByStation) != 0 {
		t.Fatalf("failed saves %d, lost the last valid reference", failures)
	}
}
