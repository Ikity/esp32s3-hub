package main

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"hash/crc32"
	"io"
	"log"
	"net"
	"net/http"
	"time"
)

var le = binary.LittleEndian

const headerLen = 24

type link struct {
	service            *service
	stream             uint32
	pipe               net.Conn
	previous, response []byte
}
type onceListener struct{ net.Conn }

func (l *onceListener) Accept() (net.Conn, error) {
	if l.Conn == nil {
		return nil, io.EOF
	}
	c := l.Conn
	l.Conn = nil
	return c, nil
}
func (l *onceListener) Close() error   { return nil }
func (l *onceListener) Addr() net.Addr { return &net.TCPAddr{} }
func (l *link) close() {
	if l.pipe != nil {
		l.pipe.Close()
		l.pipe = nil
	}
}
func (l *link) open(id uint32, peer, device string) {
	l.close()
	a, b := net.Pipe()
	l.pipe = a
	l.stream = id
	server := http.Server{ReadHeaderTimeout: 15 * time.Second, ReadTimeout: 24 * time.Hour, MaxHeaderBytes: 32768,
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			r.RemoteAddr = peer
			r.Close = true
			r.Header.Set("X-Bridge-Device", device)
			l.service.ServeHTTP(w, r)
		})}
	go server.Serve(&onceListener{b})
}
func (l *link) exchange(req []byte) []byte {
	// A retransmit must not consume output twice or append an upload twice.
	if bytes.Equal(req, l.previous) {
		return l.response
	}
	l.previous = bytes.Clone(req)
	id := le.Uint32(req[8:])
	if l.pipe == nil || l.stream != id {
		l.open(id, net.IP(req[14:18]).String(), "dpass-"+hex.EncodeToString(req[18:headerLen]))
	}
	out := make([]byte, 11+2048+4)
	copy(out, "DA02")
	copy(out[4:8], req[4:8])
	if len(req) > headerLen {
		l.pipe.SetWriteDeadline(time.Now().Add(700 * time.Millisecond))
		if _, err := l.pipe.Write(req[headerLen:]); err != nil {
			out[10] = 1
		}
	}
	wait := 2 * time.Millisecond
	if len(req) > headerLen {
		wait = 150 * time.Microsecond
	}
	l.pipe.SetReadDeadline(time.Now().Add(wait))
	n, err := l.pipe.Read(out[11 : 11+2048])
	if err != nil {
		if e, ok := err.(net.Error); !ok || !e.Timeout() {
			out[10] = 1
		}
	}
	if out[10] != 0 {
		l.close()
	}
	le.PutUint16(out[8:], uint16(n))
	l.response = le.AppendUint32(out[:11+n], crc32.ChecksumIEEE(out[:11+n]))
	return l.response
}

// Serial timeout is a gap, not EOF. Bound partial reads so a missing
// USB fragment cannot consume the next attempt's header.
type timedReader struct{ io.Reader }

func (t timedReader) Read(b []byte) (int, error) {
	n, e := t.Reader.Read(b)
	if n == 0 && e == nil {
		return 0, errGap
	}
	return n, e
}

var errGap = io.ErrNoProgress

// DP01 has no retransmission. Keep partial headers and bodies through
// empty serial reads until the original receiver's shared deadline.
func peekUntil(r *bufio.Reader, n int, deadline time.Time) ([]byte, error) {
	for {
		data, err := r.Peek(n)
		if err != errGap || !time.Now().Before(deadline) {
			return data, err
		}
	}
}

func run(port io.ReadWriter, s *service) error {
	r := bufio.NewReaderSize(timedReader{port}, 8192)
	l := link{service: s}
	defer l.close()
	var old legacy
	defer old.reset()
	for {
		magic, e := r.Peek(4)
		if e == errGap {
			continue
		}
		if e != nil {
			return e
		}
		kind := string(magic)
		if kind != "DP01" && kind != "DW02" {
			r.Discard(1)
			continue
		}
		header := headerLen
		var deadline time.Time
		if kind == "DP01" {
			header = 6
			deadline = time.Now().Add(8 * time.Second)
		}
		head, e := peekUntil(r, header, deadline)
		if e == errGap {
			log.Printf("%s: partial header %d/%d", kind, len(head), header)
			r.Discard(r.Buffered())
			continue
		}
		if e != nil {
			return e
		}
		var size int
		if kind == "DP01" {
			n := int(le.Uint16(head[4:]))
			if n < 1 || n > 512 {
				r.Discard(1)
				continue
			}
			size = 6 + n
		} else {
			n := int(le.Uint16(head[12:]))
			if n > 2048 {
				r.Discard(1)
				continue
			}
			size = headerLen + 4 + n
		}
		frame, e := peekUntil(r, size, deadline)
		if e == errGap {
			log.Printf("%s: partial frame %d/%d", kind, len(frame), size)
			r.Discard(r.Buffered())
			continue
		}
		if e != nil {
			return e
		}
		var answer []byte
		if kind == "DP01" {
			op := frame[6]
			body, e := old.handle(s, frame[6:])
			if e != nil {
				log.Printf("BLE DP01 op=%d rejected: %v", op, e)
				old.reset()
				answer = []byte("AK01\x01")
			} else {
				if op == 1 || op == 9 {
					log.Printf("BLE DP01 start op=%d, sending ACK", op)
				}
				answer = append([]byte("AK01\x00"), body...)
			}
		} else {
			if crc32.ChecksumIEEE(frame[:size-4]) != le.Uint32(frame[size-4:]) {
				log.Print("CRC mismatch")
				r.Discard(size)
				continue
			}
			answer = l.exchange(frame[:size-4])
		}
		r.Discard(size)
		if n, e := port.Write(answer); e != nil {
			return e
		} else if n != len(answer) {
			return io.ErrShortWrite
		}
	}
}
