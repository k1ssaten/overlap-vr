package engine

import "github.com/k1ssaten/overlap-vr/apps/desktop/core/align"

// For the tests that need the words too, which this package cannot import.

func (e *Engine) Hear(m any)                  { e.hear(m) }
func (e *Engine) Aligner() *align.Aligner     { return e.aligner }
func (e *Engine) StatusAt(now float64) Status { return e.status(now) }
