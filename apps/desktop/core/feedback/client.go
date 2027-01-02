package feedback

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/egoist/mygo/netproxy"
)

const maxZIP = 20 << 20

var tooLarge = errors.New("feedback exceeds 20 MiB")
var receipt = regexp.MustCompile("^[2-9A-HJ-NP-Z]{7}$")

// State is a snapshot of the in-memory form. Only the app owns it, across window visits.
type State struct {
	Phase, Code, Number, Headset string
	Part                         float64
	Text, Contact                string
	Files                        bool
	Screenshots                  int
}

type Client struct {
	endpoint string
	http     http.Client
	collect  func(context.Context, *zip.Writer, *Summary) error
	save     func() error
	pick     func() (string, error)

	mu       sync.Mutex
	state    State
	id       string
	sent     *report // what went out under this ID
	cancel   context.CancelFunc
	shots    [][]byte
	revision uint64
}

// New returns nil when this build has no secure feedback address.
func New(origin string, collect func(context.Context, *zip.Writer, *Summary) error, save func() error, pick func() (string, error)) *Client {
	u, err := url.Parse(origin)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" || u.Path != "" && u.Path != "/" {
		return nil
	}
	return &Client{
		endpoint: "https://" + u.Host + "/v1/feedback",
		http:     http.Client{Transport: netproxy.Transport(), Timeout: 3 * time.Minute, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }},
		collect:  collect, save: save, pick: pick, state: State{Phase: "idle", Files: true},
	}
}

func (c *Client) State() State {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.state
}

func (c *Client) Save() error { return c.save() }

func (c *Client) Reset() {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.cancel != nil {
		c.cancel()
		c.cancel = nil
	}
	c.state = State{Phase: "idle", Files: true}
	c.shots = nil
	c.id, c.sent = "", nil
	c.revision++
}

func (c *Client) Cancel() {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.cancel != nil {
		c.cancel()
		c.cancel = nil
		c.state.Phase, c.state.Headset, c.state.Part = "idle", "", 0
	}
}

func (c *Client) Edit(text, contact string, files bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.cancel == nil && c.state.Phase != "done" {
		c.edit(text, contact, files)
	}
}

func (c *Client) edit(text, contact string, files bool) {
	if c.state.Text == text && c.state.Contact == contact && c.state.Files == files && c.state.Screenshots == len(c.shots) {
		return
	}
	c.id, c.sent = "", nil
	c.state = State{Phase: "idle", Text: text, Contact: contact, Files: files, Screenshots: len(c.shots)}
}

// Submit starts exactly one attempt. Keep the ID after a timeout or cancellation:
// the server can have committed the report before the response was lost.
func (c *Client) Submit(text, contact string, files bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.cancel != nil || c.state.Phase == "done" {
		return
	}
	c.edit(text, contact, files)
	switch {
	case strings.TrimSpace(text) == "" || !utf8.ValidString(text) || utf8.RuneCountInString(text) > 2000:
		c.state.Phase, c.state.Code = "failed", "text"
		return
	case !utf8.ValidString(contact) || utf8.RuneCountInString(contact) > 200:
		c.state.Phase, c.state.Code = "failed", "contact"
		return
	}
	if c.id == "" {
		c.id = newID()
	}
	c.revision++
	c.state.Phase, c.state.Code, c.state.Headset, c.state.Part = "collecting", "", "", 0
	ctx, cancel := context.WithCancel(context.Background())
	c.cancel = cancel
	go c.attempt(ctx, cancel, c.state, c.id, append([][]byte(nil), c.shots...), c.sent)
}

func newID() string {
	var id [16]byte
	rand.Read(id[:])
	return hex.EncodeToString(id[:])
}

// report is what went out. The server keeps the first one of an ID, so a retry sends the same again.
type report struct {
	summary Summary
	zip     []byte
}

type boundedBuffer struct {
	buf bytes.Buffer
}

func (b *boundedBuffer) Write(p []byte) (int, error) {
	if len(p) > maxZIP-b.buf.Len() {
		return 0, tooLarge
	}
	return b.buf.Write(p)
}

func (c *Client) attempt(ctx context.Context, cancel context.CancelFunc, draft State, id string, shots [][]byte, r *report) {
	var err error
	if r == nil {
		if r, err = c.pack(ctx, draft, shots); err == nil {
			c.mu.Lock()
			if ctx.Err() == nil {
				c.sent = r
			}
			c.mu.Unlock()
		}
	}
	if ctx.Err() != nil {
		return
	}
	var number, code string
	switch {
	case errors.Is(err, tooLarge):
		code = "too_large"
	case err != nil:
		code = "collect"
	default:
		number, code = c.send(ctx, draft, id, r.summary, r.zip)
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	defer cancel()
	if ctx.Err() != nil {
		return
	}
	c.cancel = nil
	if code != "" {
		c.state.Phase, c.state.Code = "failed", code
		return
	}
	c.state = State{Phase: "done", Part: 1, Number: number, Headset: r.summary.Headset, Files: true}
	c.id, c.sent = "", nil
	c.shots = nil
}

// pack collects the logs and adds the screenshots.
func (c *Client) pack(ctx context.Context, draft State, shots [][]byte) (*report, error) {
	r := &report{}
	if !draft.Files && len(shots) == 0 {
		return r, nil
	}
	var zipData boundedBuffer
	var err error
	z := zip.NewWriter(&zipData)
	if draft.Files {
		err = c.collect(ctx, z, &r.summary)
	}
	for i, data := range shots {
		if err != nil || ctx.Err() != nil {
			break
		}
		var w io.Writer
		w, err = z.CreateHeader(&zip.FileHeader{Name: fmt.Sprintf("screenshots/%d.png", i+1), Method: zip.Store})
		if err == nil {
			_, err = w.Write(data)
		}
	}
	err = errors.Join(err, z.Close())
	r.zip = zipData.buf.Bytes()
	return r, err
}

type progress struct {
	io.Reader
	total, sent int
	update      func(float64)
}

func (p *progress) Read(b []byte) (int, error) {
	n, err := p.Reader.Read(b)
	p.sent += n
	p.update(float64(p.sent) / float64(p.total))
	return n, err
}

func (c *Client) send(ctx context.Context, draft State, id string, s Summary, archive []byte) (string, string) {
	fields := map[string]string{"app": "Overlap", "text": draft.Text, "contact": draft.Contact}
	if draft.Files {
		fields["version"], fields["system"], fields["failure"] = s.Version, s.System, s.Failure
	}
	header, err := json.Marshal(fields)
	if err != nil || len(header) > 16384 {
		return "", "collect"
	}
	start := binary.BigEndian.AppendUint16(nil, uint16(len(header)))
	body := &progress{Reader: io.MultiReader(bytes.NewReader(start), bytes.NewReader(header), bytes.NewReader(archive)),
		total: 2 + len(header) + len(archive), update: func(part float64) {
			c.mu.Lock()
			defer c.mu.Unlock()
			if ctx.Err() == nil && c.cancel != nil {
				c.state.Phase, c.state.Headset, c.state.Part = "sending", s.Headset, part
			}
		}}
	body.update(0)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint, body)
	if err != nil {
		return "", "server"
	}
	req.ContentLength = int64(body.total)
	req.Header.Set("Content-Type", "application/vnd.feedback.v1")
	req.Header.Set("X-Draft-ID", id)
	resp, err := c.http.Do(req)
	if err != nil {
		return "", networkError(err)
	}
	defer resp.Body.Close()
	switch resp.StatusCode {
	case 413:
		return "", "too_large"
	case 429:
		return "", "limit"
	case 408, 504:
		return "", "timeout"
	case 200:
		var result struct {
			Number string `json:"number"`
		}
		data, err := io.ReadAll(io.LimitReader(resp.Body, 257))
		if err != nil {
			return "", networkError(err)
		}
		if len(data) <= 256 && json.Unmarshal(data, &result) == nil && receipt.MatchString(result.Number) {
			return result.Number, ""
		}
		// The report may be there already. The same draft ID finds it again.
		return "", "receipt"
	}
	return "", "server"
}

func networkError(err error) string {
	var n net.Error
	if errors.As(err, &n) && n.Timeout() {
		return "timeout"
	}
	return "network"
}
