package setup

import (
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestHeldRegistration(t *testing.T) {
	for _, change := range []bool{false, true} {
		path := filepath.Join(t.TempDir(), "openvrpaths.vrpath")
		write(t, path, `{"external_drivers":[]}`)
		o, original, err := snapshot(path)
		if err != nil {
			t.Fatal(err)
		}
		o["external_drivers"] = []string{"ours"}
		f, err := os.Open(path)
		if err != nil {
			t.Fatal(err)
		}
		const newer = `{"external_drivers":["another"]}`
		released := make(chan error, 1)
		time.AfterFunc(250*time.Millisecond, func() {
			var err error
			if change {
				err = os.WriteFile(path, []byte(newer), 0600)
			}
			f.Close()
			released <- err
		})
		err = writeJSON(path, o, original)
		if e := <-released; e != nil {
			t.Fatal(e)
		}
		saved, readErr := os.ReadFile(path)
		if readErr != nil || change && (err == nil || string(saved) != newer) || !change && (err != nil || string(saved) == string(original)) {
			t.Errorf("concurrent edit %v: save %v, read %v, got %s", change, err, readErr, saved)
		}
	}
}

func TestReadOnlyRegistrationStaysProtected(t *testing.T) {
	path := filepath.Join(t.TempDir(), "openvrpaths.vrpath")
	write(t, path, `{"external_drivers":[]}`)
	o, original, err := snapshot(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(path, 0400); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(path, 0600)
	o["external_drivers"] = []string{"ours"}
	if err := writeJSON(path, o, original); !errors.Is(err, os.ErrPermission) {
		t.Fatal(err)
	}
	if b, err := os.ReadFile(path); err != nil || string(b) != string(original) {
		t.Fatal("changed a read-only registration")
	}
}

func TestHeldRegistrationBeyondShortWait(t *testing.T) {
	path := filepath.Join(t.TempDir(), "openvrpaths.vrpath")
	write(t, path, `{"external_drivers":[]}`)
	o, original, err := snapshot(path)
	if err != nil {
		t.Fatal(err)
	}
	o["external_drivers"] = []string{"new"}
	f, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	err = writeJSON(path, o, original)
	f.Close()
	if !errors.Is(err, ErrFileHeld) {
		t.Fatalf("held registration: %v", err)
	}
	if err := writeJSON(path, o, original); err != nil {
		t.Fatal(err)
	}
}

func TestReplacementDistinguishesHeldAndReadOnly(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "target")
	write(t, path, "old")
	denied := &os.LinkError{Op: "rename", Old: filepath.Join(dir, "staged"), New: path, Err: fs.ErrPermission}
	if err := replacementError(denied); !errors.Is(err, fs.ErrPermission) {
		t.Fatal("directory access alone does not prove a sharing conflict")
	}
	f, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if err := replacementError(denied); !errors.Is(err, ErrFileHeld) {
		t.Errorf("writable target and directory: %v", err)
	}
	if err := os.Chmod(path, 0400); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(path, 0600)
	if err := replacementError(denied); !errors.Is(err, fs.ErrPermission) || errors.Is(err, ErrFileHeld) {
		t.Errorf("read-only target: %v", err)
	}
	if got, err := os.ReadFile(path); err != nil || string(got) != "old" {
		t.Fatal("the probe changed the target")
	}
	if entries, err := os.ReadDir(dir); err != nil || len(entries) != 1 {
		t.Fatal("the probe left files behind")
	}
}
