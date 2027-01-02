package feedback

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"image"
	"image/png"
	"io"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/egoist/mygo/netproxy"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

func await(t *testing.T, c *Client, phase string) State {
	t.Helper()
	for deadline := time.Now().Add(5 * time.Second); time.Now().Before(deadline); {
		s := c.State()
		if s.Phase == phase {
			return s
		}
		if s.Phase == "failed" || s.Phase == "done" {
			t.Fatalf("want %s, got %+v", phase, s)
		}
		time.Sleep(time.Millisecond)
	}
	t.Fatalf("deadline waiting for %s: %+v", phase, c.State())
	return State{}
}

func local(t *testing.T, h http.HandlerFunc) *Client {
	t.Helper()
	server := httptest.NewTLSServer(h)
	t.Cleanup(server.Close)
	c := New(server.URL, nil, nil, nil)
	c.http.Transport = server.Client().Transport
	t.Cleanup(c.Reset)
	return c
}

func TestLostResponseKeepsOneDraft(t *testing.T) {
	ids := make(chan string, 3)
	var calls atomic.Int32
	c := local(t, func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "POST" || r.URL.Path != "/v1/feedback" || r.Header.Get("Content-Type") != "application/vnd.feedback.v1" {
			t.Error("unexpected request")
		}
		data, err := io.ReadAll(r.Body)
		if err != nil || int64(len(data)) != r.ContentLength || int(binary.BigEndian.Uint16(data))+2 != len(data) {
			t.Error("unexpected diagnostics")
		}
		var fields map[string]string
		if json.Unmarshal(data[2:], &fields) != nil || len(fields) != 3 || fields["contact"] != "optional" {
			t.Error("unexpected form")
		}
		ids <- r.Header.Get("X-Draft-ID")
		if calls.Add(1) == 1 {
			conn, _, _ := w.(http.Hijacker).Hijack()
			conn.Close()
			return
		}
		io.WriteString(w, `{"number":"2B3C4DA"}`)
	})
	c.Edit("测试", "optional", false)
	if c.State().Text != "测试" || calls.Load() != 0 {
		t.Fatal("edit sent the report")
	}
	c.Submit("测试", "optional", false)
	s := await(t, c, "failed")
	if s.Code != "network" || s.Text != "测试" || s.Contact != "optional" || s.Files {
		t.Fatal(s)
	}
	saved := false
	c.save = func() error { saved = true; return nil }
	if c.Save() != nil || !saved || c.State() != s {
		t.Fatal("local save changed the form")
	}
	c.Submit(s.Text, s.Contact, s.Files)
	if done := await(t, c, "done"); done.Number != "2B3C4DA" || done.Text != "" || done.Contact != "" || done.Headset != "" {
		t.Fatal(done)
	}
	id := <-ids
	if len(id) != 32 || id != <-ids {
		t.Fatal("retry changed the ID")
	}
	c.Reset()
	c.Submit("测试", "optional", false)
	await(t, c, "done")
	if id == <-ids {
		t.Fatal("new draft reused old ID")
	}
}

// The server keeps the first report of an ID. What we say about the logs must be true of that one.
func TestRetrySendsTheSameReport(t *testing.T) {
	var bodies, ids []string
	c := local(t, func(w http.ResponseWriter, r *http.Request) {
		data, _ := io.ReadAll(r.Body)
		bodies, ids = append(bodies, string(data)), append(ids, r.Header.Get("X-Draft-ID"))
		if len(bodies) == 1 {
			conn, _, _ := w.(http.Hijacker).Hijack()
			conn.Close()
			return
		}
		io.WriteString(w, `{"number":"2B3C4DA"}`)
	})
	collected := 0
	c.collect = func(_ context.Context, z *zip.Writer, s *Summary) error {
		// The headset is there now, or its logs cannot be read any more: neither matters for a retry.
		if collected++; collected > 1 {
			return errors.New("collected again")
		}
		s.Headset = "none"
		_, err := z.Create("system.txt")
		return err
	}
	c.Submit("test", "", true)
	await(t, c, "failed")
	c.Submit("test", "", true)
	if done := await(t, c, "done"); done.Headset != "none" || len(bodies) != 2 || bodies[0] != bodies[1] || ids[0] != ids[1] {
		t.Fatalf("shown %q, %d requests, ids %v", done.Headset, len(bodies), ids)
	}
	c.collect = func(context.Context, *zip.Writer, *Summary) error { return nil }
	c.Reset()
	c.Submit("test", "", true)
	if await(t, c, "done"); ids[2] == ids[0] {
		t.Fatal("the next report has the ID of the last one")
	}
}

func TestManualScreenshotsAndCollection(t *testing.T) {
	dir := t.TempDir()
	os.WriteFile(filepath.Join(dir, "log.txt"), []byte("time=2026-11-11T12:00:00Z level=INFO msg=sample\nprivate line\n"), 0600)
	var b bytes.Buffer
	png.Encode(&b, image.NewGray(image.Rect(0, 0, 4, 4)))
	path := filepath.Join(dir, "private-name.png")
	os.WriteFile(path, append(b.Bytes(), []byte("private trailer")...), 0600)
	bodies := make(chan []byte, 2)
	c := local(t, func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		bodies <- raw
		io.WriteString(w, `{"number":"ABCDE23"}`)
	})
	c.collect = func(ctx context.Context, z *zip.Writer, s *Summary) error {
		return Collect(ctx, z, dir, PC{App: "0.0.0-test"}, &link.Client{}, s)
	}
	c.pick = func() (string, error) { return path, nil }
	for _, files := range []bool{false, true} {
		c.Reset()
		for range 3 {
			if err := c.PickScreenshot(); err != nil {
				t.Fatal(err)
			}
		}
		if c.PickScreenshot() == nil {
			t.Fatal("four pictures")
		}
		c.RemoveScreenshot(1)
		if c.State().Screenshots != 2 {
			t.Fatal("remove")
		}
		c.Submit("test", "", files)
		done := await(t, c, "done")
		if done.Screenshots != 0 || (done.Headset == "none") != files {
			t.Fatal(done)
		}
		body := <-bodies
		start := 2 + int(binary.BigEndian.Uint16(body))
		fileset, err := zip.NewReader(bytes.NewReader(body[start:]), int64(len(body)-start))
		if err != nil {
			t.Fatal(err)
		}
		for _, entry := range fileset.File {
			raw, err := fs.ReadFile(fileset, entry.Name)
			if err != nil || strings.Contains(entry.Name+string(raw), "private") {
				t.Fatal("unsafe file")
			}
		}
		if !files && len(fileset.File) != 2 {
			t.Fatal("unexpected records")
		}
		if _, err := fs.ReadFile(fileset, "screenshots/2.png"); err != nil {
			t.Fatal(err)
		}
		if files {
			if log, err := fs.ReadFile(fileset, "pc/log.txt"); err != nil || !bytes.Contains(log, []byte("sample")) {
				t.Fatal("missing log")
			}
			if _, err := fs.ReadFile(fileset, "summary.json"); err != nil {
				t.Fatal(err)
			}
		}
	}
}

func TestCancelDuringCollectionAndUpload(t *testing.T) {
	started := make(chan struct{})
	c := local(t, func(w http.ResponseWriter, r *http.Request) {
		io.Copy(io.Discard, r.Body)
		close(started)
		<-r.Context().Done()
	})
	stopped := make(chan struct{})
	c.collect = func(ctx context.Context, z *zip.Writer, s *Summary) error {
		<-ctx.Done()
		close(stopped)
		return ctx.Err()
	}
	c.Submit("draft", "", true)
	c.Cancel()
	select {
	case <-stopped:
	case <-time.After(time.Second):
		t.Fatal("still collecting")
	}
	if c.State().Phase != "idle" || c.State().Text != "draft" {
		t.Fatal(c.State())
	}
	c.Submit("draft", "", false)
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("no upload")
	}
	c.Submit("other", "", false)
	if s := c.State(); s.Phase != "sending" || s.Part != 1 || s.Text != "draft" {
		t.Fatal(s)
	}
	c.Cancel()
	if s := c.State(); s.Phase != "idle" || s.Part != 0 || s.Text != "draft" {
		t.Fatal(s)
	}
}

func TestRejectOrKeepDraft(t *testing.T) {
	for _, origin := range []string{"", "http://example.org", "https://user@example.org"} {
		if New(origin, nil, nil, nil) != nil {
			t.Fatal("insecure origin")
		}
	}
	c := New("https://example.invalid", nil, nil, nil)
	for _, tc := range []struct{ text, contact, code string }{{" ", "", "text"}, {strings.Repeat("🌕", 2001), "", "text"}, {"ok", strings.Repeat("测", 201), "contact"}} {
		c.Submit(tc.text, tc.contact, false)
		if c.State().Code != tc.code {
			t.Fatal(c.State())
		}
	}
	c.collect = func(_ context.Context, z *zip.Writer, _ *Summary) error { return errors.New("local error") }
	c.Submit("abc", "", true)
	if await(t, c, "failed").Code != "collect" {
		t.Fatal("collect")
	}
	c.collect = func(_ context.Context, z *zip.Writer, _ *Summary) error {
		w, _ := z.CreateHeader(&zip.FileHeader{Name: "file", Method: zip.Store})
		_, err := w.Write(make([]byte, maxZIP+1))
		return err
	}
	c.Submit("abc", "", true)
	if await(t, c, "failed").Code != "too_large" {
		t.Fatal("size")
	}
	for status, code := range map[int]string{413: "too_large", 429: "limit", 500: "server", 200: "receipt", 302: "server", 0: "timeout"} {
		c := local(t, func(w http.ResponseWriter, r *http.Request) {
			if status == 0 {
				io.Copy(io.Discard, r.Body)
				<-r.Context().Done()
				return
			}
			if status == 302 {
				w.Header().Set("Location", "/redirect")
				if r.URL.Path == "/redirect" {
					t.Error("redirect followed")
				}
			}
			w.WriteHeader(status)
			io.WriteString(w, `{"number":"../file"}`)
		})
		if status == 0 {
			c.http.Timeout = 100 * time.Millisecond
		}
		c.Submit(strings.Repeat("测", 2000), strings.Repeat("🌕", 200), false)
		if s := await(t, c, "failed"); s.Code != code || s.Text == "" || s.Contact == "" {
			t.Fatal(status, s.Code)
		}
	}
}

func TestFeedbackUsesTheSystemProxy(t *testing.T) {
	c := New("https://feedback.example", nil, nil, nil)
	if c.http.Transport != netproxy.Transport() {
		t.Fatal("feedback does not use the system proxy resolver used for updates")
	}
}
