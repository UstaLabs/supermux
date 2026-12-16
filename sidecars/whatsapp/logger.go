package main

import (
	"fmt"
	"os"
	"strings"
	"time"

	waLog "go.mau.fi/whatsmeow/util/log"
)

// stderrLogger is whatsmeow's logger, aimed at stderr: stdout is the protocol channel and must carry
// nothing but protocol lines. The broker keeps stderr in its own log.
type stderrLogger struct {
	mod string
	min int
}

var levels = map[string]int{"DEBUG": 0, "INFO": 1, "WARN": 2, "ERROR": 3}

func newStderrLogger(module, level string) waLog.Logger {
	l, ok := levels[strings.ToUpper(level)]
	if !ok {
		l = 2
	}
	return &stderrLogger{mod: module, min: l}
}

func (l *stderrLogger) out(level string, n int, msg string, args []any) {
	if n < l.min {
		return
	}
	fmt.Fprintf(os.Stderr, "%s [%s %s] %s\n", time.Now().Format("15:04:05.000"), l.mod, level, fmt.Sprintf(msg, args...))
}

func (l *stderrLogger) Errorf(msg string, args ...any) { l.out("ERROR", 3, msg, args) }
func (l *stderrLogger) Warnf(msg string, args ...any)  { l.out("WARN", 2, msg, args) }
func (l *stderrLogger) Infof(msg string, args ...any)  { l.out("INFO", 1, msg, args) }
func (l *stderrLogger) Debugf(msg string, args ...any) { l.out("DEBUG", 0, msg, args) }
func (l *stderrLogger) Sub(module string) waLog.Logger {
	return &stderrLogger{mod: l.mod + "/" + module, min: l.min}
}
