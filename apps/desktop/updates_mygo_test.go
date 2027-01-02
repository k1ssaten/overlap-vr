//go:build mygo_updates

package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
)

// Run the test binary with a test public key and an isolated install directory.
// The source cannot make any network request, even if the build has a real feed.
type fixtureFeed string

func (f fixtureFeed) Manifest(context.Context, bool) (io.ReadCloser, error) {
	if f == "" {
		return nil, errors.New("offline")
	}
	return io.NopCloser(strings.NewReader(string(f))), nil
}

func (fixtureFeed) Open(context.Context, string) (io.ReadCloser, error) {
	return io.NopCloser(strings.NewReader("bad")), nil
}

func TestMyGoFeed(t *testing.T) {
	if !mygo.Updater.Enabled() {
		t.Skip("run in an isolated install directory with a test public key")
	}
	defer mygo.Updater.SetSource(nil)
	defer mygo.App.SetVersion(mygo.App.Version())
	mygo.App.SetVersion("0.12.5")
	for _, f := range []fixtureFeed{"", "{"} {
		mygo.Updater.SetSource(f)
		if got := checkUpdate(t.Context()); got.install != nil || got.state.PC != "" || got.state.Headset != "" {
			t.Fatal("offline or malformed check made an offer")
		}
	}
	for _, version := range []string{"0.12.4", "0.12.5", "0.12.6"} {
		mygo.Updater.SetSource(fixtureFeed(fmt.Sprintf(`{"version":%q,"url":"fixture","signature2":"invalid","size":3}`, version)))
		up, err := mygo.Updater.Check(t.Context())
		if err != nil {
			t.Fatal(err)
		}
		if version != "0.12.6" {
			if up != nil {
				t.Fatal("offered", version)
			}
			continue
		}
		if up == nil {
			t.Fatal("missing offer")
		}
		if err := up.Install(t.Context(), nil); err == nil || updateFailure(err) != "signature" {
			t.Fatalf("expected signature rejection, got %v", err)
		}
	}
}

func TestMyGoProtected(t *testing.T) {
	if mygo.IsDev() || mygo.Updater.Enabled() {
		t.Skip("run the production test binary under a protected parent")
	}
	defer mygo.App.SetVersion(mygo.App.Version())
	mygo.App.SetVersion("0.13.3")
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/windows-amd64.json" {
			t.Errorf("unexpected download: %v", r.URL)
		}
		io.WriteString(w, `{"version":"0.13.4","headsetVersion":"0.13.4","signature2":"test","url":"https://example.invalid/file"}`)
	}))
	defer server.Close()
	defer func(old string) { checkOnlyFeed = old }(checkOnlyFeed)
	checkOnlyFeed = server.URL + "/windows-amd64.json"
	var log strings.Builder
	u := &updates{version: mygo.App.Version(), log: slog.New(slog.NewTextHandler(&log, nil))}
	s := Service{updates: u, engine: engine.New(engine.Options{Data: t.TempDir(), Log: u.log})}
	if !u.configure(false) || !s.About().Updates || !u.status("").Manual || u.enabled {
		t.Fatal("protected folder hid the settings row or changed the automatic check preference")
	}
	got := checkFeed(t.Context(), server.Client().Transport)
	if got.state.PC != "0.13.4" || got.state.Headset != "0.13.4" || got.install != nil || !got.state.Manual || got.state.Stage != "ready" {
		t.Fatalf("protected install lost the offer or allowed replacement: %+v", got)
	}
	u.checked(got, time.Now(), true)
	if strings.Count(log.String(), "fault pc.update.no-write") != 1 || !strings.Contains(log.String(), "update pc.ready") {
		t.Fatal(log.String())
	}
	t.Log("settings visible, manual offer ready, no installer")
}
