package engine

import (
	"bytes"
	"log/slog"
	"strings"
	"testing"
	"time"
)

func TestCostReportsOnlyTheCurrentInterval(t *testing.T) {
	var out bytes.Buffer
	log := slog.New(slog.NewTextHandler(&out, nil))
	start := time.Now()
	u := usage{start: start}
	u.update(log, start, start.Add(time.Millisecond), 3)
	if out.Len() != 0 {
		t.Fatal("reported too soon")
	}
	at := start.Add(10 * time.Minute)
	u.update(log, at.Add(-33*time.Millisecond), at, 4)
	first := out.String()
	if !strings.Contains(first, "head_poses=7 updates=2 late=1 longest_ms=33") || strings.Contains(first, "unavailable") {
		t.Fatal(first)
	}
	out.Reset()
	u.report(log, at.Add(time.Second))
	if !strings.Contains(out.String(), "head_poses=0 updates=0 late=0") {
		t.Fatal(out.String())
	}
}
