package engine

import (
	"encoding/json"
	"io"
	"log/slog"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/sim"
)

func TestRecallSight(t *testing.T) {
	e := New(Options{Data: t.TempDir(), Log: slog.New(slog.NewTextHandler(io.Discard, nil))})
	now := 100.
	room := sim.New(1, func() float64 { return now })
	var layout link.Layout
	e.aligner.Open = room.SteamVR
	e.aligner.HeadsetTime = func() (float64, bool) { return 0, true }
	e.aligner.Send = func(v any) {
		if m, ok := v.(link.Layout); ok {
			layout = m
		}
	}
	connect := link.Connected{Hello: link.Hello{ID: "headset"}}
	e.hear(connect)
	var world string
	run := func(seconds float64, recheck bool) {
		for end := now + seconds; now < end; {
			from := now
			now += .02
			name, poses := room.HeadsInHeadset(from, now)
			world = name
			e.hear(link.Heads{Room: name, Poses: poses, Recheck: recheck})
			e.aligner.Step(now)
		}
	}
	run(3, false)
	state := func(extra string) {
		var m link.State
		if err := json.Unmarshal([]byte(`{"t":"s","room":"`+world+`","awake":true,"known":true`+extra+`}`), &m); err != nil {
			t.Fatal(err)
		}
		e.hear(m)
	}
	want := func(say align.Say, sight string) {
		t.Helper()
		s := e.status(now)
		if s.View.Say != say || s.RecallSight != sight {
			t.Fatalf("got %s %q, want %s %q", s.View.Say, s.RecallSight, say, sight)
		}
	}
	state("")
	run(.5, false)
	want(align.Slept, "") // Older headsets omit the key.
	state(`,"recallSight":"none"`)
	want(align.Slept, "none")
	state(`,"recallSight":"seen"`)
	want(align.Slept, "seen")
	state("")
	want(align.Slept, "")
	state(`,"recallSight":"unknown"`)
	want(align.Slept, "")
	e.hear(link.State{Room: world, Awake: false, Known: true, RecallSight: "seen"})
	want(align.Slept, "") // The state arrives before the next decision.
	state(`,"recallSight":"seen"`)
	e.hear(room.Answer(layout))
	run(10, false)
	state(`,"recallSight":"seen"`)
	want(align.Aligned, "")
	run(.5, true)
	state(`,"recallSight":"seen"`)
	want(align.Relook, "seen")
	room.Sleep()
	room.Wake()
	run(.5, false)
	want(align.Slept, "")
	state(`,"recallSight":"none"`)
	run(.5, false)
	want(align.Slept, "none")
	e.hear(link.Closed{})
	if e.status(now).RecallSight != "" {
		t.Fatal("a sighting survived disconnect")
	}
	e.hear(connect)
	if e.status(now).RecallSight != "" {
		t.Fatal("a new link inherited a sighting")
	}
}
