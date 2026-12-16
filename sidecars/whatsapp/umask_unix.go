//go:build !windows

package main

import "syscall"

func setPrivateUmask() { syscall.Umask(0o077) }
