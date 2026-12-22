package main

// ---- media tunnel to relays (0.7.1) ----
//
// People in Iran often can't reach a relay abroad, while the relay can always reach this server
// (that's how it shows Online). So the relay keeps a few spare connections open to this server
// (/api/relay/tunnel); when a phone here needs the relay's TURN, one of them is used: this server
// says "go", the relay connects it to its own coturn, and the bytes flow through.
//
// Who uses it:
//   - phones here calling someone behind a relay: their TURN-over-TCP goes to this server's app
//     port; the first byte tells TURN (STUN framing) from HTTP/TLS, and the call they asked
//     /api/ice about tells which relay.
//   - the group-call server (SFU), for people behind a relay: a loopback port per relay.
// Calls still meet on the relay, so people abroad never see this server's address.

import (
	"bufio"
	"crypto/subtle"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	tunnelIdle  = 4 // spare connections each relay keeps open
	tunnelGo    = 0x01
	tunnelAlive = 0x00
)

type tunnelPool struct {
	mu   sync.Mutex
	idle []net.Conn
}

func (p *tunnelPool) take() net.Conn {
	p.mu.Lock()
	defer p.mu.Unlock()
	if n := len(p.idle); n > 0 {
		c := p.idle[n-1]
		p.idle = p.idle[:n-1]
		return c
	}
	return nil
}

func (p *tunnelPool) put(c net.Conn) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	if len(p.idle) >= 32 {
		return false
	}
	p.idle = append(p.idle, c)
	return true
}

func (p *tunnelPool) size() int {
	p.mu.Lock()
	defer p.mu.Unlock()
	return len(p.idle)
}

var (
	tunnelsMu sync.Mutex
	tunnels   = map[string]*tunnelPool{}
	loopMu    sync.Mutex
	loopPorts = map[string]int{} // relay id -> 127.0.0.1 port for the SFU
	turnRoute sync.Map           // client IP -> turnRouteEntry
	pingOnce  sync.Once
)

type turnRouteEntry struct {
	relay string
	until time.Time
}

func poolFor(id string) *tunnelPool {
	tunnelsMu.Lock()
	defer tunnelsMu.Unlock()
	p := tunnels[id]
	if p == nil {
		p = &tunnelPool{}
		tunnels[id] = p
	}
	return p
}

// tunnelReady: the relay has spare connections waiting (it runs 0.7.1 or newer).
func tunnelReady(id string) bool {
	tunnelsMu.Lock()
	p := tunnels[id]
	tunnelsMu.Unlock()
	return p != nil && p.size() > 0
}

// pingTunnels keeps idle tunnels alive through NATs and drops dead ones.
func pingTunnels() {
	for {
		time.Sleep(25 * time.Second)
		tunnelsMu.Lock()
		pools := make([]*tunnelPool, 0, len(tunnels))
		for _, p := range tunnels {
			pools = append(pools, p)
		}
		tunnelsMu.Unlock()
		for _, p := range pools {
			var all []net.Conn
			for c := p.take(); c != nil; c = p.take() {
				all = append(all, c)
			}
			for _, c := range all {
				_ = c.SetWriteDeadline(time.Now().Add(5 * time.Second))
				if _, err := c.Write([]byte{tunnelAlive}); err != nil || !p.put(c) {
					c.Close()
					continue
				}
				_ = c.SetWriteDeadline(time.Time{})
			}
		}
	}
}

// GET /api/relay/tunnel?id=&key= from a relay: the connection is parked until it's needed.
func handleRelayTunnel(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	rl := relayByID(q.Get("id"))
	if rl == nil || subtle.ConstantTimeCompare([]byte(rl.Key), []byte(q.Get("key"))) != 1 {
		fail(w, 403, "unknown_relay")
		return
	}
	hj, ok := w.(http.Hijacker)
	if !ok {
		fail(w, 500, "no_hijack")
		return
	}
	conn, buf, err := hj.Hijack()
	if err != nil {
		return
	}
	_, _ = buf.WriteString("HTTP/1.1 101 Switching Protocols\r\nUpgrade: callmeow-tunnel\r\nConnection: Upgrade\r\n\r\n")
	if buf.Flush() != nil {
		conn.Close()
		return
	}
	_ = conn.SetDeadline(time.Time{})
	pingOnce.Do(func() { go pingTunnels() })
	if !poolFor(rl.ID).put(conn) {
		conn.Close() // plenty parked already
	}
}

// dialRelayTURN gets a byte stream to relay id's coturn (TCP).
func dialRelayTURN(id string) (net.Conn, error) {
	p := poolFor(id)
	deadline := time.Now().Add(8 * time.Second)
	for time.Now().Before(deadline) {
		c := p.take()
		if c == nil {
			time.Sleep(100 * time.Millisecond) // the relay opens a new one right after each use
			continue
		}
		_ = c.SetWriteDeadline(time.Now().Add(5 * time.Second))
		if _, err := c.Write([]byte{tunnelGo}); err != nil {
			c.Close()
			continue
		}
		_ = c.SetWriteDeadline(time.Time{})
		return c, nil
	}
	return nil, errors.New("relay has no tunnel open (update the relay to 0.7.1+)")
}

func pipeBoth(a, b net.Conn) {
	done := make(chan struct{}, 2)
	cp := func(dst, src net.Conn) {
		_, _ = io.Copy(dst, src)
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
		done <- struct{}{}
	}
	go cp(a, b)
	go cp(b, a)
	<-done
	select {
	case <-done:
	case <-time.After(30 * time.Second):
	}
	a.Close()
	b.Close()
}

// noteTurnRoute: this phone (by IP) is about to call someone behind relay id.
func noteTurnRoute(ip, relay string) {
	turnRoute.Store(ip, turnRouteEntry{relay: relay, until: time.Now().Add(15 * time.Minute)})
}

func routeFor(ip string) string {
	if v, ok := turnRoute.Load(ip); ok {
		e := v.(turnRouteEntry)
		if time.Now().Before(e.until) {
			return e.relay
		}
		turnRoute.Delete(ip)
	}
	// only one relay with a tunnel: it can only be that one
	tunnelsMu.Lock()
	defer tunnelsMu.Unlock()
	only := ""
	for id, p := range tunnels {
		if p.size() > 0 {
			if only != "" {
				return ""
			}
			only = id
		}
	}
	return only
}

// ---- the app port: TURN or HTTP? ----

type sniffListener struct {
	net.Listener
	conns chan net.Conn
	errs  chan error
}

func newSniffListener(ln net.Listener) *sniffListener {
	s := &sniffListener{Listener: ln, conns: make(chan net.Conn, 64), errs: make(chan error, 1)}
	go s.loop()
	return s
}

func (s *sniffListener) loop() {
	for {
		c, err := s.Listener.Accept()
		if err != nil {
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				time.Sleep(50 * time.Millisecond)
				continue
			}
			s.errs <- err
			return
		}
		go s.sniff(c)
	}
}

func (s *sniffListener) sniff(c net.Conn) {
	_ = c.SetReadDeadline(time.Now().Add(15 * time.Second))
	br := bufio.NewReaderSize(c, 4096)
	first, err := br.Peek(1)
	_ = c.SetReadDeadline(time.Time{})
	if err != nil {
		c.Close()
		return
	}
	pc := &peekedConn{Conn: c, r: br}
	if first[0] <= 0x01 { // STUN/TURN message types start with two zero bits
		go handleTurnConn(pc)
		return
	}
	s.conns <- pc
}

func (s *sniffListener) Accept() (net.Conn, error) {
	select {
	case c := <-s.conns:
		return c, nil
	case err := <-s.errs:
		return nil, err
	}
}

type peekedConn struct {
	net.Conn
	r *bufio.Reader
}

func (p *peekedConn) Read(b []byte) (int, error) { return p.r.Read(b) }

func (p *peekedConn) CloseWrite() error {
	if cw, ok := p.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return nil
}

func handleTurnConn(c net.Conn) {
	id := routeFor(ipOnly(c.RemoteAddr().String()))
	if id == "" {
		c.Close()
		return
	}
	up, err := dialRelayTURN(id)
	if err != nil {
		log.Printf("turn via relay %s: %v", id, err)
		c.Close()
		return
	}
	pipeBoth(c, up)
}

// loopbackTURN is a 127.0.0.1 port that leads to relay id's coturn (for the SFU's own TURN client).
func loopbackTURN(id string) (int, error) {
	loopMu.Lock()
	defer loopMu.Unlock()
	if p, ok := loopPorts[id]; ok {
		return p, nil
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	port := ln.Addr().(*net.TCPAddr).Port
	loopPorts[id] = port
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				up, err := dialRelayTURN(id)
				if err != nil {
					c.Close()
					return
				}
				pipeBoth(c, up)
			}()
		}
	}()
	return port, nil
}

// ---- relay side ----

// relayTunnels keeps tunnelIdle spare connections open to the main server.
func relayTunnels(rc RelayConfig) {
	sem := make(chan struct{}, tunnelIdle)
	for {
		sem <- struct{}{}
		go func() {
			defer func() { <-sem }()
			if err := relayTunnelOnce(rc); err != nil {
				time.Sleep(5 * time.Second)
			}
		}()
	}
}

// relayTunnelOnce opens one tunnel, waits for "go", then hands it to coturn (returns once handed over).
func relayTunnelOnce(rc RelayConfig) error {
	up, err := rc.dialUpstream()
	if err != nil {
		return err
	}
	host := rc.SNI
	if host == "" {
		host = rc.Upstream
	}
	req := "GET /api/relay/tunnel?id=" + rc.ID + "&key=" + rc.Key + " HTTP/1.1\r\nHost: " + host +
		"\r\nConnection: Upgrade\r\nUpgrade: callmeow-tunnel\r\n\r\n"
	_ = up.SetDeadline(time.Now().Add(15 * time.Second))
	if _, err := up.Write([]byte(req)); err != nil {
		up.Close()
		return err
	}
	br := bufio.NewReader(up)
	resp, err := http.ReadResponse(br, nil)
	if err != nil {
		up.Close()
		return err
	}
	if resp.StatusCode != 101 {
		up.Close()
		if resp.StatusCode == 404 {
			time.Sleep(5 * time.Minute) // main server is older than 0.7.1
		}
		return errors.New("tunnel refused: " + resp.Status)
	}
	// wait for "go"; the main server pings every 25 s while we're idle
	for {
		_ = up.SetReadDeadline(time.Now().Add(90 * time.Second))
		b, err := br.ReadByte()
		if err != nil {
			up.Close()
			return err
		}
		if b == tunnelGo {
			break
		}
	}
	_ = up.SetDeadline(time.Time{})
	turn, err := net.DialTimeout("tcp", "127.0.0.1:"+strconv.Itoa(rc.TurnPort), 5*time.Second)
	if err != nil {
		up.Close()
		return err
	}
	go pipeBoth(turn, &peekedConn{Conn: up, r: br})
	return nil
}

func (c Config) appPort() int {
	if _, p, err := net.SplitHostPort(c.Listen); err == nil {
		if n, _ := strconv.Atoi(p); n > 0 {
			return n
		}
	}
	return 8443
}

// turnURLHost: host:port phones here use for TURN through a relay (this server's app port).
func turnURLHost(c Config) string {
	host := c.Domain
	if host == "" {
		host = c.PublicIP
	}
	return net.JoinHostPort(strings.Trim(host, "[]"), strconv.Itoa(c.appPort()))
}
