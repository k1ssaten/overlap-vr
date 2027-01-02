package room

import (
	"testing"
	"unsafe"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

func at(x, y, z, yaw float64) geo.Move { return geo.Move{Q: geo.Yaw(yaw), P: geo.V3{x, y, z}} }

func TestOnlyANewShapeOfTheRoomIsAChange(t *testing.T) {
	list := []vr.Device{
		{Kind: vr.Station, Serial: "LHB-B", Generation: 2, Channel: 2, Valid: true, Pose: at(1.7, 2.4, 1.5, 3)},
		{Kind: vr.Tracker, Serial: "LHR-1", Valid: true},
		{Kind: vr.Station, Serial: "LHB-A", Generation: 2, Channel: 1, Valid: true, Pose: at(-2, 2.4, -1.4, 0.5)},
		{Kind: vr.Station, Serial: "LHB-C", Valid: false},
	}
	l := OfDevices(list)
	if len(l.Stations) != 2 || l.Stations[0].ID != "LHB-A" {
		t.Fatalf("%+v", l)
	}
	all := at(5, -1, 3, 2)
	moved := OfDevices(list)
	for i := range moved.Stations {
		moved.Stations[i].Pose = all.Of(moved.Stations[i].Pose)
	}
	if Changed(l, moved) {
		t.Error("a move of the whole world is a change")
	}
	level := geo.Move{Q: geo.FromVec(geo.V3{geo.Rad(1.4), 0, 0})}
	for i := range moved.Stations {
		moved.Stations[i].Pose = level.Of(moved.Stations[i].Pose)
	}
	if !Changed(l, moved) {
		t.Error("a gravity correction was not sent")
	}
	moved = OfDevices(list)
	moved.Stations[1].Pose.P[0] += .004
	if !Changed(l, moved) {
		t.Error("the headset can use a 4 mm change between two stations")
	}
	if !Changed(l, Layout{From: SteamVR}) || Changed(Layout{}, Layout{}) {
		t.Error("the number of stations")
	}
}

func TestOpenHouse(t *testing.T) {
	m := &houseRoom{Magic: houseMagic, Version: 1, Beat: 10, Epoch: 1, Settled: 1, Count: 2}
	if unsafe.Sizeof(houseBase{}) != 112 || unsafe.Sizeof(*m) != 104+16*112 {
		t.Fatalf("sizes %d %d", unsafe.Sizeof(houseBase{}), unsafe.Sizeof(*m))
	}
	for i, s := range []string{"LHB-B", "LHB-A"} {
		copy(m.Bases[i].Serial[:], s)
		m.Bases[i].Visible, m.Bases[i].Placed, m.Bases[i].Q, m.Bases[i].Sigma = 1, 1, [4]float64{1}, 0.002
	}
	l, ok := readHouse(unsafe.Pointer(m), 11)
	if !ok || !l.Ready || len(l.Stations) != 2 || l.Stations[0].ID != "LHB-A" {
		t.Fatalf("%+v %v", l, ok)
	}
	steam := Layout{From: SteamVR, Ready: true, Stations: []Station{{ID: "LHB-A", Kind: 2, Channel: 5}}}
	if b := Best(steam, l, ok); b.From != OpenHouse || b.Stations[0].Channel != 5 {
		t.Errorf("%+v", b)
	}
	for _, x := range []float64{10000, 1e160} {
		m.Bases[0].P[0] = x
		if limited, ok := readHouse(unsafe.Pointer(m), 11); !ok || len(limited.Stations) != 1 || limited.Stations[0].ID != "LHB-A" {
			t.Fatalf("invalid station at %g m affected the other station", x)
		}
	}
	m.Bases[0].P[0] = 0
	m.Settled = 0
	l, ok = readHouse(unsafe.Pointer(m), 11)
	if b := Best(steam, l, ok); b.From != SteamVR {
		t.Errorf("a room that is not settled is used: %+v", b)
	}
	if _, ok = readHouse(unsafe.Pointer(m), 20); ok {
		t.Error("a dead OpenHouse is used")
	}
	m.Seq = 1
	if _, ok = readHouse(unsafe.Pointer(m), 11); ok {
		t.Error("a half written room is used")
	}
}

func TestOpenHouseCannotReplaceAStationThatSteamVRSees(t *testing.T) {
	a := Station{ID: "A", Pose: at(-2, 2, -1, 0)}
	b := Station{ID: "B", Pose: at(2, 2, 1, 3)}
	c := Station{ID: "C", Pose: at(2, 2, -1, 1)}
	d := Station{ID: "D", Pose: at(-2, 2, 1, -1)}
	steam := Layout{From: SteamVR, Ready: true, Stations: []Station{a, b, c}}
	house := Layout{From: OpenHouse, Ready: true, Stations: []Station{a, b, d}}
	if got := Best(steam, house, true); got.From != SteamVR || got.Stations[2].ID != c.ID {
		t.Fatalf("replaced a live station with one from another room: %+v", got)
	}
	// A station can reach OpenHouse before it reaches SteamVR.
	house.Stations = []Station{a, b, c, d}
	if got := Best(steam, house, true); got.From != OpenHouse || len(got.Stations) != 4 {
		t.Fatalf("lost the station that arrived early: %+v", got)
	}
}
