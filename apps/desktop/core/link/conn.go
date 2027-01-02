package link

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"sync"
	"time"
)

const (
	quiet     = 5 * time.Second
	longest   = 1 << 20
	maxHello  = 4096
	handshake = 3 * time.Second
)

var errHeadsetBusy = errors.New("headset in use")

type lines struct {
	c      net.Conn
	r      *bufio.Reader
	mu     sync.Mutex
	tx, rx *traffic
	out    chan any
}

func newLines(c net.Conn) *lines { return &lines{c: c, r: bufio.NewReaderSize(c, maxHello+1)} }

// Only the two greetings are sent as lines. Keep the exact bytes for key derivation.
func (l *lines) greet(h Hello) ([]byte, error) {
	raw, err := json.Marshal(h)
	if err != nil {
		return nil, err
	}
	if len(raw) > maxHello {
		return nil, errRecord
	}
	l.c.SetWriteDeadline(time.Now().Add(2 * time.Second))
	_, err = l.c.Write(append(raw, '\n'))
	return raw, err
}

func (l *lines) greeting(h *Hello) ([]byte, error) {
	l.c.SetReadDeadline(time.Now().Add(handshake))
	line, err := l.r.ReadSlice('\n')
	if err != nil {
		return nil, err
	}
	raw := line[:len(line)-1]
	if json.Unmarshal(raw, h) != nil {
		return nil, errRecord
	}
	if h.T == "busy" && h.V == Version {
		return nil, errHeadsetBusy
	}
	if h.T != "hello" {
		return nil, errRecord
	}
	return raw, nil
}

func (l *lines) send(v any) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	frame, err := l.tx.seal(b)
	if err != nil {
		return err
	}
	l.c.SetWriteDeadline(time.Now().Add(2 * time.Second))
	_, err = l.c.Write(frame)
	return err
}

func (l *lines) next(wait time.Duration) (string, []byte, error) {
	l.c.SetReadDeadline(time.Now().Add(wait))
	b, err := l.rx.read(l.r)
	if err != nil {
		return "", nil, err
	}
	var head struct {
		T string `json:"t"`
	}
	if json.Unmarshal(b, &head) != nil || head.T == "" {
		return "", nil, errRecord
	}
	return head.T, b, nil
}

// The handshake is ordered. Never skip a record while waiting for the next step.
func (l *lines) want(wait time.Duration, types ...string) (step, error) {
	t, b, err := l.next(wait)
	if err != nil {
		return step{}, err
	}
	var m step
	if json.Unmarshal(b, &m) != nil {
		return m, errRecord
	}
	if t == "no" {
		return m, Refused{m.Why}
	}
	for _, w := range types {
		if t == w {
			return m, nil
		}
	}
	return m, errRecord
}

const (
	ByUser = "user"
	Hidden = "hidden"
)

type Refused struct{ Why string }

func (r Refused) Error() string { return "the link was refused: " + r.Why }

// Old is the app that is too old for the other one. They talk only if both have the same version of the link.
type Old string

const (
	OldHeadset Old = "headset"
	OldPC      Old = "PC"
)

func oldOf(headset int) Old {
	switch {
	case headset < Version:
		return OldHeadset
	case headset > Version:
		return OldPC
	}
	return ""
}

func versionError(v int) error {
	return Refused{fmt.Sprintf("please update the %s app (link version %d)", oldOf(v), v)}
}
