package link

import (
	"bytes"
	"compress/gzip"
	"context"
	"encoding/json"
	"testing"
	"time"
)

func TestHeadsetObservationsStayWithTheirPeer(t *testing.T) {
	h := Hello{ID: "a", App: "0.13.0"}
	c := Client{last: newContact(h, nil), Tell: func(any) {}}
	c.take("n", []byte(`{"text":"app 0.13.0, system PICO_6.4.0, world room, may stay awake"}`))
	c.take("n", []byte(`{"text":"display off"}`))
	if !c.HeadsetAsleep() {
		t.Fatal("lost display off before a state packet")
	}
	c.take("s", []byte(`{"awake":true}`))
	c.take("n", []byte(`{"text":"5 s ago: display off"}`))
	if r, _ := c.Collect(t.Context(), nil); c.HeadsetAsleep() || r.LastState != "awake" {
		t.Fatalf("old note overrode the new state: %+v", r)
	}
	c.last = newContact(h, c.last)
	if r, _ := c.Collect(t.Context(), nil); r.System != "PICO_6.4.0" || r.LastState != "" {
		t.Fatalf("same headset, new connection: %+v", r)
	}
	c.last = newContact(Hello{ID: "b"}, c.last)
	if r, _ := c.Collect(t.Context(), nil); r.System != "" || r.App != "" || r.LastState != "" {
		t.Fatalf("another headset inherited old details: %+v", r)
	}
}

func TestRejectArchivePathsBeforeWriting(t *testing.T) {
	var compressed bytes.Buffer
	gz := gzip.NewWriter(&compressed)
	gz.Write([]byte("F 1\n"))
	gz.Close()
	for _, name := range []string{"../log.txt", "numbers/../log.txt", `..\\crash-main.txt`, "/log.txt", "log.txt\x00", "numbers/measure-1234567890123.txt"} {
		c := Client{now: &lines{out: make(chan any, 1)}, last: &contact{id: "test"}}
		ctx, cancel := context.WithTimeout(t.Context(), time.Second)
		go func() {
			for i := 0; i < 3; i++ {
				select {
				case v := <-c.now.out:
					m := v.(map[string]any)
					if i == 1 {
						m["name"], m["data"], m["last"] = name, compressed.Bytes(), true
					}
					if i == 2 {
						m["done"] = true
					}
					raw, _ := json.Marshal(m)
					c.reportChunk(raw)
				case <-ctx.Done():
					return
				}
			}
		}()
		var accepted string
		r, err := c.Collect(ctx, func(path string, _ []byte) error { accepted = path; return nil })
		cancel()
		valid := name == "numbers/measure-1234567890123.txt"
		if err != nil || !r.Requested || r.Complete != valid || (accepted != "") != valid {
			t.Fatalf("path %q, got %q, report %+v, err %v", name, accepted, r, err)
		}
	}
}
