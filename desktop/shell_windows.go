package main

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"syscall"

	"golang.org/x/sys/windows"
)

func systemUptime() string { return uptimeText(windows.DurationSinceBoot()) }

func homeSpace() (free, total uint64, err error) {
	home, err := os.UserHomeDir()
	if err != nil {
		return 0, 0, err
	}
	path, err := windows.UTF16PtrFromString(home)
	if err != nil {
		return 0, 0, err
	}
	err = windows.GetDiskFreeSpaceEx(path, &free, &total, nil)
	return
}

func shellCommand(ctx context.Context, shell, line string) *exec.Cmd {
	system, err := windows.GetSystemDirectory()
	if err != nil {
		return exec.CommandContext(ctx, "")
	}
	if shell == "CMD" {
		cmd := exec.CommandContext(ctx, filepath.Join(system, "cmd.exe"))
		// cmd.exe parses its own command string, not CommandLineToArgvW.
		cmd.SysProcAttr = &syscall.SysProcAttr{CmdLine: `cmd.exe /d /s /c "chcp 65001 >nul & ` + line + `"`}
		return cmd
	}
	return exec.CommandContext(ctx, filepath.Join(system, `WindowsPowerShell\v1.0\powershell.exe`),
		"-NoLogo", "-NoProfile", "-NonInteractive", "-Command",
		"[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; "+line)
}
