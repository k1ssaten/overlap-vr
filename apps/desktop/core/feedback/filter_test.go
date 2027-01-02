package feedback

import (
	"strings"
	"testing"
)

func TestReceiverIDsStayOutOfFeedback(t *testing.T) {
	const line = "time=2026-01-01T00:00:00Z level=INFO msg="
	f := newFilter([]string{"AB12CD34EF"})
	out := string(f.text("log.txt", []byte(line+"device shutdown accepted\n"+line+"receiver=ab12cd34ef\n")))
	if !strings.Contains(out, "device shutdown accepted") || strings.Contains(strings.ToUpper(out), "AB12CD34EF") || !strings.Contains(out, "1 lines left out") {
		t.Fatal(out)
	}
}

func TestOnlyExactErrorValuesSurvive(t *testing.T) {
	const prefix = `time=2026-12-29T21:43:15Z level=INFO msg="driver installed" error=`
	f := newFilter([]string{"Receiver42"})
	for _, value := range []string{"<nil>", "no-bluetooth", "denied", `"SteamVR was not found"`, `"exit SteamVR before replacing this driver"`, `"SteamVR does not answer: 306"`} {
		line := prefix + value + "\n"
		if got := string(f.text("log.txt", []byte(line))); got != line {
			t.Errorf("lost %q in %q", value, got)
		}
	}
	for _, value := range []string{
		"Alice", "ALICE_42", "123456789", "0xABCDEF", "Receiver42", "LHR-C419000A",
		`"open C:\Users\Alice\config"`, "/home/alice", "192.168.1.12", "fe80::42",
		"<nil> Alice", "<nil>/private/Alice", "denied-alice", "denied error=<nil>",
		`"SteamVR was not found: Alice"`, `"SteamVR does not answer: Alice"`, `"SteamVR does not answer: 306 Alice"`, `"SteamVR was not found" owner=Alice`,
		`"SteamVR was not found\" Alice"`, "denied\tAlice", "denied\x00Alice",
	} {
		if got := string(f.text("log.txt", []byte(prefix+value+"\n"))); got != prefix+"[omitted]\n" {
			t.Errorf("unsafe error %q produced %q", value, got)
		}
	}
	// A known value must still pass the machine-specific privacy checks.
	if got := string(newFilter([]string{"denied"}).text("log.txt", []byte(prefix+"denied\n"))); strings.Contains(got, "denied") {
		t.Fatal(got)
	}
}
