//go:build windows

package main

// Windows has no umask; the store lives in the user's own profile directory, whose ACL is already private.
func setPrivateUmask() {}
