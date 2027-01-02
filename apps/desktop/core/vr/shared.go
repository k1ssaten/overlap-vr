package vr

import (
	"bytes"
	"math"
	"sync"
	"sync/atomic"
	"unsafe"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/match"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/shm"
)

// These structs have the same layout as those in apps/driver/src/shared.h.
const (
	magic     = 0x504C564F
	version   = 1
	heads     = 256
	devices   = 64
	tapped    = 1
	restart   = 2
	tapFailed = 4
)

type cPose struct {
	T float64
	P [3]float64
	Q [4]float64
}

func (p *cPose) move() geo.Move { return geo.Move{Q: geo.Q(p.Q).Unit(), P: geo.V3(p.P)} }

type cDevice struct {
	Seq                                    uint32
	Kind, Generation, Channel, Role, Valid int32
	Serial, Model, System                  [32]byte
	Pose                                   cPose
}

type cShared struct {
	Magic, Version, Size uint32
	PID                  int32
	Session              uint64
	Beat                 float64
	State, Moved         uint32

	MoveSeq, MoveOn uint32
	MoveQ           [4]float64
	MoveP           [3]float64
	AppBeat         float64

	Heads  uint64
	Head   [heads]cPose
	Device [devices]cDevice
}

const sharedSize = unsafe.Sizeof(cShared{})

// The driver publishes the last command it accepted in a separate mapping.
type cApplied struct {
	Seq, On uint32
	Session uint64
	Q       [4]float64
	P       [3]float64
}

// After this many seconds without a frame, check the process.
const silent = 3.0

// shared reads and writes the memory of the driver.
type shared struct {
	m        *cShared
	session  uint64
	pid      int32
	running  func() bool
	lastBeat float64
	read     uint64
	bases    [devices]Device
	now      func() float64
	close    func()
}

func openShared(p unsafe.Pointer, now func() float64, close func(), watch func(uint32) (func() bool, func())) (*shared, error) {
	m := (*cShared)(p)
	if m.Magic != magic {
		close()
		return nil, ErrNotRunning
	}
	if m.Version != version || uintptr(m.Size) != sharedSize {
		close()
		return nil, ErrVersion
	}
	s := &shared{m: m, now: now, close: close, session: atomic.LoadUint64(&m.Session), pid: atomic.LoadInt32(&m.PID)}
	if s.pid != 0 {
		running, release := watch(uint32(s.pid))
		s.running = running
		s.close = func() { release(); close() }
	}
	_, err := s.status(now())
	if err != nil && err != ErrStalled {
		s.Close()
		if err == ErrEnded {
			return nil, ErrNotRunning
		}
		return nil, err
	}
	s.read = atomic.LoadUint64(&m.Heads)
	return s, nil
}

func (s *shared) beat() float64 {
	return math.Float64frombits(atomic.LoadUint64((*uint64)(unsafe.Pointer(&s.m.Beat))))
}

func (s *shared) status(now float64) (float64, error) {
	b := s.beat()
	if !(b > 0) || atomic.LoadUint64(&s.m.Session) != s.session || atomic.LoadInt32(&s.m.PID) != s.pid ||
		atomic.LoadUint32(&s.m.Magic) != magic {
		return 0, ErrEnded
	}
	if atomic.LoadUint32(&s.m.Version) != version || uintptr(atomic.LoadUint32(&s.m.Size)) != sharedSize {
		return 0, ErrVersion
	}
	if now-b >= silent {
		if s.running == nil || !s.running() {
			return 0, ErrEnded
		}
		return b, ErrStalled
	}
	return b, nil
}

func (s *shared) Close() { s.close() }

func (s *shared) Poll() (Frame, error) {
	beat, err := s.status(s.now())
	if err != nil && err != ErrStalled {
		return Frame{}, err
	}
	state := atomic.LoadUint32(&s.m.State)
	end := atomic.LoadUint64(&s.m.Heads)
	f := Frame{Session: s.session, Beat: beat, Restart: state&restart != 0,
		TapFailed: state&tapFailed != 0}
	if end < s.read {
		return Frame{}, ErrEnded
	}
	if err == ErrStalled {
		s.read = end
		f.Stalled = true
		return f, nil
	}
	// Keep poses from other driver threads queued until RunFrame advances.
	if beat == s.lastBeat {
		end = s.read
	}
	s.lastBeat = beat
	if end-s.read > heads/2 {
		s.read = end - heads/2
	}
	for ; s.read < end; s.read++ {
		p := s.m.Head[s.read%heads]
		if atomic.LoadUint64(&s.m.Heads)-s.read >= heads-1 {
			continue // it was written again meanwhile
		}
		f.Heads = append(f.Heads, match.Pose{T: p.T, P: geo.V3(p.P), Q: geo.Q(p.Q).Unit()})
	}
	for i := range s.m.Device {
		d, ok := readDevice(&s.m.Device[i])
		if !ok {
			// A busy slot alone does not change the room.
			if base := s.bases[i]; base.Kind == Station {
				f.Devices = append(f.Devices, base)
			}
			continue
		}
		if d.Kind != int32(Station) && s.bases[i].Kind == Station {
			s.bases[i] = Device{}
		}
		if d.Kind == int32(None) {
			continue
		}
		out := Device{
			Index: i, Kind: Kind(d.Kind), Generation: int(d.Generation), Channel: int(d.Channel), Role: int(d.Role),
			Serial: text(d.Serial[:]), Model: text(d.Model[:]), Valid: d.Valid != 0 && d.Pose.T > 0,
			T: d.Pose.T, Pose: d.Pose.move(),
		}
		if (out.Kind == Controller || out.Kind == Tracker) && out.Pose.P.Len() > parked {
			continue
		}
		if out.Kind == Head {
			f.Streamer = text(d.System[:]) + " " + out.Model
		} else if out.Kind == Station {
			s.bases[i] = out
		}
		f.Devices = append(f.Devices, out)
	}
	if b, err := s.status(s.now()); err != nil {
		if err == ErrStalled {
			return Frame{Session: s.session, Beat: b, Stalled: true}, nil
		}
		return Frame{}, err
	}
	return f, nil
}

// OpenHouse registers its radio repeater as a tracker, 1000 m below the floor. Base stations reach some metres. What is
// farther away than this, in metres, is no tracked device of the room.
const parked = 100

func readDevice(d *cDevice) (cDevice, bool) {
	for range 8 {
		a := atomic.LoadUint32(&d.Seq)
		if a&1 != 0 {
			continue
		}
		out := *d
		if atomic.LoadUint32(&d.Seq) == a {
			return out, true
		}
	}
	return cDevice{}, false
}

// onlyCopy excludes other desktop processes. Two handles in this process
// can still refer to the same mapping, even at different addresses.
var command sync.Mutex

func (s *shared) Move(m geo.Move, on bool) error {
	command.Lock()
	defer command.Unlock()
	now := s.now()
	if _, err := s.status(now); err != nil {
		return err
	}
	if !m.Finite() {
		on, m = false, geo.Still
	}
	c := s.m
	// Keep the clock call outside the write. Even a short pause here can
	// otherwise expose an unfinished move to a whole frame of controllers.
	c.AppBeat = now
	seq := atomic.LoadUint32(&c.MoveSeq)
	if seq != 0 && seq&1 == 0 && (c.MoveOn != 0) == on && c.MoveQ == m.Q && c.MoveP == m.P {
		return nil
	}
	// Odd while it writes. An app that ended in the middle has left it odd already.
	seq |= 1
	atomic.StoreUint32(&c.MoveSeq, seq)
	// If Begin ran before the odd store, this writer no longer owns the
	// mapping. If it runs after this check, it resets the sequence to zero.
	if atomic.LoadUint64(&c.Session) != s.session {
		return ErrEnded
	}
	c.MoveQ, c.MoveP, c.MoveOn = m.Q, m.P, 0
	if on {
		c.MoveOn = 1
	}
	next := seq + 1
	if next == 0 {
		next = 2 // zero never publishes a command
	}
	if !atomic.CompareAndSwapUint32(&c.MoveSeq, seq, next) {
		return ErrEnded
	}
	_, err := s.status(now)
	return err
}

func (s *shared) Moved() (geo.Move, bool) {
	command.Lock()
	defer command.Unlock()
	c := s.m
	seq := atomic.LoadUint32(&c.MoveSeq)
	if seq&1 != 0 {
		// Never read any part of an interrupted command, even its on flag.
		p, done := shm.Open(`Local\overlap-applied`, false, unsafe.Sizeof(cApplied{}))
		if p == nil {
			return geo.Still, false
		}
		defer done()
		return s.applied(seq, (*cApplied)(p))
	}
	if seq == 0 || c.MoveOn == 0 {
		return geo.Still, false
	}
	return s.checked(seq, geo.Move{Q: c.MoveQ, P: c.MoveP})
}

func (s *shared) applied(interrupted uint32, a *cApplied) (geo.Move, bool) {
	seq := atomic.LoadUint32(&a.Seq)
	if seq == 0 || seq&1 != 0 || a.On != 1 || s.session == 0 || atomic.LoadUint64(&a.Session) != s.session {
		return geo.Still, false
	}
	m := geo.Move{Q: a.Q, P: a.P}
	if atomic.LoadUint32(&a.Seq) != seq {
		return geo.Still, false
	}
	return s.checked(interrupted, m)
}

func (s *shared) checked(seq uint32, m geo.Move) (geo.Move, bool) {
	q := m.Q
	n := q[0]*q[0] + q[1]*q[1] + q[2]*q[2] + q[3]*q[3]
	_, err := s.status(s.now())
	if atomic.LoadUint32(&s.m.MoveSeq) != seq || err != nil && err != ErrStalled || !m.Finite() || !(n > 0.98 && n < 1.02) {
		return geo.Still, false
	}
	m.Q = q.Unit()
	return m, true
}

func text(b []byte) string {
	if i := bytes.IndexByte(b, 0); i >= 0 {
		b = b[:i]
	}
	return string(b)
}
