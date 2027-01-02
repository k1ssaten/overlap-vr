package look

import (
	"math"
	"reflect"
	"slices"
	"sort"
	"strings"
	"time"
	"unicode"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// BarHeight of the title bar, that the window draws under the buttons of the system.
const BarHeight = 44

// Actions are what the window asks of the app. They are called from a goroutine, and their errors are in the words of the
// user.
type Actions interface {
	Do(words.Deed) error
	About() About
	UpdateSettings(func(*store.Settings)) error
	SetStartAtLogin(bool) error
	SetLanguage(tag string) error
	Forget(id string) error
	InstallDriver() error
	RemoveDriver() error
	ShowLog() error
	ExportFeedback() error
	// Reports sends feedback. Nil: this build has no address for it, and the user can only export.
	Reports() Reporter
	// SetPart tells where a tracker is worn, as in align.Thing. Empty: the app finds it out.
	SetPart(id, part string) error
	// PowerOff asks devices to switch themselves off, one after the other.
	PowerOff(ids ...string) error
	// CheckStations reads which base stations are on, if SteamVR is closed. It does not wait for that.
	CheckStations()
	// SwitchStations switches base stations on or off while SteamVR is closed.
	SwitchStations(on bool, serials ...string) error
}

// About has what the settings show and the status does not.
type About struct {
	Version  string
	Settings store.Settings
	// Updates: this build looks for newer versions.
	Updates bool
	// StartAtLogin is what Windows does. The user can also change it in Task Manager.
	StartAtLogin bool
	Headsets     []Paired
	// Language that the user has chosen: en, zh-Hans, zh-Hant, ja, ko, or empty for that of the system.
	Language string
}

// Paired is a headset that may connect.
type Paired struct{ ID, Model string }

// Window is the page of the app. It lasts longer than the window that shows it. All of it belongs to the main thread.
type Window struct {
	do   Actions
	away func(func()) // runs what may take time

	lang   *ui.Signal[words.Lang]
	page   *ui.Signal[words.Page]
	setup  *ui.Signal[engine.Setup]
	logs   *ui.Signal[away] // what keeps the logs of the headset from us now
	inks   *ui.Signal[shades]
	about  *ui.Signal[*About]
	body   *ui.Signal[bool]
	idle   *ui.Signal[bool] // the page asks for nothing, so the room has the window
	turned *ui.Signal[bool]
	room   *Room
	hand   hand             // the pointer in it
	points *ui.Signal[bool] // at a device
	mark   mark
	state  engine.Status
	stale  bool   // nobody has seen the window for a while: the next picture stands at once
	first  func() // what somebody asked for before there was a page

	*visit
}

// visit is what lasts only as long as one window: a window that opens again begins at the first page.
type visit struct {
	c         *ui.Context            // nil while there is no window
	busy      *ui.Signal[words.Deed] // the button that works now
	failed    *ui.Signal[string]     // what the last button did not do
	stays     time.Time              // until then that outlasts a change of the state
	at        *ui.Memo[layout]       // how the window divides its room
	exporting *ui.Signal[bool]
	settings  *ui.Signal[bool]
	devices   *ui.Signal[bool]
	of        *ui.Signal[string]   // the device that was pressed last
	home      bool                 // its page was opened from the room, and leads back there
	over      string               // the one under the pointer, in the list
	armed     *ui.Signal[[]string] // the next press switches these off
	typing    *ui.Signal[bool]     // the address of a headset
	sure      *ui.Signal[string]   // the button that waits for its second press
	telling   *ui.Signal[bool]     // the page for feedback, in the place of the settings
	letter    *letter              // what that page works on
	asks      *ui.Signal[bool]     // the help is open
	newest    words.Offer          // the last offer of a new version
	words     []*lying             // the texts that can lie on the room
	wrong     *ui.Signal[trouble]
	last      chan struct{} // closed when the last change of a setting is done
	stage     ui.Element
	asked     bool // for another picture, which comes only when it can be seen
	badge     ui.Element
	desk      *desk      // nil at a high zoom
	trail     *trail     // the steps in the last line
	canvas    ui.Element // shows the room, on which the stage lies
	old       bool       // the state of the stations was not read again, because nobody looked
	asking    bool       // the page of the devices is about to open with a question
}

func newVisit(c *ui.Context) *visit {
	return &visit{c: c, exporting: ui.NewSignal(false), busy: ui.NewSignal(words.Deed("")), failed: ui.NewSignal(""), settings: ui.NewSignal(false),
		devices: ui.NewSignal(false), of: ui.NewSignal(""), armed: ui.NewSignalFunc[[]string](nil, slices.Equal[[]string]), typing: ui.NewSignal(false), sure: ui.NewSignal(""), telling: ui.NewSignal(false), asks: ui.NewSignal(false), wrong: ui.NewSignal(trouble{})}
}

// shades says which colors the picture of the room has, if it is empty, and if both worlds are one in it.
type shades struct{ blue, orange, empty, person, one bool }

// NewWindow makes the page. A window shows it with ui.View(w.View).
func NewWindow(do Actions, l words.Lang) *Window {
	w := &Window{
		do: do, away: func(f func()) { go f() },
		lang: ui.NewSignal(l), page: ui.NewSignalFunc(words.Page{}, same[words.Page]), setup: ui.NewSignal(engine.Setup{}), logs: ui.NewSignal(reachable),
		inks: ui.NewSignal(shades{}), about: ui.NewSignalFunc[*About](nil, same[*About]), body: ui.NewSignal(false), idle: ui.NewSignal(false), turned: ui.NewSignal(false),
		room: NewRoom(), points: ui.NewSignal(false), visit: newVisit(nil),
	}
	w.room.Along = glides
	w.hand = hand{room: w.room, loose: 6, opens: func(id string) bool {
		p := w.page.Peek()
		return p.Code == "" && deviceOf(p.Devices, id) != nil
	}}
	return w
}

func same[T any](a, b T) bool { return reflect.DeepEqual(a, b) }

// Fresh is for a window that nobody has seen for a while: the next state stands at once, without a way to it.
func (w *Window) Fresh() {
	w.stale = true
	if w.c != nil {
		w.c.DisableAnimations() // until the next picture
	}
	w.room.Fresh()
	w.mark.begun = false
}

// Front tells if the user can be looking at the window. Otherwise the sign stands still.
func (w *Window) Front(on bool) {
	if w.mark.front != on {
		w.mark.front, w.mark.last = on, time.Time{}
		if w.mark.swings() && w.c != nil {
			w.badge.Repaint()
		}
		if on && w.old {
			w.check()
		}
	}
}

// wrong: one of the things that a sync needs has a red sign.
func wrong(p words.Page) bool {
	return slices.ContainsFunc(p.Links, func(x words.Link) bool { return x.State == words.Bad })
}

// Page is what the window says now.
func (w *Window) Page() words.Page { return w.page.Peek() }

// Show takes the newest state.
func (w *Window) Show(st engine.Status) {
	// A new state makes the last failure old. The press that failed takes away what was said before it, and that is none.
	now, was := st.Setup, w.state.Setup
	now.DriverFailure, was.DriverFailure = nil, nil
	if (st.View.Say != w.state.View.Say || now != was) && time.Now().After(w.stays) {
		w.failed.Set("")
	}
	ready := w.state.Setup.Unknown && !st.Setup.Unknown
	w.state = st
	if ready {
		w.reload()
	}
	if answered(st) {
		w.typing.Set(false)
	}
	l := w.lang.Peek()
	p := words.For(l, st)
	if !p.Keeps || w.stale || w.page.Peek().Title == "" {
		w.idle.Set(p.Idle)
	}
	w.page.Set(p)
	w.setup.Set(st.Setup)
	w.logs.Set(awayOf(st))
	w.room.Show(st.View, p, words.Head(l))
	w.inks.Set(w.shades())
	if w.inks.Peek().empty || st.View.Me == nil {
		w.scope(false)
	}
	if w.of.Peek() != "" && w.device() == nil {
		if w.home {
			w.closeDevices()
		} else {
			w.leaveDevice()
		}
	}
	if len(p.Devices) == 0 && w.devices.Peek() {
		w.closeDevices()
		if x := w.wrong.Peek(); x.where == "off" {
			w.stayedOn(x.text)
		}
	}
	if id, ok := strings.CutPrefix(w.sure.Peek(), offOne); ok && len(offOf(p.Devices, id, true)) == 0 {
		w.sure.Set("")
	}
	if set := w.armed.Peek(); set != nil && !(w.devices.Peek() && counts(set, p.Devices, w.of.Peek())) {
		// The first press was for other devices.
		w.armed.Set(nil)
	}
	w.aim()
	if !p.Synced {
		w.asks.Set(false)
	}
	w.moved()
	if w.mark.set(p.Synced, wrong(p), p.Title) {
		w.badge.Repaint()
	}
	if w.stale {
		if d := w.desk; d != nil {
			d.root.Relayout() // also if nothing has changed, so that the next page moves again
		} else {
			w.stale = false
		}
	}
}

func (w *Window) shades() shades {
	blue, orange := w.room.Inks()
	return shades{blue, orange, w.room.Empty(), w.state.View.Me != nil, w.room.one}
}

// SetLanguage changes all words at once.
func (w *Window) SetLanguage(l words.Lang) {
	if l != w.lang.Peek() {
		w.lang.Set(l)
		w.Show(w.state)
	}
}

// moved paints the room again if it is another one.
func (w *Window) moved() {
	w.turned.Set(w.room.Turned())
	if w.room.Moving() && !w.asked {
		w.asked = true
		w.canvas.Repaint()
	}
}

func (w *Window) scope(body bool) {
	w.body.Set(body)
	w.aim()
	w.moved()
}

// run does what a button says. The button waits so long.
func (w *Window) run(d words.Deed) {
	if d == words.Address {
		w.wrong.Set(trouble{})
		w.typing.Set(true)
		return
	}
	act := func() error { return w.do.Do(d) }
	if d == words.Feedback {
		if w.reports() != nil {
			w.tell()
			return
		}
		act = w.do.ExportFeedback
	}
	v := w.visit
	v.busy.Set(d)
	v.failed.Set("")
	w.away(func() {
		err := act()
		v.c.Post(func() {
			v.busy.Set("")
			if err != nil {
				v.failed.Set(err.Error())
			}
		})
	})
}

// ---- The view ----

var fill = s.Of(s.Width(s.Fill), s.Height(s.Fill))

// See desk.go for where the parts of the window stand. A side page has its title at the top, and its rows below.
const (
	signSize = 36 // the sign over the title
	signGap  = 10
	lead     = 14 // from the title to the first line of a page
	lastLine = 32 // from the lower edge to the middle of the last line
)

// layout says how the window divides its room.
type layout struct {
	size   ui.Size
	low    bool    // little room: smaller type
	narrow bool    // at a high zoom the words and the room stand one above the other, and the page scrolls
	split  float32 // where the room begins while there are words beside it
	col    float32 // the longest line of the words
	side   float32 // the width of what stands on a side page
	edge   float32
	top    float32 // over the title of a side page
	row    float32 // the height of a row with one line of words. What belongs to it stands in the middle of that line.
	apart  float32 // between two groups of rows
}

// Smallest is the size below which the page area of the window does not go: each page stands well there in every language.
// room is what the display has. On a display with less than that, the page scrolls.
func Smallest(room, roomHigh int) (int, int) { return min(900, room), min(640, roomHigh) }

func layoutOf(size ui.Size) layout {
	x, y := float64(size.Width), float64(size.Height)
	l := layout{
		// Every page fits beside the room down to this height, also with the longest news of an update. A display of
		// 1600 x 1200 or 1920 x 1200 at 200 % leaves 545.
		size: size, low: x < 960 || y < 620, narrow: x < 660 || y < 540,
		split: float32(math.Round(x * golden)), side: float32(clamp(x*.385, 340, 400)), edge: float32(clamp(x*.036, 24, 56)), top: float32(math.Round(clamp(8+(y-640)*.3, 8, 72))),
		// The settings are all in sight in the smallest window. A higher one gives them more air.
		row: float32(math.Round(clamp(33+(y-640)/20, 33, 40))), apart: float32(math.Round(clamp(14+(y-640)/20, 14, 22))),
	}
	// The space at the left of the longest line is as wide as the edge at least, and has its proportion then too.
	l.col = float32(math.Floor(clamp(float64(l.split)-float64(l.edge)/golden, 220, 400)))
	if l.narrow {
		// Both take all of the window then.
		l.side, l.col, l.top = size.Width-2*l.edge, size.Width-2*l.edge, 4
	}
	return l
}

// letter is the size of the title.
func (l layout) letter(in words.Lang) float32 {
	if in == words.Japanese { // ten signs in a line: the word for a base station and one more
		return pick[float32](l.low, 22, 26)
	}
	return pick[float32](l.low, 24, 28)
}

// titleLine is the height of one line of it.
func (l layout) titleLine() float32 { return pick[float32](l.low, 32, 36) }

// View makes the elements. It runs once for each window.
func (w *Window) View() {
	c := ui.Current()
	w.visit = newVisit(c)
	w.hand.leave()
	w.room.behind, w.room.shade = false, 0 // the last window can have ended with its settings open
	w.Fresh()
	ui.OnCleanup(func() {
		w.visit = newVisit(nil)
		w.room.Forget()
	})
	w.reload()
	ui.Effect(func() { c.SetThemes(themes(c.Preferences())) })
	// Large text of the system, and the keys of a browser, make all of it larger.
	base := max(1, float32(ui.Untrack(c.Preferences).TextScale))
	c.SetZoom(base)
	zoom := func(by float32) func() { return func() { c.SetZoom(min(2.5, max(1, c.Zoom()*by))) } }
	ui.Shortcut(ui.Cmd, ui.KeyEqual, zoom(1.1))
	ui.Shortcut(ui.Cmd, ui.KeyMinus, zoom(1/1.1))
	ui.Shortcut(ui.Cmd, ui.Key0, func() { c.SetZoom(base) })
	ui.Shortcut(ui.Cmd, ui.KeyComma, func() { w.open() })

	hidden := c.WindowHidden()
	ui.Watch(hidden.Get, func(on, _ bool) {
		// Nobody sees the way. What moves is where it goes to, and nothing asks for another picture.
		if on {
			w.Fresh()
			w.room.Rest()
			w.mark.t = w.mark.goal()
			w.Show(w.state)
		}
	})
	size := c.Size()
	at := ui.NewMemo(func() layout { return layoutOf(size.Get()) })
	w.at = at
	ui.DynamicOn(w.lang.Get, func(l words.Lang) {
		ui.Column().Style(fill, face(l), s.FontSize(15), s.FixedLineHeight(24)).Lang(tag(l)).Children(func() {
			w.bar(at)
			ui.Column().Style(s.Grow(1), s.MinHeight(0)).Children(func() {
				ui.Show(func() bool { return at.Get().narrow }, func() { w.tall(at) }, func() { w.wide(at) })
				w.asides(at)
			})
		})
	})
	if do := w.first; do != nil {
		w.first = nil
		c.Post(do)
	}
}

func tag(l words.Lang) string { return []string{"zh-Hans", "en", "ja", "ko", "zh-Hant"}[l] }

func (w *Window) bar(at *ui.Memo[layout]) {
	bar := ui.Current().TitleBar()
	ui.Row().DragWindow().Style(s.Dynamic(func() s.Attr {
		b := bar.Get()
		e := at.Get().edge
		return s.Of(s.Height(max(b.Height, BarHeight)), s.NoShrink(true), s.Padding(0, max(e, b.Right+20), 0, max(e, b.Left+12)))
	})).Children(func() {
		// The sign of the app, not of the state: the two circles always stand apart.
		ui.Box().Style(s.Width(16), s.Height(16), s.NoShrink(true), s.Margin(0, 7, 0, 0)).AccessHidden(true).Draw(func(p *ui.Painter, r ui.Rect) {
			icon(p, r, inksOf(p))
		})
		ui.Text("Overlap").Style(little, muted, s.Grow(1))
		// Each opens its page, and a second press closes it.
		ui.Show(func() bool { p := w.page.Get(); return len(p.Devices) > 0 && p.Code == "" }, func() {
			ui.Row().Style(passes(), s.NoShrink(true)).Children(func() {
				w.entry(func() string { return deviceWords[w.lang.Peek()].title }, w.devices, func(p *ui.Painter, r ui.Rect, c s.Color) {
					p.Transform(ui.Matrix{A: .8, D: .8, X: r.X, Y: r.Y}, func() { shape(p, listShape, ui.Rect{}, 1.9, c) })
				}, w.showDevices, w.closeDevices)
			})
		})
		w.entry(func() string { return sheetWords[w.lang.Peek()].settings }, w.settings, func(p *ui.Painter, r ui.Rect, c s.Color) {
			symbol(p, gearShape, r, c)
		}, w.open, func() { w.telling.Set(false); w.settings.Set(false) }).Hidden(func() bool { return w.setup.Get().Unknown })
	})
}

// entry is a way to a side page in the title bar. It keeps back until somebody looks for it, or its page is open.
func (w *Window) entry(name func() string, on *ui.Signal[bool], sign func(*ui.Painter, ui.Rect, s.Color), open, leave func()) ui.Element {
	under := ui.NewSignal(false)
	lit := func() bool { return under.Get() || on.Get() }
	return bare(func() {
		icon := ui.Box().Style(s.Width(16), s.Height(16), s.NoShrink(true)).Draw(func(p *ui.Painter, r ui.Rect) {
			k := inksOf(p)
			sign(p, r, pick(ui.Untrack(lit), k.Ink, k.Soft))
		})
		ui.Watch(lit, func(bool, bool) { icon.Repaint() })
		ui.Text(name)
	}).Label(name).Style(s.When(on, s.TextColor(s.Palette.Text))).AccessSelected(on).OnHover(under.Set).OnClick(func() {
		if on.Peek() {
			leave()
		} else {
			open()
		}
	})
}

// wide has the words and the room side by side, or the room alone with one line below it.
func (w *Window) wide(at *ui.Memo[layout]) {
	news := newBulletin()
	typing := func() bool { return w.typing.Get() && w.about.Get() != nil }
	calm := func() bool { return w.idle.Get() && !typing() }
	now := func() string { return keyOf(w.page.Get()) }
	page := func() string {
		switch {
		case typing():
			return "\x00address"
		case calm():
			return ""
		case news.open.Get():
			return "\x00news"
		}
		return now()
	}
	// what is open over the line of the state.
	what := func() string {
		switch {
		case calm() && news.open.Get():
			return "news"
		case calm() && w.asks.Get() && w.page.Get().Help != nil:
			return "help"
		}
		return ""
	}
	// Somebody has pressed the question, so the room may go aside. The news come when the pointer only passes, and it stays.
	open := func() bool { return calm() && w.asks.Get() && w.page.Get().Help != nil }
	d := w.newDesk(at, calm, page, open)
	w.desk = d
	ui.OnCleanup(func() {
		// After a change of the language the next one is there already.
		if w.desk == d {
			w.desk = nil
		}
	})
	d.root = ui.Box().Style(s.Grow(1), s.MinHeight(0)).Placer(d)
	d.root.Children(func() {
		d.picture, d.stage = w.view(at)
		d.legend = w.legend(s.End, ui.LivePose(func() s.Transform { return s.Transform{Y: d.raised.Get(), Scale: 1} })).Style(s.Align(s.Start))
		d.foot, d.ways = w.foot(at, calm)
		d.legend.Style(ui.LiveOpacity(ui.AnimateTo(func() float32 { return pick[float32](w.trail.open.Get() && d.crowds.Get(), 0, 1) }, travel(turning/2))))
		d.tail = w.under(ui.Column()).Children(func() {
			tail := new(stack)
			stays(tail, func() string { return pick(calm(), told(w.page.Get()), "") }, wordless, func(t string) {
				w.written(at, t, 13, 20, 0).Role(ui.RoleStatus).Style(s.Margin(0, 0, 10, 0)).Selectable()
			})
			ui.Show(func() bool { return !typing() }, func() { w.note(at, tail) })
			w.offer(at, news, tail)
		})
		d.block = w.under(ui.Column()).Style(ui.LiveOpacity(d.blink)).Children(func() {
			ui.DynamicOn(page, func(key string) {
				if key == "" {
					return
				}
				ui.Column().Style(d.leaf()).Children(func() {
					switch key {
					case "\x00address":
						w.address(at)
					case "\x00news":
						w.news(at, news)
					default:
						w.say(at, w.while(key), d.blink)
					}
				})
			})
		})
		d.line = w.under(ui.Row()).Style(s.Align(s.Center)).Children(func() {
			ui.DynamicOn(func() string { return pick(calm(), now(), "") }, func(key string) {
				if key != "" {
					w.status(at, w.while(key), news.open.Get)
				}
			})
		})
		d.over = w.under(ui.Column()).Children(func() {
			stays(new(stack), what, wordless, func(what string) {
				if what == "news" {
					w.opens(0, func() { w.news(at, news) })
					return
				}
				w.opens(answers, func() {
					ui.Shortcut(0, ui.KeyEscape, func() { w.asks.Set(false) })
					h := w.page.Peek().Help
					ui.DynamicOnFunc(func() *words.Help {
						if now := w.page.Get().Help; now != nil {
							h = now
						}
						return h
					}, func(h *words.Help) { w.steps(at, h.Do, 0) }, same)
				})
			})
		})
		d.sign = w.under(ui.Box()).Style(d.signs())
		w.sign(d.sign)
	})
	ui.Watch(func() float32 { return d.left.Get() }, func(float32, float32) { w.canvas.Repaint() })
	ui.Effect(func() {
		calm()
		page()
		at.Get()
		d.root.Relayout()
	})
	ui.Watch(w.aside, func(bool, bool) { d.cover(turning, 0) })
	ui.Watch(open, func(on, _ bool) { d.cover(yielding, pick(on, 0, soon)) })
}

// tall is for a high zoom: one part above the other, in a page that scrolls.
func (w *Window) tall(at *ui.Memo[layout]) {
	never := func() bool { return false }
	w.under(ui.ScrollView()).Style(s.Grow(1), s.Padding(func() s.Edges { e := at.Get().edge; return s.Pad(0, e, 0, e) })).Children(func() {
		w.sign(ui.Box().Style(s.Width(signSize), s.Height(signSize), s.Margin(0, 0, signGap, 0), s.NoShrink(true)))
		ui.Show(func() bool { return w.typing.Get() && w.about.Get() != nil }, func() { w.address(at) }, func() {
			all := new(stack)
			stays(all, func() string { return keyOf(w.page.Get()) }, func(string) bool { return false }, func(key string) { w.say(at, w.while(key), nil) })
			w.note(at, all)
			w.offer(at, newBulletin(), all)
		})
		ui.Column().Style(s.Height(300), s.Margin(16, 0, 0, 0)).Children(func() {
			all := s.Of(s.Position(s.Absolute), s.Left(0), s.Right(0), s.Top(0), s.Bottom(0))
			picture, stage := w.view(at)
			picture.Style(all)
			stage.Style(all)
		})
		w.legend(s.Start)
		w.foot(at, never)
	})
}

// keyOf tells one page from another. A number in the title, as that of the stations, makes no other page.
func keyOf(p words.Page) string {
	return strings.Map(func(r rune) rune {
		if unicode.IsDigit(r) {
			return -1
		}
		return r
	}, p.Title)
}

// while gives the page as long as it is this one. Words that are on their way out do not change to those of the next page.
func (w *Window) while(key string) func() words.Page {
	last := w.page.Peek()
	return func() words.Page {
		if p := w.page.Get(); keyOf(p) == key {
			last = p
		}
		return last
	}
}

// opens is something that opens over the line of the state, upwards. It has no ground, which would cut into the floor and into
// the words below it. after: the room goes to the side first.
func (w *Window) opens(after time.Duration, show func()) {
	come := ui.NewAnimated(0, ui.Animation{Duration: turning, Delay: after, Ease: glides})
	come.Set(1)
	ui.Column().Style(s.Padding(overPad), ui.LiveOpacity(come)).Children(show)
}

// status is the page in one line, for a state in which nobody has to do anything.
func (w *Window) status(at *ui.Memo[layout], page func() words.Page, covered func() bool) {
	l := w.lang.Peek()
	// It tells at most one thing more than the title.
	more := func() string {
		p := page()
		all := append([]string{pick(p.Synced, "", p.Lead)}, append(p.Do, p.Facts...)...) // see told
		return whole(l, strings.Join(slices.DeleteFunc(all, func(x string) bool { return x == "" }), " "))
	}
	// Where the steps become the sign, the words come after it.
	come := ui.NewAnimated(1, ui.Animation{})
	if ui.Untrack(func() bool { w.trail.aim(); return w.trail.holds.Get() }) {
		come.Jump(0)
		come.Animate(1, fades(feel.comes, feel.pops))
	}
	ui.Row().IgnoreInput(waitsForWords(come)).Style(passes(), ui.LiveOpacity(come), s.Align(s.Center)).Children(func() {
		ui.Text(func() string { return oneLine(l, page().Title) }).Role(ui.RoleHeading).Level(1).
			Style(s.FontSize(statusSize), s.FixedLineHeight(statusLine), s.FontWeight(s.Semibold), s.NoWrap(true), s.NoShrink(true))
		ui.Row().Style(s.Align(s.Center), s.MinWidth(0)).Children(func() {
			ui.Text(func() string { return pick(w.failed.Get() != "", whole(l, w.failed.Get()), more()) }).Role(ui.RoleStatus).
				Style(s.FontSize(13), s.FixedLineHeight(18), muted, s.When(func() bool { return w.failed.Get() != "" }, s.TextColor(s.Palette.Danger)), s.Balance(true), s.MinWidth(0), s.Margin(0, 0, 0, 14)).
				Hidden(func() bool { return more() == "" && w.failed.Get() == "" })
			ui.DynamicOnFunc(func() *words.Help { return page().Help }, func(h *words.Help) {
				if h != nil {
					bare(func() {
						ui.Text(h.Text)
						arrow(w.asks, true)
					}).Label(h.Text).Style(s.Margin(0, 0, 0, 4)).OnClick(func() { w.asks.Set(!w.asks.Peek()) }).Disabled(covered)
				}
			}, same)
			ui.DynamicOnFunc(func() []words.Button { return page().Buttons }, func(all []words.Button) {
				for _, b := range all {
					bare(func() { ui.Text(b.Text) }).Label(b.Text).OnClick(func() { w.run(b.Deed) }).Disabled(func() bool { return w.busy.Get() != "" })
				}
			}, same)
		})
	})
}

// told is what a sync that goes on has to say. It stands over the line of the state, because it can be longer than that.
func told(p words.Page) string {
	if !p.Synced {
		return ""
	}
	return strings.Trim(p.Lead+"\n"+p.Then, "\n")
}

// oneLine is a title without its line break.
func oneLine(l words.Lang, t string) string {
	return strings.ReplaceAll(t, "\n", pick(l.Dense(), "", " "))
}

var (
	little  = s.Of(s.FontSize(13), s.FixedLineHeight(20))
	muted   = s.TextColor(s.Palette.TextMuted)
	heading = s.FontWeight(s.Semibold)

	// There are two ranks of buttons. quiet and loud have a ground: they are for what the page asks for now, and loud is the
	// one that helps most. All others are bare.
	quiet = s.Of(s.MinHeight(36), s.Padding(6, 18), s.Radius(18), s.FontSize(14), s.FixedLineHeight(20), s.FontWeight(s.Semibold), slowly,
		s.Background(s.Palette.Surface), s.Hover(s.Background(s.Palette.SurfaceHover)), s.FocusVisible(s.Background(s.Palette.SurfaceHover)), s.Pressed(s.Background(s.Palette.SurfacePressed)))
	loud = s.Of(quiet, s.Background(s.Palette.Accent), s.TextColor(s.Palette.AccentText), s.Hover(s.Background(s.Palette.AccentHover)),
		s.FocusVisible(s.Background(s.Palette.AccentHover)), s.Pressed(s.Background(s.Palette.AccentPressed)))
	faint = s.Of(s.MinHeight(28), s.Padding(4, 12), s.Radius(14), s.FontSize(13), s.FixedLineHeight(20), s.NoShrink(true), s.HitSlop(4), muted, slowly,
		s.Hover(s.TextColor(s.Palette.Text)), s.FocusVisible(s.TextColor(s.Palette.Text)))
	// alarmed is such a button that waits for its second press. It is the same thing at the same place: only the words and
	// their color change.
	alarmed = func() s.Attr {
		red := s.TextColor(s.Palette.Danger)
		return s.Of(red, s.Hover(red), s.FocusVisible(red))
	}()
	slowly = ui.Animate(&ui.Transition{Animation: ui.Animation{Duration: soon}, Colors: true})
	// rises is for what a bare button shows. The button itself stays, so that nothing shakes when the pointer is at its edge.
	rises = s.Of(s.GroupHover(s.Translate(0, -2)), s.GroupPressed(s.Translate(0, 0)),
		ui.Animate(&ui.Transition{Animation: ui.Animation{Duration: soon, Ease: ui.EaseOut}, Pose: true}))
)

// pressable is a button before it has a look.
func pressable(radius float32) ui.Element { return near(ui.ButtonBase(), radius) }

// bare is a button without a ground: words, a sign, or both. They get darker and rise a little under the pointer.
func bare(show func()) ui.Element {
	return pressable(pill).Group().Style(faint).Children(func() { ui.Row().Style(rises, s.Gap(6)).Children(show) })
}

// pill is the radius of a shape with round ends.
const pill = -1

// near shows where the keyboard is: a soft ring around the shape of the control, with a gap between the two.
func near(e ui.Element, radius float32) ui.Element {
	on := ui.AnimateTo(func() float32 { return pick[float32](e.FocusVisible(), 1, 0) }, ui.Animation{Duration: soon, Ease: ui.EaseOut})
	ui.Watch(on.Get, func(float32, float32) { e.Repaint() })
	return e.FocusRing(false).DrawOver(func(p *ui.Painter, r ui.Rect) { ring(p, r, radius, on.Peek()) })
}

const ringGap, ringWide = 2, 2

func ring(p *ui.Painter, r ui.Rect, radius, part float32) {
	if part <= 0 {
		return
	}
	const out = ringGap + ringWide
	if radius == pill {
		radius = min(r.W, r.H) / 2
	}
	p.Border(ui.Rect{X: r.X - out, Y: r.Y - out, W: r.W + 2*out, H: r.H + 2*out}, p.Theme().Focus.Alpha(part), ringWide, radius+out)
}

// title is the heading of a page. It is as wide as its longest line.
func (w *Window) title(at *ui.Memo[layout], text func() string) ui.Element {
	l := w.lang.Peek()
	look := func(a layout) s.Attr {
		return s.Of(heading, s.FontSize(a.letter(l)), s.FixedLineHeight(a.titleLine()))
	}
	e := ui.Text(text).Role(ui.RoleHeading).Level(1).Style(heading, s.Dynamic(func() s.Attr {
		a := at.Get()
		return s.Of(look(a), w.tight(text(), look(a), a.col, true))
	}))
	return w.lies(e, func(wide float32) *ui.TextLayout { return w.shaped(ui.Untrack(text), look(at.Peek()), wide) })
}

// shaped is a text as the window has it.
func (w *Window) shaped(t string, look s.Attr, wide float32) *ui.TextLayout {
	l := w.lang.Peek()
	if l == words.Korean {
		t = keepWords(t)
	}
	return w.c.ShapeText(t, s.Of(face(l), look), wide)
}

// tight makes a text as wide as its longest line. A text that takes more than one line has all of its column otherwise, and
// nobody could tell where the words end. Even is for lines of about the same length: the narrowest width that takes no more
// lines. The balance of the system does the same, and does not tell the width.
func (w *Window) tight(t string, look s.Attr, room float32, even bool) s.Attr {
	at := func(width float32) *ui.TextLayout { return w.shaped(t, look, width) }
	all := at(room)
	width := math.Ceil(float64(min(room, all.Width)))
	if lines := len(all.Lines); even && lines > 1 {
		from := int(width / 2)
		width = float64(from + sort.Search(int(width)-from, func(i int) bool { return len(at(float32(from+i)).Lines) <= lines }))
	}
	// Each of two paragraphs has its own lines in that width.
	return s.Of(s.Width(float32(width)), s.Balance(even && strings.Contains(t, "\n")))
}

// part follows one part of the page.
func part[T any](w *Window, get func(words.Page) T) func() T {
	return func() T { return get(w.page.Get()) }
}

// sign tells if there is a sync, whatever stands under it.
func (w *Window) sign(e ui.Element) {
	w.badge = e.Draw(func(p *ui.Painter, r ui.Rect) {
		w.mark.calm = p.ReduceMotion()
		switch next := w.mark.step(p.Now()); {
		case next == swingStep:
			p.RepaintAfter(next)
		case next > 0:
			p.AnimationFrameRate(60)
		}
		w.mark.draw(p, float64(r.X), float64(r.Y), float64(r.W), inksOf(p))
	})
}

// say is what is, where to do something, and what to do there.
func (w *Window) say(at *ui.Memo[layout], page func() words.Page, opacity *ui.Animated) {
	waiting := waitsForWords(opacity)
	w.title(at, func() string { return page().Title })
	type how struct {
		facts             []string
		lead, where, then string
		soon              string // a note that must not wait
		place             words.Place
		do                []string
	}
	of := func() how {
		p := page()
		h := how{facts: p.Facts, lead: p.Lead, where: p.Where, then: p.Then, place: p.Place, do: p.Do}
		if p.Note != nil && p.Note.Soon {
			h.soon = p.Note.Text
		}
		return h
	}
	// A title that says it all has no empty line below it.
	alone := func() bool {
		return len(page().Facts)+len(page().Do) == 0 && same(of(), how{facts: page().Facts, do: page().Do})
	}
	ui.Column().Role(ui.RoleStatus).Style(s.Align(s.Start), s.Margin(func() s.Edges { return s.Pad(pick[float32](alone() && !at.Get().narrow, 0, lead), 0, 0, 0) })).Children(func() {
		ui.DynamicOnFunc(of, func(h how) {
			for _, f := range h.facts {
				ui.Text(f).Style(s.FontFeatures("tnum"))
			}
			if h.lead != "" {
				w.prose(at, h.lead, muted).Selectable()
			}
			first := h.lead == "" && len(h.facts) == 0
			if h.where != "" {
				ui.Row().Style(s.Gap(8), s.Margin(pick[float32](first, 0, 20), 0, 8, 0)).Children(func() {
					ui.Box().Style(s.Width(20), s.Height(20)).Draw(func(p *ui.Painter, r ui.Rect) { place(p, h.place, r, inksOf(p).Soft) })
					ui.Text(h.where).Style(s.FontSize(14), muted)
				})
			}
			w.steps(at, h.do, pick[float32](h.where == "" && !first, 14, 0))
			if h.then != "" {
				w.small(at, h.then).Style(s.Margin(14, 0, 0, 0))
			}
			if h.soon != "" {
				w.prose(at, h.soon, muted).Style(s.Margin(pick[float32](h.lead == "", 0, 14), 0, 0, 0)).Selectable()
			}
		}, same)
	})
	// In the wide window only the line of a state without a step has a help.
	if ui.Untrack(at.Get).narrow {
		ui.DynamicOnFunc(func() *words.Help { return page().Help }, func(h *words.Help) {
			if h != nil {
				w.help(at, h, func() bool {
					p := page()
					return p.Lead == "" && p.Where == "" && p.Then == "" && len(p.Facts) == 0 && len(p.Do) == 0
				})
			}
		}, same)
	}
	ui.DynamicOnFunc(func() []words.Button { return page().Buttons }, func(all []words.Button) {
		if len(all) > 0 {
			ui.Row().IgnoreInput(waiting).Style(s.Wrap(true), s.Gap(8), s.Margin(24, 0, 0, 0)).Children(func() {
				for _, b := range all {
					w.button(b)
				}
			})
		}
	}, same)
	ui.Show(func() bool { return w.failed.Get() != "" }, func() {
		ui.DynamicOn(w.failed.Get, func(t string) {
			w.small(at, t).Role(ui.RoleAlert).Style(s.TextColor(s.Palette.Danger), s.Margin(8, 0, 0, 0))
		})
	})
}

// prose is a text of more than one line, as wide as the longest of them.
func (w *Window) prose(at *ui.Memo[layout], t string, st ...s.Attr) ui.Element {
	return w.written(at, t, 15, 24, 0, st...)
}

// broad is a text of a side page. It has the whole width, and row is how many signs of Chinese fit in a line.
func (w *Window) broad(t string, row float64, st ...s.Attr) ui.Element {
	l := w.lang.Peek()
	t = whole(l, t)
	return ui.Text(t).Style(append(st, evenly(l, t, row))...)
}

// small is one that matters less.
func (w *Window) small(at *ui.Memo[layout], t string) ui.Element {
	return w.written(at, t, 13, 20, 0, muted)
}

// written is a text of this size in the column of the words. less is what else stands in its line.
func (w *Window) written(at *ui.Memo[layout], t string, size, line, less float32, st ...s.Attr) ui.Element {
	l := w.lang.Peek()
	t = whole(l, t)
	look := s.Of(s.FontSize(size), s.FixedLineHeight(line))
	e := ui.Text(t).Style(append(st, s.Dynamic(func() s.Attr {
		room := at.Get().col - less
		return s.Of(look, w.tight(t, look, room, even(l, t, float64(room/size))))
	}))...)
	return w.lies(e, func(wide float32) *ui.TextLayout { return w.shaped(t, look, wide) })
}

// steps are what the user does, one thing after another.
func (w *Window) steps(at *ui.Memo[layout], all []string, top float32) {
	const number = 28
	for i, x := range all {
		ui.Row().Style(s.Align(s.Start), s.Margin(pick(i > 0, 6, top), 0, 0, 0)).Children(func() {
			if len(all) > 1 {
				ui.Textf("%d", i+1).Style(s.Width(number-8), s.NoShrink(true), s.TextAlign(s.Center), s.Margin(0, 8, 0, 0), muted)
			}
			w.written(at, x, 15, 24, pick[float32](len(all) > 1, number, 0))
		})
	}
}

// help is a question that opens its answer below it.
func (w *Window) help(at *ui.Memo[layout], h *words.Help, first func() bool) {
	ui.Column().Style(s.Align(s.Start), s.Margin(func() s.Edges { return s.Pad(pick[float32](first(), -4, 4), 0, 0, 0) })).Children(func() {
		bare(func() {
			ui.Text(h.Text)
			arrow(w.asks, false)
		}).Label(h.Text).Style(s.Margin(0, 0, 0, -12)).OnClick(func() { w.asks.Set(!w.asks.Peek()) })
		ui.Show(w.asks, func() { ui.Column().Style(s.Width(s.Fill)).Children(func() { w.steps(at, h.Do, 14) }) })
	})
}

func (w *Window) button(b words.Button) ui.Element {
	if b.Deed == words.Feedback && w.reports() == nil {
		b.Text = sheetWords[w.lang.Peek()].export // all that this build can do
	}
	return press(b.Text, b.Main, func() { w.run(b.Deed) }).Disabled(func() bool { return w.busy.Get() != "" })
}

func press[V ui.StringValue](text V, main bool, do func()) ui.Element {
	return pressable(pill).Label(text).Style(pick(main, loud, quiet)).OnClick(do).Children(func() { ui.Text(text) })
}

// arrow shows that more opens below, or above, and closes again.
func arrow(open *ui.Signal[bool], above bool) {
	e := ui.Box().Style(s.Width(8), s.Height(16), s.NoShrink(true)).Draw(func(p *ui.Painter, r ui.Rect) {
		shape(p, pick(open.Peek() != above, upShape, downShape), ui.Rect{X: r.X - 7.75, Y: r.Y}, 1.5, inksOf(p).Soft)
	})
	ui.Watch(open.Get, func(bool, bool) { e.Repaint() })
}

// note is something to know that does not stand in the way. It has its place at the lower edge.
func (w *Window) note(at *ui.Memo[layout], of *stack) {
	stays(of, part(w, func(p words.Page) *words.Note { return p.Note }), func(n *words.Note) bool { return n == nil || n.Soon }, func(n *words.Note) {
		ui.Column().Style(s.Align(s.Start), s.Gap(10), s.Margin(func() s.Edges { return s.Pad(pick[float32](at.Get().narrow, 20, 0), 0, 0, 0) })).Children(func() {
			w.small(at, n.Text)
			if n.Button != nil {
				w.lies(w.button(*n.Button), nil)
			}
		})
	})
}

// view makes the room, or the number to compare while a headset asks. canvas shows it, and reaches over the whole width of the
// window, so that the room can move in it. stage lies over the part where it stands, and takes the pointer and the keys.
func (w *Window) view(at *ui.Memo[layout]) (canvas, stage ui.Element) {
	l := roomWords[w.lang.Peek()]
	code := func() string { return w.page.Get().Code }
	digits := ui.Untrack(code)
	coded := ui.AnimateTo(func() float32 { return pick[float32](code() != "", 1, 0) }, travel(turning))
	w.canvas = ui.Box().Draw(func(p *ui.Painter, r ui.Rect) {
		k := inksOf(p)
		w.room.corner = spot{x: float64(r.X), y: float64(r.Y)}
		if d := w.desk; d != nil {
			left := d.left.Peek()
			r.X, r.W = r.X+left, r.W-left
		}
		// The one goes before the other comes.
		if now := w.page.Peek().Code; now != "" {
			digits = now
		}
		turn := coded.Peek()
		if turn > 0 && turn < 1 {
			defer func() { p.Fill(r, k.Paper.Alpha(1-abs(2*turn-1)), 0) }()
		}
		if turn > .5 {
			lights(p, digits, r, k)
			return
		}
		w.asked = false
		if w.desk != nil {
			w.desk.tell()
		}
		w.room.Calm = p.ReduceMotion()
		w.room.Size(float64(r.W), float64(r.H))
		w.room.Step(p.Now())
		w.room.Draw(p, r, k, face(w.lang.Peek()))
		if w.reach(); w.hand.check() {
			w.c.Post(w.pointed)
		}
		if w.shades() != w.inks.Peek() {
			w.c.Post(func() { w.inks.Set(w.shades()) }) // a movement has ended, and its color is gone
		}
		// People move with the states, about 30 a second. Only the view needs more pictures than there are states. A name
		// that is still on its way comes along with them, or alone after the last one.
		switch {
		case w.room.moving:
			p.AnimationFrameRate(pick[float32](w.room.plays, 30, 60))
		case w.room.dirty:
			p.RepaintAfter(100 * time.Millisecond)
		}
	})
	ui.Watch(func() float32 { return coded.Get() }, func(float32, float32) { w.canvas.Repaint() })
	w.stage = ui.Box().Style(s.Grow(1), s.MinHeight(0), s.Radius(6), s.Cursor(func() s.CursorShape { return pick(w.points.Get(), s.CursorPointer, s.CursorGrab) })).Role(ui.RoleImage).Focusable().FocusRing(false)
	// A screen reader spells the number that has to be compared.
	w.stage.Label(func() string {
		if code := code(); code != "" {
			return strings.Join(strings.Split(code, ""), " ")
		}
		return l.label
	})
	w.stage.Children(w.turns)
	ui.Watch(code, func(string, string) { w.canvas.Repaint() })
	ui.Watch(w.settings.Get, func(open, _ bool) {
		w.room.Behind(open)
		w.moved()
	})
	place := func(x, y float32) spot {
		w.reach()
		on := w.stage.LayoutBounds()
		return spot{x: float64(x + on.X), y: float64(y + on.Y)}
	}
	h := &w.hand
	w.stage.OnPointer(func(e ui.PointerEvent) {
		at := place(e.X, e.Y)
		switch {
		case e.Kind == ui.PointerPress && e.Button == 0:
			switch free := h.down(at, e.Clicks > 1); {
			case free && w.settings.Peek():
				// The room is behind the settings. A click on it leads back.
				h.leave()
				w.settings.Set(false)
			case free && e.Clicks == 2:
				h.leave()
				w.room.Reset()
			}
		case e.Kind == ui.PointerMove && h.held:
			if x, y := h.move(at); (x != 0 || y != 0) && !w.settings.Peek() {
				w.room.Turn(x, y)
			}
		case e.Kind == ui.PointerRelease && h.held:
			if id := h.up(at); id != "" {
				w.openDevice(id)
			}
		case e.Kind == ui.PointerCancel:
			h.leave()
		}
		w.pointed()
	})
	w.stage.OnPointerMove(func(x, y float32) {
		if !h.held {
			h.move(place(x, y))
			w.pointed()
		}
	})
	w.stage.OnHover(func(in bool) {
		if !in && !h.held {
			h.leave()
			w.pointed()
		}
	})
	w.stage.OnScroll(func(e ui.ScrollEvent) bool {
		// At a high zoom the page itself scrolls until the user has chosen the room.
		if layoutOf(w.c.Size().Peek()).narrow && !w.stage.Focused() {
			return false
		}
		w.room.Zoom(math.Exp(-float64(e.DY) * .0012))
		w.moved()
		return true
	})
	w.stage.OnKey(func(e ui.KeyEvent) bool {
		if e.Mods&(ui.Ctrl|ui.Alt|ui.Super|ui.Cmd) != 0 {
			return false
		}
		switch e.Key {
		case ui.KeyLeft:
			w.room.Turn(25, 0)
		case ui.KeyRight:
			w.room.Turn(-25, 0)
		case ui.KeyUp:
			w.room.Turn(0, 20)
		case ui.KeyDown:
			w.room.Turn(0, -20)
		case ui.KeyEqual:
			w.room.Zoom(1.2)
		case ui.KeyMinus:
			w.room.Zoom(1 / 1.2)
		case ui.KeyHome:
			w.room.Reset()
		default:
			return false
		}
		w.moved()
		return true
	})
	return w.canvas, w.stage
}

// reach tells the pointer where the picture is now.
func (w *Window) reach() {
	at := w.canvas.LayoutBounds()
	if d := w.desk; d != nil {
		at.X += d.left.Peek()
	}
	w.hand.in = spot{x: float64(at.X), y: float64(at.Y)}
}

// turns is the sign in the corner of the room that the arrow keys turn it now.
func (w *Window) turns() {
	const size, far, half = 32, 8.5, 2.75
	on := w.stage.FocusVisible
	ui.Box().Style(s.Position(s.Absolute), s.Right(6), s.Bottom(6), s.Width(size), s.Height(size), s.Opacity(func() float32 { return pick[float32](on(), 1, 0) }),
		ui.Animate(&ui.Transition{Animation: ui.Animation{Duration: soon}, Opacity: true})).IgnoreInput(true).AccessHidden(true).Draw(func(p *ui.Painter, r ui.Rect) {
		k := inksOf(p)
		p.Fill(r, k.Fill, size/2)
		ring(p, r, pill, 1)
		for _, d := range [][2]float32{{1, 0}, {-1, 0}, {0, 1}, {0, -1}} {
			x, y := r.X+size/2+d[0]*far, r.Y+size/2+d[1]*far
			bx, by := x-d[0]*half, y-d[1]*half
			p.StrokePath(new(ui.Path).MoveTo(bx-d[1]*half, by-d[0]*half).LineTo(x, y).LineTo(bx+d[1]*half, by+d[0]*half).Cap(ui.RoundCap).Join(ui.RoundJoin), 1.5, k.Ink)
		}
	})
}

// legend explains the colors of the picture. st is for the ones of one picture.
func (w *Window) legend(side s.Alignment, st ...s.Attr) ui.Element {
	type ink struct {
		text   string
		orange bool
		dot    bool
		ring   bool
	}
	inks := func() []ink {
		p, has := w.page.Get(), w.inks.Get()
		var out []ink
		if p.Code != "" {
			return nil
		}
		if has.blue {
			out = append(out, ink{text: p.Inks.Headset, dot: true})
		}
		if has.orange {
			out = append(out, ink{text: p.Inks.SteamVR, orange: true, dot: true, ring: p.Inks.Ring})
		}
		if p.Inks.Hint != "" && !has.empty {
			out = append(out, ink{text: p.Inks.Hint})
		}
		return out
	}
	return w.fades(ui.Row()).Style(little, muted, s.Wrap(true), s.MinHeight(pick[float32](side == s.End, 0, 32)), s.GapX(18), s.Justify(side)).Children(func() {
		ui.DynamicOnFunc(inks, func(all []ink) {
			ui.Row().Style(st...).Style(passes(), s.Wrap(true), s.GapX(18)).Children(func() {
				for _, i := range all {
					ui.Row().Style(s.Gap(8)).Children(func() {
						if i.dot {
							ui.Box().Style(s.Width(8), s.Height(8), s.NoShrink(true)).Draw(func(p *ui.Painter, r ui.Rect) {
								k := inksOf(p)
								if i.ring {
									p.StrokePath(new(ui.Path).Circle(r.X+4, r.Y+4, 3.5), 1.5, k.Orange)
									return
								}
								p.Fill(r, pick(i.orange, k.Orange, k.Blue), 4)
							})
						}
						ui.Text(i.text)
					})
				}
			})
		}, same)
	})
}

// choice is one of several words in a row. A dot, as on the floor, stands under the chosen one.
func choice(text string, on func() bool, do func()) ui.Element {
	return pressable(pill).Group().Label(text).Style(faint, s.When(on, s.TextColor(s.Palette.Text))).AccessSelected(on).OnClick(do).Children(func() {
		ui.Text(text).Style(s.NoWrap(true), rises)
		chosen(on)
	})
}

// chosen is the dot under what is chosen.
func chosen(on func() bool) {
	ui.Box().Style(s.Position(s.Absolute), s.Left(s.Percent(50)), s.Margin(0, 0, 0, -2), s.Bottom(-1), s.Width(4), s.Height(4), s.Radius(2),
		s.Background(s.Palette.Text)).Hidden(func() bool { return !on() })
}

// footHigh is the height of the last line of the room and of a side page.
const footHigh = 52

// foot is the last line of the room. It has the four things that a sync needs, until the two worlds are one: see trail.go.
// After that the title tells what is missing, also while the stream has a pause. At its end are the two ways to look at the
// room.
func (w *Window) foot(at *ui.Memo[layout], calm func() bool) (all, ways ui.Element) {
	l := roomWords[w.lang.Peek()]
	whole := func() bool {
		i := w.inks.Get()
		return !i.empty && i.person && i.one
	}
	all = w.fades(ui.Row()).Style(little, muted, s.MinHeight(footHigh), s.NoShrink(true), s.Padding(func() s.Edges {
		return pick(at.Get().narrow, s.Pad(8, 0), s.Pad(0, 0, 2*lastLine-footHigh, 0))
	})).Children(func() {
		w.newTrail(at, calm)
		// It is as wide as the line, so that what leaves it at its end stays where it was.
		ways = ui.Row().Style(s.Position(s.Absolute), s.Left(0), s.Right(0), s.Top(0),
			s.Bottom(func() float32 { return pick[float32](at.Get().narrow, 0, 2*lastLine-footHigh) }), s.Justify(s.End), s.Align(s.Center)).Children(func() {
			ui.Show(w.turned.Get, func() {
				bare(func() { ui.Text(l.reset).Style(s.NoWrap(true)) }).Style(s.Margin(0, 0, 0, 22)).OnClick(func() { w.room.Reset(); w.moved() })
			})
			ui.Show(whole, func() {
				ui.Row().Style(passes(), s.Margin(0, -12, 0, 12), s.NoShrink(true)).Role(ui.RoleGroup).Label(l.views).Children(func() {
					choice(l.room, func() bool { return !w.body.Get() }, func() { w.scope(false) })
					choice(l.body, w.body.Get, func() { w.scope(true) })
				})
			})
		})
	})
	return
}
