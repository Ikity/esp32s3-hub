package main

import (
	"fmt"
	"runtime"
	"time"
)

// These fixed queries return values directly. No arguments, program paths
// or shell text are passed to an interpreter.
func quickInfo(shell, line string) (string, bool) {
	switch line {
	case ":time":
		return time.Now().Format(time.RFC1123), true
	case ":uptime":
		return systemUptime(), true
	case ":space":
		free, total, err := homeSpace()
		if err != nil {
			return "Размер диска недоступен", true
		}
		return fmt.Sprintf("Домашний диск: свободно %.2f из %.2f ГиБ", float64(free)/(1<<30), float64(total)/(1<<30)), true
	case ":cpu":
		return fmt.Sprintf("Логических процессоров: %d", runtime.NumCPU()), true
	}
	switch shell + ":" + line {
	case "PowerShell:Get-Date", "CMD:echo %DATE% %TIME%", "Linux:date":
		return time.Now().Format(time.RFC1123), true
	case "Linux:uptime":
		return systemUptime(), true
	}
	return "", false
}

func uptimeText(d time.Duration) string {
	return fmt.Sprintf("Время работы: %d дн. %02d:%02d:%02d", d/(24*time.Hour), d/time.Hour%24, d/time.Minute%60, d/time.Second%60)
}
