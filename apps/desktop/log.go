package main

import (
	"errors"
	"io"
	"log/slog"
	"net"
	"os"
	"path/filepath"
	"runtime/debug"
	"sync"
)

const logLimit = 2 << 20

// Keep operating system error codes without user folders or network endpoints.
func logAttr(_ []string, a slog.Attr) slog.Attr {
	err, ok := a.Value.Any().(error)
	if !ok {
		return a
	}
	var path *os.PathError
	var rename *os.LinkError
	var op *net.OpError
	switch {
	case errors.As(err, &path):
		err = path.Err
	case errors.As(err, &rename):
		err = rename.Err
	case errors.As(err, &op):
		err = op.Err
	}
	return slog.Any(a.Key, err)
}

type logFile struct {
	mu   sync.Mutex
	file *os.File
	size int64
}

func openLog(data string) (io.Writer, string) {
	path := filepath.Join(data, "log.txt")
	os.MkdirAll(data, 0o700)
	f, err := os.OpenFile(path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		return os.Stderr, ""
	}
	info, err := f.Stat()
	if err != nil {
		f.Close()
		return os.Stderr, ""
	}
	return &logFile{file: f, size: info.Size()}, path
}

func (l *logFile) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.file == nil {
		return os.Stderr.Write(p)
	}
	if l.size+int64(len(p)) > logLimit {
		path := l.file.Name()
		err := l.file.Close()
		l.file = nil
		if err == nil {
			err = os.Rename(path, path+".old")
		}
		if err == nil {
			l.file, err = os.OpenFile(path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
		}
		if err != nil {
			log := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{ReplaceAttr: logAttr}))
			log.Error("log rotation failed", "error", err)
			return os.Stderr.Write(p)
		}
		l.size = 0
	}
	n, err := l.file.Write(p)
	l.size += int64(n)
	return n, err
}

// Keep the last nonempty crash across clean restarts. The runtime duplicates the handle.
func crashOutput(data string, log *slog.Logger) error {
	path := filepath.Join(data, "crash.txt")
	if info, err := os.Stat(path); err == nil && info.Size() > 0 {
		log.Warn("previous run crashed", "time_of_crash", info.ModTime())
		if err := os.Rename(path, path+".old"); err != nil {
			return err
		}
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	defer f.Close()
	return debug.SetCrashOutput(f, debug.CrashOptions{})
}
