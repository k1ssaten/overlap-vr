package main

import (
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"testing/fstest"
	"testing/synctest"
	"time"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

type feedRequest struct{ url string }

func (f *feedRequest) RoundTrip(r *http.Request) (*http.Response, error) {
	f.url = r.URL.String()
	return &http.Response{StatusCode: http.StatusNotFound, Body: http.NoBody}, nil
}

func TestReleaseManifestLocation(t *testing.T) {
	const base = releasesPage + "/latest/download/"
	var target feedRequest
	m := manifestCopy{transport: &target}
	for from, want := range map[string]string{
		base + "update-windows-amd64.json":              base + "windows-amd64.json",
		"https://example.org/update-windows-amd64.json": "https://example.org/update-windows-amd64.json",
	} {
		req := httptest.NewRequest(http.MethodGet, from, nil)
		if _, err := m.RoundTrip(req); err != nil || target.url != want || req.URL.String() != from {
			t.Fatalf("request %s went to %s, want %s: %v", from, target.url, want, err)
		}
	}
}

func TestReadOnlyFeed(t *testing.T) {
	defer mygo.App.SetVersion(mygo.App.Version())
	mygo.App.SetVersion("0.13.3")
	const valid = `{"version":"0.13.4","url":"https://example.invalid/app","signature2":"test","headsetVersion":"0.13.6","news":{"en":["Faster start"]}}`
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/ready":
			fmt.Fprint(w, valid)
		case "/current":
			fmt.Fprint(w, `{"version":"0.13.3","url":"fixture","headsetVersion":"0.13.6"}`)
		case "/unsigned":
			fmt.Fprint(w, `{"version":"0.13.4","url":"fixture"}`)
		case "/large":
			fmt.Fprint(w, valid, strings.Repeat(" ", 1<<20))
		case "/redirect":
			http.Redirect(w, r, "http://example.invalid/", http.StatusFound)
		default:
			t.Errorf("unexpected request: %v", r.URL)
		}
	}))
	defer server.Close()
	defer func(old string) { checkOnlyFeed = old }(checkOnlyFeed)
	read := func(path string) offer {
		checkOnlyFeed = server.URL + path
		m := manifestCopy{transport: server.Client().Transport}
		return m.checkOnly(t.Context())
	}
	for _, path := range []string{"/unsigned", "/large", "/redirect"} {
		if got := read(path); got.checkFailure == "" || got.state.PC != "" || got.install != nil {
			t.Errorf("bad offer from %s: %+v", path, got)
		}
	}
	if got := read("/current"); got.state.PC != "" || got.state.Headset != "0.13.6" || !got.state.Manual {
		t.Fatal("lost the headset hint or folder status")
	}
	u := updates{enabled: true}
	u.checked(read("/ready"), time.Now(), false)
	if got := u.status(""); got.Stage != "ready" || got.PC != "0.13.4" || !got.Manual || u.install != nil || !reflect.DeepEqual(got.News["en"], []string{"Faster start"}) {
		t.Fatalf("wrong manual offer: %+v", got)
	}
	var pages []string
	open := func(page string) error { pages = append(pages, page); return fs.ErrPermission }
	if err := u.start(open); !errors.Is(err, fs.ErrPermission) || u.status("").Stage != "ready" {
		t.Fatal("could not retry a failed browser launch")
	}
	u.setEnabled(false)
	if err := u.start(open); err != nil || !u.status("").Manual || !reflect.DeepEqual(pages, []string{releasesPage + "/latest"}) {
		t.Fatalf("stale press or unsafe destination: %v, pages %v", err, pages)
	}
	dir, err := mygo.App.Path(mygo.PathUserData)
	if err != nil {
		t.Fatal(err)
	}
	marker := filepath.Join(dir, "mygo-rolled-back")
	if err := os.WriteFile(marker, []byte("0.13.4\ntold\n"), 0600); err != nil {
		t.Fatal(err)
	}
	defer os.Remove(marker)
	if got := read("/ready"); got.state.PC != "" || got.state.Headset != "0.13.6" || got.checkFailure != "" {
		t.Fatal("offered a rolled-back release or lost the headset hint")
	}
}

func TestUpdateVersions(t *testing.T) {
	driver := fstest.MapFS{
		"driver.vrdrivermanifest":      {Data: []byte("manifest")},
		"bin/win64/driver_overlap.dll": {Data: []byte("driver")},
	}
	digest, err := setup.DriverDigest(driver)
	if err != nil {
		t.Fatal(err)
	}
	var m manifestCopy
	fmt.Fprintf(&m.body, `{"version":"0.12.5","headsetVersion":"0.12.10","driverSHA256":%q,"url":"https://example.invalid"}`, digest)
	for _, pc := range []bool{true, false} {
		var up *mygo.Update
		if pc {
			up = &mygo.Update{Version: "0.12.5"}
		}
		u := updates{enabled: true, offer: m.offer(up, driver)}
		if u.state.DriverChanged {
			t.Fatalf("wrong driver hint: %+v", u.offer)
		}
		for app, want := range map[string]bool{"0.12.4": true, "0.12.9": true, "0.12.10": false, "0.13.0": false, "": false, "1\n": false} {
			got := u.status(app)
			if got.HeadsetOld != want || (got.PC != "") != pc || (got.Stage == "ready") != pc {
				t.Errorf("PC offer=%v, headset=%q: %+v", pc, app, got)
			}
		}
	}
	driver["driver.vrdrivermanifest"].Data = []byte("other")
	if !m.offer(&mygo.Update{Version: "0.12.5"}, driver).state.DriverChanged {
		t.Fatal("missed changed driver")
	}
	for _, data := range []string{"{", `{"version":"<b>2.0.0</b>"}`, `{"version":"01.0.0"}`, `{"version":"1.2.345678"}`, `{"version":"1.2.3","version":"2.3.4"}`, `{"version":"1.2.3","headsetVersion":"1.2.3\n"}`} {
		m.body.Reset()
		m.body.WriteString(data)
		if o := m.offer(nil, driver); !reflect.DeepEqual(o.state, engine.Update{}) {
			t.Errorf("displayed invalid data %s", data)
		}
	}
}

func TestUpdateNewsDoesNotChangeTheOffer(t *testing.T) {
	full := strings.Repeat("🖥", 120)
	valid := []string{"Version 0.13.1", "修正。", "修復。", full}
	check := func(news any, want map[string][]string) {
		t.Helper()
		var m manifestCopy
		data, err := json.Marshal(news)
		if err != nil {
			t.Fatal(err)
		}
		fmt.Fprintf(&m.body, `{"version":"0.13.1","headsetVersion":"0.13.1","news":%s}`, data)
		o := m.offer(&mygo.Update{Version: "0.13.1"}, fstest.MapFS{})
		if o.state.Stage != "ready" || o.state.Headset != "0.13.1" || o.install == nil || !reflect.DeepEqual(o.state.News, want) {
			t.Fatalf("news %s changed the offer: %+v", data, o.state)
		}
	}
	check(nil, nil)
	check([]string{"wrong type"}, nil)
	check(map[string]any{"en": true, "unknown": valid}, nil)
	for _, bad := range []any{
		"one", []string{}, []string{"1", "2", "3", "4", "5"}, []any{"one", 2}, []any{nil},
		[]string{"one", "  "}, []string{full + "x"}, []string{"\t"}, []string{"a\nb"}, []string{"a\rb"},
		[]string{"a\u0085b"}, []string{"x\u2028y"}, []string{"x\u2029y"}, []string{"a\u202eb"},
		[]string{"https://example.org"}, []string{"see www.example.org"}, []string{"[more](here)"}, []string{"<b>text</b>"},
	} {
		check(map[string]any{"en": valid, "ja": bad}, map[string][]string{"en": valid})
	}
}

func TestUpdateSwitchAndInterval(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "state.json")
	if err := os.WriteFile(path, []byte(`{"settings":{"keepRunning":false}}`), 0600); err != nil {
		t.Fatal(err)
	}
	e := engine.New(engine.Options{Data: dir, Log: slog.New(slog.DiscardHandler)})
	if !e.Store.Settings().CheckUpdates {
		t.Fatal("an existing installation missed the default")
	}
	u := &updates{}
	s := Service{engine: e, updates: u}
	enable := func(on bool) {
		t.Helper()
		if err := s.UpdateSettings(func(v *store.Settings) { v.CheckUpdates = on }); err != nil {
			t.Fatal(err)
		}
		if store.Open(path).Settings().CheckUpdates != on {
			t.Fatal("setting not saved")
		}
	}
	enable(false)
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		u.wake = make(chan struct{}, 1)
		var n atomic.Int32
		go u.run(ctx, func(context.Context) offer { n.Add(1); return offer{} }, time.Now)
		time.Sleep(25 * time.Hour)
		synctest.Wait()
		if n.Load() != 0 {
			t.Fatal("checked while disabled")
		}
		enable(true)
		synctest.Wait()
		if n.Load() != 1 || !reflect.DeepEqual(u.status(""), engine.Update{}) {
			t.Fatal("expected one silent check")
		}
		enable(false)
		enable(true)
		time.Sleep(59 * time.Second)
		synctest.Wait()
		if n.Load() != 1 {
			t.Fatal("checked early")
		}
		time.Sleep(time.Second)
		synctest.Wait()
		if n.Load() != 2 {
			t.Fatalf("expected two checks, got %d", n.Load())
		}
		time.Sleep(2 * time.Minute)
		enable(false)
		enable(true)
		synctest.Wait()
		if n.Load() != 3 {
			t.Fatal("switch did not check immediately")
		}
	})
}

func TestUpdateDay(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		start := time.Now()
		// At 06:00 the PC sleeps for eight hours. Only the wall clock advances.
		now := func() time.Time {
			at := time.Now()
			if at.Sub(start) >= 6*time.Hour {
				at = at.Add(8 * time.Hour)
			}
			return at
		}
		var checks []time.Duration
		u := &updates{enabled: true, wake: make(chan struct{}, 1)}
		go u.run(ctx, func(context.Context) offer {
			at := now().Sub(start)
			checks = append(checks, at)
			if at >= time.Hour && at < 5*time.Hour {
				return offer{checkFailure: "download"}
			}
			return offer{}
		}, now)
		advance := func(d time.Duration) {
			time.Sleep(d)
			synctest.Wait()
		}
		synctest.Wait()
		advance(30 * time.Minute)
		u.windowOpened(now())
		advance(time.Second)
		u.windowOpened(now())
		advance(30*time.Minute - time.Second)

		// 200 opens in total. During the outage, toggle in bursts across retry deadlines.
		for range 33 {
			for range 6 {
				u.windowOpened(now())
				u.setEnabled(false)
				u.setEnabled(true)
				advance(10 * time.Second)
			}
			advance(5 * time.Minute)
		}
		advance(16*time.Hour - time.Since(start))
		t.Logf("%d checks in 24h: %v", len(checks), checks)
		want := []time.Duration{0, 30*time.Minute + time.Second, time.Hour, 65 * time.Minute, 80 * time.Minute,
			140 * time.Minute, 200 * time.Minute, 260 * time.Minute, 320 * time.Minute}
		if len(checks) != 11 || !reflect.DeepEqual(checks[:len(want)], want) {
			t.Fatalf("through recovery: got %v, want %v", checks, want)
		}
		if checks[9] < 14*time.Hour || checks[9] > 14*time.Hour+time.Minute {
			t.Fatalf("wake did not trigger one overdue check: %v", checks)
		}
		if checks[10]-checks[9] < 345*time.Minute || checks[10]-checks[9] > 375*time.Minute {
			t.Fatal("unexpected background schedule")
		}
	})
}

func TestManualUpdateCheck(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		u := &updates{built: true, wake: make(chan struct{}, 1)}
		s := &Service{updates: u}
		var calls, installs int
		go u.run(ctx, func(ctx context.Context) offer {
			calls++
			switch calls {
			case 1:
				return offer{state: engine.Update{PC: "0.13.1", Stage: "ready"}, install: func(context.Context, func(int64, int64)) error {
					installs++
					return fs.ErrPermission
				}}
			case 2:
				<-ctx.Done()
				return offer{}
			default:
				return offer{checkFailure: "signature"}
			}
		}, time.Now)
		u.windowOpened(time.Now())
		time.Sleep(time.Hour)
		synctest.Wait()
		if calls != 0 {
			t.Fatal("checked on open while disabled")
		}
		s.Do(words.CheckUpdate)
		synctest.Wait()
		first := u.status("")
		checked := time.Now()
		time.Sleep(4 * time.Second)
		s.Do(words.CheckUpdate)
		synctest.Wait()
		if calls != 1 || first.PC != "0.13.1" || first.Stage != "ready" || first.Check != "" {
			t.Fatalf("first check: %d calls, %+v", calls, first)
		}
		time.Sleep(time.Second)
		s.Do(words.CheckUpdate)
		synctest.Wait()
		if got := u.status(""); got.Check != "checking" || got.PC != first.PC || got.Stage != "ready" {
			t.Fatalf("offer while checking: %+v", got)
		}
		time.Sleep(10 * time.Second)
		s.Do(words.CheckUpdate)
		time.Sleep(20 * time.Second)
		synctest.Wait()
		if got := u.status(""); calls != 2 || got.Check != "failed" || u.checkFailure != "download" || got.PC != first.PC || !u.lastSuccess.Equal(checked) {
			t.Fatalf("after timeout: %d calls, %+v", calls, got)
		}
		s.Do(words.CheckUpdate)
		time.Sleep(12 * time.Hour)
		synctest.Wait()
		if got := u.status(""); calls != 3 || got.Check != "failed" || u.checkFailure != "signature" || got.Stage != "ready" || installs != 0 {
			t.Fatalf("manual retry with automatic checks off: %d calls, %+v", calls, got)
		}
		s.Do("update-pc")
		synctest.Wait()
		if got := u.status(""); installs != 1 || got.Failure != "files" || got.Stage != "failed" {
			t.Fatalf("saved install action: %d installs, %+v", installs, got)
		}
	})
}

func TestAutomaticChecksAreQuiet(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		u := &updates{enabled: true, wake: make(chan struct{}, 1)}
		calls := 0
		go u.run(ctx, func(ctx context.Context) offer {
			calls++
			switch calls {
			case 1:
				<-ctx.Done()
			case 2:
				return offer{}
			}
			return offer{checkFailure: "download"}
		}, time.Now)
		synctest.Wait()
		u.checkNow()
		if got := u.status(""); got.Check != "checking" {
			t.Fatalf("press during an automatic check: %+v", got)
		}
		// The switch does not take the answer to a press away.
		u.setEnabled(false)
		time.Sleep(31 * time.Second)
		synctest.Wait()
		if got := u.status(""); calls != 1 || got.Check != "failed" {
			t.Fatalf("%d checks, the running one did not answer the press: %+v", calls, got)
		}
		u.checkNow()
		time.Sleep(time.Hour)
		synctest.Wait()
		if got := u.status(""); calls != 2 || got.Check != "latest" {
			t.Fatalf("manual result while disabled: %+v", got)
		}
		u.setEnabled(true)
		synctest.Wait()
		if got := u.status(""); calls != 3 || got.Check != "" {
			t.Fatalf("automatic failure changed the settings row: %+v", got)
		}
	})
}

func TestUpdateOnlyOnClick(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		var attempts, restarts int
		u := &updates{enabled: true, wake: make(chan struct{}, 1), relaunch: func() { restarts++ }}
		s := &Service{updates: u}
		pkg := offer{state: engine.Update{PC: "0.12.5", Stage: "ready"}, install: func(ctx context.Context, progress func(int64, int64)) error {
			attempts++
			progress(25, 25)
			if u.status("").Stage != "installing" {
				t.Error("missing verification stage")
			}
			progress(3, 70)
			if got := u.status(""); got.Stage != "downloading" || got.Total != 70 || got.Downloaded != 3 {
				t.Errorf("full fallback: %+v", got)
			}
			time.Sleep(time.Second)
			if attempts == 1 {
				return errors.New("the update is not signed with the app's key as the archive")
			}
			return nil
		}}
		go u.run(ctx, func(context.Context) offer { return pkg }, time.Now)
		synctest.Wait()
		if attempts != 0 {
			t.Fatal("started automatically")
		}
		s.Do("update-pc")
		s.Do("update-pc")
		time.Sleep(2 * time.Second)
		synctest.Wait()
		if got := u.status(""); got.Stage != "failed" || got.Failure != "signature" || restarts != 0 || attempts != 1 {
			t.Fatalf("after rejection: %+v", got)
		}
		s.Do("update-pc")
		time.Sleep(2 * time.Second)
		synctest.Wait()
		if u.status("").Stage != "restarting" || restarts != 1 || attempts != 2 {
			t.Fatal("retry did not restart exactly once")
		}
	})
	for err, reason := range map[error]string{context.DeadlineExceeded: "download", fs.ErrPermission: "files"} {
		if updateFailure(err) != reason {
			t.Errorf("%v: want %s", err, reason)
		}
	}
}

func TestSwitchOffTakesTheOfferAway(t *testing.T) {
	found := engine.Update{PC: "9.9.9", Stage: "ready"}
	u := &updates{enabled: true, wake: make(chan struct{}, 1), offer: offer{state: found}}
	u.setEnabled(false)
	if got := u.status(""); got.PC != "" {
		t.Fatalf("still offered: %+v", got)
	}
	u.enabled, u.state = true, engine.Update{PC: "9.9.9", Stage: "downloading"}
	u.setEnabled(false)
	if got := u.status(""); got.Stage != "downloading" {
		t.Fatalf("a running update was dropped: %+v", got)
	}
}
