package look

import (
	"bytes"
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/stories"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// sentence is one of a page. other is the same page, in which only this sentence is a different one.
type sentence struct {
	what, text string
	other      words.Page
}

func sentences(p words.Page) (out []sentence) {
	add := func(what, text string, set func(*words.Page, string)) {
		if text == "" {
			return
		}
		o := p
		o.Do, o.Facts, o.Buttons = slices.Clone(p.Do), slices.Clone(p.Facts), slices.Clone(p.Buttons)
		if p.Note != nil {
			o.Note = new(words.Note)
			*o.Note = *p.Note
		}
		if p.Help != nil {
			o.Help = new(words.Help)
			*o.Help = *p.Help
		}
		set(&o, "■"+string([]rune(text)[1:]))
		out = append(out, sentence{what, text, o})
	}
	add("title", p.Title, func(p *words.Page, t string) { p.Title = t })
	add("lead", p.Lead, func(p *words.Page, t string) { p.Lead = t })
	// The line of a state has no room for the place, and its sentence tells enough.
	if !p.Idle {
		add("where", p.Where, func(p *words.Page, t string) { p.Where = t })
	}
	add("then", p.Then, func(p *words.Page, t string) { p.Then = t })
	for i, x := range p.Do {
		add("do", x, func(p *words.Page, t string) { p.Do[i] = t })
	}
	for i, x := range p.Facts {
		add("fact", x, func(p *words.Page, t string) { p.Facts[i] = t })
	}
	for i, x := range p.Buttons {
		add("button", x.Text, func(p *words.Page, t string) { p.Buttons[i].Text = t })
	}
	if p.Note != nil {
		add("note", p.Note.Text, func(p *words.Page, t string) { p.Note.Text = t })
	}
	if p.Help != nil {
		add("help", p.Help.Text, func(p *words.Page, t string) { p.Help.Text = t })
	}
	return
}

// looking are all states, each also while somebody looks for a base station and after the headset has found one.
func looking(t *testing.T) (out []stories.Frame) {
	for _, f := range append(frames(t), variants(t)...) {
		out = append(out, f)
		for seen := range 2 {
			g := f
			g.Name += fmt.Sprintf(", looks %d", seen)
			g.Status.View.CanLook, g.Status.View.Look.On, g.Status.View.Look.Seen = true, true, seen
			out = append(out, g)
		}
	}
	return
}

// TestTheCardTellsAll: no sentence of a page is missing on the card. Another sentence has to give another picture.
func TestTheCardTellsAll(t *testing.T) {
	all := looking(t)
	for _, l := range tongues {
		seen, lost, now := map[string]bool{}, map[string]bool{}, time.Unix(1_000_000, 0)
		for _, f := range all {
			c := NewCard(l)
			c.Calm, c.room.Calm = true, true
			c.Show(f.Status)
			page := c.page
			// The arrangement depends on what there is and on how long it is.
			long := 0
			for _, x := range sentences(page) {
				long += len([]rune(x.text))
			}
			key := fmt.Sprint(page.Title, page.Synced, page.Idle, page.Lead != "", page.Where, page.Then != "", len(page.Do), len(page.Facts), len(page.Buttons), page.Note != nil, page.Help != nil, long/20)
			if seen[key] {
				continue
			}
			seen[key], now = true, c.rest(now)
			was := ui.RenderDraw(CardWidth, CardHeight, .5, c.Draw)
			for _, x := range sentences(page) {
				c.page, c.changed = x.other, true
				now = c.rest(now)
				if id := x.what + x.text; !lost[id] && bytes.Equal(was.Pix, ui.RenderDraw(CardWidth, CardHeight, .5, c.Draw).Pix) {
					lost[id] = true
					t.Errorf("%v %s: the %s %q of %q is not on the card", l, f.Name, x.what, x.text, page.Title)
				}
			}
		}
		if len(seen) < 100 {
			t.Errorf("%v: only %d pages", l, len(seen))
		}
	}
}

// TestTheWindowTellsAll is the same for the window, where the words can be read.
func TestTheWindowTellsAll(t *testing.T) {
	all := looking(t)
	for _, l := range tongues {
		for _, size := range [][2]float32{{980, 660}, {480, 640}} {
			p := play(l, size[0], size[1], false)
			p.app.mail = newMail()
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			lost := map[string]bool{}
			for _, f := range all {
				p.show(f)
				there := func(x string) bool { return p.HasText(x) || p.HasText(oneLine(l, x)) }
				page := p.win.page.Peek()
				page.Idle = p.win.idle.Peek() // a page that keeps its place can be a line too
				for _, x := range sentences(page) {
					// A sentence can stand in one text with others, or in one for each of its lines.
					if id := x.what + x.text; !lost[id] && !there(x.text) && slices.ContainsFunc(strings.Split(x.text, "\n"), func(x string) bool { return !there(x) }) {
						lost[id] = true
						t.Errorf("%v %v %s: the %s %q is not in the window", l, size, f.Name, x.what, x.text)
					}
				}
			}
			p.Close()
		}
	}
}
