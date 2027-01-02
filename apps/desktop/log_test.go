package main

import (
	"archive/zip"
	"bytes"
	"io/fs"
	"log/slog"
	"net"
	"os"
	"os/exec"
	"runtime/debug"
	"strings"
	"testing"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/feedback"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

func TestBoundedLogDoesNotIdentifyUsersOrEndpoints(t *testing.T) {
	out, path := openLog(t.TempDir())
	if path == "" {
		t.Fatal("no log")
	}
	defer func() {
		if f := out.(*logFile).file; f != nil {
			f.Close()
		}
	}()
	log := slog.New(slog.NewTextHandler(out, &slog.HandlerOptions{ReplaceAttr: logAttr}))
	for range 600 {
		log.Info(strings.Repeat("a", 8192))
	}
	log.Error("file", "error", &os.PathError{Path: "private-folder", Err: os.ErrPermission})
	log.Error("link", "error", &net.OpError{Addr: &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)}, Err: os.ErrDeadlineExceeded})
	for _, p := range []string{path, path + ".old"} {
		b, err := os.ReadFile(p)
		if err != nil || len(b) > logLimit || len(b) == 0 {
			t.Fatalf("log bytes %d, error %v", len(b), err)
		}
		if bytes.Contains(b, []byte("private-folder")) || bytes.Contains(b, []byte("127.0.0.1")) {
			t.Fatal("private data in log")
		}
	}
}

func TestPanicReachesZipAfterRestart(t *testing.T) {
	if dir := os.Getenv("OVERLAP_TEST_PANIC_DIR"); dir != "" {
		if err := crashOutput(dir, slog.Default()); err != nil {
			t.Fatal(err)
		}
		go func() { panic("do-not-export-this-message") }()
		select {}
	}
	dir := t.TempDir()
	cmd := exec.Command(os.Args[0], "-test.run=^TestPanicReachesZipAfterRestart$")
	cmd.Env = append(os.Environ(), "OVERLAP_TEST_PANIC_DIR="+dir)
	if err := cmd.Run(); err == nil {
		t.Fatal("child did not crash")
	}
	var log bytes.Buffer
	if err := crashOutput(dir, slog.New(slog.NewTextHandler(&log, nil))); err != nil {
		t.Fatal(err)
	}
	debug.SetCrashOutput(nil, debug.CrashOptions{})
	if !strings.Contains(log.String(), "previous run crashed") {
		t.Fatal("no restart note")
	}
	path, err := feedback.Export(t.Context(), dir, dir, feedback.PC{}, &link.Client{})
	if err != nil {
		t.Fatal(err)
	}
	z, err := zip.OpenReader(path)
	if err != nil {
		t.Fatal(err)
	}
	defer z.Close()
	data, err := fs.ReadFile(z, "pc/crash.txt.old")
	if err != nil || !bytes.Contains(data, []byte("log_test.go:")) || bytes.Contains(data, []byte("do-not-export")) {
		t.Fatalf("bad crash trace %s, %v", data, err)
	}
}

func TestShowLogReportsAnUnavailableFile(t *testing.T) {
	dir := t.TempDir()
	if err := os.Mkdir(dir+"/log.txt", 0700); err != nil {
		t.Fatal(err)
	}
	_, path := openLog(dir)
	var out bytes.Buffer
	s := &Service{logPath: path, log: slog.New(slog.NewTextHandler(&out, nil))}
	if err := s.ShowLog(); err == nil || !strings.Contains(out.String(), "pc.log_unavailable") {
		t.Fatalf("press returned %v, log %s", err, out.String())
	}
}
