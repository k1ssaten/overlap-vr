package link

import (
	"bytes"
	"cmp"
	"compress/gzip"
	"context"
	"encoding/json"
	"io"
	"regexp"
	"strings"
	"time"
)

// Report includes the last authenticated headset even if it sent no files.
type Report struct {
	Requested, Complete          bool
	Model, System, App, Language string
	LastHeard                    time.Time
	LastState                    string // awake, asleep or unknown (empty)
}

// Keep one contact per connection so a reconnect cannot change a pending report.
type contact struct {
	id, model, app, system, state string
	heard                         time.Time
}

func newContact(h Hello, previous *contact) *contact {
	p := &contact{id: h.ID, model: h.Model, app: h.App, heard: time.Now()}
	// The headset sends its startup note only once per run.
	if previous != nil && previous.id == h.ID {
		p.system = previous.system
	}
	return p
}

var introduction = regexp.MustCompile(`^(?:[0-9]+ s ago: )?app ([^,]+), system ([^,]+), world `)

func (p *contact) note(text string) {
	// The display can turn off before the next state packet. Ignore delayed sleep notes.
	if text == "display off" {
		p.state = "asleep"
	} else if m := introduction.FindStringSubmatch(text); m != nil && (p.app == "" || p.app == m[1]) {
		p.app, p.system = m[1], m[2]
	}
}

// HeadsetAsleep reports the last observed state, including after a disconnect.
func (c *Client) HeadsetAsleep() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.last != nil && c.last.state == "asleep"
}

// A report belongs to one authenticated connection. Never stall the pose reader on disk or inflation.
func (c *Client) reportChunk(b []byte) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.reportIn == nil {
		return
	}
	if len(b) <= 16<<10 {
		select {
		case c.reportIn <- b:
			return
		default:
		}
	}
	close(c.reportIn)
	c.reportIn = nil
}

var reportFile = regexp.MustCompile(`^(log\.txt(\.old)?|(crash|exit)-(main|pose|anchors)\.txt|numbers/(measure|late)-[0-9]{13}\.txt)$`)

// Collect asks only the current peer. On interruption keep all complete files.
// The callback runs on the caller's goroutine and receives one validated path at a time.
func (c *Client) Collect(ctx context.Context, add func(string, []byte) error) (r Report, err error) {
	c.mu.Lock()
	l, peer := c.now, c.last
	var in chan []byte
	if l != nil && peer != nil && c.reportIn == nil {
		in = make(chan []byte, 1)
		c.reportIn = in
	}
	c.mu.Unlock()
	defer func() {
		c.mu.Lock()
		if c.reportIn == in {
			c.reportIn = nil
		}
		if peer != nil {
			// A report header can supply details missing from the greeting or startup note.
			peer.model = cmp.Or(r.Model, peer.model)
			peer.app = cmp.Or(r.App, peer.app)
			peer.system = cmp.Or(r.System, peer.system)
			r.Model, r.App, r.System = peer.model, peer.app, peer.system
			r.LastHeard, r.LastState = peer.heard, peer.state
		}
		c.mu.Unlock()
	}()
	if in == nil {
		return r, nil
	}
	r.Requested = true
	ctx, cancel := context.WithTimeout(ctx, 2*time.Minute)
	defer cancel()
	id := NewSecret(8)
	seen := make(map[string]bool)
	var compressed bytes.Buffer
	var name string
	total := 0
	counts := make(map[string]int)
	timer := time.NewTimer(10 * time.Second)
	defer timer.Stop()
	for n := 0; n < 4096; n++ {
		var m struct {
			ID, Name, Model, System, App, Language string
			N                                      *int
			Last, Done, Partial, Wait              bool
			Data                                   []byte
		}
		// One credit at a time. A busy writer must not disconnect the link for a report.
		select {
		case l.out <- map[string]any{"t": "report", "id": id, "n": n}:
		default:
			return r, nil
		}
		timer.Reset(10 * time.Second)
		select {
		case <-ctx.Done():
			return r, nil
		case <-timer.C:
			return r, nil
		case b, ok := <-in:
			if !ok || json.Unmarshal(b, &m) != nil || m.ID != id || m.N == nil || *m.N != n {
				return r, nil
			}
		}
		if n == 0 {
			r.Model, r.System, r.App, r.Language = m.Model, m.System, m.App, m.Language
			continue
		}
		if m.Done {
			r.Complete = !m.Partial && name == "" && len(m.Data) == 0
			return r, nil
		}
		if m.Wait && len(m.Data) == 0 {
			continue
		}
		if len(m.Data) == 0 || len(m.Data) > 8192 || seen[m.Name] || !reportFile.MatchString(m.Name) {
			return r, nil
		}
		if name == "" {
			name = m.Name
			if strings.HasPrefix(name, "numbers/") {
				kind, _, _ := strings.Cut(name, "-")
				counts[kind]++
				if counts[kind] > 10 {
					return r, nil
				}
			}
		}
		if m.Name != name || compressed.Len()+len(m.Data) > (2<<20)+4096 {
			return r, nil
		}
		compressed.Write(m.Data)
		if !m.Last {
			continue
		}
		z, e := gzip.NewReader(&compressed)
		if e != nil {
			return r, nil
		}
		z.Multistream(false)
		data, e := io.ReadAll(io.LimitReader(z, (2<<20)+1))
		z.Close()
		total += len(data)
		if e != nil || compressed.Len() != 0 || len(data) > 2<<20 || total > 46<<20 {
			return r, nil
		}
		if e := add(name, data); e != nil {
			return r, e
		}
		seen[name] = true
		name = ""
		compressed.Reset()
	}
	return r, nil
}
