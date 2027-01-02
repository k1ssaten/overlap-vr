package room

import (
	"math"
	"testing"
	"unsafe"
)

// Memory of another program can hold anything.
func FuzzRawHouse(f *testing.F) {
	var c houseRoom
	size := int(unsafe.Sizeof(c))
	c.Magic, c.Version, c.Beat, c.Settled, c.Count = houseMagic, houseVersion, 100, 1, 2
	f.Add(append([]byte(nil), unsafe.Slice((*byte)(unsafe.Pointer(&c)), size)...))
	f.Fuzz(func(t *testing.T, b []byte) {
		var c houseRoom
		copy(unsafe.Slice((*byte)(unsafe.Pointer(&c)), size), b)
		c.Magic, c.Version, c.Beat, c.Seq = houseMagic, houseVersion, 100, c.Seq&^1
		l, ok := readHouse(unsafe.Pointer(&c), 100)
		if !ok {
			return
		}
		for _, s := range l.Stations {
			if d := s.Pose.P.Len(); math.IsNaN(d) || math.IsInf(d, 0) || !s.Pose.Finite() || s.ID == "" {
				t.Fatal("station", s)
			}
		}
		Best(Layout{From: SteamVR, Ready: true, Stations: l.Stations}, l, true)
	})
}
