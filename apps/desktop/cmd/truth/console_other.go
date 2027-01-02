//go:build !windows

package main

import (
	"bufio"
	"io"
	"os"
)

// SteamVR and our driver are only on Windows. Here the program can only be built and tested.

const voiceArg = "-voice"

type silent struct{}

func (silent) Say(_, _ string) {}
func (silent) Silent() uint32  { return 1 }
func (silent) Chinese() bool   { return true }

func newVoice() voice    { return silent{} }
func speak(io.Reader)    {}
func beep(sound)         {}
func prepareConsole()    {}
func clearsScreen() bool { return true }
func waitForEnter() bool {
	_, err := bufio.NewReader(os.Stdin).ReadString('\n')
	return err == nil
}
