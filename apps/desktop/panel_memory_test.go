package main

import (
	"bytes"
	"context"
	"errors"
	"image"
	"log/slog"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/steamvr"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

// memoryCard plays what serve does with a card whose pictures go through memory, at its own pace.
type memoryCard struct {
	panelCard
	now     time.Time
	status  engine.Status
	do      look.Actions
	loads   time.Duration // SteamVR needs this long for the next picture
	there   time.Time     // when it has the last one
	sentAt  []time.Duration
	started time.Time
}

func newMemoryCard() *memoryCard {
	m := &memoryCard{now: time.Now(), status: cardStatus(-.3), loads: 100 * time.Millisecond}
	m.started = m.now
	m.frame(m.now, words.English, m.status, nil, nil)
	m.send()
	m.view.Rest()
	m.play(3 * time.Second) // the opening of the card
	m.sentAt = nil
	return m
}

func (m *memoryCard) send() {
	m.sent, m.at, m.next = append(m.sent[:0], m.image.Pix...), m.now, m.now.Add(panelRoom)
	m.there = m.now.Add(m.loads)
	m.sentAt = append(m.sentAt, m.now.Sub(m.started))
}

func (m *memoryCard) step(events ...steamvr.Pointer) {
	m.now = m.now.Add(panelLooks)
	m.frame(m.now, words.English, m.status, events, m.do)
	if m.rare(m.now, m.now.Before(m.there)) != nil {
		m.send()
	}
}

func (m *memoryCard) play(long time.Duration) {
	for end := m.now.Add(long); m.now.Before(end); {
		m.step()
	}
}

func (m *memoryCard) expect(t *testing.T, what string, pictures int) {
	t.Helper()
	if len(m.sentAt) != pictures {
		t.Errorf("%s: %d pictures, wanted %d, at %v", what, len(m.sentAt), pictures, m.sentAt)
	}
	m.sentAt = nil
}

func TestPicturesFromMemoryAreRare(t *testing.T) {
	m := newMemoryCard()
	m.play(30 * time.Second)
	m.expect(t, "nothing happens", 0)

	r := m.view.Buttons()[0].Rect
	x, y := float64(r.X+r.W/2), float64(r.Y+r.H/2)
	for i := range 40 {
		m.step(steamvr.Pointer{Kind: "move", X: x + float64(i%2)*300, Y: y})
	}
	m.play(time.Second)
	m.expect(t, "the laser goes over a button", 0)

	// The hands move all the time. The room alone is worth a picture only now and then.
	for i := range 500 {
		m.status = cardStatus(-.3 - float64(i%60)*.02)
		m.step()
	}
	for i, at := range m.sentAt {
		if i > 0 && at-m.sentAt[i-1] < panelRoom {
			t.Errorf("the room alone after %v", at-m.sentAt[i-1])
		}
	}
	if n := len(m.sentAt); n < 2 || n > 4 {
		t.Errorf("%d pictures in 40 s of moving hands", n)
	}
	m.status = cardStatus(-.3)
	m.play(2 * panelRoom)
	m.sentAt = nil

	for i := range 200 {
		m.status = cardStatus(-.3 - float64(i%2)*.002)
		m.step()
	}
	m.expect(t, "a hand trembles", 0)

	// Another page: once, when it is there, with the moving room beside it.
	m.status.View.Say = align.Asleep
	was := m.now
	m.play(3 * time.Second)
	if len(m.sentAt) == 1 {
		if after := m.sentAt[0] - was.Sub(m.started); after < panelRest || after > panelRest+3*panelLooks {
			t.Errorf("the other page came after %v", after)
		}
	}
	m.expect(t, "another page", 1)
}

// opens lets the settings of the card open.
type opens struct{ look.Actions }

func (opens) About() look.About { return look.About{} }

func TestAPressIsSeenOnAPictureFromMemory(t *testing.T) {
	m := newMemoryCard()
	m.do = opens{}
	r := m.view.Buttons()[0].Rect
	x, y := float64(r.X+r.W/2), float64(r.Y+r.H/2)
	m.step(steamvr.Pointer{Kind: "move", X: x, Y: y})
	m.step(steamvr.Pointer{Kind: "down", X: x, Y: y})
	m.step(steamvr.Pointer{Kind: "up", X: x, Y: y})
	m.play(3 * time.Second)
	m.expect(t, "a press that opens a page", 1)
}

func TestPicturesFromMemoryWaitForEachOther(t *testing.T) {
	m := newMemoryCard()
	m.loads = time.Second
	pages := []align.Say{align.Asleep, align.Aligned}
	for i := range 40 {
		m.status.View.Say = pages[i%2]
		m.play(400 * time.Millisecond)
	}
	for i, at := range m.sentAt {
		if i > 0 && at-m.sentAt[i-1] < m.loads {
			t.Errorf("a picture %v after another one that was not loaded", at-m.sentAt[i-1])
		}
	}
	if len(m.sentAt) < 5 {
		t.Error("the changes did not reach the panel:", m.sentAt)
	}
	// SteamVR says nothing about a picture.
	m.loads, m.sentAt = time.Hour, nil
	for i := range 20 {
		m.status.View.Say = pages[i%2]
		m.play(400 * time.Millisecond)
	}
	for i, at := range m.sentAt {
		if i > 0 && at-m.sentAt[i-1] < panelMost {
			t.Errorf("did not wait: %v", at-m.sentAt[i-1])
		}
	}
	if len(m.sentAt) < 2 {
		t.Error("one lost picture stops all others:", m.sentAt)
	}
}

// SteamVR stops answering and answers again. Nobody has to do anything for the card then.
func TestPicturesFromMemoryComeBack(t *testing.T) {
	m := newMemoryCard()
	page := 0
	// Each second another picture, never the one before.
	next := func() {
		page++
		m.status = cardStatus(-.3 + float64(page%7)*.2)
		m.status.View.Say = []align.Say{align.Asleep, align.Aligned}[page%2]
		m.play(time.Second)
	}
	m.loads = time.Hour
	for range 33 {
		next()
	}
	waits := []time.Duration{2 * time.Second, 4 * time.Second, 8 * time.Second, 16 * time.Second}
	if len(m.sentAt) != len(waits)+1 {
		t.Fatalf("%d attempts in 33 s, wanted %d: %v", len(m.sentAt), len(waits)+1, m.sentAt)
	}
	for i, wait := range waits {
		if gap := m.sentAt[i+1] - m.sentAt[i]; gap < wait || gap > wait+time.Second {
			t.Errorf("attempt %d after %v, wanted %v", i+2, gap, wait)
		}
	}
	next()
	if bytes.Equal(m.sent, m.image.Pix) {
		t.Fatal("this test needs a change that has not gone yet")
	}
	m.loads, m.there, m.sentAt = 100*time.Millisecond, m.now, nil
	m.play(500 * time.Millisecond)
	if !bytes.Equal(m.sent, m.image.Pix) {
		t.Error("SteamVR answers again, but the panel has an old picture")
	}
	m.expect(t, "back again", 1)
	next()
	next()
	m.expect(t, "at the usual pace again", 2)
}

// Somebody who puts the headset on again and sees an empty card does not think of opening it anew.
func TestPicturesFromMemoryAfterALongSleep(t *testing.T) {
	m := newMemoryCard()
	m.loads = time.Hour
	m.status.View.Say = align.Asleep
	m.play(30 * time.Minute)
	// SteamVR takes pictures again, but never says a word about the ones before.
	m.loads, m.sentAt = 100*time.Millisecond, nil
	was := m.now
	m.play(2 * time.Minute)
	if len(m.sentAt) == 0 || m.sentAt[0]-was.Sub(m.started) > 70*time.Second {
		t.Errorf("the card stays empty for too long: %v after %v", m.sentAt, was.Sub(m.started))
	}
	// A night: SteamVR gives the memory of 200 pictures.
	m.loads, m.sentAt = 100*time.Hour, nil
	m.play(time.Second)
	m.status.View.Say = align.Aligned
	for range 12 * 60 * 60 {
		m.now = m.now.Add(time.Second)
		if m.rare(m.now, true) != nil {
			m.send()
		}
	}
	if n := len(m.sentAt); n > 120 {
		t.Errorf("%d pictures in a night", n)
	}
}

// SteamVR takes no pictures while the headset sleeps. It keeps the memory of each one, and has room for 200.
func TestPicturesFromMemoryWhileTheHeadsetSleeps(t *testing.T) {
	m := newMemoryCard()
	m.loads = time.Hour
	m.status.View.Say = align.Asleep
	m.play(time.Second)
	m.expect(t, "another page", 1)
	m.play(2 * panelRoom)
	if n := len(m.sentAt); n < 1 || n > 2 {
		t.Errorf("the panel may be empty, and %d pictures go in 20 s", n)
	}
	m.sentAt = nil
	pages := []align.Say{align.Asleep, align.Aligned}
	for i := range 500 {
		m.status.View.Say = pages[i%2]
		m.play(2 * time.Second)
	}
	if n := len(m.sentAt); n < 2 || n > 25 {
		t.Errorf("%d pictures in 17 minutes", n)
	}
	m.play(10 * time.Minute)
	m.loads, m.there = 100*time.Millisecond, m.now
	m.play(time.Second)
	m.sentAt = nil
	m.status.View.Say = align.Asleep
	m.play(3 * time.Second)
	m.status.View.Say = align.Aligned
	m.play(3 * time.Second)
	m.expect(t, "awake again, two other pages", 2)
}

// fullPanel is a session on a graphics card without room.
type fullPanel struct {
	hiddenPanel
	visible      *atomic.Bool
	fault        *error
	where        steamvr.Picture
	shows, hides *atomic.Int32
	loads        steamvr.Picture // what comes of a picture from memory
	closed       *atomic.Int32
}

func (s *fullPanel) Visible() bool { return s.visible.Load() }
func (s *fullPanel) Show(*image.RGBA) error {
	s.shows.Add(1)
	if *s.fault == nil {
		s.where = steamvr.Loading
	}
	return *s.fault
}
func (s *fullPanel) Events() ([]steamvr.Pointer, bool) {
	if s.where == steamvr.Loading {
		s.where = s.loads
	}
	return nil, false
}
func (s *fullPanel) Picture() steamvr.Picture { return s.where }
func (s *fullPanel) Hide() error {
	s.where = steamvr.OnCard
	s.hides.Add(1)
	return nil
}

func TestTheCardStaysWithoutAPicture(t *testing.T) {
	for _, c := range []struct {
		name  string
		fault error
		loads steamvr.Picture
		well  bool
	}{
		{"neither way works", errors.New("the panel from memory: RequestFailed (23)"), steamvr.Loaded, false},
		{"SteamVR cannot load it", nil, steamvr.NotLoaded, false},
		{"from memory", nil, steamvr.Loaded, true},
	} {
		t.Run(c.name, func(t *testing.T) {
			var log strings.Builder
			dir := t.TempDir()
			e := engine.New(engine.Options{Data: dir, Log: slog.New(slog.DiscardHandler)})
			p := &panel{engine: e, log: slog.New(slog.NewTextHandler(&log, nil)), data: dir, up: func(bool) bool { return true }}
			var visible atomic.Bool
			var shows, hides atomic.Int32
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			ended := make(chan struct{})
			go func() {
				p.serve(ctx, &fullPanel{visible: &visible, fault: &c.fault, loads: c.loads, shows: &shows, hides: &hides}, func() {})
				close(ended)
			}()
			for opening := int32(1); opening <= 3; opening++ {
				before := shows.Load()
				visible.Store(true)
				time.Sleep(700 * time.Millisecond)
				if n := shows.Load() - before; n < 1 || !c.well && n > 1 || n > 2 {
					t.Errorf("opening %d: %d pictures", opening, n)
				}
				if bad := e.Status().Setup.PanelUnavailable; bad == c.well {
					t.Errorf("opening %d: a fault on the page of the PC: %v", opening, bad)
				}
				visible.Store(false)
				time.Sleep(200 * time.Millisecond)
				if hides.Load() != opening {
					t.Errorf("opening %d: the panel was cleared %d times", opening, hides.Load())
				}
			}
			select {
			case <-ended:
				t.Error("the card left SteamVR")
			default:
			}
			cancel()
			<-ended
			if n := strings.Count(log.String(), "level=ERROR"); (n != 0) == c.well || n > 3 {
				t.Errorf("%d errors in the log: %s", n, log.String())
			}
			if p.marker != "" {
				t.Error("a picture that fails counts as a crash")
			}
		})
	}
}
