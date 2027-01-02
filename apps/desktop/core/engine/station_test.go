package engine_test

import (
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

func TestUnknownStationOffersBothDirections(t *testing.T) {
	s := engine.Status{StationPower: engine.StationPower{Manual: true, State: "idle", Stations: []engine.StationState{
		{Serial: "a", Generation: 2, Number: 1, Time: 1},
		{Serial: "b", Generation: 2, Number: 2, Time: 1},
		{Serial: "c", Generation: 1, Number: 3, Time: 1},
	}}}
	for _, l := range words.All {
		p := words.For(l, s)
		if !p.Power.ByHand || p.Power.Trouble || p.Power.Text != "" || len(p.Devices) != 3 {
			t.Fatal("a reachable station does not need troubleshooting")
		}
		for _, d := range p.Devices {
			if d.Switch != "both" || d.Note == "" || d.Busy || d.Tracked || l == words.English && d.Note != "Unknown" {
				t.Errorf("generation %d: %q, switch=%q", d.Generation, d.Note, d.Switch)
			}
		}
	}
}

func TestStationControlsAlongsideTrackedDevices(t *testing.T) {
	pose := &align.Pose{}
	s := engine.Status{
		Setup: engine.Setup{Found: true, Driver: true, Running: true, Follows: true},
		View: align.View{Linked: true, Head: true, SteamVR: true, CheckedS: -1, Say: align.Aligned, Things: []align.Thing{
			{ID: "hand", Kind: "left", SteamVR: pose, Valid: true, CanPowerOff: true},
			{ID: "a", Kind: "station", SteamVR: pose, Valid: true, Seen: true, Number: 1},
			{ID: "other", Kind: "station", Headset: pose, Seen: true},
		}},
		StationPower: engine.StationPower{Manual: true, Running: true, State: "switching", Stations: []engine.StationState{
			{Serial: "a", Generation: 2, Number: 1, State: "asleep", Assumed: true},
			{Serial: "b", Generation: 1, Number: 2, State: "waking", Busy: true},
			{Serial: "c", Generation: 2, Number: 3, State: "on"},
		}},
	}
	p := words.For(words.English, s)
	if p.Power.ByHand || len(p.Devices) != 5 || !p.Synced {
		t.Fatal("lost the live page or duplicated a station")
	}
	for _, d := range p.Devices {
		switch d.ID {
		case "hand":
			if !d.TurnsOff || d.Switch != "" {
				t.Fatal("controller was routed to station power")
			}
		case "other":
			if d.Switch != "" || d.Serial != "" {
				t.Fatal("headset-only station can be switched")
			}
		case "a":
			if d.Switch != "on" || d.Tracked || !d.Assumed || d.Note != "Asleep" {
				t.Fatal("a cached pose hid a manual sleep")
			}
		case "b":
			if !d.Busy || d.Switch != "" || d.Note != "Turning on" {
				t.Fatal("a queued station needs a busy row")
			}
		case "c":
			if d.Switch != "off" || d.Busy {
				t.Fatal("a saved station without a pose must remain available")
			}
		}
	}
	st := &s.StationPower.Stations[0]
	st.LastKnown, st.State, st.Failure = st.State, "no-answer", "not-found"
	if d := words.For(words.English, s).Devices[1]; d.Tracked || d.Note != "No response" || d.Switch != "both" {
		t.Fatal("a missed reading after sleep restored a stale pose or left no way to try again")
	}
	s.View = align.View{}
	if words.For(words.English, s).Power.ByHand {
		t.Fatal("periodic reads enabled while vrserver waits for its driver")
	}
}

func TestSavedRoomCanOpenToCheckForALateAdapter(t *testing.T) {
	s := engine.Status{StationPower: engine.StationPower{State: "no-bluetooth", Failure: "no-bluetooth",
		Stations: []engine.StationState{{Serial: "a", Generation: 2, Number: 1}}}}
	p := words.For(words.English, s)
	if len(p.Devices) != 1 || p.Devices[0].Switch != "" || !p.Power.Room || p.Power.Text == "" || p.Power.ByHand {
		t.Fatal("the page must be reachable with an explanation but without switches or periodic reads")
	}
}

func TestAllOnOmitsVisibleStationWithAssumedPower(t *testing.T) {
	s := engine.Status{
		View: align.View{SteamVR: true, Things: []align.Thing{{ID: "a", Kind: "station", Valid: true, SteamVR: &align.Pose{}}}},
		StationPower: engine.StationPower{Manual: true, Running: true, Stations: []engine.StationState{
			{Serial: "a", Generation: 2, Number: 1, State: "on", Assumed: true},
			{Serial: "b", Generation: 2, Number: 2, State: "on", Assumed: true},
		}},
	}
	p := words.For(words.English, s)
	if len(p.Devices) != 2 || p.Devices[0].GroupSwitch != "off" || p.Devices[1].GroupSwitch != "both" {
		t.Fatal("all on must only include the unseen motor")
	}
}
