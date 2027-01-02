// Package ble provides short, serial connections to the power characteristic.
package ble

import (
	"context"
	"errors"
	"time"
)

var (
	NoAdapter  = errors.New("no-bluetooth")
	Disabled   = errors.New("bluetooth-off")
	Denied     = errors.New("denied")
	GATTDenied = errors.New("GATT status 3")
	NotFound   = errors.New("not-found")
	ScanFailed = errors.New("scan")
)

type Advertisement struct {
	Name    string
	Address uint64
}

// Scan ends shortly after all targets have advertised. Keep listening
// during the tail for a second radio with the same name.
type Scan struct {
	Limit time.Duration
	Found func([]Advertisement) bool
}

func (s Scan) Wait(ctx context.Context, changed <-chan struct{}, stopped <-chan error, list func() []Advertisement) error {
	limit := time.After(s.Limit)
	var tail <-chan time.Time
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case err := <-stopped:
			return err
		case <-changed:
			if s.Found(list()) {
				changed = nil
				tail = time.After(500 * time.Millisecond)
			}
		case <-tail:
			return nil
		case <-limit:
			return nil
		}
	}
}

// Radio belongs to one goroutine, from New to Close. Disconnect ends a successful Connect.
type Radio interface {
	Adapter(context.Context) error
	Scan(context.Context, Scan) ([]Advertisement, error)
	Connect(ctx context.Context, address uint64, generation int) (readable bool, err error)
	Read(context.Context) ([]byte, error)
	Write(context.Context, []byte) error
	Disconnect()
	Close()
}
