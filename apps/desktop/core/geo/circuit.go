package geo

import (
	"cmp"
	"math"
	"slices"
)

// inRow is how wide a group of places can be for its length and still count as one row. The way back would lie on the
// way there.
const inRow = .15

// Circuit is the way past all places as it looks from above. It goes once around their middle, so no two of its sides
// cross. If they stand nearly in one row, it goes from one end to the other and is not closed. The headset app has the
// same rule in Circuit.kt, and testdata/circuits.txt is the test of both.
func Circuit(places []V3) (order []int, closed bool) {
	n := len(places)
	for i := range n {
		order = append(order, i)
	}
	if n < 3 {
		return order, false
	}
	flat := func(a, b V3) float64 { return math.Hypot(a[0]-b[0], a[2]-b[2]) }
	from, to, long := places[0], places[0], 0.
	var middle V3
	for i, a := range places {
		middle = middle.Add(a.Mul(1 / float64(n)))
		for _, b := range places[:i] {
			if d := flat(a, b); d > long {
				from, to, long = b, a, d
			}
		}
	}
	x, z := to[0]-from[0], to[2]-from[2]
	along := func(p V3) float64 { return (p[0]-from[0])*x + (p[2]-from[2])*z }
	low, high := 0., 0.
	for _, p := range places {
		beside := (p[0]-from[0])*z - (p[2]-from[2])*x
		low, high = min(low, beside), max(high, beside)
	}
	closed = high-low > inRow*long*long
	slices.SortStableFunc(order, func(i, j int) int {
		a, b := places[i], places[j]
		if !closed {
			return cmp.Compare(along(a), along(b))
		}
		turn := func(p V3) float64 { return math.Atan2(p[2]-middle[2], p[0]-middle[0]) }
		return cmp.Or(cmp.Compare(turn(a), turn(b)), cmp.Compare(flat(a, middle), flat(b, middle)))
	})
	// The same way always gets the same order.
	if closed {
		first := slices.Index(order, 0)
		order = append(order[first:], order[:first]...)
		if order[1] > order[n-1] {
			slices.Reverse(order[1:])
		}
	} else if order[0] > order[n-1] {
		slices.Reverse(order)
	}
	return order, closed
}
