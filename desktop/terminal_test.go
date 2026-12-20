package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http/httptest"
	"path/filepath"
	"runtime"
	"testing"
	"time"
)

func TestCommandReview(t *testing.T) {
	key, err := configurePassword(filepath.Join(t.TempDir(), "auth"), "pw")
	if err != nil {
		t.Fatal(err)
	}
	s := service{key: key}
	shell := "Linux"
	if runtime.GOOS == "windows" {
		shell = "CMD"
	}
	request := func(action, id, password, command string, status int) map[string]any {
		t.Helper()
		body, _ := json.Marshal(map[string]string{"action": action, "id": id, "shell": shell, "line": command})
		r := httptest.NewRequest("POST", "/pc/terminal", bytes.NewReader(body))
		r.Header.Set("X-DPass-Key", phoneCredential(password))
		w := httptest.NewRecorder()
		s.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s: got %d, want %d", action, w.Code, status)
		}
		var result map[string]any
		if status == 200 {
			if err := json.Unmarshal(w.Body.Bytes(), &result); err != nil {
				t.Fatal(err)
			}
		}
		return result
	}
	request("submit", "", "pw", "echo test", 403)
	var review bytes.Buffer
	q := &terminalQueue{out: &review}
	s.terminal = q
	request("submit", "", "bad", ":time", 401)
	for _, query := range []string{":time", ":uptime", ":space", ":cpu"} {
		got := request("submit", "", "pw", query, 200)
		if got["state"] != "done" || got["bytes"] == "" || q.job != nil || review.Len() != 0 {
			t.Fatal("expected a direct status response", got)
		}
	}
	if _, ok := quickInfo(shell, ":time && echo other"); ok {
		t.Fatal("quick query accepted extra input")
	}
	request("submit", "", "bad", "echo test", 401)
	request("submit", "", "pw", "echo a\necho b", 400)
	req := request("submit", "", "pw", "echo test", 200)
	id := req["id"].(string)
	request("approve", id, "pw", "", 400)
	if !bytes.Contains(review.Bytes(), []byte("echo test")) || request("read", id, "pw", "", 200)["state"] != "pending" {
		t.Fatal("not held for review")
	}
	request("submit", "", "pw", "echo replacement", 409)
	if request("cancel", id, "pw", "", 200)["state"] != "cancelled" {
		t.Fatal("cancel")
	}
	q.decide("y")
	if request("read", id, "pw", "", 200)["state"] != "cancelled" {
		t.Fatal("cancelled request executed")
	}
	next := request("submit", "", "pw", "echo test", 200)["id"].(string)
	request("read", id, "pw", "", 404)
	q.decide("y")
	for stop := time.Now().Add(5 * time.Second); time.Now().Before(stop); {
		result := request("read", next, "pw", "", 200)
		if result["state"] != "done" {
			continue
		}
		output, _ := base64.StdEncoding.DecodeString(result["bytes"].(string))
		if string(bytes.TrimSpace(output)) != "test" || result["exit"] != float64(0) {
			t.Fatalf("bad result: %v %s", result, output)
		}
		return
	}
	t.Fatal("no result")
}
