package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"runtime"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"
)

// Only the console reader can approve shell requests. Fixed status queries
// do not create a shell job.
type terminalQueue struct {
	sync.Mutex
	job *terminalJob
	out io.Writer
}
type terminalJob struct {
	id, shell, line, state string
	started, lastPoll      time.Time
	cancel                 context.CancelFunc
	exit                   int
	output                 limitedOutput
}
type limitedOutput struct {
	sync.Mutex
	data      []byte
	truncated bool
}

func (b *limitedOutput) Write(p []byte) (int, error) {
	b.Lock()
	defer b.Unlock()
	n := min(len(p), 512*1024-len(b.data))
	b.data = append(b.data, p[:n]...)
	if n < len(p) {
		b.truncated = true
	}
	return len(p), nil
}
func (q *terminalQueue) console(in io.Reader, out io.Writer) {
	q.Lock()
	q.out = out
	q.Unlock()
	scanner := bufio.NewScanner(in)
	for scanner.Scan() {
		q.decide(strings.TrimSpace(scanner.Text()))
	}
	q.Lock()
	defer q.Unlock()
	q.out = nil
	if q.job != nil {
		q.job.stop()
	}
}
func (j *terminalJob) stop() {
	switch j.state {
	case "pending":
		j.state = "cancelled"
	case "running":
		j.state = "stopping"
		j.cancel()
	}
}
func (j *terminalJob) active() bool {
	return j.state == "pending" || j.state == "running" || j.state == "stopping"
}
func (q *terminalQueue) decide(answer string) {
	q.Lock()
	defer q.Unlock()
	j := q.job
	if j == nil || !j.active() {
		return
	}
	if answer == "" || strings.EqualFold(answer, "n") || answer == "stop" {
		j.stop()
		return
	}
	if j.state != "pending" || !strings.EqualFold(answer, "y") {
		return
	}
	if time.Since(j.started) >= time.Minute || time.Since(j.lastPoll) > 15*time.Second {
		j.stop()
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	j.state = "running"
	j.cancel = cancel
	go func() {
		defer cancel()
		cmd := localCommand(ctx, j.shell, j.line)
		cmd.Stdout = &j.output
		cmd.Stderr = &j.output
		cmd.WaitDelay = 2 * time.Second
		err := cmd.Run()
		q.Lock()
		defer q.Unlock()
		j.exit = -1
		if cmd.ProcessState != nil {
			j.exit = cmd.ProcessState.ExitCode()
		}
		switch ctx.Err() {
		case context.Canceled:
			j.state = "cancelled"
		case context.DeadlineExceeded:
			j.state = "timeout"
		default:
			j.state = "done"
			if err != nil && j.exit < 0 {
				fmt.Fprintln(&j.output, err)
			}
		}
		if q.out != nil {
			fmt.Fprintf(q.out, "\nDPass: %s (%d)\n", j.state, j.exit)
		}
	}()
}
func (q *terminalQueue) watch(j *terminalJob) {
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for range ticker.C {
		q.Lock()
		if q.job != j {
			q.Unlock()
			return
		}
		gap := time.Since(j.lastPoll)
		if gap > 15*time.Second || (j.state == "pending" && time.Since(j.started) >= time.Minute) {
			j.stop()
		}
		if gap > time.Minute && !j.active() {
			q.job = nil
			q.Unlock()
			return
		}
		q.Unlock()
	}
}
func validLine(line string) bool {
	if len(line) > 4096 || strings.TrimSpace(line) == "" || !utf8.ValidString(line) {
		return false
	}
	for _, c := range line {
		if !unicode.IsPrint(c) || unicode.Is(unicode.Cf, c) {
			return false
		}
	}
	return true
}
func (q *terminalQueue) mobile(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Action, Shell, Line, ID string
		Offset                  int
	}
	if json.NewDecoder(http.MaxBytesReader(w, r.Body, 16384)).Decode(&req) != nil {
		w.WriteHeader(400)
		return
	}
	q.Lock()
	if req.Action == "submit" {
		if q.out == nil {
			q.Unlock()
			w.WriteHeader(503)
			return
		}
		if !validLine(req.Line) || req.Offset != 0 {
			q.Unlock()
			w.WriteHeader(400)
			return
		}
		if !supportedShell(req.Shell) {
			q.Unlock()
			w.WriteHeader(422)
			return
		}
		if value, ok := quickInfo(req.Shell, req.Line); ok {
			q.Unlock()
			w.Header().Set("Cache-Control", "no-store")
			jsonOut(w, map[string]any{"id": "", "state": "done", "exit": 0,
				"bytes": []byte(value + "\n"), "more": false, "truncated": false})
			return
		}
		if q.job != nil && q.job.active() {
			q.Unlock()
			w.WriteHeader(409)
			return
		}
		now := time.Now()
		j := &terminalJob{id: rand.Text(), shell: req.Shell, line: req.Line, state: "pending", started: now, lastPoll: now, exit: -1}
		q.job = j
		fmt.Fprintf(q.out, "\nDPass | %s | %s\n%s\nRun this command? [y/N] (60s) > ", runtime.GOOS, j.shell, j.line)
		go q.watch(j)
	} else if req.Action != "read" && req.Action != "cancel" {
		q.Unlock()
		w.WriteHeader(400)
		return
	} else if q.job == nil || q.job.id != req.ID {
		q.Unlock()
		w.WriteHeader(404)
		return
	}
	j := q.job
	j.lastPoll = time.Now()
	if req.Action == "cancel" {
		j.stop()
	}
	j.output.Lock()
	if req.Offset < 0 || req.Offset > len(j.output.data) {
		j.output.Unlock()
		q.Unlock()
		w.WriteHeader(400)
		return
	}
	end := min(len(j.output.data), req.Offset+16384)
	response := map[string]any{"id": j.id, "state": j.state, "exit": j.exit,
		"bytes": append([]byte{}, j.output.data[req.Offset:end]...), "more": end < len(j.output.data),
		"truncated": j.output.truncated}
	j.output.Unlock()
	q.Unlock()
	w.Header().Set("Cache-Control", "no-store")
	jsonOut(w, response)
}

func supportedShell(name string) bool {
	if runtime.GOOS == "windows" {
		return name == "PowerShell" || name == "CMD"
	}
	return name == "Linux"
}

func localCommand(ctx context.Context, shell, line string) *exec.Cmd {
	cmd := shellCommand(ctx, shell, line)
	if home, err := os.UserHomeDir(); err == nil {
		cmd.Dir = home
	}
	return cmd
}
