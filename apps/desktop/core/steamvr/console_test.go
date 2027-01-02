package steamvr

import (
	"context"
	"fmt"
	"maps"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// Run this test binary as a console stand-in. Check the argument boundaries
// and select its behavior with the invented receiver ID.
func TestMain(m *testing.M) {
	if len(os.Args) > 1 && os.Args[1] == "/serial" {
		if len(os.Args) != 4 || os.Args[3] != "poweroff" {
			os.Exit(2)
		}
		switch os.Args[2] {
		case "ACCEPT":
			os.Exit(0)
		case "UNEXPECTED":
			fmt.Println("unrecognized device")
			fmt.Fprintln(os.Stderr, "unknown reply")
			os.Exit(0)
		case "HANG":
			time.Sleep(time.Minute)
		default:
			fmt.Println("ok")
		}
		os.Exit(1)
	}
	os.Exit(m.Run())
}

func TestConsoleCommand(t *testing.T) {
	root := filepath.Join(t.TempDir(), "Steam VR")
	path := filepath.Join(root, "tools", "lighthouse", "bin", "win64", "lighthouse_console.exe")
	if consolePath(root) != "" || consolePath("") != "" || consolePath(".") != "" {
		t.Fatal("missing or relative runtime accepted")
	}
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		t.Fatal(err)
	}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(exe)
	if err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(path, data, 0700); err != nil {
		t.Fatal(err)
	}
	if consolePath(root) != path {
		t.Fatal("wrong console path")
	}
	for id, want := range map[string]bool{"ACCEPT": true, "REFUSE": false, "UNEXPECTED": true} {
		r := stockSlots(id)
		d := powerTargets(r, false, true)["tracker"]
		command := prepareConsoleOff(r, path, d)
		if command == nil || command(t.Context()) != want {
			t.Fatalf("wrong result for %s", id)
		}
	}
	ctx, cancel := context.WithTimeout(t.Context(), 250*time.Millisecond)
	defer cancel()
	start := time.Now()
	if runConsole(ctx, path, "HANG") || ctx.Err() != context.DeadlineExceeded || time.Since(start) > 3*time.Second {
		t.Fatal("child did not stop at the deadline")
	}
	r := stockSlots("ACCEPT")
	d := powerTargets(r, true, true)["tracker"]
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	command := prepareConsoleOff(r, path, d)
	if command == nil || command(t.Context()) || consolePath(root) != "" || readPower(r, true)["tracker"].CanPowerOff {
		t.Fatal("console disappeared")
	}
}

func stockSlots(receiver string) testSlots {
	return testSlots{2: {class: 3, online: true, flags: map[uintptr]bool{isWireless: true, canPowerOff: true}, text: map[uintptr]string{
		trackingSystem: "lighthouse", actualSystem: "lighthouse", serialNumber: "tracker", wirelessDongle: receiver,
	}}}
}

func TestStockTargets(t *testing.T) {
	r := stockSlots("RX-AB1234")
	d := powerTargets(r, false, true)["tracker"]
	if !d.CanPowerOff || !d.ViaConsole || !stillTarget(r, d) {
		t.Fatal("stock power needs no IVRDebug")
	}
	for _, bad := range []string{"", "/all", "/serial", "-command", "A B", "A\nB", "x&y", "rx/1", "OHDG-abcd", "rx;1", "rx'", "中", "tracker"} {
		if got := powerTargets(stockSlots(bad), true, true)["tracker"]; got.CanPowerOff {
			t.Errorf("unsafe receiver %q", bad)
		}
	}
	for name, edit := range map[string]func(testSlots){
		"shared": func(r testSlots) {
			r[4] = testSlot{class: 1, online: true, text: map[uintptr]string{wirelessDongle: "rx-ab1234"}}
		},
		"wired":         func(r testSlots) { r[2].flags[isWireless] = false },
		"no capability": func(r testSlots) { delete(r[2].flags, canPowerOff) },
		"old OpenHouse": func(r testSlots) { r[2].text[driverVersion] = "openhouse 1.0.4" },
		"virtual":       func(r testSlots) { r[2].text[actualSystem] = "other" },
		"emulated":      func(r testSlots) { r[2].text[registeredType] = "ALVR/tracker/test" },
		"disconnected":  func(r testSlots) { v := r[2]; v.online = false; r[2] = v },
	} {
		slots := stockSlots(d.Receiver)
		edit(slots)
		if powerTargets(slots, true, true)["tracker"].CanPowerOff || stillTarget(slots, d) {
			t.Errorf("unsafe %s", name)
		}
	}
	r[2].text[wirelessDongle] = "other"
	if stillTarget(r, d) {
		t.Fatal("receiver changed")
	}
	r[2].text[wirelessDongle] = d.Receiver
	r[2].text[serialNumber] = "another"
	if stillTarget(r, d) {
		t.Fatal("slot reused")
	}
	hand := testSlot{class: 2, online: true, flags: r[2].flags, text: maps.Clone(r[2].text)}
	hand.text[serialNumber], hand.text[wirelessDongle] = "hand", "second"
	r[3] = hand
	if got := powerTargets(r, false, true)["hand"]; !got.CanPowerOff || !got.ViaConsole {
		t.Fatal("stock controller unavailable")
	}
	hand.text[driverVersion], hand.text[registeredType] = "openhouse 1.0.5", "valve/index_controllerhand"
	if got := powerTargets(r, true, true)["hand"]; !got.CanPowerOff || got.ViaConsole || powerTargets(r, false, true)["hand"].CanPowerOff {
		t.Fatal("console replaced debug control")
	}
}

func TestPowerRejectsAmbiguousNamesAtScanAndDispatch(t *testing.T) {
	for _, other := range []struct {
		name  string
		class uint32
		id    string
	}{
		{"headset", 1, "RX-123"}, {"base", 4, "rx-123"}, {"tracker", 3, "RX-123"},
		{"controller", 2, "Rx-123"}, {"second slot", 3, "TRACKER"},
	} {
		t.Run(other.name, func(t *testing.T) {
			r := stockSlots("RX-123")
			d := powerTargets(r, false, true)["tracker"]
			r[4] = testSlot{class: other.class, online: true, text: map[uintptr]string{serialNumber: other.id, wirelessDongle: "other"}}
			if powerTargets(r, false, true)["tracker"].CanPowerOff || stillTarget(r, d) {
				t.Fatal("ambiguous receiver or serial")
			}
		})
	}
}

func TestDisconnectWithUnlistedReceiverOwner(t *testing.T) {
	r := stockSlots("RX-123")
	d := r[2]
	d.online = false
	r[2] = d
	r[3] = testSlot{class: 4, online: true, text: map[uintptr]string{wirelessDongle: "rx-123"}}
	devices, claims := scanPower(r, false, true)
	if len(devices) != 1 || devices["tracker"].Connected || claims["RX-123"] == 0 {
		t.Fatal("a slot without a serial still holds the receiver")
	}
}
