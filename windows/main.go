package main

import (
	"crypto/rand"
	_ "embed"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

//go:embed ui.html
var uiHTML []byte

const uiPort = 47822

type hub struct {
	mu      sync.Mutex
	clients map[chan []byte]bool
	recent  []map[string]any
}

func (h *hub) send(kind string, data any) {
	b, _ := json.Marshal(map[string]any{"kind": kind, "data": data})
	h.mu.Lock()
	for ch := range h.clients {
		select {
		case ch <- b:
		default:
		}
	}
	h.mu.Unlock()
}

func (h *hub) count() int {
	h.mu.Lock()
	defer h.mu.Unlock()
	return len(h.clients)
}

func (h *hub) addRecent(item map[string]any) {
	h.mu.Lock()
	h.recent = append([]map[string]any{item}, h.recent...)
	if len(h.recent) > 50 {
		h.recent = h.recent[:50]
	}
	h.mu.Unlock()
}

func configDir() string {
	d, err := os.UserConfigDir()
	if err != nil {
		d = "."
	}
	d = filepath.Join(d, "QuickDrop")
	os.MkdirAll(d, 0755)
	return d
}

func loadID() string {
	p := filepath.Join(configDir(), "id")
	if b, err := os.ReadFile(p); err == nil && len(b) > 0 {
		return strings.TrimSpace(string(b))
	}
	r := make([]byte, 8)
	rand.Read(r)
	id := hex.EncodeToString(r)
	os.WriteFile(p, []byte(id), 0644)
	return id
}

func main() {
	url := fmt.Sprintf("http://127.0.0.1:%d/", uiPort)
	// Single instance: if UI port is taken, just open the window.
	l, err := net.Listen("tcp4", fmt.Sprintf("127.0.0.1:%d", uiPort))
	if err != nil {
		openWindow(url)
		return
	}

	host, _ := os.Hostname()
	home, _ := os.UserHomeDir()
	saveDir := filepath.Join(home, "Downloads", "QuickDrop")
	if v := os.Getenv("QD_SAVEDIR"); v != "" {
		saveDir = v
	}
	h := &hub{clients: map[chan []byte]bool{}}
	c := &Core{ID: loadID(), Name: host, OS: "windows", SaveDir: saveDir}
	c.OnDevices = func(d []Device) { h.send("devices", d) }
	c.OnProgress = func(dir, name string, done, total int64, speed float64) {
		h.send("progress", map[string]any{"dir": dir, "name": name, "done": done, "total": total, "speed": speed})
	}
	c.OnFile = func(path, from string, size int64) {
		item := map[string]any{"type": "file", "name": filepath.Base(path), "path": path, "from": from, "size": size, "time": time.Now().Format("15:04")}
		h.addRecent(item)
		h.send("received", item)
		if h.count() == 0 {
			openWindow(url)
		}
	}
	c.OnText = func(text, from string) {
		setClipboard(text)
		item := map[string]any{"type": "text", "text": text, "from": from, "time": time.Now().Format("15:04")}
		h.addRecent(item)
		h.send("received", item)
		notify("QuickDrop", "Text copied from "+from)
	}
	if err := c.Start(); err != nil {
		fmt.Println("start error:", err)
		notify("QuickDrop", "Could not start: "+err.Error())
		return
	}

	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Write(uiHTML)
	})
	mux.HandleFunc("/state", func(w http.ResponseWriter, r *http.Request) {
		h.mu.Lock()
		rec := h.recent
		h.mu.Unlock()
		json.NewEncoder(w).Encode(map[string]any{"name": c.Name, "devices": c.Devices(), "recent": rec, "saveDir": c.SaveDir, "autostart": autostartEnabled()})
	})
	mux.HandleFunc("/events", func(w http.ResponseWriter, r *http.Request) {
		fl, ok := w.(http.Flusher)
		if !ok {
			return
		}
		w.Header().Set("Content-Type", "text/event-stream")
		w.Header().Set("Cache-Control", "no-cache")
		ch := make(chan []byte, 64)
		h.mu.Lock()
		h.clients[ch] = true
		h.mu.Unlock()
		defer func() { h.mu.Lock(); delete(h.clients, ch); h.mu.Unlock() }()
		fmt.Fprintf(w, ": hi\n\n")
		fl.Flush()
		tick := time.NewTicker(15 * time.Second)
		defer tick.Stop()
		for {
			select {
			case b := <-ch:
				fmt.Fprintf(w, "data: %s\n\n", b)
				fl.Flush()
			case <-tick.C:
				fmt.Fprintf(w, ": ping\n\n")
				fl.Flush()
			case <-r.Context().Done():
				return
			}
		}
	})
	// Raw body upload of one file: /send?to=ID&name=..&size=..
	mux.HandleFunc("/send", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "POST" {
			http.Error(w, "POST", 405)
			return
		}
		to := r.URL.Query().Get("to")
		name := r.URL.Query().Get("name")
		size, err := strconv.ParseInt(r.URL.Query().Get("size"), 10, 64)
		if err != nil {
			http.Error(w, "bad size", 400)
			return
		}
		s, err := c.Dial(to)
		if err != nil {
			http.Error(w, err.Error(), 502)
			return
		}
		if err := s.File(name, size, r.Body); err != nil {
			s.conn.Close()
			h.send("progress", map[string]any{"dir": "out-fail", "name": name})
			http.Error(w, err.Error(), 502)
			return
		}
		if err := s.Close(); err != nil {
			http.Error(w, err.Error(), 502)
			return
		}
		w.Write([]byte("ok"))
	})
	mux.HandleFunc("/text", func(w http.ResponseWriter, r *http.Request) {
		to := r.URL.Query().Get("to")
		b, _ := io.ReadAll(io.LimitReader(r.Body, 16<<20))
		s, err := c.Dial(to)
		if err == nil {
			err = s.Text(string(b))
			if err == nil {
				err = s.Close()
			} else {
				s.conn.Close()
			}
		}
		if err != nil {
			http.Error(w, err.Error(), 502)
			return
		}
		w.Write([]byte("ok"))
	})
	mux.HandleFunc("/copy", func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(io.LimitReader(r.Body, 16<<20))
		setClipboard(string(b))
		w.Write([]byte("ok"))
	})
	mux.HandleFunc("/clipboard", func(w http.ResponseWriter, r *http.Request) {
		w.Write([]byte(getClipboard()))
	})
	mux.HandleFunc("/openfolder", func(w http.ResponseWriter, r *http.Request) {
		os.MkdirAll(c.SaveDir, 0755)
		if p := r.URL.Query().Get("select"); p != "" {
			showInFolder(p)
		} else {
			openPath(c.SaveDir)
		}
		w.Write([]byte("ok"))
	})
	mux.HandleFunc("/open", func(w http.ResponseWriter, r *http.Request) {
		p := r.URL.Query().Get("path")
		if strings.HasPrefix(filepath.Clean(p), filepath.Clean(c.SaveDir)) {
			openPath(p)
		}
		w.Write([]byte("ok"))
	})
	mux.HandleFunc("/autostart", func(w http.ResponseWriter, r *http.Request) {
		setAutostart(r.URL.Query().Get("on") == "1")
		w.Write([]byte("ok"))
	})
	mux.HandleFunc("/firewall", func(w http.ResponseWriter, r *http.Request) {
		fixFirewall()
		w.Write([]byte("ok"))
	})
	mux.HandleFunc("/quit", func(w http.ResponseWriter, r *http.Request) {
		w.Write([]byte("bye"))
		go func() { time.Sleep(300 * time.Millisecond); os.Exit(0) }()
	})

	srv := &http.Server{Handler: guard(mux)}
	if os.Getenv("QD_NOWINDOW") == "" && !hasArg("--hidden") {
		go func() { time.Sleep(200 * time.Millisecond); openWindow(url) }()
	}
	srv.Serve(l)
}

// guard blocks requests from other websites (DNS rebinding / CSRF).
func guard(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hostOK := r.Host == fmt.Sprintf("127.0.0.1:%d", uiPort) || r.Host == fmt.Sprintf("localhost:%d", uiPort)
		o := r.Header.Get("Origin")
		originOK := o == "" || o == fmt.Sprintf("http://127.0.0.1:%d", uiPort) || o == fmt.Sprintf("http://localhost:%d", uiPort)
		if !hostOK || !originOK {
			http.Error(w, "forbidden", 403)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func hasArg(a string) bool {
	for _, x := range os.Args[1:] {
		if x == a {
			return true
		}
	}
	return false
}
