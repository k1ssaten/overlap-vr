package feedback

import (
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Elevated reports only the process elevation bit, never the account.
func Elevated() bool { return windows.GetCurrentProcessToken().IsElevated() }

// Read display driver fields only. Hardware IDs and device paths can identify the user.
func registry(path, name string) string {
	var key syscall.Handle
	if syscall.RegOpenKeyEx(syscall.HKEY_LOCAL_MACHINE, syscall.StringToUTF16Ptr(path), 0, syscall.KEY_QUERY_VALUE, &key) != nil {
		return ""
	}
	defer syscall.RegCloseKey(key)
	var buf [256]uint16
	size := uint32(unsafe.Sizeof(buf))
	var kind uint32
	if syscall.RegQueryValueEx(key, syscall.StringToUTF16Ptr(name), nil, &kind, (*byte)(unsafe.Pointer(&buf[0])), &size) != nil || kind != syscall.REG_SZ {
		return ""
	}
	return syscall.UTF16ToString(buf[:])
}

func hardware(f filter) (string, string) {
	const current = `SOFTWARE\Microsoft\Windows NT\CurrentVersion`
	build, _ := strconv.Atoi(registry(current, "CurrentBuildNumber"))
	version := ""
	if build > 0 {
		major := 10
		if build >= 22000 {
			major = 11
		}
		version = fmt.Sprintf("%d %s build %d", major, registry(current, "DisplayVersion"), build)
	}
	var cards []string
	versionNumber := regexp.MustCompile(`^[0-9]{1,5}(\.[0-9]{1,5}){2,3}$`)
	for i := 0; i < 32; i++ {
		path := fmt.Sprintf(`SYSTEM\CurrentControlSet\Control\Class\{4d36e968-e325-11ce-bfc1-08002be10318}\%04d`, i)
		if gpu := f.field(registry(path, "DriverDesc")); gpu != "" {
			v := registry(path, "DriverVersion")
			if !versionNumber.MatchString(v) {
				v = "unknown"
			}
			cards = append(cards, gpu+" / "+v)
		}
	}
	return version, strings.Join(cards, ", ")
}
