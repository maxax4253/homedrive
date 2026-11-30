//go:build !windows

package main

// hideFile: names starting with a dot are already hidden here.
func hideFile(string) {}
