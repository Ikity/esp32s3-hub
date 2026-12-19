package main

import (
	"encoding/binary"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
)

// DP01 is the original BLE firmware. It has no sequence IDs: never replay.
type legacy struct {
	f    *os.File
	op   byte
	name string
	left uint64
}

func (l *legacy) reset() {
	if l.f != nil {
		l.f.Close()
		if l.op == 1 {
			os.Remove(l.f.Name())
		}
	}
	*l = legacy{}
}

var invalid = errors.New("invalid or out-of-order legacy request")

func (l *legacy) handle(s *service, p []byte) ([]byte, error) {
	b := p[1:]
	switch p[0] {
	case 1:
		l.reset()
		if len(b) != 8 {
			return nil, invalid
		}
		l.left = binary.LittleEndian.Uint64(b)
		if l.left > 16<<20 {
			return nil, invalid
		}
		l.op = 1
		var e error
		l.f, e = os.CreateTemp(s.inbox, ".dpass-*")
		return nil, e
	case 2, 6:
		if ((p[0] == 2 && l.op != 1) || (p[0] == 6 && (l.op != 9 || l.f != nil))) || len(l.name)+len(b) > 500 {
			return nil, invalid
		}
		l.name += string(b)
	case 3:
		if l.op != 1 || uint64(len(b)) > l.left {
			return nil, invalid
		}
		l.left -= uint64(len(b))
		_, e := l.f.Write(b)
		return nil, e
	case 4:
		if l.op != 1 || l.left != 0 {
			return nil, invalid
		}
		defer l.reset()
		return nil, publish(l.f, l.name)
	case 9:
		l.reset()
		l.op = 9
	case 8:
		if l.op != 9 || l.f != nil || s.share == nil {
			return nil, invalid
		}
		path := filepath.FromSlash(strings.ReplaceAll(l.name, `\`, "/"))
		var e error
		l.f, e = s.share.Open(path)
		if e != nil {
			return nil, e
		}
		st, e := l.f.Stat()
		if e != nil || !st.Mode().IsRegular() || st.Size() > 16<<20 {
			return nil, invalid
		}
		l.left = uint64(st.Size())
		return binary.LittleEndian.AppendUint64(nil, l.left), nil
	case 7:
		if l.op != 9 || l.f == nil || len(b) != 2 {
			return nil, invalid
		}
		n := binary.LittleEndian.Uint16(b)
		if n == 0 || n > 243 {
			return nil, invalid
		}
		n = uint16(min(l.left, uint64(n)))
		reply := make([]byte, n+2)
		binary.LittleEndian.PutUint16(reply, n)
		_, e := io.ReadFull(l.f, reply[2:])
		l.left -= uint64(n)
		if l.left == 0 {
			l.reset()
		}
		return reply, e
	default:
		return nil, invalid
	}
	return nil, nil
}
