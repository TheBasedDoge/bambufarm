//go:build !windows

package main

func runTray(f *farm) { <-f.quitCh }
