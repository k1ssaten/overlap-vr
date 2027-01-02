package feedback

import (
	"archive/zip"
	"bytes"
	"compress/gzip"
	"context"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/clock"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
)

func unpack(t *testing.T, path string) map[string]string {
	t.Helper()
	z, err := zip.OpenReader(path)
	if err != nil {
		t.Fatal(err)
	}
	defer z.Close()
	files := map[string]string{}
	for _, file := range z.File {
		r, err := file.Open()
		if err != nil {
			t.Fatal(err)
		}
		raw, err := io.ReadAll(r)
		r.Close()
		if err != nil {
			t.Fatal(err)
		}
		files[file.Name] = string(raw)
	}
	return files
}

// Use a real authenticated pair. Include a forbidden value in each input class.
func TestFeedbackArchive(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("USERNAME", "UserSeven")
	t.Setenv("COMPUTERNAME", "RoomSeven")
	denied := []string{"UserSeven", "RoomSeven", "LHB-17ABB123", "LHR-C419000A", "ABC-Private9", "192.168.1.90", "fe80::fc2:12", "::1", "v3:" + strings.Repeat("ba", 32), "state.json", "memory.json", "room.bin", "photo.png", "vrserver.txt", "PrivatePixelData", "HiddenName"}
	pcLine := "time=2026-12-28T10:20:10.756+09:00 level=INFO msg="
	headsetLine := "2026-12-28 10:20:15.100 Overlap: "
	dirty := func(prefix string) string {
		var lines strings.Builder
		lines.WriteString(prefix + "\"joining -> aligned\"\n")
		// The last two are plain words. No rule can know them, and no line of ours has text of the user.
		for _, v := range denied[:len(denied)-2] {
			lines.WriteString(prefix + "\"" + v + "\"\n")
			lines.WriteString(prefix + "\"headset: ready after " + v + "\"\n")
		}
		lines.WriteString(prefix + "\"headset: crash at C:\\Users\\HiddenName\\main.go\"\n")
		return lines.String()
	}
	logs := map[string]string{"log.txt": dirty(pcLine), "log.txt.old": dirty(pcLine),
		"crash.txt.old": "panic: RoomSeven\nmain.run()\n\tC:\\Users\\HiddenName\\source\\main.go:37 +0x28\n"}
	for _, name := range []string{"state.json", "room.bin", "memory.json", "photo.png", "vrserver.txt"} {
		logs[name] = "PrivatePixelData"
	}
	for name, data := range logs {
		if err := os.WriteFile(filepath.Join(dir, name), []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
	}
	const trace = "# 0.12.3 987654 PICO_6.4.0\nF 1 1.367 -9.78e-05\nL 0.021 1 2\nT 1 0 2\nA 4.2 0 1\nR 1 2 0\nO 0 2 ; 3 ; 4 ; 5\n"
	const measure = "numbers/measure-1766587654321.txt"
	const late = "numbers/late-1766587654321.txt"
	files := map[string]string{"log.txt": dirty(headsetLine), "log.txt.old": dirty(headsetLine),
		"crash-main.txt":   "at io.github.haor.overlap.Link.update(Link.kt:45)\nHiddenName in crash message\n",
		"exit-anchors.txt": "pc 41ca libtracking.so\n192.168.1.90\n", measure: trace, late: trace}
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	host := link.Host{Hello: link.Hello{ID: "test", Model: "Earlier model", App: "0.12.2"}, Keys: map[string]string{}, Clock: clock.Now, Allow: func(string) string { return "" }}
	host.Serve = func(ctx context.Context, send func(any) error, in <-chan link.Line) {
		reply := func(m map[string]any) bool {
			req, ok := <-in
			if !ok || req.T != "report" || json.Unmarshal(req.Data, &m) != nil {
				return false
			}
			return send(m) == nil
		}
		if !reply(map[string]any{"model": "PICO Space Pro", "app": "0.12.3", "system": "Android 14", "language": "UserSeven"}) {
			return
		}
		for name, s := range files {
			var b bytes.Buffer
			z := gzip.NewWriter(&b)
			z.Write([]byte(s))
			z.Close()
			for b.Len() > 0 {
				piece := b.Next(64)
				if !reply(map[string]any{"name": name, "data": piece, "last": b.Len() == 0}) {
					return
				}
			}
		}
		if !reply(map[string]any{"done": true}) {
			return
		}
		// A rejected measurement alone contributes no file. A retained one is a real part.
		for _, data := range []string{"PrivatePixelData", trace} {
			var b bytes.Buffer
			gz := gzip.NewWriter(&b)
			gz.Write([]byte(data))
			gz.Close()
			if !reply(map[string]any{}) || !reply(map[string]any{"name": measure, "data": b.Bytes(), "last": true}) ||
				!reply(map[string]any{"done": true, "partial": true}) {
				return
			}
		}
		<-ctx.Done()
	}
	if err := host.Listen("127.0.0.1:0"); err != nil {
		t.Fatal(err)
	}
	go host.Run(ctx)
	ready := make(chan struct{}, 1)
	c := link.Client{ID: "pc", Name: "RoomSeven", Address: host.Address(), Book: store.Open(filepath.Join(t.TempDir(), "book.json")),
		Tell: func(v any) {
			if _, ok := v.(link.Connected); ok {
				ready <- struct{}{}
			}
		}}
	go c.Run(ctx)
	select {
	case <-ready:
	case <-ctx.Done():
		t.Fatal("no connection")
	}
	pc := PC{App: "0.12.3", Language: "zh-Hans", Streamer: "RoomSeven", Serials: []string{"ABC-Private9"}, OpenHouseSeen: true}
	path, err := Export(ctx, dir, dir, pc, &c)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(filepath.Base(path), "Overlap-") {
		t.Fatal(filepath.Base(path))
	}
	zipFiles := unpack(t, path)
	if len(zipFiles) != len(files)+6 {
		t.Fatalf("unexpected contents %v", zipFiles)
	}
	for name, data := range zipFiles {
		for _, s := range denied {
			if strings.Contains(name+data, s) {
				t.Errorf("private value %q in %s", s, name)
			}
		}
	}
	for _, name := range []string{"pc/log.txt", "pc/log.txt.old", "headset/log.txt", "headset/log.txt.old"} {
		if !strings.Contains(zipFiles[name], "joining -> aligned") {
			t.Errorf("missing log in %s", name)
		}
	}
	if !strings.Contains(zipFiles["pc/crash.txt.old"], "main.go:37") || !strings.Contains(zipFiles["headset/crash-main.txt"], "Link.kt:45") || !strings.Contains(zipFiles["headset/exit-anchors.txt"], "libtracking.so") || zipFiles[measure] != trace || zipFiles[late] != trace || !strings.Contains(zipFiles["system.txt"], "PICO Space Pro") || strings.Contains(zipFiles["说明.txt"], "不完整") {
		t.Fatalf("missing evidence %v", zipFiles)
	}
	for _, bad := range []string{"# 0.12.3 RoomSeven UserSeven\nL 1\n", "F 192.168.1.90\n", "F " + strings.Repeat("2", 64), "\x89PNG\r\n", "L 0\n# PrivatePixelData\n"} {
		if newFilter(nil).numbers([]byte(bad)) {
			t.Errorf("accepted %q", bad)
		}
	}
	for _, want := range []string{"none", "partial"} {
		path, err := Export(ctx, dir, dir, pc, &c)
		if err != nil {
			t.Fatal(err)
		}
		got := unpack(t, path)
		partial := want == "partial"
		if !strings.Contains(got["system.txt"], "Headset system = Android 14") ||
			!strings.Contains(got["summary.json"], `"headset":"`+want+`"`) || (got[measure] == trace) != partial ||
			strings.Contains(got["说明.txt"], "只保留了已收齐的文件") != partial || strings.Contains(got["说明.txt"], "未收到头显文件") == partial {
			t.Errorf("expected %s, got %v", want, got)
		}
	}
	path, err = Export(ctx, dir, dir, pc, &link.Client{})
	if err != nil {
		t.Fatal(err)
	}
	offline := unpack(t, path)
	for _, line := range []string{"elevated=" + strconv.FormatBool(Elevated()), "atExport.OpenHouseActive = false", "thisPCRun.OpenHouseSeen = true", "thisPCRun.OpenHouseLayoutWasReady = false"} {
		if !strings.Contains(offline["system.txt"], line) {
			t.Errorf("missing %q after SteamVR shut down", line)
		}
	}
	if len(offline) != 6 || !strings.Contains(offline["说明.txt"], "只有电脑记录") {
		t.Fatal(offline)
	}
}

func TestExportWhenHeadsetStopsAnswering(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	dir := t.TempDir()
	host := link.Host{
		Hello: link.Hello{ID: "PrivateID", Name: "PrivateName", Model: "PICO 4", App: "0.13.0"},
		Keys:  map[string]string{}, Clock: clock.Now, Allow: func(string) string { return "" },
		Serve: func(ctx context.Context, send func(any) error, in <-chan link.Line) {
			send(link.Note{T: "n", Text: "12 s ago: app 0.13.0, system PICO_6.4.0, world PrivateRoom, may stay awake"})
			send(link.State{T: "s", Awake: false})
			<-in // Disconnect without answering the first report request.
		},
	}
	if err := host.Listen("127.0.0.1:0"); err != nil {
		t.Fatal(err)
	}
	go host.Run(ctx)
	ready := make(chan struct{})
	run, stop := context.WithCancel(ctx)
	defer stop()
	c := link.Client{ID: "pc", Address: host.Address(), Book: store.Open(filepath.Join(dir, "book.json")),
		Tell: func(v any) {
			switch v.(type) {
			case link.State:
				close(ready)
			case link.Closed:
				stop()
			}
		}}
	started := time.Now()
	go c.Run(run)
	select {
	case <-ready:
	case <-ctx.Done():
		t.Fatal("missing headset state")
	}
	for _, phase := range []string{"waiting for first reply", "already disconnected"} {
		path, err := Export(ctx, dir, dir, PC{Language: "en"}, &c)
		if err != nil {
			t.Fatal(err)
		}
		files := unpack(t, path)
		system := files["system.txt"]
		for _, s := range []string{"Headset model = PICO 4", "Headset app = 0.13.0", "Headset system = PICO_6.4.0", "Headset last state = asleep"} {
			if !strings.Contains(system, s) {
				t.Errorf("%s: missing %q in %s", phase, s, system)
			}
		}
		_, rest, _ := strings.Cut(system, "Headset last heard = ")
		stamp, _, _ := strings.Cut(rest, "\n")
		heard, err := time.Parse(time.RFC3339Nano, stamp)
		if err != nil || heard.Before(started) || heard.After(time.Now()) || !c.HeadsetAsleep() ||
			strings.Contains(system+files["summary.json"], "Private") || !strings.Contains(files["summary.json"], `"headset":"none"`) ||
			!strings.Contains(files["说明.txt"], "No files were received from the headset") || strings.Contains(files["说明.txt"], "incomplete") {
			t.Fatalf("%s: %v", phase, files)
		}
	}
	c.Forget(host.Hello.ID)
	if r, _ := c.Collect(ctx, nil); !r.LastHeard.IsZero() || r.Model != "" || c.HeadsetAsleep() {
		t.Fatalf("kept a forgotten headset: %+v", r)
	}
}

// These lines name the versions and the headset. A filter that drops them makes the export useless.
func TestTheFilterKeepsWhatWeNeed(t *testing.T) {
	f := newFilter([]string{"LHB-17ABB123"})
	prefix := "time=2026-12-28T10:20:10.756+09:00 level=INFO msg="
	for _, line := range []string{
		`"headset connected: protocol 3, app \"1.0.0\""`,
		`"SteamVR head source (tracking system and model): \"pico PICO 4S\""`,
		`"placement 0 is confirmed: a device walks with the head; parts of the head's way that are left: 0: 0.40"`,
		`"headset: 2 s ago: app 0.12.3, system 6.4.0, world f9108d24bdee5d6f-0, may stay awake"`,
		`"headset: camera-free correction: 2.0-one-piece, hand SD 16.4 mm"`,
		`"a line that nobody has thought of yet: 3.5 mm"`,
	} {
		if out := string(f.text("log.txt", []byte(prefix+line+"\n"))); !strings.HasPrefix(out, prefix) {
			t.Errorf("lost: %s", line)
		}
	}
	out := string(f.text("log.txt", []byte(prefix+"\"station LHB-17ABB123\"\n"+prefix+"start\n")))
	if strings.Contains(out, "LHB") || !strings.Contains(out, "# 1 lines left out") {
		t.Errorf("%q", out)
	}
}
