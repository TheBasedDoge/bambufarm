//go:build !windows

package main

import (
	"os"
	"os/exec"
	"syscall"
)

// Only for developing the launcher on Linux or a Mac; the shipped program is Windows only.
func singleInstance() (func(), bool) { return func() {}, true }
func adopt(*os.Process)              {}
func prepare(*exec.Cmd)              {}
func processAlive(pid int) bool      { return syscall.Kill(pid, 0) == nil }
func shellOpen(string)               {}
func openBrowser(string)             {}
func messageBox(t string)            { println(t) }
func startsWithWindows() bool        { return false }
func setStartWithWindows(bool) error { return nil }
