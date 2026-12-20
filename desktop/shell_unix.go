//go:build !windows

package main

import (
	"context"
	"golang.org/x/sys/unix"
	"os"
	"os/exec"
	"runtime"
	"time"
)

func systemUptime() string {
	var info unix.Sysinfo_t
	if unix.Sysinfo(&info) != nil {
		return "Время работы недоступно"
	}
	return uptimeText(time.Duration(info.Uptime) * time.Second)
}
func homeSpace() (uint64, uint64, error) {
	home, err := os.UserHomeDir()
	if err != nil {
		return 0, 0, err
	}
	var info unix.Statfs_t
	if err = unix.Statfs(home, &info); err != nil {
		return 0, 0, err
	}
	return info.Bavail * uint64(info.Bsize), info.Blocks * uint64(info.Bsize), nil
}

func shellCommand(ctx context.Context, shell, line string) *exec.Cmd {
	path := "/bin/sh"
	if runtime.GOOS == "android" {
		path = "/system/bin/sh"
	}
	return exec.CommandContext(ctx, path, "-c", line)
}
