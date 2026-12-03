//go:build !windows

package main

import "fmt"

var clip string

func setClipboard(s string)     { clip = s; fmt.Println("[clipboard]", s) }
func getClipboard() string      { return clip }
func openWindow(url string)     { fmt.Println("[open]", url) }
func openPath(p string)         {}
func showInFolder(p string)     {}
func autostartEnabled() bool    { return false }
func setAutostart(on bool)      {}
func fixFirewall()              {}
func notify(title, msg string)  { fmt.Println("[notify]", title, msg) }
