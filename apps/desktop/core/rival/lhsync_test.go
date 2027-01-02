package rival

import (
	"bufio"
	"strings"
	"testing"
)

func TestTheStateOfLHSyncIsRead(t *testing.T) {
	var l LHSync
	for text, want := range map[string]bool{
		`{"type":"status","alignment":{"has":true,"locked":false}}` + "\n" + `{"type":"event","code":"x"}`: true,
		"broken\n" + `{"type":"status","alignment":{"has":false}}`:                                         false,
	} {
		if l.read(bufio.NewScanner(strings.NewReader(text))); l.Aligns() != want {
			t.Errorf("%s: %v", text, l.Aligns())
		}
	}
}

func TestPartialStatusCannotTakeDevicesBackFromLHSync(t *testing.T) {
	var l LHSync
	l.read(bufio.NewScanner(strings.NewReader(`{"type":"status","alignment":{"has":true}}
{"type":"status","alignment":{}}
{"type":"status"}`)))
	if !l.Aligns() {
		t.Fatal("the last complete status still has an alignment")
	}
	l.read(bufio.NewScanner(strings.NewReader(`{"type":"status","alignment":{"has":false}}`)))
	if l.Aligns() {
		t.Fatal("ignored a complete release")
	}
}
