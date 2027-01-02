package setup

import "testing"

func TestServerEventFields(t *testing.T) {
	raw := []byte("10:20:30 Could not load driver overlap from C:\\Users\\Private\\token\n10:20:31 Found base station LHB-12345678 at 10.1.2.3\n10:20:32 Unhandled exception: secret\nanother message\n")
	if got := string(serverEvents(raw)); got != "10:20:30 driver.overlap.load_failed\n10:20:31 station.found\n10:20:32 server.crash_signal\n" {
		t.Fatal(got)
	}
}
