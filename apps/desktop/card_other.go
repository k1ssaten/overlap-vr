//go:build !windows

package main

func servePart(string, string) {}

func startedBySteamVR() bool            { return false }
func startOnDesktop(string, bool) error { return nil }
