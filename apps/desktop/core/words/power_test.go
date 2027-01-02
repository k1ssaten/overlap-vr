package words

import (
	"strings"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
)

func TestEverySilentStationIsNamedWithItsReason(t *testing.T) {
	p := engine.StationPower{State: "idle", Stations: []engine.StationState{
		{Serial: "a", Number: 1, State: "no-answer"},
		{Serial: "b", Number: 2, State: "on"},
		{Serial: "c", Number: 3, State: "no-answer", Failure: refused},
		{Serial: "d", Number: 4, State: "no-answer", Failure: "ambiguous"},
		{Serial: "e", Number: 5, State: "no-answer"},
		{Serial: "f", Number: 6, State: "no-answer", Failure: refused},
	}}
	for _, l := range All {
		names := map[string]Name{"e": {Name: l.channel(8)}}
		text := l.power(p, names).Text
		// The last two have the same reason, so their kind is said once.
		both := strings.Replace(l.station(3), "Station", "Stations", 1) + pick(l.Dense(), "、", ",\u00a0") + "6"
		for _, name := range []string{l.station(1), l.station(4), l.channel(8), both} {
			if strings.Count(text, name) != 1 {
				t.Errorf("%v: missing or repeated %q in %q", l, name, text)
			}
		}
		if strings.Contains(text, l.station(2)) || strings.Contains(text, l.station(5)) || !strings.Contains(text, l.sameName()) {
			t.Errorf("%v: wrong station or reason in %q", l, text)
		}
	}
}
