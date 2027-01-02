package geo

import (
	"fmt"
	"math"
	"math/rand/v2"
	"os"
	"slices"
	"strings"
	"testing"
)

// TestCircuits has the cases that the headset app checks too.
func TestCircuits(t *testing.T) {
	text, err := os.ReadFile("testdata/circuits.txt")
	if err != nil {
		t.Fatal(err)
	}
	n := 0
	for line := range strings.Lines(string(text)) {
		if strings.HasPrefix(line, "#") {
			continue
		}
		part := strings.Split(strings.TrimSpace(line), " | ")
		var places []V3
		for p := range strings.SplitSeq(part[1], "; ") {
			var v V3
			if _, err := fmt.Sscan(p, &v[0], &v[1], &v[2]); err != nil {
				t.Fatal(line, err)
			}
			places = append(places, v)
		}
		order, closed := Circuit(places)
		if got := strings.Trim(fmt.Sprint(order), "[]"); got != part[3] || closed != (part[2] == "ring") {
			t.Errorf("%s: %s, closed %v, want %s %s", part[0], got, closed, part[2], part[3])
		}
		n++
	}
	if n < 50 {
		t.Errorf("only %d cases", n)
	}
}

// TestCircuitNeverCrosses also puts one more place in: with places on a convex curve, only one side gives way to it.
func TestCircuitNeverCrosses(t *testing.T) {
	r := rand.New(rand.NewPCG(1, 2))
	flat := func(a, b, c V3) float64 { return (b[0]-a[0])*(c[2]-a[2]) - (b[2]-a[2])*(c[0]-a[0]) }
	sides := func(places []V3) (out [][2]int) {
		order, closed := Circuit(places)
		if !slices.Equal(slices.Sorted(slices.Values(order)), slices.Sorted(slices.Values(identity(len(places))))) {
			t.Fatalf("%v is not every place once", order)
		}
		for i, a := range order {
			if i+1 < len(order) || closed {
				b := order[(i+1)%len(order)]
				out = append(out, [2]int{min(a, b), max(a, b)})
			}
		}
		return
	}
	for range 20000 {
		places := make([]V3, 3+r.IntN(6))
		round := r.IntN(2) == 0
		for i := range places {
			places[i] = V3{r.Float64()*8 - 4, r.Float64() * 3, r.Float64()*8 - 4}
			if round {
				a := r.Float64() * 2 * math.Pi
				places[i] = V3{4 * math.Cos(a), 2, 3 * math.Sin(a)}
			}
		}
		all := sides(places)
		if len(all) == len(places) {
			for i, a := range all {
				for _, b := range all[:i] {
					p, q, u, v := places[a[0]], places[a[1]], places[b[0]], places[b[1]]
					if flat(p, q, u)*flat(p, q, v) < -1e-9 && flat(u, v, p)*flat(u, v, q) < -1e-9 {
						t.Fatalf("%v and %v cross: %v", a, b, places)
					}
				}
			}
		}
		if before := sides(places[1:]); round && len(before) == len(places)-1 && len(all) == len(places) && len(before) > 2 {
			gone := 0
			for _, s := range before {
				if !slices.Contains(all, [2]int{s[0] + 1, s[1] + 1}) {
					gone++
				}
			}
			if gone != 1 {
				t.Fatalf("%d sides gave way to one new place: %v", gone, places)
			}
		}
	}
}

func identity(n int) (out []int) {
	for i := range n {
		out = append(out, i)
	}
	return
}
