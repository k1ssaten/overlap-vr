package ble

import (
	"context"
	"fmt"
	"runtime"
	"syscall"
	"time"
	"unsafe"
)

var (
	combase      = syscall.NewLazyDLL("combase.dll")
	initialize   = combase.NewProc("RoInitialize")
	uninitialize = combase.NewProc("RoUninitialize")
	createString = combase.NewProc("WindowsCreateString")
	deleteString = combase.NewProc("WindowsDeleteString")
	stringBuffer = combase.NewProc("WindowsGetStringRawBuffer")
	getFactory   = combase.NewProc("RoGetActivationFactory")
	activate     = combase.NewProc("RoActivateInstance")

	asyncInfo = syscall.GUID{Data1: 0x36, Data4: [8]byte{0xc0, 0, 0, 0, 0, 0, 0, 0x46}}
	closable  = syscall.GUID{Data1: 0x30d5a829, Data2: 0x7fa4, Data3: 0x4026, Data4: [8]byte{0x83, 0xbb, 0xd7, 0x5b, 0xae, 0x4e, 0xa9, 0x9e}}
)

func New() (Radio, error) {
	runtime.LockOSThread()
	hr, _, _ := initialize.Call(1) // RO_INIT_MULTITHREADED
	if err := result(hr); err != nil {
		runtime.UnlockOSThread()
		return nil, err
	}
	return &radio{}, nil
}

func (r *radio) Close() {
	r.Disconnect()
	uninitialize.Call()
	runtime.UnlockOSThread()
}

func result(hr uintptr) error {
	switch {
	case int32(hr) >= 0:
		return nil
	case uint32(hr) == 0x80070005:
		return Denied
	default:
		return fmt.Errorf("WinRT %#x", uint32(hr))
	}
}

// The slot numbers below follow the WinRT ABI in the Windows SDK. Each
// IInspectable starts with IUnknown and three more methods.
type object struct{ table *[24]uintptr }

//go:uintptrescapes
func (o *object) call(slot int, args ...uintptr) error {
	hr, _, _ := syscall.SyscallN(o.table[slot], append([]uintptr{uintptr(unsafe.Pointer(o))}, args...)...)
	return result(hr)
}

func (o *object) release() {
	if o != nil {
		o.call(2)
	}
}

func (o *object) close() {
	if o == nil {
		return
	}
	if c, err := o.query(&closable); err == nil {
		c.call(6)
		c.release()
	}
	o.release()
}

func (o *object) query(id *syscall.GUID) (*object, error) {
	return o.get(0, uintptr(unsafe.Pointer(id)))
}

//go:uintptrescapes
func (o *object) get(slot int, args ...uintptr) (*object, error) {
	var out *object
	// Pin before appending the address to the argument slice. The stack
	// can move between that conversion and SyscallN.
	var pin runtime.Pinner
	pin.Pin(&out)
	defer pin.Unpin()
	err := o.call(slot, append(args, uintptr(unsafe.Pointer(&out)))...)
	if err == nil && out == nil {
		err = NotFound
	}
	return out, err
}

func class(name string, id *syscall.GUID) (*object, error) {
	s, err := syscall.UTF16FromString(name)
	if err != nil {
		return nil, err
	}
	var h uintptr
	hr, _, _ := createString.Call(uintptr(unsafe.Pointer(&s[0])), uintptr(len(s)-1), uintptr(unsafe.Pointer(&h)))
	if err := result(hr); err != nil {
		return nil, err
	}
	defer deleteString.Call(h)
	var out *object
	if id == nil {
		hr, _, _ = activate.Call(h, uintptr(unsafe.Pointer(&out)))
	} else {
		hr, _, _ = getFactory.Call(h, uintptr(unsafe.Pointer(id)), uintptr(unsafe.Pointer(&out)))
	}
	return out, result(hr)
}

// Poll IAsyncInfo on the worker thread. No completion handler or output
// pointer survives a timeout. Cancel is a request, not a wait for the radio.
func (op *object) await(ctx context.Context, out unsafe.Pointer) error {
	defer op.release()
	info, err := op.query(&asyncInfo)
	if err != nil {
		return err
	}
	defer info.release()
	tick := time.NewTicker(20 * time.Millisecond)
	defer tick.Stop()
	for {
		var status uint32
		if err := info.call(7, uintptr(unsafe.Pointer(&status))); err != nil {
			return err
		}
		if status != 0 {
			defer info.call(10)             // Close, only in a terminal state
			return op.call(8, uintptr(out)) // GetResults also reports a failed operation
		}
		select {
		case <-ctx.Done():
			info.call(9) // Cancel
			return ctx.Err()
		case <-tick.C:
		}
	}
}

//go:uintptrescapes
func (o *object) async(ctx context.Context, slot int, args ...uintptr) (*object, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	op, err := o.get(slot, args...)
	if err != nil {
		return nil, err
	}
	var out *object
	err = op.await(ctx, unsafe.Pointer(&out))
	if err == nil && out == nil {
		err = NotFound
	}
	return out, err
}
