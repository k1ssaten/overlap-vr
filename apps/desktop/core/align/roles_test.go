package align

import (
	"strings"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

func TestTrackerRolePriority(t *testing.T) {
	s := &store{parts: map[string]string{hashed("a"): PartWaist, hashed("c"): PartLeftFoot}}
	a := New()
	a.Store, a.now = s, 10
	for _, id := range []string{"a", "b", "c"} {
		a.frame.Devices = append(a.frame.Devices, vr.Device{Kind: vr.Tracker, Serial: id, T: a.now})
	}
	a.identifyTrackers()
	roles := map[string]string{"a": "TrackerRole_LeftFoot", "b": "vive_tracker_right_foot"}
	poll := func() { a.PollTrackerRoles(func(d vr.Device) string { return roles[d.Serial] }) }
	poll()
	checkPart(t, a, "a", PartLeftFoot, false)
	checkPart(t, a, "b", PartRightFoot, false)
	checkPart(t, a, "c", "", false)
	if err := a.SetPart("a", PartRightFoot); err != nil {
		t.Fatal(err)
	}
	poll()
	checkPart(t, a, "a", PartRightFoot, true)
	checkPart(t, a, "b", PartLeftFoot, true)
	for _, id := range []string{"a", "b"} {
		if err := a.SetPart(id, PartAuto); err != nil {
			t.Fatal(err)
		}
	}
	checkPart(t, a, "a", PartLeftFoot, false)
	checkPart(t, a, "b", PartRightFoot, false)
	if len(s.parts) != 0 || len(s.chosen) != 0 {
		t.Fatal("saved live SteamVR roles")
	}

	roles["b"] = "vive_tracker_left_foot"
	poll()
	checkPart(t, a, "a", "", false)
	checkPart(t, a, "b", "", false)
	roles["b"] = "TrackerRole_Chest"
	poll()
	checkPart(t, a, "a", PartLeftFoot, false)
	checkPart(t, a, "b", PartChest, false)
	a.PollTrackerRoles(nil)
	checkPart(t, a, "a", "", false)
	checkPart(t, a, "b", "", false)
}

func TestUnmappedRoles(t *testing.T) {
	for _, v := range []string{"TrackerRole_None", "vive_tracker", "", "other"} {
		if _, set := steamPart(v); set {
			t.Errorf("%q blocked recognition", v)
		}
	}
	for _, v := range []string{"TrackerRole_LeftShoulder", "vive_tracker_right_shoulder", "vive_tracker_camera", "TrackerRole_Keyboard", "vive_tracker_handed"} {
		if part, set := steamPart(v); part != "" || !set {
			t.Errorf("unsupported role %q", v)
		}
	}
}

func TestCorrectTrackerRoles(t *testing.T) {
	b := newBench(t, 7)
	b.room.Pace()
	b.connect()
	b.run(1, nil)
	b.look()
	b.a.Hear(link.State{Awake: true, Floor: new(b.room.Floor())})
	var left, right string
	read := func(d vr.Device) string {
		switch d.Index {
		case 6:
			left = d.Serial
			return "TrackerRole_RightFoot"
		case 7:
			right = d.Serial
			return "TrackerRole_LeftFoot"
		}
		return "vive_tracker"
	}
	b.a.PollTrackerRoles(read)
	checkPart(t, b.a, left, PartRightFoot, false)
	checkPart(t, b.a, right, PartLeftFoot, false)
	b.run(11, func() {
		b.a.PollTrackerRoles(read)
		checkPart(t, b.a, left, PartRightFoot, false)
		checkPart(t, b.a, right, PartLeftFoot, false)
	})
	b.run(5, nil)
	b.a.PollTrackerRoles(read)
	checkPart(t, b.a, left, PartLeftFoot, false)
	checkPart(t, b.a, right, PartRightFoot, false)
	if b.store.parts[hashed(left)] != PartLeftFoot || b.store.parts[hashed(right)] != PartRightFoot {
		t.Fatal("lost the correction")
	}
}

func TestSmallStepsCannotChangeASteamVRRole(t *testing.T) {
	a := New()
	a.Store, a.say, a.place, a.state.Floor = &store{}, Aligned, geo.Still, new(0.)
	for n := 1; n <= 240; n++ {
		head, devices := smallSteps("slow", 1, n)
		a.now, a.top, a.frame.Devices = head.T, head.P[1], devices
		a.match.Headset.Add(head)
		a.match.SteamVR.Add(head)
		a.PollTrackerRoles(func(d vr.Device) string {
			if d.Index == 6 {
				return "TrackerRole_RightFoot"
			}
			return "TrackerRole_LeftFoot"
		})
		a.identifyTrackers()
		checkPart(t, a, "a", PartRightFoot, false)
		checkPart(t, a, "b", PartLeftFoot, false)
	}
}

func TestUnnamedTrackerLog(t *testing.T) {
	a := New()
	a.Store, a.say, a.place, a.state.Floor = &store{}, Aligned, geo.Still, new(0.)
	var lines []string
	a.Log = func(line string) { lines = append(lines, line) }
	for n := 1; n <= 500; n++ {
		head, devices := smallSteps("still", 1, n)
		a.now, a.top = head.T, head.P[1]
		a.match.Headset.Add(head)
		a.match.SteamVR.Add(head)
		for i := range devices {
			if devices[i].Kind == vr.Tracker {
				devices[i].Serial = "private-" + devices[i].Serial
			}
			if devices[i].Index == 7 {
				devices[i].Valid = false
			}
		}
		a.frame.Devices = devices
		a.identifyTrackers()
		if send := a.logs.batch(); send != nil {
			send()
		}
		switch {
		case n < 120 && len(lines) != 0, n < 440 && len(lines) > 2:
			t.Fatalf("premature or repeated diagnostic at sample %d: %v", n, lines)
		}
	}
	if len(lines) != 4 || !strings.Contains(lines[0], "tracker 1 unnamed: insufficient steps") ||
		!strings.Contains(lines[1], "tracker 2 unnamed: too few fresh poses") || strings.Contains(strings.Join(lines, " "), "private-") {
		t.Fatalf("unexpected diagnostics: %v", lines)
	}
}
