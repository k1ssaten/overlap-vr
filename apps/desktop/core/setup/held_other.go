//go:build !windows

package setup

func replacementError(err error) error { return err }
