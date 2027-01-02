package align

import (
	"maps"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

// numbered has what the headset calls the stations. It counts them in the order in which the user finds them, and SteamVR
// lists them in its own, so only the headset can tell. The last visit counts.
type numbered struct {
	numbers map[string]int // by the hashed IDs, as they are kept
	read    bool
	from    numberSource
}

// numberSource is what the numbers follow from.
type numberSource struct {
	places, n int // how many places there are, and the sum of their numbers
	answer    *link.Answer
	at        int
}

// number finds out which of the listed stations the headset means. It keeps what it knew when nothing tells.
func (a *Aligner) number() {
	if !a.numbered.read {
		a.numbers, a.numbered.read = a.Store.Numbers(), true
	}
	if a.answer == nil || a.picker.at < 0 || a.unsure() || a.state.Room != "" && a.answer.Room != "" && a.state.Room != a.answer.Room {
		return
	}
	from := numberSource{places: len(a.state.Places), answer: a.answer, at: a.picker.at}
	for i, p := range a.state.Places {
		from.n += (i + 1) * p.N
	}
	if from == a.numbered.from || from.n == 0 {
		return
	}
	a.numbered.from = from
	list := a.answer.Stations
	if a.picker.at > 0 {
		list = a.picker.ways[a.picker.at].list
	}
	next := map[string]int{}
	maps.Copy(next, a.numbers)
	for _, p := range a.state.Places {
		for _, s := range list {
			if p.N > 0 && s.ID != "" && s.P.Dist(p.P) < samePlace {
				maps.DeleteFunc(next, func(_ string, n int) bool { return n == p.N })
				next[hashed(s.ID)] = p.N
				break
			}
		}
	}
	if !maps.Equal(next, a.numbers) {
		a.numbers = next
		a.saves.pending = append(a.saves.pending, func() { a.Store.KeepNumbers(next) })
	}
}
