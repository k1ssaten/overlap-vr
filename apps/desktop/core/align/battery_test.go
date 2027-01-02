package align

import (
	"encoding/json"
	"strings"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

func TestBatteryBySerial(t *testing.T) {
	a := New()
	a.frame.Devices = []vr.Device{
		{Serial: "hand", Kind: vr.Controller, T: 1},
		{Serial: "foot", Kind: vr.Tracker, T: 1},
		{Serial: "station", Kind: vr.Station, T: 1},
	}
	a.SetBatteries(map[string]steamvr.Battery{
		"hand":    {Percent: new(0), Charging: new(false)},
		"foot":    {Percent: new(90), Charging: new(true)},
		"station": {Percent: new(10)},
	})
	things := a.View().Things
	data, err := json.Marshal(things[0])
	if err != nil || !strings.Contains(string(data), `"battery":0`) || !strings.Contains(string(data), `"charging":false`) {
		t.Fatalf("lost a known reading: %s, %v", data, err)
	}
	if *things[1].Battery != 90 || !*things[1].Charging || things[2].Battery != nil {
		t.Fatal("wrong device")
	}
	a.frame.Devices[0].Serial = "other"
	if a.View().Things[0].Battery != nil {
		t.Fatal("the new controller inherited a battery from the same slot")
	}
	a.SetBatteries(nil)
	if d := a.View().Things[1]; d.Battery != nil || d.Charging != nil {
		t.Fatal("retained readings after the session ended")
	}
}
