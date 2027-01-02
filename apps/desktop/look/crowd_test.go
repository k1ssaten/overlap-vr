package look

import (
	"strings"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"
)

// TestNoLanguageCrowds: a page has room in every language. No paragraph takes more than three lines, and no language needs
// much more height than Chinese, for which the page was drawn.
func TestNoLanguageCrowds(t *testing.T) {
	all := append(frames(t), variants(t)...)
	window, card := make([]float64, len(all)), make([]float64, len(all))
	for _, l := range tongues {
		p, c := play(l, 980, 660, false), NewCard(l)
		p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
		for i, f := range all {
			var bad problems
			p.show(f)
			p.Advance(time.Second)
			page := p.win.page.Peek()
			words := append([]string{page.Lead, page.Then}, page.Do...)
			end, top := 0., 0.
			if title, ok := p.title(); ok {
				top = float64(title.UnclippedBounds.Y)
			}
			for _, a := range p.leaves() {
				b := boxOf(a.UnclippedBounds)
				if b.left > 330 || b.bottom > 600 {
					continue
				}
				end = max(end, b.bottom)
				for _, x := range words {
					// A path is as long as it is.
					if x != "" && unjoined(a.Name) == unjoined(x) && !strings.Contains(x, `\`) {
						bad.add(b.bottom-b.top <= 3*24+.5, "%.0f px for %q", b.bottom-b.top, x)
					}
				}
			}
			c.Show(f.Status)
			ui.RenderDraw(CardWidth, CardHeight, .2, c.Draw)
			end -= top // the block begins higher when it is higher
			if l == tongues[0] {
				window[i], card[i] = end, float64(c.foot)
			}
			// A second line of the title, and three more below it.
			bad.add(end <= window[i]+36+3*24, "%.0f px more than in Chinese in the window", end-window[i])
			bad.add(float64(c.foot) <= card[i]+100, "%.0f px more than in Chinese on the card", float64(c.foot)-card[i])
			report(t, bad, "%v %s", l, f.Name)
		}
		p.Close()
	}
}
