//go:build !windows

package engine

import (
	"syscall"
	"time"
)

func processCPU() (time.Duration, error) {
	var r syscall.Rusage
	if err := syscall.Getrusage(syscall.RUSAGE_SELF, &r); err != nil {
		return 0, err
	}
	return time.Duration(r.Utime.Sec+r.Stime.Sec)*time.Second +
		time.Duration(r.Utime.Usec+r.Stime.Usec)*time.Microsecond, nil
}
