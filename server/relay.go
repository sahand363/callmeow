package main

// ---- relays (0.6.0) ----
//
// A relay is a small server in another country that people abroad connect to instead of
// this one. It only passes bytes through (app port) and runs its own coturn with our TURN
// secret, so a user behind a relay never sees this server's address:
//
//   - the panel adds a relay by its IP and gets a token; `relay.sh TOKEN` installs it
//   - the relay says hello every minute (its ports, version); requests arriving from a
//     relay's IP are "via relay"
//   - via relay: /api/ice hands out the relay's TURN only, relay-only; call signals sent to
//     that user lose every ICE candidate that isn't on the relay; the panel isn't reachable
//   - a direct user calling someone who is via a relay also gets the relay's TURN, so both
//     sides meet on the relay and neither learns the other's or this server's address

import (
	"bufio"
	"bytes"
	"context"
	"crypto/subtle"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

type Relay struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	IP        string `json:"ip"`         // the address users are given (as typed in the panel)
	Key       string `json:"key"`        // proves the hello comes from this relay
	Port      int    `json:"port"`       // app port on the relay, reported by its hello
	TurnPort  int    `json:"turn_port"`  // coturn on the relay, reported by its hello
	SourceIP  string `json:"source_ip"`  // where its connections to us come from (may differ from IP behind NAT)
	CreatedAt int64  `json:"created_at"` // unix ms
}

// what relays told us lately, kept in memory only
var relaySeen sync.Map // id -> relayStatus

type relayStatus struct {
	At      int64
	Version string
}

func ipOnly(addr string) string {
	if h, _, err := net.SplitHostPort(addr); err == nil {
		return h
	}
	return strings.Trim(addr, "[]")
}

// relayFor returns the relay a request came through, or nil for a direct connection.
func relayFor(r *http.Request) *Relay {
	ip := ipOnly(r.RemoteAddr)
	for _, rl := range getCfg().Relays {
		if ip != "" && (ip == rl.IP || ip == rl.SourceIP) {
			x := rl
			return &x
		}
	}
	return nil
}

func relayByID(id string) *Relay {
	for _, rl := range getCfg().Relays {
		if rl.ID == id {
			x := rl
			return &x
		}
	}
	return nil
}

// relayToken is everything relay.sh needs, base64url JSON.
type relayToken struct {
	ID         string `json:"id"`
	Key        string `json:"k"`
	Upstream   string `json:"u"`   // host:port of this server
	TLS        bool   `json:"tls"` // upstream speaks TLS
	SNI        string `json:"sni"` // domain to verify the upstream certificate against
	TurnSecret string `json:"ts"`
	RelayIP    string `json:"ip"`
}

func makeRelayToken(rl Relay) string {
	c := getCfg()
	host := c.PublicIP
	if host == "" {
		host = c.Domain
	}
	port := "8443"
	if i := strings.LastIndex(c.Listen, ":"); i >= 0 {
		port = c.Listen[i+1:]
	}
	t := relayToken{ID: rl.ID, Key: rl.Key, Upstream: net.JoinHostPort(host, port), TLS: c.CertFile != "",
		SNI: c.Domain, TurnSecret: c.TurnSecret, RelayIP: rl.IP}
	b, _ := json.Marshal(t)
	return base64.RawURLEncoding.EncodeToString(b)
}

func repoName() string {
	b, err := os.ReadFile(filepath.Join(filepath.Dir(cfgPath), "repo"))
	if s := strings.TrimSpace(string(b)); err == nil && s != "" {
		return s
	}
	return "sahand363/callmeow"
}

func relayInstallCommand(rl Relay) string {
	return fmt.Sprintf("bash <(curl -fsSL https://raw.githubusercontent.com/%s/main/relay.sh) %s", repoName(), makeRelayToken(rl))
}

var relayNameRe = regexp.MustCompile(`^[\p{L}\p{N} ._-]{0,40}$`)

// GET/POST/DELETE <panel>/api/relays
func handleAdminRelays(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodPost:
		var req struct{ IP, Name string }
		if err := readJSON(r, &req); err != nil {
			fail(w, 400, "bad_request")
			return
		}
		ip := strings.TrimSpace(req.IP)
		if net.ParseIP(ip) == nil {
			fail(w, 400, "invalid_ip")
			return
		}
		name := strings.TrimSpace(req.Name)
		if !relayNameRe.MatchString(name) {
			fail(w, 400, "invalid_name")
			return
		}
		c := getCfg()
		if ip == c.PublicIP {
			fail(w, 400, "same_as_server")
			return
		}
		for _, rl := range c.Relays {
			if rl.IP == ip {
				fail(w, 409, "relay_exists")
				return
			}
		}
		rl := Relay{ID: randHex(4), Name: name, IP: ip, Key: randHex(24), CreatedAt: now()}
		if err := updateCfg(func(c *Config) { c.Relays = append(append([]Relay{}, c.Relays...), rl) }); err != nil {
			fail(w, 500, "config")
			return
		}
	case http.MethodDelete:
		id := r.URL.Query().Get("id")
		_ = updateCfg(func(c *Config) {
			out := []Relay{}
			for _, rl := range c.Relays {
				if rl.ID != id {
					out = append(out, rl)
				}
			}
			c.Relays = out
		})
		relaySeen.Delete(id)
	}
	out := []map[string]any{}
	for _, rl := range getCfg().Relays {
		var seen int64
		ver := ""
		if s, ok := relaySeen.Load(rl.ID); ok {
			seen, ver = s.(relayStatus).At, s.(relayStatus).Version
		}
		addr := ""
		if rl.Port > 0 {
			addr = "http://" + net.JoinHostPort(rl.IP, strconv.Itoa(rl.Port))
		}
		out = append(out, map[string]any{
			"id": rl.ID, "name": rl.Name, "ip": rl.IP, "port": rl.Port, "turn_port": rl.TurnPort,
			"address": addr, "last_seen": seen, "version": ver, "online": seen > 0 && now()-seen < 3*60*1000,
			"command": relayInstallCommand(rl), "created_at": rl.CreatedAt,
		})
	}
	writeJSON(w, 200, out)
}

// POST /api/relay/hello {id, key, port, turn_port, version}, from the relay itself.
func handleRelayHello(w http.ResponseWriter, r *http.Request) {
	var req struct {
		ID       string `json:"id"`
		Key      string `json:"key"`
		Port     int    `json:"port"`
		TurnPort int    `json:"turn_port"`
		Version  string `json:"version"`
	}
	if err := readJSON(r, &req); err != nil {
		fail(w, 400, "bad_request")
		return
	}
	rl := relayByID(req.ID)
	if rl == nil || subtle.ConstantTimeCompare([]byte(rl.Key), []byte(req.Key)) != 1 {
		fail(w, 403, "unknown_relay")
		return
	}
	src := ipOnly(r.RemoteAddr)
	if rl.Port != req.Port || rl.TurnPort != req.TurnPort || rl.SourceIP != src {
		_ = updateCfg(func(c *Config) {
			rs := append([]Relay{}, c.Relays...)
			for i := range rs {
				if rs[i].ID == req.ID {
					rs[i].Port, rs[i].TurnPort, rs[i].SourceIP = req.Port, req.TurnPort, src
				}
			}
			c.Relays = rs
		})
	}
	relaySeen.Store(req.ID, relayStatus{At: now(), Version: req.Version})
	writeJSON(w, 200, map[string]any{"ok": true, "server_version": Version})
}

// ---- ICE candidate filtering for users behind a relay ----

var candLine = regexp.MustCompile(`(?m)^a=candidate:.*\r?\n`)

// allowedCandidate keeps only relay candidates on the given relay address.
func allowedCandidate(cand string, relayIP string) bool {
	f := strings.Fields(strings.TrimPrefix(strings.TrimSpace(cand), "a="))
	// candidate:<foundation> <component> <proto> <priority> <ip> <port> typ <type> ...
	if len(f) < 8 || f[6] != "typ" {
		return false
	}
	return f[7] == "relay" && f[4] == relayIP
}

// sanitizeSignal removes from a call signal every address a user behind relayIP shouldn't see.
// It returns nil when nothing is left to send (a dropped ICE candidate).
func sanitizeSignal(data any, relayIP string) any {
	d, ok := data.(map[string]any)
	if !ok {
		return data
	}
	out := make(map[string]any, len(d))
	for k, v := range d {
		out[k] = v
	}
	switch str(d["kind"]) {
	case "ice":
		if !allowedCandidate(str(d["candidate"]), relayIP) {
			return nil
		}
	case "offer", "answer":
		if sdp := str(d["sdp"]); sdp != "" {
			sdp = candLine.ReplaceAllStringFunc(sdp, func(line string) string {
				if allowedCandidate(strings.TrimSpace(line), relayIP) {
					return line
				}
				return ""
			})
			// the connection line can carry the default candidate's address
			sdp = regexp.MustCompile(`(?m)^c=IN IP4 (\S+)`).ReplaceAllStringFunc(sdp, func(line string) string {
				if strings.HasSuffix(line, " "+relayIP) {
					return line
				}
				return "c=IN IP4 0.0.0.0"
			})
			out["sdp"] = sdp
		}
	}
	return out
}

// ---- relay mode: `callmeow-server relay` on the relay machine ----

type RelayConfig struct {
	ID         string `json:"id"`
	Key        string `json:"key"`
	Upstream   string `json:"upstream"`
	TLS        bool   `json:"tls"`
	SNI        string `json:"sni"`
	Listen     string `json:"listen"`    // ":8443"
	TurnPort   int    `json:"turn_port"` // the relay's coturn
	RelayIP    string `json:"relay_ip"`
	TurnSecret string `json:"turn_secret"`
}

func decodeRelayToken(s string) (relayToken, error) {
	var t relayToken
	b, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(strings.TrimSpace(s), "="))
	if err != nil {
		return t, fmt.Errorf("token is damaged: %v", err)
	}
	if err := json.Unmarshal(b, &t); err != nil || t.ID == "" || t.Key == "" || t.Upstream == "" {
		return t, fmt.Errorf("token is damaged")
	}
	return t, nil
}

// relayInit writes the relay config from a panel token: callmeow-server relay-init TOKEN PORT TURNPORT CONFIG
func relayInit(args []string) {
	if len(args) != 4 {
		log.Fatal("usage: relay-init TOKEN PORT TURN_PORT CONFIG_PATH")
	}
	t, err := decodeRelayToken(args[0])
	if err != nil {
		log.Fatal(err)
	}
	port, _ := strconv.Atoi(args[1])
	turn, _ := strconv.Atoi(args[2])
	rc := RelayConfig{ID: t.ID, Key: t.Key, Upstream: t.Upstream, TLS: t.TLS, SNI: t.SNI, Listen: ":" + strconv.Itoa(port),
		TurnPort: turn, RelayIP: t.RelayIP, TurnSecret: t.TurnSecret}
	b, _ := json.MarshalIndent(rc, "", "  ")
	if err := os.MkdirAll(filepath.Dir(args[3]), 0o700); err != nil {
		log.Fatal(err)
	}
	if err := os.WriteFile(args[3], b, 0o600); err != nil {
		log.Fatal(err)
	}
	// stdout: what the shell script needs (no secrets beyond what it already has)
	fmt.Printf("%s\n%s\n%s\n", t.TurnSecret, t.RelayIP, t.Upstream)
}

func loadRelayConfig(path string) RelayConfig {
	var rc RelayConfig
	b, err := os.ReadFile(path)
	if err != nil {
		log.Fatalf("relay config: %v", err)
	}
	if err := json.Unmarshal(b, &rc); err != nil {
		log.Fatalf("relay config: %v", err)
	}
	return rc
}

func (rc RelayConfig) dialUpstream() (net.Conn, error) {
	d := &net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second}
	if !rc.TLS {
		return d.Dial("tcp", rc.Upstream)
	}
	sni := rc.SNI
	if sni == "" {
		sni = ipOnly(rc.Upstream)
	}
	return tls.DialWithDialer(d, "tcp", rc.Upstream, &tls.Config{ServerName: sni, MinVersion: tls.VersionTLS12})
}

// runRelay passes every connection on rc.Listen through to the main server, byte for byte.
func runRelay(path string) {
	rc := loadRelayConfig(path)
	ln, err := net.Listen("tcp", rc.Listen)
	if err != nil {
		log.Fatalf("relay: %v", err)
	}
	log.Printf("CallMeow relay %s: %s -> main server", Version, rc.Listen)
	go relayHello(rc)
	go relayTunnels(rc)
	for {
		c, err := ln.Accept()
		if err != nil {
			log.Printf("relay accept: %v", err)
			time.Sleep(100 * time.Millisecond)
			continue
		}
		go relayConn(rc, c)
	}
}

// relayConn (0.8.1): the relay's app port also carries TURN over TCP to its own coturn, so a phone
// abroad only needs this one port open; anything else goes through to the main server.
func relayConn(rc RelayConfig, c net.Conn) {
	_ = c.SetReadDeadline(time.Now().Add(15 * time.Second))
	br := bufio.NewReaderSize(c, 4096)
	first, err := br.Peek(1)
	_ = c.SetReadDeadline(time.Time{})
	if err != nil {
		c.Close()
		return
	}
	pc := &peekedConn{Conn: c, r: br}
	if first[0] <= 0x01 && rc.TurnPort > 0 { // STUN/TURN framing
		turn, err := net.DialTimeout("tcp", "127.0.0.1:"+strconv.Itoa(rc.TurnPort), 5*time.Second)
		if err != nil {
			c.Close()
			return
		}
		pipeBoth(pc, turn)
		return
	}
	relayPipe(rc, pc)
}

func relayPipe(rc RelayConfig, c net.Conn) {
	defer c.Close()
	up, err := rc.dialUpstream()
	if err != nil {
		// the user only ever sees a closed connection, never the main server's address
		log.Printf("relay: main server unreachable: %v", err)
		return
	}
	defer up.Close()
	done := make(chan struct{}, 2)
	cp := func(dst, src net.Conn) {
		_, _ = io.Copy(dst, src)
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
		done <- struct{}{}
	}
	go cp(up, c)
	go cp(c, up)
	<-done
	// give the other direction a moment to finish, then close both
	select {
	case <-done:
	case <-time.After(30 * time.Second):
	}
}

func relayHello(rc RelayConfig) {
	port := 0
	if i := strings.LastIndex(rc.Listen, ":"); i >= 0 {
		port, _ = strconv.Atoi(rc.Listen[i+1:])
	}
	tr := &http.Transport{
		DialContext:       func(context.Context, string, string) (net.Conn, error) { return rc.dialUpstream() },
		DisableKeepAlives: true,
	}
	hc := &http.Client{Timeout: 20 * time.Second, Transport: tr}
	for {
		body, _ := json.Marshal(map[string]any{"id": rc.ID, "key": rc.Key, "port": port, "turn_port": rc.TurnPort, "version": Version})
		// plain HTTP framing over a connection dialUpstream already secured when needed
		req, _ := http.NewRequest("POST", "http://"+rc.Upstream+"/api/relay/hello", bytes.NewReader(body))
		if rc.SNI != "" {
			req.Host = rc.SNI
		}
		req.Header.Set("Content-Type", "application/json")
		resp, err := hc.Do(req)
		if err != nil {
			log.Printf("relay: hello failed: %v", err)
		} else {
			b, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
			resp.Body.Close()
			if resp.StatusCode != 200 {
				log.Printf("relay: main server said %d %s", resp.StatusCode, strings.TrimSpace(string(b)))
			}
		}
		time.Sleep(60 * time.Second)
	}
}

// relayCheck prints whether the relay can reach the main server (for the install script).
func relayCheck(path string) {
	rc := loadRelayConfig(path)
	c, err := rc.dialUpstream()
	if err != nil {
		fmt.Println("unreachable:", err)
		os.Exit(1)
	}
	defer c.Close()
	host := rc.Upstream
	if rc.SNI != "" {
		host = rc.SNI
	}
	fmt.Fprintf(c, "GET /api/app HTTP/1.1\r\nHost: %s\r\nConnection: close\r\n\r\n", host)
	_ = c.SetReadDeadline(time.Now().Add(10 * time.Second))
	line, _ := bufio.NewReader(c).ReadString('\n')
	if !strings.Contains(line, " 200 ") {
		fmt.Println("unexpected answer:", strings.TrimSpace(line))
		os.Exit(1)
	}
	fmt.Println("ok")
}
