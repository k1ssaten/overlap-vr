package room

import (
	"bytes"
	"sync/atomic"
	"unsafe"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/clock"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/shm"
)

// The room that OpenHouse publishes for other tools, version 1 of its room_shm.h. OpenHouse is
// (c) 2026 YusufOzmen01, MIT License.
const (
	houseMagic   = 0x4D52484C
	houseVersion = 1
	houseBases   = 16
	houseFresh   = 2.0 // s
)

type houseBase struct {
	Serial                       [32]byte
	Visible, Placed, Origin, Pad int32
	P                            [3]float64
	Q                            [4]float64
	Sigma                        float64
}

type houseRoom struct {
	Magic, Version, Seq uint32
	PID                 int32
	Beat                float64
	Epoch               uint64
	Settled, Count      int32
	Room                [64]byte
	Bases               [houseBases]houseBase
}

// readHouse copies the room; false when it is not there or not alive.
func readHouse(p unsafe.Pointer, now float64) (Layout, bool) {
	m := (*houseRoom)(p)
	if m.Magic != houseMagic || m.Version != houseVersion {
		return Layout{}, false
	}
	var c houseRoom
	whole := false
	for range 8 {
		a := atomic.LoadUint32(&m.Seq)
		if a&1 != 0 {
			continue
		}
		c = *m
		if whole = atomic.LoadUint32(&m.Seq) == a; whole {
			break
		}
	}
	if !whole || c.Beat <= 0 || now-c.Beat > houseFresh {
		return Layout{}, false
	}
	l := Layout{From: OpenHouse, Ready: c.Settled != 0 && c.Epoch != 0}
	for _, b := range c.Bases[:max(0, min(int(c.Count), houseBases))] {
		serial, _, _ := bytes.Cut(b.Serial[:], []byte{0})
		pose := geo.Move{Q: geo.Q(b.Q), P: geo.V3(b.P)}
		if b.Visible != 0 && b.Placed != 0 && len(serial) > 0 && pose.Finite() && pose.P.Len() < 10000 {
			pose.Q = pose.Q.Unit()
			l.Stations = append(l.Stations, Station{ID: string(serial), Pose: pose, Sigma: b.Sigma})
		}
	}
	l.Sort()
	return l, true
}

// House is the Source for a running OpenHouse.
type House struct {
	p     unsafe.Pointer
	close func()
	next  float64
}

// Layout opens the room when it is there, and lets it go when OpenHouse ends.
func (h *House) Layout() (Layout, bool) {
	now := clock.Now()
	if h.p == nil {
		if now < h.next {
			return Layout{}, false
		}
		h.next = now + 2
		if h.p, h.close = shm.Open(`Local\openhouse-room`, false, unsafe.Sizeof(houseRoom{})); h.p == nil {
			return Layout{}, false
		}
	}
	l, ok := readHouse(h.p, now)
	if !ok {
		h.close()
		h.p = nil
	}
	return l, ok
}

// OpenHouseNow checks the heartbeat independently of the user's layout preference.
func OpenHouseNow() (active, settled bool) {
	var h House
	l, ok := h.Layout()
	if ok {
		h.close()
	}
	return ok, ok && l.Ready
}
