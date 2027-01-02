package engine

import (
	"log/slog"
	"runtime/metrics"
	"time"
)

const frameTime = 20 * time.Millisecond

type usage struct {
	start                time.Time
	updates, poses, late int
	longest              time.Duration
}

func (u *usage) update(log *slog.Logger, due, end time.Time, poses int) {
	u.updates++
	u.poses += poses
	// Include scheduler delays and time spent waiting for the aligner.
	elapsed := end.Sub(due)
	u.longest = max(u.longest, elapsed)
	if elapsed > frameTime {
		u.late++
	}
	if end.Sub(u.start) >= 10*time.Minute {
		u.report(log, end)
		*u = usage{start: end}
	}
}

func (u *usage) report(log *slog.Logger, now time.Time) {
	s := []metrics.Sample{{Name: "/memory/classes/heap/objects:bytes"}}
	metrics.Read(s)
	cpu, err := processCPU()
	if err != nil {
		log.Warn("process CPU time unavailable", "error", err)
	}
	log.Info("cost", "seconds", now.Sub(u.start).Seconds(), "process_cpu_ms_total", cpu.Milliseconds(),
		"heap_bytes", s[0].Value.Uint64(), "head_poses", u.poses, "updates", u.updates,
		"late", u.late, "longest_ms", float64(u.longest.Microseconds())/1000)
}
