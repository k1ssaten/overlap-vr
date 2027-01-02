package truth

import (
	"flag"
	"fmt"
	"math"
	"slices"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

var people = flag.Int("people", 10, "simulated people for each case")

type tally struct {
	off, place, seconds, sd []float64 // mm, mm, s, mm
	fail                    map[Failure]int
	open                    int // they never came to an end
}

func many(c scene) tally {
	t := tally{fail: map[Failure]int{}}
	for seed := range *people {
		o := play(c, uint64(seed), nil)
		switch {
		case o.status.Say != Finished:
			t.open++
		case o.status.Failure != NoFailure:
			t.fail[o.status.Failure]++
		default:
			n := len(o.off) - 1
			for _, v := range o.off[:n] {
				t.place = append(t.place, v*1000)
			}
			t.off = append(t.off, o.off[n]*1000)
			t.seconds = append(t.seconds, o.seconds)
			t.sd = append(t.sd, o.result.All.SD*1000)
		}
	}
	return t
}

// part is a quantile.
func part(v []float64, p float64) float64 {
	if len(v) == 0 {
		return math.NaN()
	}
	v = slices.Clone(v)
	slices.Sort(v)
	return v[min(len(v)-1, int(p*float64(len(v))))]
}

func (t tally) String() string {
	return fmt.Sprintf("%2d numbers: median %4.1f, 90 %% %4.1f mm (expected %3.1f); one place %4.1f, %4.1f; %3.0f s, 90 %% %3.0f s; no number: %v, open %d",
		len(t.off), part(t.off, .5), part(t.off, .9), part(t.sd, .5), part(t.place, .5), part(t.place, .9),
		part(t.seconds, .5), part(t.seconds, .9), t.fail, t.open)
}

// normal has a noise of 1 mm and 0.2 degrees on each axis, nearly all of it slow.
func normal(mm, deg, ms float64) scene {
	return scene{noiseP: 0.001, noiseR: geo.Rad(0.2), delay: ms / 1000, wrongP: mm / 1000, wrongR: geo.Rad(deg)}
}

func TestTheErrorIsFound(t *testing.T) {
	all := [][2]float64{{0, 0}, {10, 0.5}, {30, 1}, {80, 2}}
	for i, ms := range []float64{0, 30, 60} {
		for k, wrong := range all {
			// The size of the error hardly changes the answer: a short run takes some of the pairs.
			if *people <= 10 && k%3 != i%3 {
				continue
			}
			c := normal(wrong[0], wrong[1], ms)
			c.others = true
			r := many(c)
			t.Logf("%2.0f mm %.1f deg, %2.0f ms late: %v", wrong[0], wrong[1], ms, r)
			if len(r.off) < *people*95/100 || part(r.off, .5) > 2 || part(r.off, .9) > 3 || part(r.place, .9) > 6 || part(r.seconds, .9) > 100 {
				t.Error("too far off, or too slow")
			}
		}
	}
}

func TestPeopleAndRoomsThatAreNotPerfect(t *testing.T) {
	for _, x := range []struct {
		name string
		set  func(*scene)
		most float64 // mm, 90 %
	}{
		{"noise x2", func(c *scene) { c.noiseP *= 2; c.noiseR *= 2 }, 4},
		{"noise x3", func(c *scene) { c.noiseP *= 3; c.noiseR *= 3 }, 6},
		{"cannot stand still", func(c *scene) { c.sway = 3 }, 3},
		{"0.5 % larger world", func(c *scene) { c.grow = 0.005 }, 6},
		{"some looks are hidden", func(c *scene) { c.lost = 0.4 }, 4},
		{"does not walk", func(c *scene) { c.stays = true }, 7},
		{"headset on a desk at first", func(c *scene) { c.desk, c.others = true, true }, 3},
		{"one look is wrong", func(c *scene) { c.outlier, c.others = true, true }, 3.5},
		{"soft strap", func(c *scene) { c.soft = 0.03 }, 5},
		{"stream hangs", func(c *scene) { c.hangs = true }, 3},
		{"uneven delay", func(c *scene) { c.delay, c.uneven = 0.06, 0.5 }, 3},
		{"the app corrects", func(c *scene) { c.correct = true }, 3},
	} {
		c := normal(30, 1, 40)
		x.set(&c)
		r := many(c)
		t.Logf("%-27s %v", x.name, r)
		if len(r.off) < *people*80/100 || part(r.off, .9) > x.most {
			t.Error("too few numbers, or too far off")
		}
	}
}

func TestNoNumberWhenThereIsNone(t *testing.T) {
	for _, x := range []struct {
		name string
		set  func(*scene)
		want []Failure
	}{
		{"nothing is tied", func(c *scene) { c.others, c.none = true, true }, []Failure{NotTied}},
		{"slips 10 mm 3 deg", func(c *scene) { c.slipP, c.slipR = 0.010, geo.Rad(3) }, []Failure{LooseTied}},
		{"slips 20 mm 10 deg", func(c *scene) { c.slipP, c.slipR = 0.020, geo.Rad(10) }, []Failure{LooseTied}},
		{"slips slowly 15 mm 6 deg", func(c *scene) { c.slipP, c.slipR, c.creep = 0.015, geo.Rad(6), true }, []Failure{LooseTied}},
		{"the world jumps", func(c *scene) { c.jump = 20 }, []Failure{Jumped}},
	} {
		c := normal(30, 1, 40)
		x.set(&c)
		r := many(c)
		t.Logf("%-25s %v", x.name, r)
		n := 0
		for _, f := range x.want {
			n += r.fail[f]
		}
		// A slip at the very end does no harm, and a slow one is seen only when it has gone far enough.
		if n < *people*80/100 || len(r.off) > 0 && part(r.off, 1) > 6 {
			t.Error("not seen")
		}
	}
}

// A small slip is no reason to give up: the number is only less sure. The last one is at the limit.
func TestSmallSlipsDoLittleHarm(t *testing.T) {
	for _, x := range [][2]float64{{2, 0.5}, {4, 1}, {5, 2}} {
		c := normal(30, 1, 40)
		c.slipP, c.slipR = x[0]/1000, geo.Rad(x[1])
		r := many(c)
		t.Logf("slips %2.0f mm %.1f deg: %v", x[0], x[1], r)
		if x[1] < 2 && len(r.off) < *people*80/100 || part(r.off, .9) > 6 {
			t.Error("too few numbers, or too far off")
		}
	}
}

func TestSomebodyWhoOnlyTurnsGetsNoNumber(t *testing.T) {
	c := normal(30, 1, 40)
	c.flat = true
	if o := play(c, 1, nil); o.status.Say != Up {
		t.Errorf("%+v", o.status)
	}
	// Also without the guide: the height cannot be known from such looks.
	var h []Hold
	tied := Move{Q: geo.FromVec(V3{1, 0.3, 0.2}), P: V3{0.02, 0.1, 0.1}}
	for i := range 12 {
		head := Move{Q: geo.Yaw(float64(i%4) * 0.4), P: V3{float64(i / 4), 1.6, 0.1 * float64(i%2)}}
		h = append(h, Hold{T: float64(i), Place: i / 4, Head: head, Device: head.Of(tied), Moved: geo.Still})
	}
	if r := Solve(h, []float64{0, 0, 0}); r.State != TooLittle || !r.UpDown {
		t.Errorf("%+v", r)
	}
}

func TestEveryPlaceHasItsOwnError(t *testing.T) {
	// The lighthouse world is 2 % too large, as seen from the first place: the error grows with the way from there.
	c := normal(0, 0, 0)
	c.grow = 0.02
	uneven := 0
	for seed := range *people {
		o := play(c, uint64(seed), nil)
		if o.status.Failure != NoFailure || len(o.result.Places) != 3 {
			t.Fatalf("%+v %+v", o.status, o.result)
		}
		var got, want []float64
		for i, p := range o.result.Places {
			got, want = append(got, p.Size*1000), append(want, o.want[i].Size*1000)
			// Nobody can see at the head that the way to the hands is 2 % longer too.
			if math.Abs(p.Size-o.want[i].Size) > 0.018 {
				t.Errorf("person %d, place %d", seed, i)
			}
		}
		if o.result.Uneven {
			uneven++
		}
		if seed < 4 {
			t.Logf("places %.1f mm, truth %.1f mm, uneven: %v", got, want, o.result.Uneven)
		}
	}
	t.Logf("%d of %d are called uneven", uneven, *people)
	if uneven < *people*9/10 {
		t.Error("the growth is not seen")
	}
}
