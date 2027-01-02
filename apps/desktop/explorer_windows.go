package main

import (
	"errors"
	"fmt"
	"runtime"
	"syscall"
	"time"
	"unsafe"

	win "golang.org/x/sys/windows"
)

// Only ask the normal desktop of this same user. In particular, the
// elevated part must not start another elevated copy or use another account.
func checkDesktop() error {
	var pid uint32
	if _, err := win.GetWindowThreadProcessId(win.GetShellWindow(), &pid); err != nil || pid == 0 {
		return errors.New("no desktop shell")
	}
	shell, err := win.OpenProcess(win.PROCESS_QUERY_LIMITED_INFORMATION, false, pid)
	if err != nil {
		return err
	}
	defer win.CloseHandle(shell)
	var token win.Token
	if err := win.OpenProcessToken(shell, win.TOKEN_QUERY, &token); err != nil {
		return err
	}
	defer token.Close()
	desktop, err := token.GetTokenUser()
	if err != nil {
		return err
	}
	self, err := win.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return err
	}
	if token.IsElevated() || !desktop.User.Sid.Equals(self.User.Sid) {
		return errors.New("no unelevated desktop for this user")
	}
	return nil
}

// Create the shell interfaces and release all of them in one apartment.
// The UI and the OpenVR session have threads of their own.
func explorerStart(exe, args string) error {
	if err := checkDesktop(); err != nil {
		return err
	}
	done := make(chan error, 1)
	go func() {
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()
		done <- shellExecute(exe, args)
	}()
	// A hung Explorer must not keep a SteamVR child alive indefinitely.
	// Only the short-lived request or the card part calls this function.
	select {
	case err := <-done:
		return err
	case <-time.After(10 * time.Second):
		return errors.New("desktop shell did not respond")
	}
}

// Windows SDK interfaces from exdisp.h, shobjidl.h and shldisp.h.
// The slots include IUnknown and, for automation interfaces, IDispatch.
type shellObject struct{ table *[32]uintptr }

//go:uintptrescapes
func (o *shellObject) call(slot int, args ...uintptr) uintptr {
	hr, _, _ := syscall.SyscallN(o.table[slot], append([]uintptr{uintptr(unsafe.Pointer(o))}, args...)...)
	return hr
}

func (o *shellObject) release() { o.call(2) }

//go:uintptrescapes
func (o *shellObject) get(method string, slot int, args ...uintptr) (*shellObject, error) {
	var next *shellObject
	var pin runtime.Pinner
	pin.Pin(&next)
	defer pin.Unpin()
	hr := o.call(slot, append(args, uintptr(unsafe.Pointer(&next)))...)
	if hr != 0 || next == nil {
		return nil, fmt.Errorf("%s: HRESULT %#x", method, uint32(hr))
	}
	return next, nil
}

func shellID(s string) *win.GUID {
	id, err := win.GUIDFromString(s)
	if err != nil {
		panic(err) // constant from the Windows SDK
	}
	return &id
}

// Use the automation object of Explorer's desktop view. ShellExecute in
// this process would still make the resident a descendant of SteamVR.
// https://learn.microsoft.com/windows/win32/shell/samples-execinexplorer
func shellExecute(exe, args string) error {
	if err := win.CoInitializeEx(0, win.COINIT_APARTMENTTHREADED|win.COINIT_DISABLE_OLE1DDE); err != nil && err != syscall.Errno(1) {
		return err
	}
	defer win.CoUninitialize()
	create := win.NewLazySystemDLL("ole32.dll").NewProc("CoCreateInstance")
	cls := shellID("{9BA05972-F6A8-11CF-A442-00A0C90A8F39}")
	iid := shellID("{85CB6900-4D95-11CF-960C-0080C7F4EE85}")
	var windows *shellObject
	const localServer = 4
	hr, _, _ := create.Call(uintptr(unsafe.Pointer(cls)), 0, localServer, uintptr(unsafe.Pointer(iid)), uintptr(unsafe.Pointer(&windows)))
	if hr != 0 || windows == nil {
		return fmt.Errorf("ShellWindows: HRESULT %#x", uint32(hr))
	}
	defer windows.release()

	// The 64-bit Windows ABI passes each 24-byte VARIANT by reference.
	type variant struct{ kind, value, extra uint64 }
	var empty variant
	var hwnd int32
	const desktop, needDispatch = 8, 1
	dispatch, err := windows.get("FindWindowSW", 15, uintptr(unsafe.Pointer(&empty)), uintptr(unsafe.Pointer(&empty)), desktop, uintptr(unsafe.Pointer(&hwnd)), needDispatch)
	if err != nil {
		return err
	}
	defer dispatch.release()
	provider, err := dispatch.get("IServiceProvider", 0, uintptr(unsafe.Pointer(shellID("{6D5140C1-7436-11CE-8034-00AA006009FA}"))))
	if err != nil {
		return err
	}
	defer provider.release()
	top := shellID("{4C96BE40-915C-11CF-99D3-00AA004AE837}")
	browserID := shellID("{000214E2-0000-0000-C000-000000000046}")
	browser, err := provider.get("QueryService", 3, uintptr(unsafe.Pointer(top)), uintptr(unsafe.Pointer(browserID)))
	if err != nil {
		return err
	}
	defer browser.release()
	view, err := browser.get("QueryActiveShellView", 15)
	if err != nil {
		return err
	}
	defer view.release()
	background, err := view.get("GetItemObject", 15, 0, uintptr(unsafe.Pointer(shellID("{00020400-0000-0000-C000-000000000046}"))))
	if err != nil {
		return err
	}
	defer background.release()
	folder, err := background.get("IShellFolderViewDual", 0, uintptr(unsafe.Pointer(shellID("{E7A1AF80-4D96-11CF-960C-0080C7F4EE85}"))))
	if err != nil {
		return err
	}
	defer folder.release()
	app, err := folder.get("Application", 7)
	if err != nil {
		return err
	}
	defer app.release()
	shell, err := app.get("IShellDispatch2", 0, uintptr(unsafe.Pointer(shellID("{A4C6892C-3BA9-11D2-9DEA-00C04FB16162}"))))
	if err != nil {
		return err
	}
	defer shell.release()

	ole := win.NewLazySystemDLL("oleaut32.dll")
	alloc, free := ole.NewProc("SysAllocString"), ole.NewProc("SysFreeString")
	bstr := func(value string) uintptr {
		w, err := win.UTF16PtrFromString(value)
		if err != nil {
			return 0
		}
		p, _, _ := alloc.Call(uintptr(unsafe.Pointer(w)))
		return p
	}
	file, parameters := bstr(exe), bstr(args)
	defer free.Call(file)
	defer free.Call(parameters)
	if file == 0 || parameters == 0 {
		return errors.New("cannot allocate shell arguments")
	}
	const vtBSTR = 8
	arg := variant{kind: vtBSTR, value: uint64(parameters)}
	hr = shell.call(31, file, uintptr(unsafe.Pointer(&arg)), uintptr(unsafe.Pointer(&empty)), uintptr(unsafe.Pointer(&empty)), uintptr(unsafe.Pointer(&empty)))
	if int32(hr) < 0 {
		return fmt.Errorf("ShellExecute: HRESULT %#x", uint32(hr))
	}
	return nil
}
