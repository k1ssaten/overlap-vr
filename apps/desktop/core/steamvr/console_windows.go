package steamvr

import (
	"context"
	"fmt"
	"path/filepath"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Attach the process to the job at creation. A later assignment would
// leave a child behind if the app exited between the two calls.
func runTool(ctx context.Context, path string, args []string) bool {
	job, err := windows.CreateJobObject(nil, nil)
	if err != nil {
		return false
	}
	defer windows.CloseHandle(job)
	var limit windows.JOBOBJECT_EXTENDED_LIMIT_INFORMATION
	limit.BasicLimitInformation.LimitFlags = windows.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
	if _, err := windows.SetInformationJobObject(job, windows.JobObjectExtendedLimitInformation, uintptr(unsafe.Pointer(&limit)), uint32(unsafe.Sizeof(limit))); err != nil {
		return false
	}
	attrs, err := windows.NewProcThreadAttributeList(1)
	if err != nil {
		return false
	}
	defer attrs.Delete()
	const jobList = 0x0002000d // PROC_THREAD_ATTRIBUTE_JOB_LIST, Windows 10+
	if err := attrs.Update(jobList, unsafe.Pointer(&job), unsafe.Sizeof(job)); err != nil {
		return false
	}
	var si windows.StartupInfoEx
	si.Cb = uint32(unsafe.Sizeof(si))
	si.ProcThreadAttributeList = attrs.List()
	app, err := windows.UTF16PtrFromString(path)
	if err != nil {
		return false
	}
	line, err := windows.UTF16PtrFromString(windows.ComposeCommandLine(append([]string{path}, args...)))
	if err != nil {
		return false
	}
	dir, err := windows.UTF16PtrFromString(filepath.Dir(path))
	if err != nil || ctx.Err() != nil {
		return false
	}
	var pi windows.ProcessInformation
	flags := uint32(windows.EXTENDED_STARTUPINFO_PRESENT | windows.CREATE_NO_WINDOW)
	if windows.CreateProcess(app, line, nil, nil, false, flags, nil, dir, &si.StartupInfo, &pi) != nil {
		return false
	}
	windows.CloseHandle(pi.Thread)
	defer windows.CloseHandle(pi.Process)
	for ctx.Err() == nil {
		event, err := windows.WaitForSingleObject(pi.Process, 50)
		if err != nil {
			return false
		}
		if event == windows.WAIT_OBJECT_0 {
			var code uint32
			return windows.GetExitCodeProcess(pi.Process, &code) == nil && code == 0 && ctx.Err() == nil
		}
	}
	windows.TerminateJobObject(job, 1)
	windows.WaitForSingleObject(pi.Process, 1000)
	return false
}

// OpenHouse 1.0.3 replaced this DLL and supplied a dongle ID without
// identifying itself in the slot's driver version. Check the installed
// driver once per OpenVR session, without loading it into the app.
func stockDriver(root string) bool {
	path := filepath.Join(root, "drivers", "lighthouse", "bin", "win64", "driver_lighthouse.dll")
	var unused windows.Handle
	size, err := windows.GetFileVersionInfoSize(path, &unused)
	if err != nil || size == 0 {
		return false
	}
	block := unsafe.Pointer(&make([]byte, size)[0])
	if windows.GetFileVersionInfo(path, 0, size, block) != nil {
		return false
	}
	var language *[2]uint16
	var n uint32
	if windows.VerQueryValue(block, `\VarFileInfo\Translation`, unsafe.Pointer(&language), &n) != nil || n < 4 {
		return false
	}
	prefix := fmt.Sprintf(`\StringFileInfo\%04x%04x\`, language[0], language[1])
	value := func(name string) string {
		var p *uint16
		if windows.VerQueryValue(block, prefix+name, unsafe.Pointer(&p), &n) != nil {
			return ""
		}
		return windows.UTF16ToString(unsafe.Slice(p, n))
	}
	return value("CompanyName") == "Valve Corporation" && value("ProductName") == "SteamVR"
}
