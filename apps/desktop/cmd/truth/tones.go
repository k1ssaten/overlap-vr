package main

import (
	"bytes"
	"encoding/binary"
	"math"
)

type sound int

const (
	soundLook sound = iota
	soundDone
	soundNo
)

// notes are Hz and s.
var notes = map[sound][][2]float64{
	soundLook: {{1320, 0.18}},
	soundDone: {{880, 0.15}, {1100, 0.15}, {1320, 0.3}},
	soundNo:   {{440, 0.25}, {330, 0.4}},
}

// tones is a sound as a WAV file.
func tones(s sound) []byte {
	const rate = 44100
	var pcm []int16
	for _, n := range notes[s] {
		size := int(n[1] * rate)
		for i := range size {
			edge := min(1, float64(min(i, size-i))/(0.01*rate)) // a hard edge clicks
			pcm = append(pcm, int16(12000*edge*math.Sin(2*math.Pi*n[0]*float64(i)/rate)))
		}
	}
	size := uint32(2 * len(pcm))
	var b bytes.Buffer
	for _, v := range []any{
		[]byte("RIFF"), 36 + size, []byte("WAVEfmt "), uint32(16), uint16(1), uint16(1), uint32(rate), uint32(2 * rate), uint16(2), uint16(16),
		[]byte("data"), size, pcm,
	} {
		binary.Write(&b, binary.LittleEndian, v)
	}
	return b.Bytes()
}
