package setup

import (
	"errors"
	"fmt"
	"os"

	"golang.org/x/sys/windows"
)

// Windows can return access denied for a rename when an open handle
// does not share delete access. Ask for that right without changing
// the target. A writable folder alone says nothing about the file ACL.
func replacementError(err error) error {
	if err == nil {
		return nil
	}
	var rename *os.LinkError
	if !errors.As(err, &rename) || rename.Op != "rename" {
		return err
	}
	cause := rename.Err
	if errors.Is(cause, os.ErrPermission) {
		info, statErr := os.Stat(rename.New)
		if statErr != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0o222 == 0 {
			return err
		}
		name, nameErr := windows.UTF16PtrFromString(rename.New)
		if nameErr != nil {
			return err
		}
		const share = windows.FILE_SHARE_READ | windows.FILE_SHARE_WRITE | windows.FILE_SHARE_DELETE
		h, openErr := windows.CreateFile(name, windows.DELETE, share, nil, windows.OPEN_EXISTING, 0, 0)
		if openErr == nil {
			windows.CloseHandle(h)
			return err
		}
		cause = openErr
	}
	if errors.Is(cause, windows.ERROR_SHARING_VIOLATION) {
		return fmt.Errorf("%w: %v", ErrFileHeld, err)
	}
	return err
}
