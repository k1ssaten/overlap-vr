package steamvr

import (
	"math"
	"testing"
)

func TestBattery(t *testing.T) {
	for _, n := range []float32{-1, 1.001, float32(math.NaN())} {
		b := battery(n, 0, true, 0)
		if b.Percent != nil || b.Charging == nil || !*b.Charging {
			t.Fatalf("bad level %v also lost the charging state", n)
		}
	}
	if b := battery(0, 0, false, 0); b.Percent == nil || *b.Percent != 0 || b.Charging == nil || *b.Charging {
		t.Fatal("zero or false became unknown")
	}
	if b := battery(.728, 0, false, 1); b.Percent == nil || *b.Percent != 73 || b.Charging != nil {
		t.Fatal("missing charging state or wrong percentage")
	}
	if b := battery(0, 1, false, 1); b != (Battery{}) {
		t.Fatal("property errors became readings")
	}
}
