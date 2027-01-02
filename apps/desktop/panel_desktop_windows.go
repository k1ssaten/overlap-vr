package main

import (
	"syscall"
	"unsafe"

	"github.com/egoist/mygo"
)

var (
	getWindow     = user32.NewProc("GetWindow")
	getStyle      = user32.NewProc("GetWindowLongW")
	visibleWindow = user32.NewProc("IsWindowVisible")
	iconic        = user32.NewProc("IsIconic")
	dwmAttribute  = syscall.NewLazyDLL("dwmapi.dll").NewProc("DwmGetWindowAttribute")
	gdi           = syscall.NewLazyDLL("gdi32.dll")
	createRegion  = gdi.NewProc("CreateRectRgn")
	setRegion     = gdi.NewProc("SetRectRgn")
	combine       = gdi.NewProc("CombineRgn")
	deleteRegion  = gdi.NewProc("DeleteObject")
)

func init() { covered = fullyCovered }

// IsWindowVisible stays true behind another window. Subtract opaque
// frames above ours in physical screen coordinates, excluding DWM shadows.
func fullyCovered(win *mygo.Window) bool {
	frame := func(hwnd uintptr) [4]int32 {
		var r [4]int32
		if hr, _, _ := dwmAttribute.Call(hwnd, 9, uintptr(unsafe.Pointer(&r)), unsafe.Sizeof(r)); hr != 0 {
			return [4]int32{}
		}
		return r
	}
	hwnd := win.NativeHandle()
	var hidden uint32
	if hr, _, _ := dwmAttribute.Call(hwnd, 14, uintptr(unsafe.Pointer(&hidden)), 4); hr == 0 && hidden != 0 {
		return true
	}
	bounds := frame(hwnd)
	if bounds[2] <= bounds[0] || bounds[3] <= bounds[1] {
		return false
	}
	left, _, _ := createRegion.Call(uintptr(bounds[0]), uintptr(bounds[1]), uintptr(bounds[2]), uintptr(bounds[3]))
	defer deleteRegion.Call(left)
	rect, _, _ := createRegion.Call(0, 0, 0, 0)
	defer deleteRegion.Call(rect)
	if left == 0 || rect == 0 {
		return false
	}
	// The order can change during traversal. Never follow a cycle indefinitely.
	for range 256 {
		hwnd, _, _ = getWindow.Call(hwnd, 3) // GW_HWNDPREV
		if hwnd == 0 {
			return false
		}
		if ok, _, _ := visibleWindow.Call(hwnd); ok == 0 {
			continue
		}
		if yes, _, _ := iconic.Call(hwnd); yes != 0 {
			continue
		}
		if style, _, _ := getStyle.Call(hwnd, ^uintptr(19)); style&0x80020 != 0 {
			continue
		} // layered or transparent
		var cloak uint32
		if hr, _, _ := dwmAttribute.Call(hwnd, 14, uintptr(unsafe.Pointer(&cloak)), 4); hr != 0 || cloak != 0 {
			continue
		}
		r := frame(hwnd)
		if r[2] <= bounds[0] || r[3] <= bounds[1] || r[0] >= bounds[2] || r[1] >= bounds[3] {
			continue
		}
		if ok, _, _ := setRegion.Call(rect, uintptr(r[0]), uintptr(r[1]), uintptr(r[2]), uintptr(r[3])); ok == 0 {
			return false
		}
		if kind, _, _ := combine.Call(left, left, rect, 4); kind <= 1 {
			return kind == 1
		} // RGN_DIFF, NULLREGION
	}
	return false
}
