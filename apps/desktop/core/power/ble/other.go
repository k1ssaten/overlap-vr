//go:build !windows

package ble

func New() (Radio, error) { return nil, NoAdapter }
