// Package filewait handles short Windows file locks during installation and saves.
package filewait

import (
	"errors"
	"os"
	"runtime"
	"syscall"
	"time"
)

// Retry repeats an operation for at most two seconds on Windows. An open
// file can prevent replacement of the file or a rename of its parent.
func Retry(do func() error) error {
	err := do()
	if err == nil || runtime.GOOS != "windows" {
		return err
	}
	deadline := time.Now().Add(2 * time.Second)
	for errors.Is(err, syscall.Errno(5)) || errors.Is(err, syscall.Errno(32)) {
		left := time.Until(deadline)
		if left <= 0 {
			break
		}
		time.Sleep(min(100*time.Millisecond, left))
		err = do()
	}
	return err
}

func Rename(from, to string) error {
	return Retry(func() error { return os.Rename(from, to) })
}
