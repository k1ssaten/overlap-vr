package steamvr

import (
	"os"
	"os/exec"
	"testing"
	"time"

	"golang.org/x/sys/windows"
)

// The other process of the next test: an app that joins the pipe, says nothing and ends.
func TestPipeApp(t *testing.T) {
	if os.Getenv("OVERLAP_PIPE_APP") == "" {
		t.Skip("only for the next test")
	}
	name, err := pipeName()
	if err != nil {
		t.Fatal(err)
	}
	if _, err := windows.CreateFile(name, windows.GENERIC_READ|windows.GENERIC_WRITE, 0, nil, windows.OPEN_EXISTING, 0, 0); err != nil {
		t.Fatal(err)
	}
	time.Sleep(2 * time.Second)
	os.Exit(0)
}

// Nobody reads the pipe here, as in a part that hangs in OpenVR.
func TestThePartEndsAfterItsAppWithoutReadingThePipe(t *testing.T) {
	app := exec.Command(os.Args[0], "-test.run=^TestPipeApp$")
	app.Env = append(os.Environ(), "OVERLAP_PIPE_APP=1")
	time.AfterFunc(500*time.Millisecond, func() { app.Start() })
	conn, err := waitForApp()
	if err != nil {
		t.Skip("a part runs on this computer:", err)
	}
	defer conn.Close()
	ended := make(chan time.Time, 1)
	gone := endAfter(windows.Handle(conn.Fd()), func() { ended <- time.Now() })
	if gone() {
		t.Error("the part would leave an app that only opens its session again")
	}
	if err := app.Wait(); err != nil {
		t.Fatal(err)
	}
	if !gone() {
		t.Error("the part would wait for an app that has ended")
	}
	left := time.Now()
	select {
	case at := <-ended:
		if at.Sub(left) < 2*time.Second {
			t.Error("no time to close the session:", at.Sub(left))
		}
	case <-time.After(10 * time.Second):
		t.Fatal("the part would stay until SteamVR ends")
	}
}
