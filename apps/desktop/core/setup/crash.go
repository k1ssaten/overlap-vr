package setup

import (
	"encoding/binary"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"time"
	"unicode/utf16"
)

// Streams of a Windows minidump and the sizes of their records (minidumpapiset.h).
const (
	dumpHeader  = 32
	moduleList  = 4
	exception   = 6
	moduleSize  = 108
	maxModules  = 2000
	crashedDays = 7
	maxCrashes  = 5
)

// fileName is all that a report may hold of a module: no folder and no free text.
var fileName = regexp.MustCompile(`^[a-z0-9_.-]{1,64}$`)

// crash tells which module failed in a program that Windows ended.
type crash struct {
	at      time.Time
	code    uint32
	module  string
	offset  uint64
	drivers []string
}

// readCrash reads the few records it needs. A dump also holds memory, which must not leave this function.
func readCrash(r io.ReaderAt) (c crash, err error) {
	read := func(at uint32, size int) []byte {
		b := make([]byte, size)
		if err == nil {
			_, err = r.ReadAt(b, int64(at))
		}
		return b
	}
	u32, u64 := binary.LittleEndian.Uint32, binary.LittleEndian.Uint64
	head := read(0, dumpHeader)
	if err != nil {
		return c, err
	}
	if string(head[:4]) != "MDMP" {
		return c, fmt.Errorf("not a minidump")
	}
	c.at = time.Unix(int64(u32(head[20:])), 0).UTC()
	streams := map[uint32]uint32{}
	list := read(u32(head[12:]), int(min(u32(head[8:]), 64))*12)
	for ; len(list) >= 12; list = list[12:] {
		streams[u32(list)] = u32(list[8:])
	}
	if streams[exception] == 0 || streams[moduleList] == 0 {
		return c, fmt.Errorf("the dump tells no failed module")
	}
	failed := read(streams[exception]+8, 24)
	c.code = u32(failed)
	address := u64(failed[16:])
	count := int(min(u32(read(streams[moduleList], 4)), maxModules))
	modules := read(streams[moduleList]+4, count*moduleSize)
	c.module = "unknown"
	for ; len(modules) >= moduleSize && err == nil; modules = modules[moduleSize:] {
		base, size := u64(modules), uint64(u32(modules[8:]))
		at := u32(modules[20:])
		path := make([]uint16, min(u32(read(at, 4)), 2048)/2)
		for i, b := 0, read(at+4, len(path)*2); i < len(path); i++ {
			path[i] = binary.LittleEndian.Uint16(b[2*i:])
		}
		name := strings.ToLower(string(utf16.Decode(path)))
		name = name[strings.LastIndexAny(name, `\/`)+1:]
		if !fileName.MatchString(name) {
			name = "other"
		}
		if address >= base && address-base < size {
			c.module, c.offset = name, address-base
		}
		if driver, ok := strings.CutPrefix(name, "driver_"); ok {
			c.drivers = append(c.drivers, strings.TrimSuffix(driver, ".dll"))
		}
	}
	slices.Sort(c.drivers)
	return c, err
}

// crashes describes the newest failures of SteamVR that Windows kept in this folder.
func crashes(folder string, now time.Time) []byte {
	type dump struct {
		path, program string
		at            time.Time
	}
	var found []dump
	for _, program := range []string{"vrserver", "vrcompositor", "vrmonitor"} {
		paths, _ := filepath.Glob(filepath.Join(folder, program+".exe.*.dmp"))
		for _, path := range paths {
			if s, err := os.Lstat(path); err == nil && s.Mode().IsRegular() && now.Sub(s.ModTime()) < crashedDays*24*time.Hour {
				found = append(found, dump{path, program, s.ModTime()})
			}
		}
	}
	slices.SortFunc(found, func(a, b dump) int { return b.at.Compare(a.at) })
	var out strings.Builder
	for _, d := range found[:min(len(found), maxCrashes)] {
		f, err := os.Open(d.path)
		if err != nil {
			continue
		}
		c, err := readCrash(f)
		f.Close()
		if err != nil {
			continue
		}
		fmt.Fprintf(&out, "%s crash program=%s code=%08x module=%s+%x drivers=%s\n", c.at.Format(time.RFC3339),
			d.program, c.code, c.module, c.offset, strings.Join(c.drivers, ","))
	}
	return []byte(out.String())
}
