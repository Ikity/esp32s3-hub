package main

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

const api = "/api/localsend/v2/"

type file struct {
	Name      string `json:"fileName"`
	Size      int64  `json:"size"`
	Hash      string `json:"sha256"`
	Directory bool   `json:"directory"`
	token     string
}
type service struct {
	terminal *terminalQueue
	inbox    string
	share    *os.Root
	key      verifier
	mu       sync.Mutex
	id, peer string
	expires  time.Time
	files    map[string]file
}

func jsonOut(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(v)
}
func safeName(name string) string {
	name = filepath.Base(strings.ReplaceAll(name, `\`, "/"))
	name = strings.Map(func(r rune) rune {
		if r < 32 || strings.ContainsRune(`:*?"<>|/`, r) {
			return '_'
		}
		return r
	}, name)
	runes := []rune(name)
	if len(runes) > 190 {
		runes = runes[len(runes)-190:]
	}
	for len(string(runes)) > 190 {
		runes = runes[1:]
	}
	name = strings.Trim(string(runes), ". ")
	if name == "" {
		return "file.bin"
	}
	return name
}

// Prefer atomic publication; FAT/exFAT and some sandboxes forbid hard links.
func linkOrCopy(source, path string) error {
	err := os.Link(source, path)
	if err == nil || os.IsExist(err) {
		return err
	}
	in, e := os.Open(source)
	if e != nil {
		return e
	}
	defer in.Close()
	out, e := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if e != nil {
		return e
	}
	_, e = io.Copy(out, in)
	if e == nil {
		e = out.Sync()
	}
	if closeErr := out.Close(); e == nil {
		e = closeErr
	}
	if e != nil {
		os.Remove(path)
	}
	return e
}

func publish(f *os.File, name string) error {
	if err := f.Sync(); err != nil {
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	path := filepath.Join(filepath.Dir(f.Name()), safeName(name))
	if !filepath.IsLocal(filepath.Base(path)) {
		return fmt.Errorf("reserved name")
	}
	if err := linkOrCopy(f.Name(), path); err != nil {
		if !os.IsExist(err) {
			return err
		}
		path = filepath.Join(filepath.Dir(f.Name()), rand.Text()[:8]+"-"+safeName(name))
		if err = linkOrCopy(f.Name(), path); err != nil {
			return err
		}
	}
	log.Printf("Saved %s", path)
	return nil
}
func (s *service) receive(w http.ResponseWriter, r *http.Request, f file) {
	if f.Size < 0 || (r.ContentLength >= 0 && r.ContentLength != f.Size) {
		w.WriteHeader(400)
		return
	}
	tmp, e := os.CreateTemp(s.inbox, ".dpass-*")
	if e != nil {
		w.WriteHeader(500)
		return
	}
	defer os.Remove(tmp.Name())
	defer tmp.Close()
	h := sha256.New()
	n, e := io.Copy(io.MultiWriter(tmp, h), http.MaxBytesReader(w, r.Body, f.Size))
	if e != nil || n != f.Size {
		w.WriteHeader(400)
		return
	}
	if f.Hash != "" && !strings.EqualFold(f.Hash, hex.EncodeToString(h.Sum(nil))) {
		w.WriteHeader(422)
		return
	}
	if err := publish(tmp, f.Name); err != nil {
		log.Print(err)
		w.WriteHeader(500)
		return
	}
	w.WriteHeader(200)
}
func (s *service) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Connection", "close")
	q := r.URL.Query()
	if strings.HasPrefix(r.URL.Path, "/pc/") {
		if !s.key.accepts(r.Header.Get("X-DPass-Key")) {
			w.WriteHeader(401)
			return
		}
		if r.Method == "POST" && r.URL.Path == "/pc/terminal" {
			if s.terminal == nil {
				w.WriteHeader(403)
				return
			}
			s.terminal.mobile(w, r)
			return
		}
		if r.Method == "POST" && r.URL.Path == "/pc/send" {
			s.receive(w, r, file{Name: q.Get("name"), Size: r.ContentLength})
			return
		}
		if s.share == nil || r.Method != "GET" {
			w.WriteHeader(403)
			return
		}
		path := q.Get("path")
		if path == "" {
			path = "."
		}
		f, e := s.share.Open(filepath.FromSlash(path))
		if e != nil {
			w.WriteHeader(404)
			return
		}
		defer f.Close()
		st, e := f.Stat()
		if e != nil {
			w.WriteHeader(404)
			return
		}
		if r.URL.Path == "/pc/file" && st.Mode().IsRegular() {
			w.Header().Set("Content-Type", "application/octet-stream")
			http.ServeContent(w, r, st.Name(), st.ModTime(), f)
			return
		}
		if r.URL.Path == "/pc/list" && st.IsDir() {
			entries, e := f.ReadDir(-1)
			if e != nil {
				w.WriteHeader(500)
				return
			}
			list := []file{}
			for _, entry := range entries {
				if strings.HasPrefix(entry.Name(), ".dpass-") {
					continue
				}
				if info, err := entry.Info(); err == nil && (info.IsDir() || info.Mode().IsRegular()) {
					list = append(list, file{Name: entry.Name(), Directory: info.IsDir(), Size: info.Size()})
				}
			}
			jsonOut(w, list)
			return
		}
		w.WriteHeader(404)
		return
	}
	switch r.Method + " " + r.URL.Path {
	case "POST " + api + "register", "GET " + api + "info":
		jsonOut(w, map[string]any{"alias": "DPass-PC", "version": "2.0", "deviceType": "desktop", "fingerprint": r.Header.Get("X-Bridge-Device"), "protocol": "http", "port": 53317})
	case "POST " + api + "prepare-upload":
		var in struct{ Files map[string]file }
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 2<<20)).Decode(&in) != nil || len(in.Files) == 0 {
			w.WriteHeader(400)
			return
		}
		tokens := map[string]string{}
		for id, f := range in.Files {
			if f.Size < 0 || id == "" || f.Name == "" {
				w.WriteHeader(400)
				return
			}
			f.token = rand.Text()
			in.Files[id] = f
			tokens[id] = f.token
		}
		s.mu.Lock()
		defer s.mu.Unlock()
		s.files = in.Files
		s.id = rand.Text()
		s.peer = r.RemoteAddr
		s.expires = time.Now().Add(time.Hour)
		jsonOut(w, map[string]any{"sessionId": s.id, "files": tokens})
	case "POST " + api + "cancel", "POST " + api + "upload":
		s.mu.Lock()
		if s.id == "" || s.id != q.Get("sessionId") || s.peer != r.RemoteAddr || time.Now().After(s.expires) {
			s.mu.Unlock()
			w.WriteHeader(403)
			return
		}
		if r.URL.Path == api+"cancel" {
			s.files = nil
			s.id = ""
			s.mu.Unlock()
			return
		}
		id := q.Get("fileId")
		f, ok := s.files[id]
		if !ok || f.token != q.Get("token") {
			s.mu.Unlock()
			w.WriteHeader(403)
			return
		}
		delete(s.files, id)
		s.expires = time.Now().Add(time.Hour)
		s.mu.Unlock()
		s.receive(w, r, f)
	default:
		w.WriteHeader(404)
	}
}
