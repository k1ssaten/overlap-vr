package look

import (
	"strings"
	"time"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// The way to a newer version stands in the lower left corner: a line with its number, and the button. While the pointer or
// the keyboard is there, the news take the place of the words of the page, from their title on. After the press a bar takes
// the place of the button. Nothing else moves in all of this.

const (
	settles = 150 * time.Millisecond // a pointer that only passes opens nothing
	lingers = 250 * time.Millisecond // and one that slips off for a moment closes nothing
)

// bulletin tells if the news are open.
type bulletin struct {
	over, pinned, keys, shut *ui.Signal[bool]
	open                     *ui.Memo[bool]
}

func newBulletin() *bulletin {
	n := &bulletin{over: ui.NewSignal(false), pinned: ui.NewSignal(false), keys: ui.NewSignal(false), shut: ui.NewSignal(false)}
	n.open = ui.NewMemo(func() bool { return !n.shut.Get() && (n.over.Get() || n.pinned.Get() || n.keys.Get()) })
	return n
}

// close is for Escape. It holds until the pointer or the keyboard comes back.
func (n *bulletin) close() { n.pinned.Set(false); n.shut.Set(true) }

// offered is the offer of now. While one goes, it still is the last one.
func (w *Window) offered() words.Offer {
	if o := w.page.Get().Offer; o != nil {
		w.newest = *o
	}
	return w.newest
}

func (w *Window) offer(at *ui.Memo[layout], n *bulletin, of *stack) {
	// What changes while it loads makes nothing new.
	still := func() words.Offer {
		o := w.offered()
		if o.Part >= 0 {
			o.Part, o.Text, o.More = 0, "", ""
		}
		return o
	}
	stays(of, func() bool { return w.page.Get().Offer != nil }, not, func(bool) {
		stop := func() {}
		ui.OnCleanup(func() { stop(); n.over.Set(false); n.close() })
		block := ui.Column().Role(ui.RoleStatus).Style(s.Margin(12, 0, 0, 0), s.Width(s.Fill))
		block.OnHover(func(in bool) {
			stop()
			stop = w.c.After(pick(in, settles, lingers), func() {
				n.over.Set(in && !at.Peek().narrow && w.page.Peek().Offer != nil && w.page.Peek().Offer.Version != "")
				n.shut.Set(false)
				if !in {
					n.pinned.Set(false)
				}
			})
		})
		block.Children(func() {
			stays(new(stack), func() bool { return n.open.Get() && at.Get().narrow }, not, func(bool) { w.news(at, n) })
			ui.DynamicOnFunc(still, func(o words.Offer) {
				if o.Part >= 0 {
					w.loading()
					return
				}
				line := ui.Row().Style(s.Gap(8), s.MinHeight(20)).Children(func() {
					w.lies(ui.Text(o.Text).Style(little, s.FontWeight(s.Semibold), s.TextColor(s.Palette.Text), s.Balance(true)), nil)
					if o.Version != "" {
						arrow(n.pinned, true)
					}
				})
				if o.Version != "" {
					line.OnClick(func() { n.shut.Set(false); n.pinned.Set(!n.pinned.Peek()) }).TabStop(false).Style(s.Cursor(s.CursorPointer))
				} else if o.More != "" {
					w.small(at, o.More)
				}
				if b := o.Button; b != nil {
					e := bare(func() {
						ui.Box().Style(s.Width(16), s.Height(16), s.NoShrink(true)).Draw(func(p *ui.Painter, r ui.Rect) { symbol(p, loadShape, r, inksOf(p).Ink) })
						ui.Text(b.Text).Style(s.FontWeight(s.Semibold))
					}).Label(b.Text).Style(s.TextColor(s.Palette.Text), s.Margin(4, 0, 0, -12), s.AlignSelf(s.Start)).OnClick(func() { w.run(b.Deed) }).
						Disabled(func() bool { return w.busy.Get() != "" })
					w.lies(e, nil)
					if o.Version != "" {
						told := append([]string{sheetWords[w.lang.Peek()].news}, o.News...)
						if h := o.ByHand; h != nil {
							told = append([]string{h.Title, h.Lead}, h.Do...)
						}
						e.Description(strings.Join(append(told, o.Then), "\n"))
						ui.Watch(e.FocusVisible, func(on, _ bool) { n.keys.Set(on); n.shut.Set(false) })
						ui.OnCleanup(func() { n.keys.Set(false) })
					}
				}
			}, same)
		})
	})
}

// loading tells what happens now. A short bar stands where the button was, and after it how much has been loaded.
func (w *Window) loading() {
	const long, thick = 120, 4
	more := func() string { return w.offered().More }
	look := s.Of(little, s.FontWeight(s.Semibold))
	w.lies(ui.Text(func() string { return w.offered().Text }).Style(look, s.TextColor(s.Palette.Text)), func(wide float32) *ui.TextLayout {
		return w.shaped(ui.Untrack(w.offered).Text, look, wide)
	})
	part := ui.AnimateTo(func() float32 { return float32(max(0, w.offered().Part)) }, ui.Animation{Duration: 200 * time.Millisecond, Ease: ui.EaseOut})
	ui.Row().Style(s.Height(28), s.Margin(4, 0, 0, 0), s.Gap(12)).Children(func() {
		bar := ui.Box().Style(s.Height(thick), s.Width(long), s.NoShrink(true)).AccessHidden(true).Draw(func(p *ui.Painter, r ui.Rect) {
			k := inksOf(p)
			p.Fill(r, k.Over, thick/2)
			if done := r.W * part.Peek(); done > 0 {
				p.Fill(ui.Rect{X: r.X, Y: r.Y, W: max(done, thick), H: thick}, k.Ink, thick/2)
			}
		})
		ui.Watch(part.Get, func(float32, float32) { bar.Repaint() })
		w.lies(bar, nil)
		w.lies(ui.Text(more).Style(little, muted, s.FontFeatures("tnum"), s.NoWrap(true)).Hidden(func() bool { return more() == "" }), nil)
	})
}

// news are what the version brings, and what the update does. Their title stands where that of the page does.
func (w *Window) news(at *ui.Memo[layout], n *bulletin) {
	ui.Shortcut(0, ui.KeyEscape, n.close)
	e := ui.Column()
	if ui.Untrack(at.Get).narrow {
		e.Style(s.Margin(0, 0, 16, 0))
	}
	type leaf struct {
		version, then string
		all           []string
		hand          *words.ByHand
		low           bool // the longest news fit into the lowest window with less space between their lines
	}
	e.Children(func() {
		ui.DynamicOnFunc(func() leaf { o := w.offered(); return leaf{o.Version, o.Then, o.News, o.ByHand, at.Get().low} }, func(o leaf) {
			name := sheetWords[w.lang.Peek()].news
			if o.hand != nil {
				name = o.hand.Title
			}
			ui.Row().Style(s.Gap(10), s.Margin(0, 0, lead, 0)).Children(func() {
				w.title(at, func() string { return name }).Style(s.MinWidth(0))
				w.lies(ui.Text(o.version).Style(little, muted, s.NoShrink(true), s.Margin(5, 0, 0, 0)), nil)
			})
			if h := o.hand; h != nil {
				w.prose(at, h.Lead, muted)
				w.steps(at, h.Do, 14)
				w.small(at, o.then).Style(s.Margin(14, 0, 0, 0))
				return
			}
			ui.Column().Role(ui.RoleList).Style(s.Gap(pick[float32](o.low, 6, 10))).Children(func() {
				for _, x := range o.all {
					w.written(at, x, 14, pick[float32](o.low, 20, 22), 0).Role(ui.RoleListItem)
				}
			})
			w.small(at, o.then).Style(s.Margin(pick[float32](len(o.all) == 0, 0, pick[float32](o.low, 12, 20)), 0, 0, 0))
		}, same)
	})
}
