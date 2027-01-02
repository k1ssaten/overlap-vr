package setup

import (
	"bytes"
	"encoding/binary"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
	"unicode/utf16"
)

// smallDump holds the records that Windows writes for a failure at this address.
func smallDump(at time.Time, address uint64, modules map[string]uint64) []byte {
	var names, list bytes.Buffer
	le := binary.LittleEndian
	const listAt = 512
	namesAt := listAt + 4 + len(modules)*moduleSize
	_ = binary.Write(&list, le, uint32(len(modules)))
	for path, base := range modules {
		record := make([]byte, moduleSize)
		le.PutUint64(record, base)
		le.PutUint32(record[8:], 0x10000)
		le.PutUint32(record[20:], uint32(namesAt+names.Len()))
		list.Write(record)
		name := utf16.Encode([]rune(path))
		_ = binary.Write(&names, le, uint32(2*len(name)))
		_ = binary.Write(&names, le, name)
	}
	b := make([]byte, listAt)
	copy(b, "MDMP")
	le.PutUint32(b[8:], 2)
	le.PutUint32(b[12:], 32)
	le.PutUint32(b[20:], uint32(at.Unix()))
	le.PutUint32(b[32:], exception)
	le.PutUint32(b[40:], 128)
	le.PutUint32(b[44:], moduleList)
	le.PutUint32(b[52:], listAt)
	le.PutUint32(b[128+8:], 0xc0000005)
	le.PutUint64(b[128+24:], address)
	return append(append(b, list.Bytes()...), names.Bytes()...)
}

func TestACrashNamesTheModuleAndNoFolder(t *testing.T) {
	folder, now := t.TempDir(), time.Date(2026, 1, 2, 3, 4, 5, 0, time.UTC)
	raw := smallDump(now, 0x7ffa00006077, map[string]uint64{
		`C:\Program Files\Steam\vrserver.exe`:               0x7ff700000000,
		`D:\Private Name\driver_second.dll`:                 0x7ffa00000000,
		`C:\Users\Private Name\x\driver_first.dll`:          0x7ffb00000000,
		`C:\Users\Private Name\x\driver_Private Name's.dll`: 0x7ffc00000000,
	})
	path := filepath.Join(folder, "vrserver.exe.42.dmp")
	for name, b := range map[string][]byte{"vrserver.exe.42.dmp": raw, "vrserver.exe.43.dmp": raw[:600], "vrmonitor.exe.1.dmp": []byte("MDMP"), "other.exe.7.dmp": raw} {
		if err := os.WriteFile(filepath.Join(folder, name), b, 0600); err != nil {
			t.Fatal(err)
		}
	}
	written, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	got := string(crashes(folder, written.ModTime()))
	if got != "2026-01-02T03:04:05Z crash program=vrserver code=c0000005 module=driver_second.dll+6077 drivers=first,second\n" {
		t.Fatal(got)
	}
	if got := crashes(folder, written.ModTime().Add(8*24*time.Hour)); len(got) != 0 {
		t.Fatalf("an old crash: %s", got)
	}
}

func TestServerLogNamesDrivers(t *testing.T) {
	raw := strings.Join([]string{
		`10:20:30.1 [Info] - Loaded server driver second (IServerTrackedDeviceProvider_004) from D:\Private\driver_second.dll`,
		`10:20:31.1 [Warning] - Not loading driver first because it is disabled in settings`,
		`10:20:31.2 [Warning] - Not loading driver third because it was blocked by a previous safe mode event`,
		`10:20:32.1 [Info] - second: Enabled hook for IVRServerDriverHost005::TrackedDevicePoseUpdated`,
		`10:20:32.2 [Info] - [Input] attempting to load default config from file:///D:/Private/drivers/x.json`,
		`10:20:33.1 [Info] - Exception c0000005`,
		`10:20:40.1 [Info] - Found saved crash timestamp time 1 -- Using safe mode`,
		`10:20:50.1 [Info] - [vrserver] Graceful exit`,
	}, "\n")
	want := `10:20:30 driver.second.loaded
10:20:31 driver.first.disabled
10:20:31 driver.third.blocked
10:20:32 driver.second.hook.ivrserverdriverhost005
10:20:33 server.crash_signal
10:20:40 server.safe_mode
10:20:50 server.ended
`
	if got := string(serverEvents([]byte(raw))); got != want {
		t.Fatal(got)
	}
}
