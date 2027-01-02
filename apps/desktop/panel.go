package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"image"
	"image/draw"
	"log/slog"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"time"

	"github.com/egoist/mygo"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

const (
	// SteamVR stores the user’s startup choice under this key.
	panelKey     = "io.github.haor.overlap"
	panelSharp   = 1.6 // 1536 by 960 physical pixels, independent of the monitor
	panelMeters  = 2.4
	panelFrame   = time.Second / 30
	panelLooks   = 80 * time.Millisecond
	panelAsks    = 500 * time.Millisecond
	panelBattery = 30 * time.Second
	panelAgain   = 10 // s
	panelSteady  = 5  // consecutive checks, one second apart, before opening OpenVR
	panelPart    = 30 // s: SteamVR starts the part some seconds after its driver
	partAlone    = time.Minute

	// A picture from memory empties the panel for a moment.
	panelRest = 300 * time.Millisecond // a change has come to its end
	panelMost = 2 * time.Second        // a change without an end, or a picture that SteamVR says nothing about
	panelRoom = 10 * time.Second       // the room alone
	panelWait = time.Minute            // the longest wait for a word about a picture
	panelLost = 100                    // pictures without a word. SteamVR has memory for 200.
)

type panel struct {
	engine *engine.Engine
	log    *slog.Logger
	data   string
	icon   []byte
	open   func(steamvr.Options) (steamvr.Session, error)
	up     func(opening bool) bool
	do     look.Actions

	mu         sync.Mutex
	marker     string // only while this process is opening the panel
	session    uint64 // SteamVR that owns this connection and its graphics
	listed     string // what the list of the closed SteamVR says about this app: "", on, off
	listFailed bool   // the last attempt to enter the list failed while SteamVR was closed
	before     bool   // this app has run before the SteamVR of now
	parted     bool   // the part has already carried a card in the SteamVR of now
}

func (p *panel) run(ctx context.Context) {
	// OpenVR and Direct3D want to be called from one thread.
	runtime.LockOSThread()
	// SteamVR may know this app from an older version, which did not have the part.
	if o := cardOptions(p.data, ""); fileExists(o.Manifest) {
		if err := p.describe(o); err != nil {
			p.log.Warn("SteamVR's list of programs", "error", err)
		}
	}
	failed, up, refusals := "", 0, 0
	for {
		select {
		case <-ctx.Done():
			p.list(false)
			return
		case <-time.After(time.Second):
		}
		// Asking for a panel would start SteamVR, or the rest of it, so all of it must run already. While it ends or
		// begins, its programs come and go.
		if up++; !p.up(true) {
			p.engine.SetPanelUnavailable(false)
			failed, up, refusals, p.parted = "", 0, 0, false // the next SteamVR gets its own line in the log
			p.list(true)
		} else {
			p.listed = ""
		}
		if up < panelSteady {
			continue
		}
		p.session = p.engine.DriverSession()
		if !p.recordOpening(ctx, "") {
			if failed != "startup" && ctx.Err() == nil {
				p.log.Error("panel startup blocked in this SteamVR")
			}
			p.engine.SetPanelUnavailable(ctx.Err() == nil)
			failed, up = "startup", panelSteady-panelAgain
			continue
		}
		s, err := p.connect()
		if err != nil {
			p.finishOpening()
			var refused steamvr.Refused
			if errors.As(err, &refused) && refused == steamvr.Refused(setup.AccessDenied) {
				why := p.refusal()
				if refusals++; why == engine.StartAsUsual && refusals < panelPart {
					continue // the part may still come
				}
				p.engine.SetCardRefused(why)
			} else {
				p.engine.SetPanelUnavailable(true)
			}
			if err.Error() != failed {
				if refused != "" {
					p.log.Warn("fault pc.card_refused." + string(refused))
				} else {
					p.log.Warn("no panel in SteamVR", "error", err)
				}
			}
			failed, up = err.Error(), panelSteady-panelAgain
			continue
		}
		failed, refusals, p.parted = "", 0, steamvr.ThroughPart(s)
		p.engine.SetPanelUnavailable(false)
		p.log.Info("the panel is in SteamVR", "through_part", steamvr.ThroughPart(s))
		p.serve(ctx, s, p.finishOpening)
		s.Close()
		p.finishOpening()
		p.log.Info("the panel has left SteamVR")
		up = -panelAgain // SteamVR may need a moment to end
	}
}

// Restarting this app must not repeat a crash. A new SteamVR gets a fresh attempt.
func (p *panel) mark() (path, key string) {
	return filepath.Join(p.data, "panel", "opening"), fmt.Sprintf("%s/%d\n", mygo.App.Version(), p.session)
}

// Graphics startup can now occur long after OpenVR startup. A successful
// connection must not erase a previous crash while presenting the first frame.
func (p *panel) recordOpening(ctx context.Context, suffix string) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	if ctx.Err() != nil {
		return false
	}
	path, key := p.mark()
	path += suffix
	b, err := os.ReadFile(path)
	if err != nil && !os.IsNotExist(err) {
		p.log.Warn("cannot check panel startup", "error", err)
		return true
	}
	if string(b) == key+key {
		return false
	}
	if string(b) == key {
		key += key
	}
	if err = os.MkdirAll(filepath.Dir(path), 0o700); err == nil {
		err = os.WriteFile(path, []byte(key), 0o600)
	}
	if err != nil {
		p.log.Warn("cannot record panel startup", "error", err)
		return true
	}
	p.marker = path
	return true
}

// The app can quit while OpenVR is still opening on its own thread.
func (p *panel) finishOpening() {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.marker != "" {
		if err := os.Remove(p.marker); err != nil && !os.IsNotExist(err) {
			// A scanner can deny deletion but still allow an ordinary write.
			if err := os.Truncate(p.marker, 0); err != nil {
				p.log.Warn("cannot clear panel startup", "error", err)
			}
		}
		p.marker = ""
	}
}

func (p *panel) connect() (steamvr.Session, error) {
	o := cardOptions(p.data, p.engine.Runtime())
	o.Log = p.log
	if err := p.describe(o); err != nil {
		return nil, err
	}
	return p.open(o)
}

// cardOptions are the same for the app and for its part in SteamVR.
func cardOptions(data, runtime string) steamvr.Options {
	return steamvr.Options{
		Version: mygo.App.Version(), Runtime: runtime, Key: panelKey, Name: "Overlap VR",
		Icon: filepath.Join(data, "panel", "icon.png"), Manifest: filepath.Join(data, "panel", "app.vrmanifest"),
		Width: look.CardWidth, Height: look.CardHeight, Meters: panelMeters,
	}
}

// describe writes the files that tell SteamVR about the app.
func (p *panel) describe(o steamvr.Options) error {
	app, err := os.Executable()
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(o.Icon), 0o700); err != nil {
		return err
	}
	if err := os.WriteFile(o.Icon, p.icon, 0o600); err != nil {
		return err
	}
	return steamvr.WriteManifest(o.Manifest, o.Key, app, o.Icon)
}

func fileExists(path string) bool {
	_, err := os.Stat(path)
	return err == nil
}

// refusal tells what brings the card back into a SteamVR that has refused this app.
func (p *panel) refusal() engine.CardRefusal {
	on, known := p.engine.Listed(panelKey)
	// SteamVR starts a part that has ended only with its next start.
	if p.listFailed || on && p.before && !p.parted || known && !on && !p.engine.Store.ListedOff() {
		return engine.StartAsUsual // the part should be there, or the user does not want it
	}
	return engine.RestartHelps
}

// list keeps the entry of this app in the list of a closed SteamVR, so that the next one starts the part. It is only for a
// SteamVR that has refused this app, because all others are asked while they run. An app that runs wants its card, whatever the
// setting says. Without the app only the setting counts.
func (p *panel) list(running bool) {
	store := p.engine.Store
	p.before = p.before || p.engine.SteamVRClosed()
	if !store.SteamVRElevated() {
		return
	}
	on, want := running || store.Settings().WithSteamVR, "off"
	if on {
		want = "on"
	}
	if p.listed == want {
		return
	}
	o := cardOptions(p.data, "")
	var is, changed bool
	var err error
	if !fileExists(o.Manifest) {
		err = p.describe(o)
	}
	if err == nil {
		is, changed, err = p.engine.List(o.Manifest, o.Key, on, store.ListedOff())
	}
	if errors.Is(err, setup.ErrInUse) {
		return // SteamVR is still ending, or already here again
	}
	p.listed = want // after another failure the next SteamVR is the next chance
	p.listFailed = err != nil
	if changed {
		store.KeepListedOff(!is)
	}
	if err != nil {
		p.log.Warn("SteamVR's list of programs", "error", err)
		return
	}
	p.log.Info("SteamVR's list of programs", "wanted", want, "on", is, "changed", changed)
}

// serve owns all OpenVR and card state on the session thread. A slow
// action can outlive a card, but its result belongs only to that card.
func (p *panel) serve(ctx context.Context, s steamvr.Session, works func()) {
	var shown string
	starts := p.starts(s)
	works()
	tick := time.NewTicker(panelLooks)
	defer tick.Stop()
	var card *panelCard
	var followed, checked time.Time
	defer p.engine.SetBatteries(nil)
	defer p.engine.PollTrackerRoles(nil)
	defer p.engine.EndPower()
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
		events, quit := s.Events()
		if quit || ctx.Err() != nil {
			return
		}
		now := time.Now()
		p.engine.PollPower(s, now)
		if now.Sub(checked) >= panelBattery {
			p.engine.SetBatteries(s.Batteries())
			checked = now
		}
		if now.Sub(followed) >= panelAsks {
			// A killed server can leave OpenVR silent. A stalled server
			// still has its driver session.
			if !p.up(false) {
				return
			}
			p.engine.PollTrackerRoles(s.TrackerRole)
			starts = p.follow(s, starts)
			followed = now
		}
		if !s.Visible() {
			if card != nil {
				tick.Reset(panelLooks)
				if err := s.Hide(); err != nil && !card.failed {
					p.engine.SetPanelUnavailable(true)
					p.log.Warn("releasing the panel", "error", err)
					return
				}
				card.report(p.log)
				card = nil
			}
			continue
		}
		first := card == nil
		if first {
			card = &panelCard{begin: now}
			if !p.recordOpening(ctx, "-graphics") {
				p.log.Error("panel graphics blocked in this SteamVR")
				p.engine.SetPanelUnavailable(ctx.Err() == nil)
				card.failed = true
				continue
			}
			tick.Reset(panelFrame)
		}
		// The card stays in SteamVR without a picture. The next time that the user opens it is the next chance.
		fail := func(err error) {
			p.engine.SetPanelUnavailable(true)
			p.log.Error("the panel is not drawn", "error", err)
			p.finishOpening()
			card.failed = true
		}
		if card.failed {
			continue
		}
		where := s.Picture()
		if where == steamvr.NotLoaded {
			fail(errors.New("SteamVR could not load the picture from memory"))
			continue
		}
		status := p.engine.Status()
		if code := status.PageEvent(); code != shown && p.log != nil {
			shown = code
			p.log.Info("shown page=pc."+code, "surface", "steamvr_panel")
		}
		img := card.frame(now, words.Of(mygo.App.Locale()), status, events, p.do)
		if where != steamvr.OnCard {
			img = card.rare(now, where == steamvr.Loading)
		}
		if img == nil {
			continue
		}
		drawn := time.Now()
		if err := s.Show(img); err != nil {
			fail(err)
			continue
		}
		if s.Picture() != steamvr.OnCard {
			card.sent, card.at, card.next = append(card.sent[:0], img.Pix...), now, now.Add(panelRoom)
			if !card.memory {
				card.memory = true
				card.view.Rest()
				tick.Reset(panelLooks)
			}
		}
		card.images++
		card.draw += drawn.Sub(now)
		card.show += time.Since(drawn)
		if first {
			p.finishOpening()
			p.engine.SetPanelUnavailable(false)
			p.log.Info("the panel is open", "ms", time.Since(now).Milliseconds(), "draw_us", drawn.Sub(now).Microseconds(), "from_memory", card.memory)
		}
	}
}

type panelCard struct {
	view          *look.Card
	feed          statusFeed
	result        <-chan outcome
	image         *image.RGBA
	change        look.Change // from the last frame
	touched       bool        // a press or its end came with it
	begin         time.Time
	draw, show    time.Duration
	images, rooms int
	failed        bool

	// Only for pictures from memory.
	memory     bool
	sent       []byte    // the last one
	at, next   time.Time // when it went, and when the room alone may go again
	began, was time.Time // of a change that has not gone yet: its first and its last step
	lost       int       // pictures in a row that SteamVR has said nothing about
}

// rare gives a picture that is worth a panel without one for a moment: after a change of the words, the buttons or the devices
// or a deed of the user, once that has come to its end, and now and then for the room.
func (c *panelCard) rare(now time.Time, loading bool) *image.RGBA {
	if c.change == look.All || c.touched {
		if c.was = now; c.began.IsZero() {
			c.began = now
		}
	}
	if !loading {
		c.lost = 0
	} else if c.lost >= panelLost || now.Sub(c.at) < min(panelMost<<min(c.lost, 9), panelWait) {
		// SteamVR takes no pictures while the headset sleeps, and keeps the memory of each one. Awake again, it says a word
		// about them. Until then the wait grows, but nobody shall look at an empty card for long.
		return nil
	}
	due := false
	if !c.began.IsZero() {
		if now.Sub(c.was) < panelRest && now.Sub(c.began) < panelMost {
			return nil
		}
		c.began = time.Time{}
		due = !bytes.Equal(c.image.Pix, c.sent)
	} else if !now.Before(c.next) {
		c.next = now.Add(time.Second)
		due = loading || apart(c.image.Pix, c.sent) // without a word from SteamVR the panel may still be empty
	}
	if !due {
		return nil
	}
	if loading {
		c.lost++
	}
	return c.image
}

// apart tells if somebody sees a difference: more than a mark in the room that trembles.
func apart(a, b []byte) bool {
	n := 0
	for i := 0; i < len(a); i += 4 {
		for k := range 3 {
			if d := int(a[i+k]) - int(b[i+k]); d > 24 || d < -24 {
				n++
				break
			}
		}
	}
	return n > len(a)/4/1000
}

// outcome is what came of something that was pressed.
type outcome struct {
	about *look.About
	err   error
}

func (c *panelCard) frame(now time.Time, lang words.Lang, status engine.Status, events []steamvr.Pointer, do look.Actions) *image.RGBA {
	select {
	case r := <-c.result:
		c.view.Done(r.about, r.err)
		c.result = nil
	default:
	}
	if c.view == nil {
		c.view = look.NewCard(lang)
	} else {
		c.view.SetLanguage(lang)
	}
	status.Update = engine.Update{} // Desktop offers must not redraw the card.
	if c.feed.changed(status) {
		c.view.Show(status)
	}
	c.touched = false
	for _, e := range events {
		c.touched = c.touched || e.Kind == "down" || e.Kind == "up"
		if target, ok := c.view.Point(e.Kind, e.X, e.Y); ok {
			done := make(chan outcome, 1)
			c.result = done
			act := target.Act
			go func() {
				about, err := act(do)
				done <- outcome{about, err}
			}()
		}
	}
	c.change = c.view.Step(now)
	switch {
	case c.image == nil || c.change == look.All:
		c.image = ui.RenderDraw(look.CardWidth, look.CardHeight, panelSharp, c.view.Draw)
	case c.change == look.OnlyRoom:
		// Retain static text and controls. A whole texture upload used less
		// shared memory than a boxed update on the measured driver.
		r := c.view.RoomRect()
		room := ui.RenderDraw(int(r.W), int(r.H), panelSharp, c.view.DrawRoom)
		at := image.Pt(int(r.X*panelSharp+.5), int(r.Y*panelSharp+.5))
		draw.Draw(c.image, room.Rect.Add(at), room, image.Point{}, draw.Src)
		c.rooms++
	default:
		return nil
	}
	return c.image
}

func (c *panelCard) report(log *slog.Logger) {
	n := time.Duration(max(c.images, 1))
	log.Info("the panel is closed", "pictures", c.images, "room_only", c.rooms, "from_memory", c.memory, "failed", c.failed, "open_ms", time.Since(c.begin).Milliseconds(),
		"draw_us", (c.draw / n).Microseconds(), "show_us", (c.show / n).Microseconds())
}

// starts puts the setting of the app into SteamVR's own list.
func (p *panel) starts(s steamvr.Session) bool {
	on, was := p.engine.Store.Settings().WithSteamVR, s.Starts()
	if err := s.SetStarts(on); err != nil {
		p.log.Warn("SteamVR's list", "error", err)
	}
	if on || was {
		p.engine.Store.KeepListedOff(!on)
	}
	return s.Starts()
}

// follow keeps the setting here and the switch in SteamVR's list the same. The one that was changed last counts.
func (p *panel) follow(s steamvr.Session, before bool) bool {
	if there := s.Starts(); there != before {
		_, _, err := p.engine.Store.UpdateSettings(func(v *store.Settings) { v.WithSteamVR = there })
		if err != nil {
			p.log.Warn("saving the SteamVR startup setting", "error", err)
		}
		p.engine.Store.KeepListedOff(false) // this was the user
		return there
	}
	if p.engine.Store.Settings().WithSteamVR != before {
		return p.starts(s)
	}
	return before
}
