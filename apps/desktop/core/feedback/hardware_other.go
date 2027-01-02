//go:build !windows

package feedback

func hardware(filter) (string, string) { return "", "" }

func Elevated() bool { return false }
