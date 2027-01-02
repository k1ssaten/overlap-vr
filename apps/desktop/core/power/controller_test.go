package power

import (
	"bytes"
	"context"
	"fmt"
	"log/slog"
	"maps"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/power/ble"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
)

const (
	first  = "LHB-1234ABCD"
	second = "LHB-56789012"
)

type write struct {
	addr uint64
	data []byte
}

type fake struct {
	open          atomic.Bool
	opens         atomic.Int32
	ads           []ble.Advertisement
	scans         atomic.Int32
	misses        atomic.Int32 // scans that hear nothing
	adapter       error
	connected     uint64
	calls         map[uint64]int
	writes        []write
	reading       map[uint64][]byte
	silent, stale uint64
	readError     func(uint64, int) error
	writeError    error
	afterConnect  func()
	afterWrite    func()
}

func (f *fake) Adapter(context.Context) error { return f.adapter }
func (f *fake) Scan(ctx context.Context, scan ble.Scan) ([]ble.Advertisement, error) {
	f.scans.Add(1)
	if !wait(ctx, scan.Limit) {
		return nil, ctx.Err()
	}
	if f.misses.Add(-1) >= 0 {
		return nil, nil
	}
	return f.ads, nil
}
func (f *fake) Connect(ctx context.Context, addr uint64, gen int) (bool, error) {
	if f.connected != 0 {
		panic("overlapping connections")
	}
	f.calls[addr]++
	if addr == f.silent {
		<-ctx.Done()
		return false, ctx.Err()
	}
	if addr == f.stale && f.calls[addr] == 2 {
		return false, ble.NotFound
	}
	f.connected = addr
	if f.afterConnect != nil {
		f.afterConnect()
	}
	return f.reading[addr] != nil, nil
}
func (f *fake) Read(context.Context) ([]byte, error) {
	if f.readError != nil {
		if err := f.readError(f.connected, f.calls[f.connected]); err != nil {
			return nil, err
		}
	}
	return f.reading[f.connected], nil
}
func (f *fake) Write(_ context.Context, data []byte) error {
	if f.connected == 0 {
		panic("write after disconnect")
	}
	if f.writeError != nil {
		return f.writeError
	}
	f.writes = append(f.writes, write{f.connected, slices.Clone(data)})
	if len(data) == 1 && f.reading[f.connected] != nil {
		code := byte(0)
		if data[0] != 0 {
			code = 11
		}
		f.reading[f.connected] = []byte{code}
	}
	if f.afterWrite != nil {
		f.afterWrite()
	}
	return nil
}
func (f *fake) Disconnect() { f.connected = 0 }
func (f *fake) Close() {
	if !f.open.Swap(false) {
		panic("radio already closed")
	}
	if f.connected != 0 {
		panic("leaked connection")
	}
}

type home struct {
	t           *testing.T
	path        string
	c           *Controller
	f           *fake
	up, unknown atomic.Bool
	list        atomic.Value
	stop        context.CancelFunc
}

func newHome(t *testing.T) *home {
	h := &home{t: t, path: filepath.Join(t.TempDir(), "state.json")}
	h.show(map[string]int(nil))
	h.f = &fake{
		ads:   []ble.Advertisement{{Name: "HTC BS 98abcd", Address: 1}, {Name: "lhb-56789012", Address: 2}, {Name: "LHB-ABCDEFFF", Address: 3}},
		calls: map[uint64]int{}, reading: map[uint64][]byte{2: {0}},
	}
	h.launch()
	return h
}

func stationList(generations map[string]int) room.PowerRoom {
	list := room.PowerRoom{}
	for id, gen := range generations {
		list[id] = room.PowerStation{Generation: gen}
	}
	return list
}

func (h *home) show(generations map[string]int) {
	h.list.Store(stationList(generations))
}

func (h *home) launch() {
	ctx, stop := context.WithCancel(h.t.Context())
	h.stop = stop
	h.c = New(store.Open(h.path), func() room.PowerRoom { return h.list.Load().(room.PowerRoom) }, slog.New(slog.DiscardHandler))
	h.c.server = func() (bool, bool) { return h.up.Load(), !h.unknown.Load() }
	h.c.open = func() (ble.Radio, error) {
		if h.f.open.Swap(true) {
			panic("overlapping radio jobs")
		}
		h.f.opens.Add(1)
		return h.f, nil
	}
	go h.c.Run(ctx)
	synctest.Wait()
}

func (h *home) enable(on bool) {
	if _, _, err := h.c.store.UpdateSettings(func(s *store.Settings) { s.StationPower = on }); err != nil {
		h.t.Fatal(err)
	}
	h.c.Changed()
	synctest.Wait()
}

func (h *home) save(room map[string]int) {
	h.enable(true)
	if err := h.c.store.KeepPowerRoom(stationList(room)); err != nil {
		h.t.Fatal(err)
	}
	h.enable(false)
}

func advance(seconds int) {
	time.Sleep(time.Duration(seconds) * time.Second)
	synctest.Wait()
}

func TestFirstSessionLearnsStationsOneAtATime(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.f.ads[0].Name, h.f.reading = first, nil // two write-only 2.0 stations
		h.enable(true)
		h.up.Store(true)
		check := func(room map[string]int) {
			t.Helper()
			s := h.c.Status()
			if enabled, waking := h.c.Switch(); !enabled || waking || s.State != "idle" || s.Failure != "" ||
				len(s.Stations) != len(room) || !maps.Equal(h.c.store.PowerRoom(), stationList(room)) ||
				h.f.scans.Load() != 0 || len(h.f.writes) != 0 {
				t.Fatalf("learning %v: %+v, scans %d, writes %v", room, s, h.f.scans.Load(), h.f.writes)
			}
			for _, st := range s.Stations {
				if room[st.Serial] != 2 || st.State != "on" || st.Failure != "" || !st.Assumed || st.Time == 0 {
					t.Fatal(st)
				}
			}
		}
		advance(29)
		check(nil)
		one := map[string]int{first: 2}
		h.show(one)
		advance(9)
		check(one)
		both := map[string]int{first: 2, second: 2}
		h.show(both)
		advance(20)
		check(both)

		h.show(map[string]int(nil))
		h.up.Store(false)
		advance(307)
		if !reflect.DeepEqual(h.f.writes, []write{{1, []byte{0}}, {2, []byte{0}}}) {
			t.Fatalf("first sleep: %v", h.f.writes)
		}
		h.up.Store(true)
		advance(22)
		if !reflect.DeepEqual(h.f.writes[2:], []write{{1, []byte{9}}, {2, []byte{9}}}) {
			t.Fatalf("next wake: %v", h.f.writes)
		}
	})
}

func TestEnableDuringPlaySkipsVisibleStations(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		room := map[string]int{first: 1, second: 2}
		h.save(room)
		h.up.Store(true)
		h.show(room)
		h.enable(true)
		advance(20)
		s := h.c.Status()
		if h.f.scans.Load() != 0 || s.State != "idle" || len(s.Stations) != 2 ||
			s.Stations[0].State != "on" || s.Stations[1].State != "on" {
			t.Fatalf("already on: %+v, scans %d", s, h.f.scans.Load())
		}
	})
}

func TestStationAppearsWhileConnecting(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{first: 1, second: 2})
		h.up.Store(true)
		h.f.afterConnect = func() { h.show(map[string]int{first: 1}) }
		h.enable(true)
		advance(6)
		s := h.c.Status()
		if !reflect.DeepEqual(h.f.writes, []write{{2, []byte{1}}}) || s.Stations[0].State != "on" ||
			s.Stations[1].State != "waking" {
			t.Fatalf("during wake: %+v, writes %v", s, h.f.writes)
		}
		h.show(map[string]int{first: 1, second: 2})
		advance(2)
		if _, waking := h.c.Switch(); waking || h.c.Status().Stations[1].State != "on" {
			t.Fatalf("both visible: %+v", h.c.Status())
		}
	})
}

func TestServerLifetimeAndSavedRoom(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		f := h.f
		h.save(map[string]int{first: 1, second: 2})
		h.up.Store(true)
		advance(27) // Lighthouse has already had time to place both stations.
		if h.c.store.Settings().StationPower || f.scans.Load() != 0 {
			t.Fatal("default scanned")
		}
		h.enable(true)
		if enabled, waking := h.c.Switch(); !enabled || !waking || f.scans.Load() != 1 {
			t.Fatal("missing early waking state")
		}
		advance(20)
		on := []byte{0x12, 0, 0, 0, 0xcd, 0xab, 0x34, 0x12, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}
		if !reflect.DeepEqual(f.writes, []write{{1, on}, {2, []byte{1}}}) || f.calls[3] != 0 {
			t.Fatalf("wake: %v", f.writes)
		}
		s := h.c.Status()
		if enabled, waking := h.c.Switch(); !enabled || waking {
			t.Fatal("idle station controller still reports waking")
		}
		if s.State != "idle" || !s.Stations[0].Assumed || s.Stations[1].State != "on" || s.Stations[1].Assumed {
			t.Fatalf("wake result: %+v", s)
		}
		// A silent driver is not an end. No headset or stream signal is needed.
		advance(600)
		if f.scans.Load() != 1 {
			t.Fatal("scanned during play")
		}
		h.up.Store(false)
		advance(15)
		if f.scans.Load() != 1 || h.c.Status().State != "idle" || !h.c.Status().Manual {
			t.Fatal("slept too early")
		}
		advance(7)
		enable, sleep := slices.Clone(on), slices.Clone(on)
		enable[1], sleep[1], sleep[3] = 1, 2, 1
		if !reflect.DeepEqual(f.writes[2:], []write{{1, enable}, {1, sleep}, {2, []byte{0}}}) {
			t.Fatalf("sleep: %v", f.writes)
		}
		if s := h.c.Status(); s.State != "idle" || s.Stations[1].State != "asleep" {
			t.Fatalf("sleep result: %+v", s)
		}
		h.stop()
		synctest.Wait()
		h.launch()
		advance(30)
		if f.scans.Load() != 2 {
			t.Fatal("login with SteamVR stopped caused a scan")
		}
		h.up.Store(true)
		advance(22)
		if !reflect.DeepEqual(f.writes[5:], f.writes[:2]) {
			t.Fatalf("no live layout after restart: %v", f.writes)
		}
		h.stop()
		advance(30)
		if f.scans.Load() != 3 {
			t.Fatal("quitting the app put the stations to sleep")
		}
	})
}

func TestRestartAndSwitchCancelSleep(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{second: 2})
		h.f.reading[2] = []byte{11}
		h.enable(true)
		h.up.Store(true)
		advance(8)
		h.up.Store(false)
		advance(12)
		h.up.Store(true)
		advance(10)
		if h.f.scans.Load() != 2 || len(h.f.writes) != 0 {
			t.Fatal("restart or already awake station caused a write")
		}
		h.up.Store(false)
		h.unknown.Store(true)
		advance(25)
		if h.f.scans.Load() != 2 {
			t.Fatal("a failed process snapshot counted as an exit")
		}
		h.unknown.Store(false)
		advance(302)
		if h.f.scans.Load() != 3 {
			t.Fatal("a crash without a quit event did not start sleep")
		}
		h.enable(false)
		advance(40)
		if len(h.f.writes) != 0 || h.c.Status().State != "" {
			t.Fatal("a pending sleep survived switch off")
		}
	})
}

func TestRestartBetweenFirstGenerationCommands(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{first: 1})
		h.up.Store(true)
		h.enable(true)
		advance(46)
		h.f.afterWrite = func() { h.up.Store(true) }
		h.up.Store(false)
		advance(340)
		var modes []byte
		for _, w := range h.f.writes {
			modes = append(modes, w.data[1])
		}
		if !slices.Equal(modes, []byte{0, 1, 0}) {
			t.Fatalf("stale sleep command: %v", modes)
		}
	})
}

func TestRetryOnlyMissingOrStaleStations(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{first: 1, second: 2})
		h.up.Store(true)
		h.f.silent, h.f.stale = 1, 2
		h.enable(true)
		advance(32)
		if h.c.Status().Stations[0].State == "no-answer" {
			t.Fatal("announced failure before retry")
		}
		advance(90)
		s := h.c.Status()
		if s.State != "idle" || s.Stations[0].State != "no-answer" || s.Stations[0].Failure != "timeout" ||
			s.Stations[1].State != "on" || s.Stations[1].Failure != "" || s.Stations[1].Time == 0 ||
			!maps.Equal(h.f.calls, map[uint64]int{1: 2, 2: 3}) || len(h.f.writes) != 1 || h.f.scans.Load() != 2 {
			t.Fatalf("retry: %+v calls %v writes %v scans %d", s, h.f.calls, h.f.writes, h.f.scans.Load())
		}
	})
}

func TestStationAppearsBeforeRetry(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{first: 1, second: 2})
		h.f.ads = h.f.ads[1:] // no Bluetooth reply from the first station
		h.up.Store(true)
		h.enable(true)
		advance(6)
		h.show(map[string]int{first: 1})
		advance(2)
		h.show(map[string]int(nil))
		advance(20)
		s := h.c.Status()
		if h.f.scans.Load() != 1 || s.State != "idle" || s.Failure != "" ||
			s.Stations[0].State != "on" || s.Stations[1].State != "on" || s.Stations[1].Assumed {
			t.Fatalf("late reply: %+v, scans %d", s, h.f.scans.Load())
		}
	})
}

func TestOwnershipAndDiscovery(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.show(map[string]int{"LHB-00000000": 2, "LHB-ffffffff": 1, "LHB-1234567G": 2, "LHB-12345678": 0})
		h.up.Store(true)
		h.enable(true)
		advance(10)
		if h.f.scans.Load() != 0 || len(h.c.store.PowerRoom()) != 0 || h.c.Status().Failure != "" {
			t.Fatal("Bluetooth discovered the room")
		}
		h.f.ads = append(h.f.ads, ble.Advertisement{Name: second, Address: 4})
		h.show(map[string]int{first: 1, "LHB-9876ABCD": 1, second: 2, "LHB-11111111": 2})
		advance(2)
		h.stop()
		synctest.Wait()
		h.show(map[string]int{first: 1})
		h.launch()
		advance(40)
		s := h.c.Status()
		if len(h.f.calls) != 0 || h.f.scans.Load() != 2 || len(s.Stations) != 4 {
			t.Fatalf("ambiguous or foreign station: %v, %+v", h.f.calls, s)
		}
		for _, st := range s.Stations {
			if st.Serial == first {
				if st.State != "on" || st.Failure != "" {
					t.Fatal(st)
				}
			} else if st.Serial == "LHB-11111111" {
				if st.State != "no-answer" || st.Failure != "not-found" {
					t.Fatal(st)
				}
			} else if st.Failure != "ambiguous" {
				t.Fatal(st)
			}
		}
	})
}

func TestAdapterFailureIsLocalToPower(t *testing.T) {
	for _, err := range []error{ble.Disabled, ble.NoAdapter, ble.Denied} {
		t.Run(err.Error(), func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				h := newHome(t)
				h.save(map[string]int{second: 2})
				h.up.Store(true)
				h.f.reading = nil // write-only firmware
				h.enable(true)
				advance(46)
				if len(h.f.writes) != 1 || !slices.Equal(h.f.writes[0].data, []byte{9}) {
					t.Fatal(h.f.writes)
				}
				h.f.adapter = err
				h.up.Store(false)
				advance(325)
				s := h.c.Status()
				if h.f.scans.Load() != 2 || s.Failure != err.Error() || s.Stations[0].Failure != s.Failure ||
					(err != ble.Denied && s.State != err.Error()) || s.Stations[0].State != "on" {
					t.Fatalf("adapter lost: %+v", s)
				}
			})
		})
	}
}

func TestPartialListsDoNotForgetSleepersOrTriggerContinuousScanning(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{first: 1, second: 2})
		h.show(map[string]int{first: 1})
		h.up.Store(true)
		h.enable(true)
		advance(20)
		if len(h.c.store.PowerRoom()) != 2 || h.f.scans.Load() != 1 || h.f.calls[1] != 0 ||
			!reflect.DeepEqual(h.f.writes, []write{{2, []byte{1}}}) {
			t.Fatalf("partial list: calls %v, writes %v, room %v", h.f.calls, h.f.writes, h.c.store.PowerRoom())
		}
		other := map[string]int{"LHB-ABCDEFFF": 2}
		for range 3 {
			h.show(other)
			advance(12)
			h.show(map[string]int{first: 1})
			advance(12)
		}
		if h.f.scans.Load() != 1 || len(h.c.store.PowerRoom()) != 1 {
			t.Fatalf("alternating rooms: %d scans, room %v", h.f.scans.Load(), h.c.store.PowerRoom())
		}
	})
}

func TestPowerLogDistinguishesWriteFromReadback(t *testing.T) {
	for _, alreadyOn := range []bool{false, true} {
		synctest.Test(t, func(t *testing.T) {
			h := newHome(t)
			var log bytes.Buffer
			h.c.log = slog.New(slog.NewTextHandler(&log, nil))
			if alreadyOn {
				h.f.reading[2] = []byte{1}
			}
			h.save(map[string]int{second: 2})
			h.up.Store(true)
			h.enable(true)
			advance(21)
			h.stop()
			synctest.Wait()
			got := log.String()
			if strings.Contains(got, second) {
				t.Fatal("station serial in log")
			}
			want := []string{"station_id=1", "power_command_sent=true", "state_is_assumed=true", "requested_state_confirmed=true", "since_command_ms=15000"}
			if alreadyOn {
				want = []string{"power_command_sent=false", "state=on", "state_is_assumed=false"}
				if strings.Contains(got, "station readback") {
					t.Fatal("read a running station twice")
				}
			}
			for _, field := range want {
				if !strings.Contains(got, field) {
					t.Fatalf("missing %s in %s", field, got)
				}
			}
		})
	}
}

func TestManualPowerWithoutAutomaticSwitch(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.f.reading[2] = []byte{11}
		h.list.Store(room.PowerRoom{
			first:  {Generation: 1, Number: 2},
			second: {Generation: 2, Number: 1, Channel: 7},
		})
		h.up.Store(true)
		advance(3)
		if !h.c.Status().Manual || h.c.store.Settings().StationPower {
			t.Fatal("manual control missing during play or automatic switch enabled")
		}
		advance(40)
		h.list.Store(room.PowerRoom{first: {Generation: 1, Number: 1}})
		advance(3)
		h.up.Store(false)
		advance(40)
		h.stop()
		synctest.Wait()
		h.launch()
		s := h.c.Status()
		if !s.Manual || len(s.Stations) != 2 || s.Stations[0].Generation != 1 || s.Stations[0].Number != 2 ||
			s.Stations[1].Channel != "7" || s.Stations[1].Number != 1 || s.Stations[1].State != "" || h.f.scans.Load() != 0 {
			t.Fatalf("saved room before checking: %+v, scans %d", s, h.f.scans.Load())
		}
		h.c.CheckStations()
		synctest.Wait()
		if s := h.c.Status(); !s.Manual || s.State != "checking" {
			t.Fatalf("not checking: %+v", s)
		}
		h.c.CheckStations()
		advance(6)
		s = h.c.Status()
		if h.f.scans.Load() != 1 || len(h.f.writes) != 0 || s.Stations[0].State != "" || s.Stations[1].State != "on" ||
			s.Stations[1].Assumed || h.f.calls[3] != 0 {
			t.Fatalf("check: %+v, writes %v, connections %v", s, h.f.writes, h.f.calls)
		}
		done := h.press(false, second, second)
		s = h.c.Status()
		if !s.Manual || s.State != "switching" || s.Stations[0].Busy || !s.Stations[1].Busy || s.Stations[1].State != "sleeping" {
			t.Fatalf("selection: %+v", s)
		}
		h.c.CheckStations()
		if err := <-done; err != nil {
			t.Fatal(err)
		}
		s = h.c.Status()
		if !reflect.DeepEqual(h.f.writes, []write{{2, []byte{0}}}) || h.f.calls[1] != 1 || h.f.calls[2] != 3 ||
			s.Stations[1].Busy || s.Stations[1].State != "asleep" || s.Stations[1].Assumed || s.Stations[1].Channel != "7" || h.f.open.Load() {
			t.Fatalf("sleep: %+v calls %v writes %v", s, h.f.calls, h.f.writes)
		}
		if err := h.c.SwitchStations(true, second); err != nil {
			t.Fatal(err)
		}
		advance(60)
		if st := h.c.Status().Stations[1]; st.State != "on" || st.Assumed || st.Busy || !reflect.DeepEqual(h.f.writes[1:], []write{{2, []byte{1}}}) ||
			h.f.scans.Load() != 3 || h.c.store.Settings().StationPower {
			t.Fatalf("wake: %+v, writes %v, scans %d", st, h.f.writes, h.f.scans.Load())
		}
	})
}

func TestManualRoomFromOlderVersionStaysQuiet(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.stop()
		synctest.Wait()
		if err := os.WriteFile(h.path, []byte(`{"powerRoom":{"LHB-1234ABCD":1,"LHB-56789012":2}}`), 0600); err != nil {
			t.Fatal(err)
		}
		h.launch()
		opens := h.f.opens.Load()
		advance(300)
		s := h.c.Status()
		if !s.Manual || len(s.Stations) != 2 || s.Stations[0].Number != 1 || s.Stations[1].Number != 2 ||
			h.f.opens.Load() != opens || h.f.scans.Load() != 0 || len(h.f.calls) != 0 {
			t.Fatalf("idle: %+v, opens %d", s, h.f.opens.Load())
		}
		h.unknown.Store(true)
		advance(2)
		h.c.CheckStations()
		if h.c.Status().Manual || h.c.SwitchStations(false, first) == nil {
			t.Fatal("unknown server accepted a command")
		}
		h.unknown.Store(false)
		advance(2)
		if !h.c.Status().Manual || h.c.SwitchStations(false, second, "LHB-ABCDEFFF") != outside ||
			h.f.scans.Load() != 0 || len(h.f.calls) != 0 {
			t.Fatalf("foreign selection: %+v calls %v", h.c.Status(), h.f.calls)
		}
	})
}

func TestSteamVRStartsBetweenManualWrites(t *testing.T) {
	for _, automatic := range []bool{false, true} {
		synctest.Test(t, func(t *testing.T) {
			h := newHome(t)
			h.save(map[string]int{first: 1, second: 2})
			h.enable(automatic)
			h.f.reading[2] = []byte{11}
			h.f.afterWrite = func() { h.up.Store(true) }
			if err := h.c.SwitchStations(false, first, second); err != nil {
				t.Fatal(err)
			}
			advance(24)
			s := h.c.Status()
			if !s.Manual || len(h.f.writes) != 3 || h.f.writes[0].data[1] != 1 || h.f.writes[1].data[1] != 2 ||
				s.Stations[0].State != "asleep" || s.Stations[1].State != "asleep" {
				t.Fatal("a SteamVR start interrupted or reversed a manual switch")
			}
		})
	}
}

func TestManualJobsJoinAndReleaseTheRadio(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{second: 2})
		h.f.silent = 2
		h.c.CheckStations()
		advance(5)
		if !h.f.open.Load() || h.f.calls[2] != 1 {
			t.Fatal("check did not enter Connect")
		}
		done := h.press(true, second)
		advance(5)
		if !h.f.open.Load() || h.f.calls[2] != 2 {
			t.Fatal("manual press did not replace the check")
		}
		h.stop()
		synctest.Wait()
		select {
		case err := <-done:
			if err == nil || h.f.open.Load() || h.c.Status().Manual || len(h.f.writes) != 0 {
				t.Fatal("manual job survived app exit")
			}
		default:
			t.Fatal("app exit waited for the device timeout")
		}
	})
}

// Without a second look the button to switch a station off would go away for half a minute.
func TestReadingLooksTwiceForAMissedStation(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{second: 2})
		h.f.reading[2] = []byte{11}
		h.f.misses.Store(1)
		h.c.CheckStations()
		advance(10)
		if s := h.c.Status(); h.f.scans.Load() != 2 || s.Stations[0].State != "on" || s.Stations[0].Failure != "" {
			t.Fatalf("%d scans: %+v", h.f.scans.Load(), s)
		}
		h.f.misses.Store(2)
		h.c.CheckStations()
		advance(10)
		if s := h.c.Status(); h.f.scans.Load() != 4 || s.Stations[0].State != "no-answer" || s.Stations[0].LastKnown != "on" {
			t.Fatalf("%d scans: %+v", h.f.scans.Load(), s)
		}
	})
}

func TestManualFailureDoesNotBlockOtherStations(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		var log bytes.Buffer
		h.c.log = slog.New(slog.NewTextHandler(&log, nil))
		h.save(map[string]int{first: 1, "LHB-9876ABCD": 1, second: 2})
		const address = 0x123456abcde0
		h.f.ads[1].Address = address
		h.f.reading[address] = []byte{11}
		if err := h.c.SwitchStations(false, first, second); err == nil {
			t.Fatal("ambiguous name reported success")
		}
		s := h.c.Status()
		if s.Stations[0].Failure != "ambiguous" || s.Stations[0].Busy || s.Stations[1].State != "asleep" ||
			h.f.calls[1] != 0 || !reflect.DeepEqual(h.f.writes, []write{{address, []byte{0}}}) {
			t.Fatalf("results: %+v, writes %v", s, h.f.writes)
		}
		got := strings.ToLower(log.String())
		if !strings.Contains(got, "station_id=") {
			t.Fatal("missing station number")
		}
		for _, private := range []string{"lhb-", "htc bs", strconv.FormatUint(address, 10), strconv.FormatUint(address, 16)} {
			if strings.Contains(got, private) {
				t.Fatal("identifying radio data in the log")
			}
		}
	})
}

func (h *home) press(on bool, serials ...string) <-chan error {
	done := make(chan error, 1)
	go func() { done <- h.c.SwitchStations(on, serials...) }()
	synctest.Wait()
	return done
}

func TestManualPressDuringDiscoverySharesTheScan(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{first: 1, second: 2})
		h.f.reading[2] = []byte{3}
		h.f.ads = append(h.f.ads, ble.Advertisement{Name: "HTC BS 81ABCD", Address: 4})
		a := h.press(false, first)
		advance(1)
		b := h.press(false, second)
		s := h.c.Status()
		for _, st := range s.Stations {
			if !st.Busy || st.State != "sleeping" {
				t.Fatalf("during discovery: %+v", s)
			}
		}
		if err := <-a; err != ambiguousName {
			t.Fatalf("ambiguous station: %v", err)
		}
		if err := <-b; err != nil {
			t.Fatalf("independent station: %v", err)
		}
		s = h.c.Status()
		if h.f.scans.Load() != 1 || h.f.calls[1] != 0 || h.f.calls[4] != 0 || len(h.f.writes) != 1 ||
			s.Stations[0].Busy || s.Stations[1].Busy || s.Stations[1].State != "asleep" {
			t.Fatalf("after shared scan: %+v, calls %v, writes %v", s, h.f.calls, h.f.writes)
		}
	})
}

func TestManualPressWhileAnotherMotorStarts(t *testing.T) {
	for _, restart := range []bool{false, true} {
		synctest.Test(t, func(t *testing.T) {
			h := newHome(t)
			h.save(map[string]int{first: 1, second: 2})
			waking := h.press(true, second)
			advance(6)
			sleeping := h.press(false, first)
			s := h.c.Status()
			if s.State != "switching" || !s.Stations[0].Busy || s.Stations[0].State != "sleeping" ||
				!s.Stations[1].Busy || s.Stations[1].State != "waking" || h.f.scans.Load() != 1 {
				t.Fatalf("queued: %+v, scans %d", s, h.f.scans.Load())
			}
			h.up.Store(restart)
			if err := <-waking; err != nil {
				t.Fatal(err)
			}
			if err := <-sleeping; err != nil {
				t.Fatal(err)
			}
			s = h.c.Status()
			if s.Stations[0].Busy || s.Stations[0].State != "asleep" || !s.Stations[0].Assumed ||
				s.Stations[1].Busy || s.Stations[1].State != "on" || h.f.scans.Load() != 2 || len(h.f.writes) != 3 {
				t.Fatalf("after queue: %+v, writes %v", s, h.f.writes)
			}
			h.c.CheckStations()
			advance(6)
			if st := h.c.Status().Stations[0]; st.State != "asleep" || !st.Assumed || len(h.f.writes) != 3 {
				t.Fatalf("checking 1.0 lost the option to turn it back on: %+v", st)
			}
		})
	}
}

func TestManualTimeoutAndAdapterFailure(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{first: 1, second: 2})
		h.f.silent = 1
		h.f.reading[2] = []byte{11}
		h.c.CheckStations()
		advance(20)
		s := h.c.Status()
		if s.Stations[0].State != "no-answer" || s.Stations[1].State != "on" || len(h.f.writes) != 0 {
			t.Fatalf("read: %+v, writes %v", s, h.f.writes)
		}
		if err := h.c.SwitchStations(false, first, second); err != noAnswer {
			t.Fatal(err)
		}
		if s := h.c.Status(); s.Stations[0].Busy || s.Stations[1].State != "asleep" || len(h.f.writes) != 1 {
			t.Fatalf("sleep: %+v, writes %v", s, h.f.writes)
		}
		h.f.adapter = ble.Disabled
		if err := h.c.SwitchStations(true, second); err != bluetoothOff {
			t.Fatal(err)
		}
		if s := h.c.Status(); s.State != "bluetooth-off" || s.Stations[1].Busy || s.Stations[1].State != "asleep" {
			t.Fatalf("adapter off: %+v", s)
		}
	})
}

func TestManualCheckRejectsUnknownPowerByte(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{second: 2})
		var log bytes.Buffer
		h.c.log = slog.New(slog.NewTextHandler(&log, nil))
		h.f.reading[2] = []byte{0xff}
		h.c.CheckStations()
		advance(6)
		if s := h.c.Status(); s.State != "idle" || s.Stations[0].State != "no-answer" || len(h.f.writes) != 0 ||
			!strings.Contains(log.String(), "readable=true unrecognized_state=true") {
			t.Fatal("bad readback treated as a write-only station")
		}
	})
}

func TestRefusedWakeNeedsAFreshReading(t *testing.T) {
	for _, scenario := range []string{"asleep", "awake", "waking", "write-only", "unknown", "refused", "stopped", "listed"} {
		t.Run(scenario, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				h := newHome(t)
				h.save(map[string]int{first: 2, second: 2})
				h.f.ads[0].Name = first
				h.f.reading[1] = []byte{0}
				h.f.readError = func(addr uint64, n int) error {
					if addr == 2 && n == 1 {
						switch scenario {
						case "awake":
							h.f.reading[2] = []byte{11}
						case "waking":
							h.f.reading[2] = []byte{1}
						case "unknown":
							h.f.reading[2] = []byte{255}
						case "write-only":
							delete(h.f.reading, 2)
						}
					}
					if addr == 2 && (n <= 2 || scenario == "refused") {
						if n == 2 {
							return ble.GATTDenied
						}
						return ble.Denied
					}
					return nil
				}
				var log bytes.Buffer
				h.c.log = slog.New(slog.NewTextHandler(&log, nil))
				h.up.Store(true)
				h.enable(true)
				advance(6)
				if h.c.Status().Failure == "denied" {
					t.Error("one refusal reported as a system restriction")
				}
				switch scenario {
				case "stopped":
					h.up.Store(false)
				case "listed":
					h.show(map[string]int{second: 2})
				}
				advance(78)
				s := h.c.Status()
				wakes := map[uint64]int{}
				for _, w := range h.f.writes {
					if w.data[0] != 0 {
						wakes[w.addr]++
					}
				}
				if wakes[1] != 1 || wakes[2] != 0 && scenario != "asleep" {
					t.Fatalf("unexpected writes: %v", wakes)
				}
				if s.Failure == "denied" || s.State != "idle" {
					t.Fatalf("state %s failure %s", s.State, s.Failure)
				}
				switch scenario {
				case "asleep":
					if wakes[2] != 1 || s.Stations[1].State != "on" || s.Failure != "" {
						t.Fatalf("wake not recovered: %v %s", wakes, s.Failure)
					}
				case "refused":
					if !strings.Contains(log.String(), "gatt_status=3") || !strings.Contains(log.String(), "hresult_hex=80070005") {
						t.Error("the two Windows errors cannot be distinguished")
					}
					if n := h.f.calls[2]; n != 4 || s.Stations[1].Failure != "refused" || s.Stations[1].State != "no-answer" {
						t.Fatalf("%d attempts, %s", n, s.Stations[1].Failure)
					}
				case "awake", "listed":
					if s.Stations[1].State != "on" || s.Stations[1].Failure != "" {
						t.Fatal("missed another wake")
					}
				}
			})
		})
	}
}

// Two stations of a tester went on to report a starting motor for as long as SteamVR used them.
func TestEveryRunningMotorCountsAsOn(t *testing.T) {
	for _, value := range []byte{1, 8, 9, 10} {
		for _, byHand := range []bool{false, true} {
			t.Run(fmt.Sprint(value, byHand), func(t *testing.T) {
				synctest.Test(t, func(t *testing.T) {
					h := newHome(t)
					h.save(map[string]int{second: 2})
					h.f.afterWrite = func() { h.f.reading[2] = []byte{value} }
					if byHand {
						if err := h.c.SwitchStations(true, second); err != nil {
							t.Fatal(err)
						}
					} else {
						h.up.Store(true)
						h.enable(true)
					}
					advance(60)
					h.c.CheckStations()
					advance(20)
					s := h.c.Status()
					if st := s.Stations[0]; len(h.f.writes) != 1 || s.Failure != "" || st.State != "on" || st.Assumed || st.Busy {
						t.Fatalf("%d writes, %+v", len(h.f.writes), s)
					}
				})
			})
		}
	}
}

func TestManualStationRefusal(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHome(t)
		h.save(map[string]int{second: 2})
		h.f.readError = func(uint64, int) error { return ble.GATTDenied }
		err := h.c.SwitchStations(true, second)
		if err == nil || err.Error() != "base station refused the change" || len(h.f.writes) != 0 || h.f.scans.Load() != 1 {
			t.Fatalf("manual refusal: %v, %d scans, %d writes", err, h.f.scans.Load(), len(h.f.writes))
		}
	})
}

func TestQueuedPressReturnsOnRadioFailureOrQuit(t *testing.T) {
	for _, cause := range []error{ble.NoAdapter, ble.Disabled, ble.Denied, context.Canceled} {
		t.Run(cause.Error(), func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				h := newHome(t)
				h.save(map[string]int{first: 1, second: 2})
				h.up.Store(true)
				advance(2)
				h.f.reading[1] = []byte{0}
				h.f.readError = func(uint64, int) error {
					h.f.adapter = cause // The adapter fails before the next discovery.
					return ble.NotFound
				}
				a := h.press(true, first)
				advance(1)
				b := h.press(false, second)
				if !h.c.Status().Stations[1].Busy {
					t.Fatal("second press was not queued")
				}
				if cause == context.Canceled {
					h.stop()
					synctest.Wait()
				} else {
					advance(15)
				}
				for _, done := range []<-chan error{a, b} {
					select {
					case err := <-done:
						if err == nil {
							t.Fatal("interrupted press succeeded")
						}
					default:
						t.Fatal("interrupted press did not return")
					}
				}
				if h.f.open.Load() || h.c.Status().Stations[0].Busy || h.c.Status().Stations[1].Busy {
					t.Fatal("leaked radio or busy row")
				}
			})
		})
	}
}
