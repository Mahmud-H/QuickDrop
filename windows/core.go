package main

import (
	"bufio"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

const (
	udpPort = 47820
	tcpPort = 47821
	bufSize = 1 << 20
)

type Device struct {
	ID   string    `json:"id"`
	Name string    `json:"name"`
	OS   string    `json:"os"`
	IP   string    `json:"ip"`
	Port int       `json:"port"`
	Seen time.Time `json:"-"`
}

type announce struct {
	A string `json:"a"`
	ID string `json:"id"`
	N  string `json:"n"`
	P  int    `json:"p"`
	O  string `json:"o"`
	R  bool   `json:"r,omitempty"` // reply, don't answer back
}

type header struct {
	T    string `json:"t"` // file | text
	N    string `json:"n,omitempty"`
	S    int64  `json:"s"`
	From string `json:"from,omitempty"`
}

type Core struct {
	ID, Name, OS string
	SaveDir      string

	mu      sync.Mutex
	devices map[string]*Device
	udp     *net.UDPConn

	OnDevices  func([]Device)
	OnProgress func(dir, name string, done, total int64, speed float64)
	OnFile     func(path, from string, size int64)
	OnText     func(text, from string)
}

func (c *Core) Start() error {
	c.devices = map[string]*Device{}
	ua, _ := net.ResolveUDPAddr("udp4", fmt.Sprintf(":%d", udpPort))
	u, err := net.ListenUDP("udp4", ua)
	if err != nil {
		return err
	}
	c.udp = u
	ln, err := net.Listen("tcp4", fmt.Sprintf(":%d", tcpPort))
	if err != nil {
		return err
	}
	go c.udpLoop()
	go c.announceLoop()
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				continue
			}
			go c.handleConn(conn)
		}
	}()
	return nil
}

func (c *Core) announcePacket(reply bool) []byte {
	b, _ := json.Marshal(announce{A: "qdrop", ID: c.ID, N: c.Name, P: tcpPort, O: c.OS, R: reply})
	return b
}

func broadcastAddrs() []net.IP {
	out := []net.IP{net.IPv4bcast}
	ifs, _ := net.Interfaces()
	for _, ifc := range ifs {
		if ifc.Flags&net.FlagUp == 0 || ifc.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, _ := ifc.Addrs()
		for _, a := range addrs {
			ipn, ok := a.(*net.IPNet)
			if !ok {
				continue
			}
			ip4 := ipn.IP.To4()
			if ip4 == nil || len(ipn.Mask) != 4 {
				continue
			}
			b := make(net.IP, 4)
			for i := 0; i < 4; i++ {
				b[i] = ip4[i] | ^ipn.Mask[i]
			}
			out = append(out, b)
		}
	}
	return out
}

func (c *Core) announceLoop() {
	t := 0
	for {
		pkt := c.announcePacket(false)
		for _, ip := range broadcastAddrs() {
			c.udp.WriteToUDP(pkt, &net.UDPAddr{IP: ip, Port: udpPort})
		}
		c.prune()
		t++
		if t < 5 {
			time.Sleep(700 * time.Millisecond)
		} else {
			time.Sleep(2 * time.Second)
		}
	}
}

func (c *Core) prune() {
	c.mu.Lock()
	changed := false
	for id, d := range c.devices {
		if time.Since(d.Seen) > 9*time.Second {
			delete(c.devices, id)
			changed = true
		}
	}
	c.mu.Unlock()
	if changed {
		c.emitDevices()
	}
}

func (c *Core) udpLoop() {
	buf := make([]byte, 2048)
	for {
		n, from, err := c.udp.ReadFromUDP(buf)
		if err != nil {
			continue
		}
		var a announce
		if json.Unmarshal(buf[:n], &a) != nil || a.A != "qdrop" || a.ID == c.ID || a.ID == "" {
			continue
		}
		c.mu.Lock()
		d, ok := c.devices[a.ID]
		isNew := !ok || d.IP != from.IP.String()
		if !ok {
			d = &Device{ID: a.ID}
			c.devices[a.ID] = d
		}
		d.Name, d.OS, d.IP, d.Port, d.Seen = a.N, a.O, from.IP.String(), a.P, time.Now()
		c.mu.Unlock()
		if isNew {
			if !a.R {
				c.udp.WriteToUDP(c.announcePacket(true), &net.UDPAddr{IP: from.IP, Port: udpPort})
			}
			c.emitDevices()
		}
	}
}

func (c *Core) Devices() []Device {
	c.mu.Lock()
	defer c.mu.Unlock()
	out := []Device{}
	for _, d := range c.devices {
		out = append(out, *d)
	}
	return out
}

func (c *Core) Device(id string) (Device, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	d, ok := c.devices[id]
	if !ok {
		return Device{}, false
	}
	return *d, true
}

func (c *Core) emitDevices() {
	if c.OnDevices != nil {
		c.OnDevices(c.Devices())
	}
}

// ---------- receiving ----------

func tune(conn net.Conn) {
	if tc, ok := conn.(*net.TCPConn); ok {
		tc.SetNoDelay(true)
		tc.SetReadBuffer(4 << 20)
		tc.SetWriteBuffer(4 << 20)
	}
}

func safeName(n string) string {
	n = filepath.Base(strings.ReplaceAll(n, "\\", "/"))
	for _, ch := range []string{"<", ">", ":", "\"", "/", "\\", "|", "?", "*"} {
		n = strings.ReplaceAll(n, ch, "_")
	}
	n = strings.TrimSpace(n)
	if n == "" || n == "." || n == ".." {
		n = "file"
	}
	return n
}

func uniquePath(dir, name string) string {
	p := filepath.Join(dir, name)
	if _, err := os.Stat(p); errors.Is(err, os.ErrNotExist) {
		return p
	}
	ext := filepath.Ext(name)
	base := strings.TrimSuffix(name, ext)
	for i := 1; ; i++ {
		p = filepath.Join(dir, fmt.Sprintf("%s (%d)%s", base, i, ext))
		if _, err := os.Stat(p); errors.Is(err, os.ErrNotExist) {
			return p
		}
	}
}

func (c *Core) handleConn(conn net.Conn) {
	defer conn.Close()
	tune(conn)
	r := bufio.NewReaderSize(conn, bufSize)
	buf := make([]byte, bufSize)
	for {
		var hl uint32
		if err := binary.Read(r, binary.BigEndian, &hl); err != nil {
			break // EOF: sender finished
		}
		if hl == 0 || hl > 64*1024 {
			return
		}
		hb := make([]byte, hl)
		if _, err := io.ReadFull(r, hb); err != nil {
			return
		}
		var h header
		if json.Unmarshal(hb, &h) != nil || h.S < 0 {
			return
		}
		switch h.T {
		case "text":
			if h.S > 16<<20 {
				return
			}
			tb := make([]byte, h.S)
			if _, err := io.ReadFull(r, tb); err != nil {
				return
			}
			if c.OnText != nil {
				c.OnText(string(tb), h.From)
			}
		case "file":
			os.MkdirAll(c.SaveDir, 0755)
			name := safeName(h.N)
			path := uniquePath(c.SaveDir, name)
			part := path + ".part"
			f, err := os.Create(part)
			if err != nil {
				return
			}
			var done int64
			start := time.Now()
			last := time.Time{}
			ok := true
			for done < h.S {
				want := int64(len(buf))
				if h.S-done < want {
					want = h.S - done
				}
				n, err := r.Read(buf[:want])
				if n > 0 {
					if _, werr := f.Write(buf[:n]); werr != nil {
						ok = false
						break
					}
					done += int64(n)
					if time.Since(last) > 200*time.Millisecond && c.OnProgress != nil {
						last = time.Now()
						c.OnProgress("in", name, done, h.S, float64(done)/time.Since(start).Seconds())
					}
				}
				if err != nil {
					ok = false
					break
				}
			}
			f.Close()
			if !ok {
				os.Remove(part)
				if c.OnProgress != nil {
					c.OnProgress("in-fail", name, done, h.S, 0)
				}
				return
			}
			os.Rename(part, path)
			if c.OnProgress != nil {
				c.OnProgress("in", name, h.S, h.S, float64(h.S)/time.Since(start).Seconds())
			}
			if c.OnFile != nil {
				c.OnFile(path, h.From, h.S)
			}
		default:
			return
		}
	}
	conn.Write([]byte{1}) // ack
}

// ---------- sending ----------

type Sender struct {
	c    *Core
	conn net.Conn
	w    *bufio.Writer
}

func (c *Core) Dial(id string) (*Sender, error) {
	d, ok := c.Device(id)
	if !ok {
		return nil, errors.New("device not found")
	}
	conn, err := net.DialTimeout("tcp4", fmt.Sprintf("%s:%d", d.IP, d.Port), 5*time.Second)
	if err != nil {
		return nil, err
	}
	tune(conn)
	return &Sender{c: c, conn: conn, w: bufio.NewWriterSize(conn, bufSize)}, nil
}

func (s *Sender) writeHeader(h header) error {
	h.From = s.c.Name
	hb, _ := json.Marshal(h)
	if err := binary.Write(s.w, binary.BigEndian, uint32(len(hb))); err != nil {
		return err
	}
	_, err := s.w.Write(hb)
	return err
}

func (s *Sender) Text(t string) error {
	if err := s.writeHeader(header{T: "text", S: int64(len(t))}); err != nil {
		return err
	}
	_, err := s.w.WriteString(t)
	return err
}

func (s *Sender) File(name string, size int64, src io.Reader) error {
	if err := s.writeHeader(header{T: "file", N: name, S: size}); err != nil {
		return err
	}
	buf := make([]byte, bufSize)
	var done int64
	start := time.Now()
	last := time.Time{}
	for done < size {
		want := int64(len(buf))
		if size-done < want {
			want = size - done
		}
		n, err := src.Read(buf[:want])
		if n > 0 {
			if _, werr := s.w.Write(buf[:n]); werr != nil {
				return werr
			}
			done += int64(n)
			if time.Since(last) > 200*time.Millisecond && s.c.OnProgress != nil {
				last = time.Now()
				s.c.OnProgress("out", name, done, size, float64(done)/time.Since(start).Seconds())
			}
		}
		if err == io.EOF && done < size {
			return errors.New("source ended early")
		}
		if err != nil && err != io.EOF {
			return err
		}
	}
	if s.c.OnProgress != nil {
		s.c.OnProgress("out", name, size, size, float64(size)/time.Since(start).Seconds())
	}
	return nil
}

// Close flushes, signals end and waits for the receiver's ack.
func (s *Sender) Close() error {
	defer s.conn.Close()
	if err := s.w.Flush(); err != nil {
		return err
	}
	if tc, ok := s.conn.(*net.TCPConn); ok {
		tc.CloseWrite()
	}
	s.conn.SetReadDeadline(time.Now().Add(60 * time.Second))
	b := make([]byte, 1)
	if _, err := io.ReadFull(s.conn, b); err != nil {
		return errors.New("receiver did not confirm")
	}
	return nil
}
