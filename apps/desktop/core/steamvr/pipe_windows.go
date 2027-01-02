package steamvr

import (
	"errors"
	"fmt"
	"image"
	"os"
	"runtime"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// remoteSession draws here and reaches SteamVR through the part.
type remoteSession struct {
	*remote
	canvas
}

func (s *remoteSession) Hide() error                { return s.canvas.hide(s) }
func (s *remoteSession) Show(img *image.RGBA) error { return s.canvas.show(s, img) }
func (s *remoteSession) Close() {
	s.remote.Close()
	s.canvas.release()
}

// One pipe for each session of Windows, like the memory of the driver.
func pipeName() (*uint16, error) {
	var session uint32
	if err := windows.ProcessIdToSessionId(windows.GetCurrentProcessId(), &session); err != nil {
		return nil, err
	}
	return windows.UTF16PtrFromString(fmt.Sprintf(`\\.\pipe\overlap-card-%d`, session))
}

func openPart(o Options) (Session, error) {
	name, err := pipeName()
	if err != nil {
		return nil, err
	}
	// Who answers may learn who we are, but not act for us.
	h, err := windows.CreateFile(name, windows.GENERIC_READ|windows.GENERIC_WRITE, 0, nil, windows.OPEN_EXISTING,
		windows.SECURITY_SQOS_PRESENT|windows.SECURITY_IDENTIFICATION, 0)
	if err != nil {
		return nil, errNoPart
	}
	r, err := dial(os.NewFile(uintptr(h), "part"), o.Version)
	if err != nil {
		return nil, err
	}
	if stockDriver(o.Runtime) {
		r.console = consolePath(o.Runtime)
	}
	return &remoteSession{remote: r, canvas: canvas{log: o.Log, open: openScreen}}, nil
}

// ServeApp is the work of the part: it carries the card of one app until that ends, or SteamVR. The app can close its session and
// open another one, for example after a reset of the graphics card. SteamVR would not start a second part for that. end ends the
// process. That is for a part whose app does not come within the time, or that cannot see any more that its app has gone.
func ServeApp(o Options, wait time.Duration, end func()) error {
	runtime.LockOSThread() // OpenVR wants to be called from one thread
	alone := time.AfterFunc(wait, end)
	for {
		conn, err := waitForApp()
		if err != nil {
			return err
		}
		var gone func() bool
		had, quit := serve(conn, o.Version, func() (direct, error) {
			s, err := openDirect(o)
			if err == nil {
				alone.Stop()
				gone = endAfter(windows.Handle(conn.Fd()), end)
			}
			return s, err
		})
		conn.Close()
		if quit || had && gone() {
			return nil
		}
		if had {
			alone.Reset(wait)
		}
	}
}

// endAfter gives the part some seconds to close its session once the app has ended. A call into OpenVR can hang, and then
// nobody reads the broken pipe. gone tells if the app has ended, or ends right now.
func endAfter(pipe windows.Handle, end func()) (gone func() bool) {
	var id uint32
	if windows.GetNamedPipeClientProcessId(pipe, &id) != nil {
		return func() bool { return true }
	}
	app, err := windows.OpenProcess(windows.SYNCHRONIZE, false, id)
	if err != nil {
		return func() bool { return true }
	}
	go func() {
		if e, _ := windows.WaitForSingleObject(app, windows.INFINITE); e == windows.WAIT_OBJECT_0 {
			time.Sleep(3 * time.Second)
			end()
		}
	}()
	return func() bool {
		e, _ := windows.WaitForSingleObject(app, 1000)
		return e != uint32(windows.WAIT_TIMEOUT)
	}
}

// waitForApp fails if there is another part already.
func waitForApp() (*os.File, error) {
	name, err := pipeName()
	if err != nil {
		return nil, err
	}
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return nil, err
	}
	// Only the same user, also without the rights of an administrator, and nobody from another computer.
	sd, err := windows.SecurityDescriptorFromString("D:P(A;;GRGW;;;" + user.User.Sid.String() + ")(A;;GA;;;SY)S:(ML;;NW;;;ME)")
	if err != nil {
		return nil, err
	}
	sa := windows.SecurityAttributes{SecurityDescriptor: sd}
	sa.Length = uint32(unsafe.Sizeof(sa))
	h, err := windows.CreateNamedPipe(name, windows.PIPE_ACCESS_DUPLEX|windows.FILE_FLAG_FIRST_PIPE_INSTANCE,
		windows.PIPE_TYPE_BYTE|windows.PIPE_WAIT|windows.PIPE_REJECT_REMOTE_CLIENTS, 1, 1<<16, 1<<16, 0, &sa)
	if err != nil {
		return nil, err
	}
	if err := windows.ConnectNamedPipe(h, nil); err != nil && !errors.Is(err, windows.ERROR_PIPE_CONNECTED) {
		windows.CloseHandle(h)
		return nil, err
	}
	return os.NewFile(uintptr(h), "app"), nil
}
