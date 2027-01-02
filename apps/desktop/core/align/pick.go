package align

import (
	"fmt"
	"math"
	"slices"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

const (
	// plain is the margin from which the headset is sure by the pictures alone.
	plain = 12.0
	// samePlace: a station of a new answer is still the one of the old answer, m.
	samePlace = 0.5
	// maxWays is the headset's first placement and three others.
	maxWays = 4
)

// By whom a placement was picked.
const (
	byHeadset = ""
	byWorn    = "worn devices"
	byUser    = "user"
)

type stationFit struct {
	walk   *match.Track // unmodified world poses for the placement check
	picker picker
	place  geo.Move // lighthouse -> headset
	placed bool
	miss   float64
}

func (s *stationFit) choose(now float64, answer *link.Answer, layout room.Layout) string {
	if answer == nil {
		return ""
	}
	line := s.picker.step(s.walk, now-0.05, s.picker.unsure(answer.Margin))
	if line != "" {
		s.fitStations(answer, layout)
	}
	return line
}

// fitStations finds the lighthouse world in the headset's world from the stations that both know.
func (s *stationFit) fitStations(answer *link.Answer, layout room.Layout) {
	s.placed, s.miss = false, 0
	if answer == nil || len(layout.Stations) == 0 {
		return
	}
	s.picker.fresh(waysOf(answer, layout))
	w := s.picker.ways[s.picker.at]
	if w.pairs < 2 {
		return
	}
	s.place, s.miss = w.light, w.miss
	s.placed = true
}

// way is one placement of the listed stations in the headset's world.
type way struct {
	list  []link.Placed
	light geo.Move // the raw world of the lighthouse in the headset's
	miss  float64
	pairs int
}

func (w way) usable() bool { return w.pairs >= 2 && w.miss < movedLimit }

// picker decides which of the headset's placements is in force. A wrong change is worse than no change: a user who
// plays would see all devices jump to the other side of the room. So one judgement is enough to agree, but to take back
// a placement the devices must say the same in several pieces of time that do not overlap.
type picker struct {
	worn worn
	ways []way
	at   int
	by   string
	held []link.Placed // the picked placement; it outlives a new answer in the same world

	yes       int     // judgements for it
	yesAt     float64 // when the last one was counted
	against   int     // judgements one after the other for the same other one
	other     int
	noAt      float64
	early     int     // the first judgement must come twice
	missingAt float64 // first walk against every order

	given []way     // the placements of the last answer
	none  bool      // none of them is right: only another measurement helps
	wrong []refusal // what the user has seen to be wrong, the newest last
}

// refusal is a placement that the user has ruled out, and what had spoken for it until then.
type refusal struct {
	list []link.Placed
	by   string
	yes  int
}

// forget everything that belongs to one world of the headset.
func (p *picker) forget() { *p = picker{} }

// fresh takes the placements of an answer. What was picked stays picked, wherever it is in the new list.
func (p *picker) fresh(ways []way) {
	if !sameWays(p.ways, ways) {
		p.early, p.against, p.missingAt = 0, 0, 0
	}
	if p.none && !sameWays(p.given, ways) {
		p.none, p.wrong = false, nil
	}
	p.given, p.ways, p.at = ways, ways, 0
	if p.held != nil {
		for i, w := range ways {
			if alike(w.list, p.held) {
				p.at = i
				return
			}
		}
		p.by, p.held, p.yes, p.against = byHeadset, nil, 0, 0
	}
	p.settle()
}

// settle puts in force what the user has left of the placements. The only one needs no walk. Between several the
// devices must tell, as in a room where the pictures cannot.
func (p *picker) settle() {
	if p.none {
		// An unmatched primary tells fitStations to ask for a new look.
		p.ways, p.at = []way{{}}, 0
		return
	}
	if len(p.wrong) == 0 {
		return
	}
	left := p.left()
	if len(left) == 0 {
		return // the list has too few stations now
	}
	p.at = left[0]
	if len(left) == 1 {
		p.pick(left[0], byUser)
	}
}

// left are the placements that fit the list and that the user has not ruled out.
func (p *picker) left() []int {
	var out []int
	for i, w := range p.ways {
		if w.usable() && !p.refused(i) {
			out = append(out, i)
		}
	}
	return out
}

func (p *picker) refused(i int) bool {
	return slices.ContainsFunc(p.wrong, func(r refusal) bool { return alike(p.ways[i].list, r.list) })
}

func sameWays(a, b []way) bool {
	return slices.EqualFunc(a, b, func(x, y way) bool {
		return slices.Equal(x.list, y.list)
	})
}

// alike tells if each station stands at the same place in both lists.
func alike(a, b []link.Placed) bool {
	n := 0
	for _, x := range a {
		for _, y := range b {
			if x.ID == y.ID {
				if x.P.Dist(y.P) > samePlace {
					return false
				}
				n++
			}
		}
	}
	return n > 0
}

func (p *picker) pick(i int, by string) {
	p.at, p.by, p.held, p.yes, p.against = i, by, p.ways[i].list, 0, 0
}

func (p *picker) count() int {
	n := 0
	for _, w := range p.ways {
		if w.usable() {
			n++
		}
	}
	return n
}

func (p *picker) open() bool {
	return p.count() > 1 && p.ways[0].usable()
}

// unsure: neither the pictures nor the devices nor the user have told which placement is right.
func (p *picker) unsure(margin *float64) bool {
	return p.by == byHeadset && p.open() && p.alikes(margin)
}

// alikes: the pictures cannot tell the placements apart, or the user says that they were wrong.
func (p *picker) alikes(margin *float64) bool {
	return len(p.wrong) != 0 || margin != nil && *margin < plain
}

// doubtful: a placement is in force that the pictures cannot tell from the others, and the devices have not said it
// twice. Only then does the user get a way to object.
func (p *picker) doubtful(margin *float64) bool {
	return p.by != byHeadset && p.yes < 2 && p.open() && p.alikes(margin)
}

// step looks at the worn devices, also after the user has spoken: a walk is a measurement, and somebody can press the
// wrong button. It returns a line for the log when something has changed.
func (p *picker) step(head *match.Track, now float64, unsure bool) string {
	if !p.open() {
		return ""
	}
	var moves []geo.Move
	var index []int
	for i, w := range p.ways {
		if w.usable() {
			moves, index = append(moves, w.light), append(index, i)
		}
	}
	k, rest, ok := p.worn.judge(head, moves, now)
	if unsure && k < 0 {
		if p.missingAt == 0 {
			p.missingAt = now
		} else if now-p.missingAt >= watch {
			p.none = true
			return "two walks contradict all station orders: look again"
		}
	}
	if !ok {
		p.early = 0
		return ""
	}
	p.missingAt = 0
	k = index[k]
	said := func(what string) string {
		var b strings.Builder
		for i, r := range rest {
			if !math.IsInf(r, 1) {
				fmt.Fprintf(&b, " %d: %.2f", index[i], r)
			}
		}
		return fmt.Sprintf("placement %d %s; parts of the head's way that are left:%s", k, what, b.String())
	}
	if unsure && !p.refused(k) {
		if p.early == 0 || p.other != k {
			p.early, p.other = 1, k
			return ""
		}
		p.pick(k, byWorn)
		p.yes, p.yesAt = 1, now
		return said("is right: a device walks with the head")
	}
	if k == p.at {
		p.against = 0
		if p.yes == 0 || now-p.yesAt >= watch {
			p.yes, p.yesAt = p.yes+1, now
		}
		if p.yes == 2 {
			p.wrong = nil // nobody needs the way back any more
		}
		if p.yes == 1 && p.by != byWorn {
			p.by, p.held = byWorn, p.ways[k].list
			return said("is confirmed: a device walks with the head")
		}
		return ""
	}
	if p.against == 0 || p.other != k {
		p.against, p.other, p.noAt = 1, k, now
		return said("speaks against the one in force")
	}
	if now-p.noAt < watch {
		return ""
	}
	p.against, p.noAt = p.against+1, now
	if p.against < 2+min(p.yes, 3) {
		return ""
	}
	p.wrong = slices.DeleteFunc(p.wrong, func(r refusal) bool { return alike(p.ways[k].list, r.list) })
	p.pick(k, byWorn)
	p.yes, p.yesAt = 1, now
	return said("replaces the one in force: the stations are the other way round")
}

// refuse rules out the placement in force: the user sees that the devices are not where they should be. The user does
// not have to know which other placements there are.
func (p *picker) refuse() {
	p.wrong = append(p.wrong, refusal{p.ways[p.at].list, p.by, p.yes})
	p.by, p.held, p.yes, p.against, p.early = byHeadset, nil, 0, 0, 0
	p.none = len(p.left()) == 0
	p.settle()
}

// restore takes the last refusal back.
func (p *picker) restore() bool {
	n := len(p.wrong)
	if n == 0 {
		return false
	}
	last := p.wrong[n-1]
	p.wrong, p.none, p.ways = p.wrong[:n-1], false, p.given
	p.by, p.held, p.yes, p.against, p.early = byHeadset, nil, 0, 0, 0
	for i, w := range p.ways {
		if alike(w.list, last.list) {
			p.pick(i, last.by)
			p.yes = last.yes
			return true
		}
	}
	p.settle()
	return true
}

// waysOf fits the listed stations into each placement of the answer.
func waysOf(a *link.Answer, l room.Layout) []way {
	var out []way
	for _, list := range append([][]link.Placed{a.Stations}, a.Others...) {
		if len(out) == maxWays {
			break
		}
		var from, to []geo.Move
		for i, s := range l.Stations {
			if s.ID == "" || i > 0 && s.ID == l.Stations[i-1].ID {
				continue
			}
			for _, p := range list {
				if s.ID == p.ID && p.Q != (geo.Q{}) && p.Pose().Finite() {
					from, to = append(from, s.Pose), append(to, p.Pose())
					break
				}
			}
		}
		w := way{list: list, pairs: len(from)}
		if len(from) > 0 {
			w.light, w.miss = geo.FitPoses(from, to)
		}
		out = append(out, w)
	}
	return out
}

// margin of the headset's answer; nil when it is sure, or older than this message.
func (a *headsetInput) margin() *float64 {
	if a.answer == nil {
		return nil
	}
	return a.answer.Margin
}

func (a *Aligner) unsure() bool { return a.picker.unsure(a.margin()) }

// Refuse tells that the devices are not where they should be, so the placement in force is wrong. It returns false
// when nothing is in force or there is no other placement.
func (a *Aligner) Refuse() bool {
	a.mu.Lock()
	defer a.finish()
	if !a.placed || a.unsure() || !a.picker.open() {
		return false
	}
	was := a.picker.at
	a.picker.refuse()
	a.log("the user says that placement %d is wrong, %d left", was, len(a.picker.left()))
	a.fitStations(a.answer, a.layout)
	return true
}

// Restore takes the last Refuse back.
func (a *Aligner) Restore() bool {
	a.mu.Lock()
	defer a.finish()
	if a.answer == nil || !a.picker.restore() {
		return false
	}
	a.log("the user takes it back: placement %d", a.picker.at)
	a.fitStations(a.answer, a.layout)
	return true
}
