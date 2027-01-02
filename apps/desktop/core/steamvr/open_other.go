//go:build !windows

package steamvr

import "time"

func open(Options) (direct, error) { return nil, ErrNone }

func openPart(Options) (Session, error) { return nil, errNoPart }

// ServeApp is the work of the part.
func ServeApp(Options, time.Duration, func()) error { return ErrNone }
