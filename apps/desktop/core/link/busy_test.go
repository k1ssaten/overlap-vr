package link

import (
	"bufio"
	"encoding/json"
	"net"
	"testing"
	"time"
)

// A busy answer contains no peer identity and never starts a pairing prompt.
func TestBusyHeadsetIsAnAnswer(t *testing.T) {
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	done := make(chan error, 1)
	go func() {
		conn, err := listener.Accept()
		if err != nil {
			done <- err
			return
		}
		defer conn.Close()
		line, err := bufio.NewReader(conn).ReadBytes('\n')
		if err != nil {
			done <- err
			return
		}
		var hello map[string]any
		if json.Unmarshal(line, &hello) != nil || hello["busy"] != true {
			t.Error("did not ask for a busy reply")
		}
		_, err = conn.Write([]byte("{\"t\":\"busy\",\"v\":3}\n"))
		done <- err
	}()
	b := &book{}
	c := &Client{ID: "second", Book: b, Tell: func(v any) { t.Errorf("unexpected link event %T", v) }}
	result, _ := c.serve(t.Context(), listener.Addr().String())
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if result != replied || !c.HeadsetBusy() || len(b.Headsets()) != 0 {
		t.Fatalf("busy answer counted as attempt %d", result)
	}
	c.busyUntil = time.Now().Add(-time.Second)
	if c.HeadsetBusy() {
		t.Fatal("a missing headset stayed busy")
	}
}
