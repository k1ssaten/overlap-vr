package main

import (
	"bytes"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"io"
	"io/fs"
	"log/slog"
	"math/rand/v2"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/egoist/mygo"
	"github.com/egoist/mygo/netproxy"
	"github.com/egoist/mygo/plugins/updater"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
)

// The release tags are vX.Y.Z. Only validated plain text can accompany an offer.
var releaseVersion = regexp.MustCompile(`^(0|[1-9][0-9]{0,4})(\.(0|[1-9][0-9]{0,4})){2}$`)

// Only this site can be opened by an update button. The feed cannot choose it.
const releasesPage = "https://github.com/k1ssaten/overlap-vr/releases"

const pcManifest = "windows-amd64.json"

var checkOnlyFeed string

type offer struct {
	checkFailure string
	state        engine.Update
	install      func(context.Context, func(int64, int64)) error
}

// Check returns nil on a current PC. Read the headset hint from the same
// response even then. MyGo verifies all files used for in-app installation.
type manifestCopy struct {
	body      bytes.Buffer
	transport http.RoundTripper
	manual    bool
}

func (m *manifestCopy) RoundTrip(req *http.Request) (*http.Response, error) {
	// MyGo always builds the manifest URL with an "update-" prefix. Use the
	// release asset for this package, leaving redirects and downloads alone.
	if req.URL.String() == releasesPage+"/latest/download/update-"+pcManifest {
		req = req.Clone(req.Context())
		req.URL = req.URL.JoinPath("..", pcManifest)
	}
	resp, err := m.transport.RoundTrip(req)
	if err == nil && resp.StatusCode == http.StatusOK {
		resp.Body = struct {
			io.Reader
			io.Closer
		}{io.TeeReader(resp.Body, &m.body), resp.Body}
	}
	return resp, err
}

func checkUpdate(ctx context.Context) offer {
	return checkFeed(ctx, netproxy.Transport())
}

func checkFeed(ctx context.Context, transport http.RoundTripper) offer {
	manifest := manifestCopy{transport: transport}
	updater.SetHTTPClient(&http.Client{Transport: &manifest})
	defer updater.SetHTTPClient(nil)
	up, err := mygo.Updater.Check(ctx)
	if errors.Is(err, mygo.ErrUpdatesDisabled) && checkOnlyFeed != "" && !mygo.IsDev() {
		return manifest.checkOnly(ctx)
	}
	if err != nil {
		return offer{checkFailure: updateFailure(err)}
	}
	o := manifest.offer(up, driverFiles())
	// MyGo probes the parent, but the installation itself can have a stricter ACL.
	if !writableInstall() {
		o.manualOnly()
	}
	return o
}

func writableInstall() bool {
	exe, err := os.Executable()
	if err != nil {
		return false
	}
	real, err := filepath.EvalSymlinks(exe)
	if err != nil {
		return false
	}
	probe, err := os.MkdirTemp(filepath.Dir(real), ".overlap-update-")
	return err == nil && os.Remove(probe) == nil
}

func (o *offer) manualOnly() {
	o.state.Manual = true
	o.install = nil
}

// The manifest is unsigned. This path may describe a release but must never
// download or launch anything it names. Only MyGo can install a signed archive.
func (m *manifestCopy) checkOnly(ctx context.Context) offer {
	failed := offer{checkFailure: "download", state: engine.Update{Manual: true}}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, checkOnlyFeed, nil)
	if err != nil || req.URL.Scheme != "https" {
		return failed
	}
	req.Header.Set("User-Agent", "mygo-updater")
	client := http.Client{Transport: m.transport, CheckRedirect: func(req *http.Request, via []*http.Request) error {
		if req.URL.Scheme != "https" || len(via) >= 10 {
			return http.ErrUseLastResponse
		}
		return nil
	}}
	resp, err := client.Do(req)
	if err != nil {
		return failed
	}
	defer resp.Body.Close()
	const limit = 1 << 20
	if resp.StatusCode != http.StatusOK || resp.ContentLength > limit {
		return failed
	}
	if n, err := m.body.ReadFrom(io.LimitReader(resp.Body, limit+1)); err != nil || n > limit {
		return failed
	}
	m.manual = true
	o := m.offer(nil, driverFiles())
	o.manualOnly()
	return o
}

// MyGo's RolledBack reports a rollback only once. Check also skips that
// release on later launches, using the first field of the same marker.
func skippedVersion() string {
	dir, err := mygo.App.Path(mygo.PathUserData)
	if err != nil {
		return ""
	}
	f, err := os.Open(filepath.Join(dir, "mygo-rolled-back"))
	if err != nil {
		return ""
	}
	defer f.Close()
	raw, err := io.ReadAll(io.LimitReader(f, 32))
	if fields := strings.Fields(string(raw)); err == nil && len(fields) > 0 && releaseVersion.MatchString(fields[0]) {
		return fields[0]
	}
	return ""
}

func (m *manifestCopy) offer(up *mygo.Update, driver fs.FS) offer {
	var info struct {
		Version   string         `json:"version"`
		URL       string         `json:"url"`
		Signature string         `json:"signature2"`
		Headset   string         `json:"headsetVersion"`
		News      jsontext.Value `json:"news"`
		Driver    string         `json:"driverSHA256"`
	}
	if json.Unmarshal(m.body.Bytes(), &info) != nil || !releaseVersion.MatchString(info.Version) {
		return offer{checkFailure: "download"}
	}
	var o offer
	if releaseVersion.MatchString(info.Headset) {
		o.state.Headset = info.Headset
	}
	if m.manual {
		if info.URL == "" {
			return offer{checkFailure: "download"}
		}
		if mygo.CompareUpdateVersions(info.Version, mygo.App.Version()) <= 0 {
			return o
		}
		if info.Signature == "" {
			return offer{checkFailure: "signature"}
		}
		if skipped := skippedVersion(); skipped != "" && mygo.CompareUpdateVersions(info.Version, skipped) <= 0 {
			return o
		}
	} else if up == nil || up.Version != info.Version {
		return o
	} else {
		o.install = up.Install
	}
	o.state.PC, o.state.Stage = info.Version, "ready"
	o.state.News = updateNews(info.News)
	// This hint only changes the label. The new app checks the actual files.
	digest, err := setup.DriverDigest(driver)
	o.state.DriverChanged = err != nil || digest != info.Driver
	return o
}

// The manifest is unsigned. A bad translation must not hide an update or the other languages.
var unsafeNews = regexp.MustCompile(`(?i)[<>\p{Cc}\p{Cf}\p{Zl}\p{Zp}]|\]\s*\(|//|www\.|(?:https?|ftp|file|mailto|tel|javascript|data|intent|steam):|[a-z0-9-]\.[a-z]{2,}\b`)

func updateNews(raw jsontext.Value) map[string][]string {
	var translations map[string]jsontext.Value
	if len(raw) == 0 || json.Unmarshal(raw, &translations) != nil {
		return nil
	}
	var news map[string][]string
	for _, language := range []string{"zh", "zh-Hant", "en", "ja", "ko"} {
		var lines []string
		data := translations[language]
		if len(data) == 0 || json.Unmarshal(data, &lines) != nil || len(lines) == 0 || len(lines) > 4 {
			continue
		}
		if slices.ContainsFunc(lines, func(line string) bool {
			return strings.TrimSpace(line) == "" || utf8.RuneCountInString(line) > 120 || unsafeNews.MatchString(line)
		}) {
			continue
		}
		if news == nil {
			news = make(map[string][]string)
		}
		news[language] = lines
	}
	return news
}

type updates struct {
	log     *slog.Logger
	version string
	mu      sync.Mutex
	offer
	built       bool // this build has a place to look at, set once at the start
	enabled     bool
	next        time.Time
	failures    int
	lastSuccess time.Time
	lastManual  time.Time
	cancelCheck context.CancelFunc
	wake        chan struct{}
	relaunch    func()
}

// Checking is a build capability. Access to the install folder can change
// between checks and determines only what the update button does.
func (u *updates) configure(on bool) bool {
	if mygo.IsDev() || checkOnlyFeed == "" || !releaseVersion.MatchString(u.version) {
		u.log.Info("update pc.not-built")
		return false
	}
	u.built, u.enabled = true, on
	if !mygo.Updater.Enabled() || !writableInstall() {
		u.noWrite()
	}
	return true
}

func (u *updates) noWrite() {
	if !u.state.Manual && u.log != nil {
		u.log.Warn("fault pc.update.no-write")
	}
	u.offer.manualOnly()
}

func (u *updates) status(app string) engine.Update {
	u.mu.Lock()
	defer u.mu.Unlock()
	// The window polls up to 30 times a second. Compare only on a new
	// connection or when a check replaces the offer.
	if u.state.Headset != "" && u.state.HeadsetApp != app {
		u.state.HeadsetApp, u.state.HeadsetOld = "", false
		if releaseVersion.MatchString(app) {
			u.state.HeadsetApp = app
			u.state.HeadsetOld = mygo.CompareUpdateVersions(u.state.Headset, app) > 0
		}
	}
	return u.state
}

func (u *updates) setEnabled(on bool) {
	u.mu.Lock()
	defer u.mu.Unlock()
	if u.enabled == on {
		return
	}
	u.enabled = on
	if on && u.failures == 0 {
		u.next = time.Time{}
	}
	if !on && u.state.Check != "checking" {
		if u.cancelCheck != nil {
			u.cancelCheck()
		}
		// Who turns it off does not want to hear of the version that was found by itself. A press finds it again.
		if !u.busy() && u.state.Stage != "rolled-back" {
			u.offer = offer{state: engine.Update{Manual: u.state.Manual}}
		}
	}
	u.notify()
}

func (u *updates) windowOpened(now time.Time) {
	u.mu.Lock()
	defer u.mu.Unlock()
	if u.enabled && u.failures == 0 && now.Sub(u.lastSuccess) > 30*time.Minute {
		u.next = time.Time{}
		u.notify()
	}
}

func (u *updates) checkNow() {
	u.mu.Lock()
	defer u.mu.Unlock()
	if u.busy() || u.state.Check == "checking" || time.Since(u.lastManual) < 5*time.Second {
		return
	}
	// A check that runs by itself answers the press too.
	u.state.Check = "checking"
	if u.cancelCheck == nil {
		u.notify()
	}
}

func (u *updates) notify() {
	select {
	case u.wake <- struct{}{}:
	default:
	}
}

// Use wall time for due dates, including sleep, and monotonic time for rate limits.
func (u *updates) run(ctx context.Context, check func(context.Context) offer, wallNow func() time.Time) {
	var autoAfter time.Time
	for ctx.Err() == nil {
		u.mu.Lock()
		// Serialize Check and Install. Only Check needs a copy of the response.
		if u.state.Stage == "downloading" {
			install := u.install
			u.mu.Unlock()
			u.apply(install)
			continue
		}
		if u.state.Stage == "restarting" {
			u.mu.Unlock()
			return
		}
		wait := max(u.next.Sub(wallNow()), time.Until(autoAfter))
		manual := u.state.Check == "checking"
		if manual || u.enabled && wait <= 0 {
			if manual {
				u.lastManual = time.Now()
			} else {
				u.state.Check = ""
				autoAfter = time.Now().Add(time.Minute)
			}
			one, cancel := context.WithTimeout(ctx, 30*time.Second)
			u.cancelCheck = cancel
			u.mu.Unlock()
			o := check(one)
			u.mu.Lock()
			if err := one.Err(); err != context.Canceled {
				if err == context.DeadlineExceeded {
					o.checkFailure = updateFailure(err)
					if u.log != nil {
						u.log.Warn("fault pc.update.timeout")
					}
				}
				u.checked(o, wallNow().Round(0), u.state.Check == "checking")
			}
			u.cancelCheck = nil
			cancel()
			u.mu.Unlock()
			continue
		}
		var due <-chan time.Time
		if u.enabled {
			// A suspended timer may have hours left when the PC wakes.
			due = time.After(min(wait, time.Minute))
		}
		u.mu.Unlock()
		select {
		case <-ctx.Done():
			return
		case <-u.wake:
		case <-due:
		}
	}
}

// Called with mu held. Only a successful response can replace an offer.
func (u *updates) checked(o offer, now time.Time, manual bool) {
	if o.state.Manual {
		u.noWrite()
	}
	if o.checkFailure != "" {
		u.checkFailure = o.checkFailure
		if manual {
			u.state.Check = "failed"
		}
		retry := [...]time.Duration{5 * time.Minute, 15 * time.Minute, time.Hour}
		u.next = now.Add(retry[min(u.failures, len(retry)-1)])
		u.failures++
	} else {
		if u.state.Stage == "rolled-back" && o.state.PC == "" {
			o.state.Stage = "rolled-back"
		}
		if manual && o.state.PC == "" {
			o.state.Check = "latest"
		}
		u.offer = o
		u.lastSuccess = now
		u.failures = 0
		const jitter = 15 * time.Minute
		u.next = now.Add(6*time.Hour - jitter + rand.N(2*jitter))
	}
	u.noteStage()
}

// Called with mu held.
func (u *updates) busy() bool {
	return u.state.Stage == "downloading" || u.state.Stage == "installing" || u.state.Stage == "restarting"
}

func (u *updates) start(open func(string) error) error {
	u.mu.Lock()
	if u.state.Manual && u.state.PC != "" && !u.busy() {
		u.mu.Unlock()
		return open(releasesPage + "/latest")
	}
	defer u.mu.Unlock()
	if u.install == nil || u.busy() {
		return nil
	}
	if u.cancelCheck != nil {
		u.cancelCheck()
	}
	if u.state.Check == "checking" {
		u.state.Check = ""
	}
	u.checkFailure = ""
	u.state.Stage, u.state.Failure = "downloading", ""
	u.noteStage()
	u.state.Downloaded, u.state.Total = 0, 0
	u.notify()
	return nil
}

func (u *updates) apply(install func(context.Context, func(int64, int64)) error) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Minute)
	defer cancel()
	err := install(ctx, func(done, total int64) {
		u.mu.Lock()
		defer u.mu.Unlock()
		stage := u.state.Stage
		u.state.Downloaded, u.state.Total = min(done, total), total
		u.state.Stage = "downloading" // A failed delta starts a full download.
		if done == total {
			u.state.Stage = "installing"
		}
		if stage != u.state.Stage {
			u.noteStage()
		}
	})
	u.mu.Lock()
	if err != nil {
		u.state.Stage, u.state.Failure = "failed", updateFailure(err)
		if errors.Is(err, fs.ErrPermission) {
			u.noWrite()
		}
		u.noteStage()
		u.mu.Unlock()
		return
	}
	u.state.Stage = "restarting"
	u.noteStage()
	u.mu.Unlock()
	u.relaunch()
}

func updateFailure(err error) string {
	var path *fs.PathError
	var request *url.Error
	switch {
	case errors.As(err, &path):
		return "files"
	case strings.Contains(err.Error(), "not signed with the app's key"):
		return "signature"
	case errors.Is(err, context.DeadlineExceeded), strings.Contains(err.Error(), "GET "),
		strings.Contains(err.Error(), "download"), errors.As(err, &request):
		return "download"
	default:
		return "files"
	}
}

// Never record the feed URL, installer path or raw update error.
func (u *updates) noteStage() {
	if u.log == nil {
		return
	}
	stage := u.state.Stage
	if stage == "" {
		stage = "current"
	}
	if u.checkFailure != "" {
		stage = "check_failed"
	}
	u.log.Info("update pc."+stage, "from", u.version, "to", u.state.PC)
	if u.checkFailure != "" {
		u.log.Warn("fault pc.check." + u.checkFailure)
	}
	if u.state.Failure != "" {
		u.log.Warn("fault pc.update." + u.state.Failure)
	}
	if stage == "rolled-back" {
		u.log.Warn("fault pc.update.rollback")
	}
}

// A first observation also covers installs that predate this marker.
func noteVersion(dir, version string, log *slog.Logger) {
	if !releaseVersion.MatchString(version) {
		return
	}
	path := filepath.Join(dir, "last-version.txt")
	f, err := os.Open(path)
	previous := "unknown"
	if err == nil {
		raw, err := io.ReadAll(io.LimitReader(f, 20))
		f.Close()
		if err == nil && (releaseVersion.Match(raw) || string(raw) == "removed") {
			previous = string(raw)
		}
	} else if errors.Is(err, os.ErrNotExist) {
		previous = "none"
	}
	if previous == version {
		return
	}
	log.Info("first start of version", "from", previous, "to", version)
	if err := os.WriteFile(path, []byte(version), 0600); err != nil {
		log.Warn("version marker not saved")
	}
}
