package steamvr

import (
	"maps"
	"testing"
)

type testSlot struct {
	class  uint32
	online bool
	text   map[uintptr]string
	flags  map[uintptr]bool
}

type testSlots map[uintptr]testSlot

func (r testSlots) slot(i uintptr) (uint32, bool)     { return r[i].class, r[i].online }
func (r testSlots) stringProp(i, prop uintptr) string { return r[i].text[prop] }
func (r testSlots) boolProp(i, prop uintptr) bool     { return r[i].flags[prop] }

func TestPowerOffProperties(t *testing.T) {
	good := testSlot{class: 3, online: true, flags: map[uintptr]bool{isWireless: true, canPowerOff: true},
		text: map[uintptr]string{trackingSystem: "lighthouse", actualSystem: "lighthouse", driverVersion: "openhouse 1.0.5",
			serialNumber: "foot", wirelessDongle: "receiver/1", registeredType: "htc/vive_trackerfoot"}}
	r := testSlots{1: good}
	d := readPower(r, true)["foot"]
	if !d.CanPowerOff || !stillTarget(r, d) || readPower(r, false)["foot"].CanPowerOff {
		t.Fatal("power control must require both a supported device and IVRDebug")
	}
	for _, test := range []struct {
		version string
		want    bool
	}{
		{"openhouse 1.0.4", false}, {"openhouse 1.0.5", true},
		{"openhouse 1.0.10", true}, {"openhouse 1.3.0", true}, {"openhouse 2.0.0", false},
		{"openhouse 1.0.5-dev", false}, {"openhouse 1.3.0+build", false}, {"", false},
		{"openhouse 1.3", false}, {"openhouse 1.0.05", false}, {"openhouse 1.3.-1", false},
		{"openhouse 1.0.5.0", false}, {"other 1.3.0", false},
	} {
		slot := good
		slot.text = maps.Clone(good.text)
		slot.text[driverVersion] = test.version
		devices := testSlots{1: slot}
		if readPower(devices, true)["foot"].CanPowerOff != test.want || stillTarget(devices, d) != test.want {
			t.Errorf("wrong availability or dispatch check for %q", test.version)
		}
	}
	for _, test := range []struct {
		name   string
		change func(*testSlot)
	}{
		{"stock", func(s *testSlot) { s.text[driverVersion] = "lighthouse" }},
		{"unverified", func(s *testSlot) { s.text[driverVersion] = "openhouse 1.0.5-local" }},
		{"streamer", func(s *testSlot) { s.text[actualSystem] = "streamer" }},
		{"virtual", func(s *testSlot) { s.text[registeredType] = "ALVR/tracker/foot" }},
		{"repeater", func(s *testSlot) { s.text[registeredType] = "openhouse/repeaterfoot" }},
		{"head", func(s *testSlot) { s.class = 1 }},
		{"station", func(s *testSlot) { s.class = 4 }},
		{"class", func(s *testSlot) { s.class = 2 }},
		{"wired", func(s *testSlot) { s.flags[isWireless] = false }},
		{"no-capability", func(s *testSlot) { delete(s.flags, canPowerOff) }},
		{"no-receiver", func(s *testSlot) { delete(s.text, wirelessDongle) }},
		{"no-serial", func(s *testSlot) { delete(s.text, serialNumber) }},
		{"offline", func(s *testSlot) { s.online = false }},
	} {
		t.Run(test.name, func(t *testing.T) {
			slot := testSlot{good.class, good.online, maps.Clone(good.text), maps.Clone(good.flags)}
			test.change(&slot)
			changed := testSlots{1: slot}
			if readPower(changed, true)["foot"].CanPowerOff || stillTarget(changed, d) {
				t.Fatal("unsafe target")
			}
		})
	}
	hand := testSlot{2, true, maps.Clone(good.text), good.flags}
	hand.text[serialNumber], hand.text[registeredType] = "hand", "valve/index_controllerhand"
	r[2] = hand
	if devices := readPower(r, true); devices["foot"].CanPowerOff || devices["hand"].CanPowerOff {
		t.Fatal("ambiguous receiver")
	}
	hand.text[wirelessDongle] = "receiver/2"
	devices := readPower(r, true)
	if !devices["hand"].CanPowerOff || !stillTarget(r, devices["hand"]) || !devices["foot"].CanPowerOff {
		t.Fatal("independent receiver slots unavailable")
	}
	hand.text[serialNumber] = "foot"
	if _, ok := readPower(r, true)["foot"]; ok {
		t.Fatal("ambiguous serial")
	}
}

func TestPowerOffReply(t *testing.T) {
	for _, test := range []struct {
		n     uint32
		reply string
		ok    bool
	}{
		{3, "ok\x00", true}, {2, "ok\x00", false}, {0, "", false}, {3, "ok!", false}, {3, "no\x00", false}, {4, "ok\x00!", false},
	} {
		if acceptedOff(test.n, []byte(test.reply)) != test.ok {
			t.Errorf("unexpected result for %q, size %d", test.reply, test.n)
		}
	}
}
