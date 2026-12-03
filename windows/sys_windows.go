//go:build windows

package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"time"
	"unsafe"

	"golang.org/x/sys/windows/registry"
)

var (
	user32           = syscall.NewLazyDLL("user32.dll")
	kernel32         = syscall.NewLazyDLL("kernel32.dll")
	pOpenClipboard   = user32.NewProc("OpenClipboard")
	pCloseClipboard  = user32.NewProc("CloseClipboard")
	pEmptyClipboard  = user32.NewProc("EmptyClipboard")
	pSetClipboard    = user32.NewProc("SetClipboardData")
	pGetClipboard    = user32.NewProc("GetClipboardData")
	pGlobalAlloc     = kernel32.NewProc("GlobalAlloc")
	pGlobalLock      = kernel32.NewProc("GlobalLock")
	pGlobalUnlock    = kernel32.NewProc("GlobalUnlock")
	pRtlMoveMemory   = kernel32.NewProc("RtlMoveMemory")
)

const cfUnicodeText = 13

func openClip() bool {
	for i := 0; i < 20; i++ {
		if r, _, _ := pOpenClipboard.Call(0); r != 0 {
			return true
		}
		time.Sleep(25 * time.Millisecond)
	}
	return false
}

func setClipboard(s string) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	u, err := syscall.UTF16FromString(s)
	if err != nil {
		u, _ = syscall.UTF16FromString(strings.ReplaceAll(s, "\x00", ""))
	}
	if !openClip() {
		return
	}
	defer pCloseClipboard.Call()
	pEmptyClipboard.Call()
	n := uintptr(len(u) * 2)
	h, _, _ := pGlobalAlloc.Call(0x0002, n) // GMEM_MOVEABLE
	if h == 0 {
		return
	}
	p, _, _ := pGlobalLock.Call(h)
	if p == 0 {
		return
	}
	pRtlMoveMemory.Call(p, uintptr(unsafe.Pointer(&u[0])), n)
	pGlobalUnlock.Call(h)
	pSetClipboard.Call(cfUnicodeText, h)
}

func getClipboard() string {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	if !openClip() {
		return ""
	}
	defer pCloseClipboard.Call()
	h, _, _ := pGetClipboard.Call(cfUnicodeText)
	if h == 0 {
		return ""
	}
	p, _, _ := pGlobalLock.Call(h)
	if p == 0 {
		return ""
	}
	defer pGlobalUnlock.Call(h)
	var out []uint16
	for i := uintptr(0); ; i += 2 {
		ch := *(*uint16)(unsafe.Pointer(p + i))
		if ch == 0 || len(out) > 8<<20 {
			break
		}
		out = append(out, ch)
	}
	return syscall.UTF16ToString(out)
}

func hidden(cmd *exec.Cmd) *exec.Cmd {
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000}
	return cmd
}

func openWindow(url string) {
	cands := []string{
		filepath.Join(os.Getenv("ProgramFiles(x86)"), `Microsoft\Edge\Application\msedge.exe`),
		filepath.Join(os.Getenv("ProgramFiles"), `Microsoft\Edge\Application\msedge.exe`),
		filepath.Join(os.Getenv("ProgramFiles"), `Google\Chrome\Application\chrome.exe`),
		filepath.Join(os.Getenv("ProgramFiles(x86)"), `Google\Chrome\Application\chrome.exe`),
		filepath.Join(os.Getenv("LocalAppData"), `Google\Chrome\Application\chrome.exe`),
	}
	for _, b := range cands {
		if _, err := os.Stat(b); err == nil {
			exec.Command(b, "--app="+url, "--window-size=480,780").Start()
			return
		}
	}
	hidden(exec.Command("rundll32", "url.dll,FileProtocolHandler", url)).Start()
}

func openPath(p string) {
	hidden(exec.Command("rundll32", "url.dll,FileProtocolHandler", p)).Start()
}

func showInFolder(p string) {
	exec.Command("explorer", "/select,", p).Start()
}

const runKey = `Software\Microsoft\Windows\CurrentVersion\Run`

func autostartEnabled() bool {
	k, err := registry.OpenKey(registry.CURRENT_USER, runKey, registry.QUERY_VALUE)
	if err != nil {
		return false
	}
	defer k.Close()
	_, _, err = k.GetStringValue("QuickDrop")
	return err == nil
}

func setAutostart(on bool) {
	k, err := registry.OpenKey(registry.CURRENT_USER, runKey, registry.SET_VALUE)
	if err != nil {
		return
	}
	defer k.Close()
	if on {
		exe, _ := os.Executable()
		k.SetStringValue("QuickDrop", `"`+exe+`" --hidden`)
	} else {
		k.DeleteValue("QuickDrop")
	}
}

func fixFirewall() {
	exe, _ := os.Executable()
	args := `advfirewall firewall delete rule name=QuickDrop & netsh advfirewall firewall add rule name=QuickDrop dir=in action=allow program="` + exe + `" enable=yes profile=any`
	ps := `Start-Process cmd -Verb RunAs -WindowStyle Hidden -ArgumentList '/c netsh ` + strings.ReplaceAll(args, "'", "''") + `'`
	hidden(exec.Command("powershell", "-NoProfile", "-Command", ps)).Start()
}

func notify(title, msg string) {
	esc := func(s string) string {
		s = strings.NewReplacer("&", "&amp;", "<", "&lt;", ">", "&gt;", "'", "''").Replace(s)
		if len(s) > 200 {
			s = s[:200] + "..."
		}
		return s
	}
	ps := `[Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] > $null;` +
		`$x = [Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime]::New();` +
		`$x.LoadXml('<toast><visual><binding template="ToastGeneric"><text>` + esc(title) + `</text><text>` + esc(msg) + `</text></binding></visual></toast>');` +
		`[Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier('{1AC14E77-02E7-4E5D-B744-2EB1AE5198B7}\WindowsPowerShell\v1.0\powershell.exe').Show([Windows.UI.Notifications.ToastNotification]::New($x))`
	hidden(exec.Command("powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps)).Start()
}
