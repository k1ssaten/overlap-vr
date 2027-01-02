//go:build !windows

// Package clock is the steady clock of this computer, in seconds. On Windows it is the performance counter, which other
// processes read too.
package clock

import "time"

var start = time.Now()

// Now is the time in seconds since a fixed moment.
func Now() float64 { return time.Since(start).Seconds() }
