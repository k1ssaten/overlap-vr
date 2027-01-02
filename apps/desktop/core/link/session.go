package link

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/hkdf"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"strings"
)

const (
	savedPrefix = "v3:"
	headerSize  = 4
	tagSize     = 16
)

var errRecord = errors.New("invalid link record")

// Each direction has a separate key and an implicit counter. Never resynchronise after an error.
type traffic struct {
	gcm cipher.AEAD
	seq uint64
}

func (d *traffic) nonce() ([]byte, error) {
	if d.seq >= 1<<32 {
		return nil, errRecord
	}
	var iv [12]byte
	binary.BigEndian.PutUint64(iv[4:], d.seq)
	d.seq++
	return iv[:], nil
}

func (d *traffic) seal(b []byte) ([]byte, error) {
	if len(b) == 0 || len(b) > longest {
		return nil, errRecord
	}
	iv, err := d.nonce()
	if err != nil {
		return nil, err
	}
	frame := make([]byte, headerSize+len(b)+tagSize)
	binary.BigEndian.PutUint32(frame, uint32(len(b)))
	d.gcm.Seal(frame[headerSize:headerSize], iv, b, frame[:headerSize])
	return frame, nil
}

func (d *traffic) read(r io.Reader) ([]byte, error) {
	var head [headerSize]byte
	if _, err := io.ReadFull(r, head[:]); err != nil {
		return nil, err
	}
	n := binary.BigEndian.Uint32(head[:])
	if n == 0 || n > longest {
		return nil, errRecord
	}
	buf := make([]byte, n+tagSize)
	if _, err := io.ReadFull(r, buf); err != nil {
		return nil, err
	}
	iv, err := d.nonce()
	if err != nil {
		return nil, err
	}
	return d.gcm.Open(buf[:0], iv, buf, head[:])
}

type session struct {
	pc, headset               traffic
	transcript, pair, compare []byte
}

// Bind the bytes as sent, including optional fields, before either JSON parser normalises them.
func exchange(own *ecdh.PrivateKey, peer string, pc, headset []byte) (*session, error) {
	if len(peer) != 130 {
		return nil, errRecord
	}
	point, err := hex.DecodeString(peer)
	if err != nil {
		return nil, err
	}
	pub, err := ecdh.P256().NewPublicKey(point)
	if err != nil {
		return nil, err
	}
	shared, err := own.ECDH(pub)
	if err != nil {
		return nil, err
	}
	hash := sha256.New()
	hash.Write(pc)
	hash.Write([]byte{'\n'})
	hash.Write(headset)
	hash.Write([]byte{'\n'})
	s := &session{transcript: hash.Sum(nil)}
	keys, err := hkdf.Key(sha256.New, shared, s.transcript, "Overlap v3", 128)
	if err != nil {
		return nil, err
	}
	for i, d := range []*traffic{&s.pc, &s.headset} {
		block, err := aes.NewCipher(keys[32*i : 32*i+32])
		if err != nil {
			return nil, err
		}
		d.gcm, err = cipher.NewGCM(block)
		if err != nil {
			return nil, err
		}
	}
	s.pair, s.compare = keys[64:96], keys[96:]
	return s, nil
}

func savedKey(value string) []byte {
	hexKey, ok := strings.CutPrefix(value, savedPrefix)
	if !ok || len(hexKey) != 64 {
		return nil
	}
	k, err := hex.DecodeString(hexKey)
	if err != nil {
		return nil
	}
	return k
}

func (s *session) proof(key []byte, role string) string {
	m := hmac.New(sha256.New, key)
	m.Write([]byte("Overlap v3 " + role))
	m.Write(s.transcript)
	return hex.EncodeToString(m.Sum(nil))
}

// The PC commits before it sees the headset challenge. Neither side can choose the last input.
func (s *session) code(pc, headset []byte) string {
	m := hmac.New(sha256.New, s.compare)
	m.Write(pc)
	m.Write(headset)
	return fmt.Sprintf("%06d", binary.BigEndian.Uint32(m.Sum(nil))%1000000)
}
