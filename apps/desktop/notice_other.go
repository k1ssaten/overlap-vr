//go:build !windows

package main

import "time"

func processStart() (time.Time, error) { return time.Now(), nil }

func (*windows) watchUI(time.Time) func() { return func() {} }
