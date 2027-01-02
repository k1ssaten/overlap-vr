package ble

import (
	"context"
	"errors"
	"fmt"
	"syscall"
	"unsafe"
)

var (
	deviceStatics = syscall.GUID{Data1: 0xc8cf1a19, Data2: 0xf0b6, Data3: 0x4bf0, Data4: [8]byte{0x86, 0x89, 0x41, 0x30, 0x3d, 0xe2, 0xd9, 0xf4}}
	device3       = syscall.GUID{Data1: 0xaee9e493, Data2: 0x44ac, Data3: 0x40dc, Data4: [8]byte{0xaf, 0x33, 0xb2, 0xc1, 0x3c, 0x01, 0xca, 0x46}}
	service3      = syscall.GUID{Data1: 0xb293a950, Data2: 0x0c53, Data3: 0x437c, Data4: [8]byte{0xa9, 0xb3, 0x5c, 0x32, 0x10, 0xc6, 0xe5, 0x69}}
	bufferFactory = syscall.GUID{Data1: 0x71af914d, Data2: 0xc10f, Data3: 0x484b, Data4: [8]byte{0xbc, 0x50, 0x14, 0xbc, 0x62, 0x3b, 0x3a, 0x27}}
	bufferBytes   = syscall.GUID{Data1: 0x905a0fef, Data2: 0xbc53, Data3: 0x11df, Data4: [8]byte{0x8c, 0x49, 0, 0x1e, 0x4f, 0xc6, 0x86, 0xda}}
)

type radio struct {
	device, service, power *object
	option                 uintptr
}

func (r *radio) Disconnect() {
	r.power.release()
	r.service.close()
	r.device.close()
	*r = radio{}
}

func communication(status uint32) error {
	switch status {
	case 0:
		return nil
	case 1:
		return NotFound
	case 3:
		return GATTDenied
	default:
		return fmt.Errorf("GATT status %d", status)
	}
}

func (o *object) status() error {
	var status uint32
	if err := o.call(6, uintptr(unsafe.Pointer(&status))); err != nil {
		return err
	}
	return communication(status)
}

const uncached = 1

// Both GetGattServicesForUuidWithCacheModeAsync and
// GetCharacteristicsForUuidWithCacheModeAsync return a status and a vector.
// The Windows 64-bit ABI passes the 16-byte GUID by reference.
func (o *object) find(ctx context.Context, iface *syscall.GUID, slot int, uuid syscall.GUID) (*object, error) {
	i, err := o.query(iface)
	if err != nil {
		return nil, err
	}
	defer i.release()
	res, err := i.async(ctx, slot, uintptr(unsafe.Pointer(&uuid)), uncached)
	if err != nil {
		return nil, err
	}
	defer res.release()
	if err := res.status(); err != nil {
		return nil, err
	}
	v, err := res.get(8)
	if err != nil {
		return nil, err
	}
	defer v.release()
	var n uint32
	if err := v.call(7, uintptr(unsafe.Pointer(&n))); err != nil {
		return nil, err
	}
	if n != 1 {
		return nil, NotFound
	}
	return v.get(6, 0)
}

func (r *radio) Connect(ctx context.Context, address uint64, generation int) (readable bool, err error) {
	var service, power syscall.GUID
	switch generation {
	case 1:
		service = syscall.GUID{Data1: 0xcb00, Data3: 0x1000, Data4: [8]byte{0x80, 0, 0, 0x80, 0x5f, 0x9b, 0x34, 0xfb}}
		power = service
		power.Data1 = 0xcb01
	case 2:
		service = syscall.GUID{Data1: 0x1523, Data2: 0x1212, Data3: 0xefde, Data4: [8]byte{0x15, 0x23, 0x78, 0x5f, 0xea, 0xbc, 0xd1, 0x24}}
		power = service
		power.Data1 = 0x1525
	default:
		return false, NotFound
	}
	f, err := class("Windows.Devices.Bluetooth.BluetoothLEDevice", &deviceStatics)
	if err != nil {
		return false, err
	}
	defer f.release()
	defer func() {
		if err != nil {
			r.Disconnect()
		}
	}()
	r.device, err = f.async(ctx, 7, uintptr(address))
	if err != nil {
		return false, err
	}
	r.service, err = r.device.find(ctx, &device3, 11, service)
	if err != nil {
		return false, err
	}
	r.power, err = r.service.find(ctx, &service3, 14, power)
	if err != nil {
		return false, err
	}
	var props uint32
	if err := r.power.call(7, uintptr(unsafe.Pointer(&props))); err != nil {
		return false, err
	}
	if props&8 == 0 {
		if props&4 == 0 {
			return false, errors.New("read-only power characteristic")
		}
		r.option = 1 // WriteWithoutResponse
	}
	return props&2 != 0, nil
}

func (o *object) bytes(n uint32) ([]byte, error) {
	b, err := o.query(&bufferBytes)
	if err != nil {
		return nil, err
	}
	defer b.release()
	var data *byte
	if err := b.call(3, uintptr(unsafe.Pointer(&data))); err != nil {
		return nil, err
	}
	return unsafe.Slice(data, n), nil // valid until the buffer is released
}

func (r *radio) Read(ctx context.Context) ([]byte, error) {
	res, err := r.power.async(ctx, 15, uncached)
	if err != nil {
		return nil, err
	}
	defer res.release()
	if err := res.status(); err != nil {
		return nil, err
	}
	buf, err := res.get(7)
	if err != nil {
		return nil, err
	}
	defer buf.release()
	var n uint32
	if err := buf.call(7, uintptr(unsafe.Pointer(&n))); err != nil {
		return nil, err
	}
	data, err := buf.bytes(n)
	return append([]byte(nil), data...), err
}

func (r *radio) Write(ctx context.Context, data []byte) error {
	f, err := class("Windows.Storage.Streams.Buffer", &bufferFactory)
	if err != nil {
		return err
	}
	defer f.release()
	buf, err := f.get(6, uintptr(len(data)))
	if err != nil {
		return err
	}
	defer buf.release()
	dest, err := buf.bytes(uint32(len(data)))
	if err != nil {
		return err
	}
	copy(dest, data)
	if err := buf.call(8, uintptr(len(data))); err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	op, err := r.power.get(17, uintptr(unsafe.Pointer(buf)), r.option)
	if err != nil {
		return err
	}
	var status uint32
	if err := op.await(ctx, unsafe.Pointer(&status)); err != nil {
		return err
	}
	return communication(status)
}
