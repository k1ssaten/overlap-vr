package ble

import (
	"context"
	"errors"
	"maps"
	"runtime"
	"slices"
	"sync"
	"sync/atomic"
	"syscall"
	"unsafe"
)

var (
	adapterStatics = syscall.GUID{Data1: 0x8b02fb6a, Data2: 0xac4c, Data3: 0x4741, Data4: [8]byte{0x86, 0x61, 0x8e, 0xab, 0x7d, 0x17, 0xea, 0x9f}}
	watcherID      = syscall.GUID{Data1: 0xa6ac336f, Data2: 0xf3d3, Data3: 0x4297, Data4: [8]byte{0x8d, 0x6c, 0xc8, 0x1e, 0xa6, 0x62, 0x3f, 0x40}}
	receivedID     = syscall.GUID{Data1: 0x90eb4eca, Data2: 0xd465, Data3: 0x5ea0, Data4: [8]byte{0xa6, 0x1c, 0x03, 0x3c, 0x8c, 0x5e, 0xce, 0xf2}}
	stoppedID      = syscall.GUID{Data1: 0x9936a4db, Data2: 0xdc99, Data3: 0x55c3, Data4: [8]byte{0x9e, 0x9b, 0xbf, 0x48, 0x54, 0xbd, 0x9e, 0xab}}
	unknownID      = syscall.GUID{Data4: [8]byte{0xc0, 0, 0, 0, 0, 0, 0, 0x46}}
	agileID        = syscall.GUID{Data1: 0x94ea2b94, Data2: 0xe9cc, Data3: 0x49e0, Data4: [8]byte{0xc0, 0xff, 0xee, 0x64, 0xca, 0x8f, 0x5b, 0x90}}
)

func (*radio) Adapter(ctx context.Context) error {
	f, err := class("Windows.Devices.Bluetooth.BluetoothAdapter", &adapterStatics)
	if err != nil {
		return err
	}
	defer f.release()
	a, err := f.async(ctx, 8) // GetDefaultAsync
	if errors.Is(err, NotFound) {
		return NoAdapter
	}
	if err != nil {
		return err
	}
	defer a.release()
	var lowEnergy bool
	if err := a.call(9, uintptr(unsafe.Pointer(&lowEnergy))); err != nil {
		return err
	}
	if !lowEnergy {
		return NoAdapter
	}
	r, err := a.async(ctx, 13) // GetRadioAsync
	if err != nil {
		return err
	}
	defer r.release()
	var state uint32
	if err := r.call(9, uintptr(unsafe.Pointer(&state))); err != nil {
		return err
	}
	switch state {
	case 1:
		return nil
	case 2, 3:
		return Disabled
	default:
		return NoAdapter
	}
}

// WinRT may release the last reference on a callback thread after Stop.
// Pin only the delegate. Keep its Go data out of the COM object.
type delegate struct {
	table uintptr
	refs  atomic.Int32
	id    syscall.GUID
}

type subscription struct {
	pin  runtime.Pinner
	scan *observations
}

type observations struct {
	mu      sync.Mutex
	seen    map[Advertisement]bool
	changed chan struct{}
	stopped chan error
}

var scans sync.Map // *delegate -> *subscription
var receivedTable = eventTable(received)
var stoppedTable = eventTable(stopped)

func eventTable(invoke any) [4]uintptr {
	return [4]uintptr{syscall.NewCallback(queryEvent), syscall.NewCallback(addRef), syscall.NewCallback(releaseRef), syscall.NewCallback(invoke)}
}

func (s *observations) listen(w *object, slot int, id syscall.GUID, table *[4]uintptr) (func(), error) {
	d := &delegate{table: uintptr(unsafe.Pointer(table)), id: id}
	sub := &subscription{scan: s}
	sub.pin.Pin(d)
	addRef(d)
	scans.Store(d, sub)
	var token int64
	if err := w.call(slot, uintptr(unsafe.Pointer(d)), uintptr(unsafe.Pointer(&token))); err != nil {
		releaseRef(d)
		return nil, err
	}
	return func() {
		w.call(slot+1, uintptr(token))
		releaseRef(d)
	}, nil
}

func queryEvent(d *delegate, id *syscall.GUID, out **delegate) uintptr {
	*out = nil
	if *id != unknownID && *id != agileID && *id != d.id {
		return 0x80004002
	}
	addRef(d)
	*out = d
	return 0
}

func addRef(d *delegate) uintptr { return uintptr(d.refs.Add(1)) }

func releaseRef(d *delegate) uintptr {
	n := d.refs.Add(-1)
	if n == 0 {
		v, _ := scans.LoadAndDelete(d)
		v.(*subscription).pin.Unpin()
	}
	return uintptr(n)
}

func stopped(d *delegate, _ uintptr, args *object) uintptr {
	var code uint32
	err := args.call(6, uintptr(unsafe.Pointer(&code))) // BluetoothError
	if err == nil {
		switch code {
		case 1, 6, 9:
			err = NoAdapter
		case 5, 8:
			err = Denied
		case 7:
			err = Disabled
		default:
			err = ScanFailed
		}
	}
	v, _ := scans.Load(d)
	select {
	case v.(*subscription).scan.stopped <- err:
	default:
	}
	return 0
}

func received(d *delegate, _ uintptr, args *object) uintptr {
	var a Advertisement
	if args.call(7, uintptr(unsafe.Pointer(&a.Address))) != nil || a.Address == 0 {
		return 0
	}
	adv, err := args.get(10)
	if err != nil {
		return 0
	}
	defer adv.release()
	var h uintptr
	if adv.call(8, uintptr(unsafe.Pointer(&h))) != nil || h == 0 {
		return 0
	}
	defer deleteString.Call(h)
	var n uint32
	buf, _, _ := stringBuffer.Call(h, uintptr(unsafe.Pointer(&n)))
	// LHB-xxxxxxxx or HTC BS xxxxxx
	if n != 12 && n != 13 {
		return 0
	}
	p := *(**uint16)(unsafe.Pointer(&buf))
	a.Name = syscall.UTF16ToString(unsafe.Slice(p, n))
	v, _ := scans.Load(d)
	s := v.(*subscription).scan
	s.mu.Lock()
	if !s.seen[a] {
		s.seen[a] = true
		select {
		case s.changed <- struct{}{}:
		default:
		}
	}
	s.mu.Unlock()
	return 0
}

func (s *observations) list() []Advertisement {
	s.mu.Lock()
	defer s.mu.Unlock()
	return slices.Collect(maps.Keys(s.seen))
}

func (*radio) Scan(ctx context.Context, scan Scan) ([]Advertisement, error) {
	w, err := class("Windows.Devices.Bluetooth.Advertisement.BluetoothLEAdvertisementWatcher", nil)
	if err != nil {
		return nil, err
	}
	defer w.release()
	watcher, err := w.query(&watcherID)
	if err != nil {
		return nil, err
	}
	defer watcher.release()
	// Active scanning includes names in scan responses.
	if err := watcher.call(12, 1); err != nil {
		return nil, err
	}
	s := &observations{seen: make(map[Advertisement]bool), changed: make(chan struct{}, 1), stopped: make(chan error, 1)}
	remove, err := s.listen(watcher, 19, receivedID, &receivedTable)
	if err != nil {
		return nil, err
	}
	defer remove()
	remove, err = s.listen(watcher, 21, stoppedID, &stoppedTable)
	if err != nil {
		return nil, err
	}
	defer remove()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if err := watcher.call(17); err != nil {
		return nil, err
	}
	if err = scan.Wait(ctx, s.changed, s.stopped, s.list); err == nil {
		var status uint32
		if err = watcher.call(10, uintptr(unsafe.Pointer(&status))); err == nil && status != 1 {
			err = ScanFailed
		}
	}
	stopErr := watcher.call(18)
	if err != nil {
		return nil, err
	}
	if stopErr != nil {
		return nil, stopErr
	}
	return s.list(), nil
}
