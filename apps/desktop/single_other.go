//go:build !windows

package main

// onlyCopy leaves it to MyGo's lock.
func onlyCopy(bool, func()) bool { return true }
