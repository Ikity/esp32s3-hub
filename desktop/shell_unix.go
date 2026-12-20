//go:build !windows

package main

import (
	"context"
	"os/exec"
	"runtime"
)

func shellCommand(ctx context.Context, shell, line string) *exec.Cmd {
	path := "/bin/sh"
	if runtime.GOOS == "android" {
		path = "/system/bin/sh"
	}
	return exec.CommandContext(ctx, path, "-c", line)
}
