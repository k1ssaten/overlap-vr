// Package rival watches other programs that align the same devices.
package rival

import (
	"bufio"
	"context"
	"encoding/json"
	"os"
	"sync/atomic"
	"time"
)

// pipe of LHSync's service. It sends its state as lines of JSON.
const pipe = `\\.\pipe\LHSync`

// LHSync tells if LHSync has an alignment and moves the devices.
type LHSync struct{ aligns atomic.Bool }

// Aligns is true while LHSync moves the devices.
func (l *LHSync) Aligns() bool { return l.aligns.Load() }

// Run watches until the context ends.
func (l *LHSync) Run(ctx context.Context) {
	for ctx.Err() == nil {
		if f, err := os.OpenFile(pipe, os.O_RDWR, 0); err == nil {
			stop := context.AfterFunc(ctx, func() { f.Close() })
			l.read(bufio.NewScanner(f))
			stop()
			f.Close()
			l.aligns.Store(false)
		}
		select {
		case <-ctx.Done():
		case <-time.After(3 * time.Second):
		}
	}
}

func (l *LHSync) read(s *bufio.Scanner) {
	s.Buffer(make([]byte, 1<<16), 1<<22)
	for s.Scan() {
		var m struct {
			Type      string `json:"type"`
			Alignment struct {
				Has *bool `json:"has"`
			} `json:"alignment"`
		}
		if json.Unmarshal(s.Bytes(), &m) == nil && m.Type == "status" && m.Alignment.Has != nil {
			l.aligns.Store(*m.Alignment.Has)
		}
	}
}
