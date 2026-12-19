package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"fmt"
	"hash/crc32"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"
)

type fragmentedPort struct {
	chunks [][]byte
	bytes.Buffer
}

func (p *fragmentedPort) Read(dst []byte) (int, error) {
	if len(p.chunks) == 0 {
		return 0, io.EOF
	}
	n := copy(dst, p.chunks[0])
	p.chunks = p.chunks[1:]
	return n, nil
}
func TestBLEFirstPacketAcrossEmptyReads(t *testing.T) {
	p := &fragmentedPort{chunks: [][]byte{
		[]byte("DP01"), nil, {9}, nil, {0, 1, 1}, nil, nil, {0, 0, 0, 0, 0, 0, 0},
	}}
	if err := run(p, &service{inbox: t.TempDir()}); err != io.EOF || p.String() != "AK01\x00" {
		t.Fatal(err, p.Bytes())
	}
}
func TestRememberPassword(t *testing.T) {
	path := filepath.Join(t.TempDir(), "DPassHub", "password.v1")
	if _, err := configurePassword(path, "Пример 1"); err != nil {
		t.Fatal(err)
	}
	v, err := configurePassword(path, "")
	if err != nil || !v.accepts(phoneCredential("Пример 1")) || v.accepts(phoneCredential("wrong")) {
		t.Fatal("password reload", err)
	}
	v, err = configurePassword(path, "new")
	if err != nil || !v.accepts(phoneCredential("new")) || v.accepts(phoneCredential("Пример 1")) {
		t.Fatal("password replacement", err)
	}
	args := cliArgs([]string{"COM7", "Пример 1", "-share", "Docs"})
	if !slices.Equal(args, []string{"-port", "COM7", "-password", "Пример 1", "-share", "Docs"}) {
		t.Fatal(args)
	}
}

func TestBridge(t *testing.T) {
	dir := t.TempDir()
	root, e := os.OpenRoot(dir)
	if e != nil {
		t.Fatal(e)
	}
	defer root.Close()
	key, err := configurePassword(filepath.Join(t.TempDir(), "auth"), "demo")
	if err != nil {
		t.Fatal(err)
	}
	s := &service{inbox: dir, share: root, key: key}
	host, device := net.Pipe()
	defer device.Close()
	go func() { defer host.Close(); run(host, s) }()
	device.SetDeadline(time.Now().Add(45 * time.Second))
	var seq, id uint32
	call := func(method, path string, data []byte, want int) []byte {
		t.Helper()
		id++
		raw := append([]byte(fmt.Sprintf("%s %s HTTP/1.1\r\nHost: dpass\r\nX-DPass-Key: %s\r\nContent-Length: %d\r\n\r\n", method, path, phoneCredential("demo"), len(data))), data...)
		var response bytes.Buffer
		for {
			seq++
			n := min(2048, len(raw))
			frame := le.AppendUint32([]byte("DW02"), seq)
			frame = le.AppendUint32(frame, id)
			frame = le.AppendUint16(frame, uint16(n))
			frame = append(frame, 192, 168, 4, 2)
			frame = append(frame, 1, 2, 3, 4, 5, 6)
			frame = append(frame, raw[:n]...)
			raw = raw[n:]
			frame = le.AppendUint32(frame, crc32.ChecksumIEEE(frame))
			if seq == 1 {
				bad := bytes.Clone(frame)
				bad[len(bad)-1] ^= 1
				device.Write(bad)
			}
			var prev []byte
			for attempt := 0; attempt < 2; attempt++ {
				if _, e := device.Write(frame); e != nil {
					t.Fatal(e)
				}
				h := make([]byte, 11)
				if _, e := io.ReadFull(device, h); e != nil {
					t.Fatal(e)
				}
				p := make([]byte, int(le.Uint16(h[8:]))+4)
				if _, e := io.ReadFull(device, p); e != nil {
					t.Fatal(e)
				}
				got := append(h, p...)
				if string(h[:4]) != "DA02" || le.Uint32(h[4:]) != seq || crc32.ChecksumIEEE(got[:len(got)-4]) != le.Uint32(got[len(got)-4:]) {
					t.Fatal("bad response")
				}
				if attempt == 1 && !bytes.Equal(prev, got) {
					t.Fatal("duplicate mismatch")
				}
				prev = got
			}
			response.Write(prev[11 : len(prev)-4])
			if prev[10] != 0 {
				break
			}
		}
		res, err := http.ReadResponse(bufio.NewReader(&response), nil)
		if err != nil {
			t.Fatal(err)
		}
		b, err := io.ReadAll(res.Body)
		res.Body.Close()
		if err != nil || res.StatusCode != want {
			t.Fatalf("%v %v %q", res.StatusCode, err, b[:min(100, len(b))])
		}
		return b
	}
	data := bytes.Repeat([]byte{0, 255, 1, 2}, 131072)
	meta := []byte(`{"files":{"42":{"fileName":"../a.bin","size":524288}}}`)
	var info struct {
		SessionId string
		Files     map[string]string
	}
	if err := json.Unmarshal(call("POST", api+"prepare-upload", meta, 200), &info); err != nil {
		t.Fatal(err)
	}
	path := api + "upload?sessionId=" + info.SessionId + "&fileId=42&token=" + info.Files["42"]
	call("POST", path, data, 200)
	call("POST", path, nil, 403)
	if !bytes.Equal(call("GET", "/pc/file?path=a.bin", nil, 200), data) {
		t.Fatal("download mismatch")
	}
	call("GET", "/pc/file?path=../bad", nil, 404)
	call("POST", "/pc/send?name=empty", nil, 200)
	if st, e := os.Stat(filepath.Join(dir, "empty")); e != nil || st.Size() != 0 {
		t.Fatal("empty file")
	}
	for _, req := range [][]byte{{1, 2, 0, 0, 0, 0, 0, 0, 0}, {2, 'b'}, {3, 23, 45}, {4}, {9}, {6, 'b'}, {8}, {7, 2, 0}} {
		device.Write(append(le.AppendUint16([]byte("DP01"), uint16(len(req))), req...))
		bytesWanted := 5
		if req[0] == 8 {
			bytesWanted += 8
		}
		if req[0] == 7 {
			bytesWanted += 4
		}
		answer := make([]byte, bytesWanted)
		if _, err := io.ReadFull(device, answer); err != nil || string(answer[:5]) != "AK01\x00" {
			t.Fatal(err, answer)
		}
		if req[0] == 7 && !bytes.Equal(answer[5:], []byte{2, 0, 23, 45}) {
			t.Fatal(answer)
		}
	}
}
