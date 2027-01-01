package main

import (
	"crypto/tls"
	"embed"
	"encoding/json"
	"fmt"
	"io/fs"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/crypto/bcrypt"
)

// Version is set at build time (-ldflags "-X main.Version=0.4.0"); this is the fallback.
var Version = "0.9.0"

//go:embed panel
var panelFS embed.FS

func usage() {
	fmt.Println(`callmeow-server ` + Version + `
usage:
  callmeow-server serve                 run the server
  callmeow-server set-admin USER PASS   set panel login
  callmeow-server set KEY VALUE         set a config value (domain, public_ip, cert_file, key_file, listen, relay_only, turn_port, turn_tls_port,
                                        max_file_mb, weekly_quota_mb, saved_quota_mb, file_retention_days, web_app)
  callmeow-server info                  print panel URL and status as JSON
  callmeow-server version
relay (on a relay machine, see relay.sh):
  callmeow-server relay-init TOKEN PORT TURN_PORT CONFIG
  callmeow-server relay CONFIG          pass connections through to the main server
  callmeow-server relay-check CONFIG    can the relay reach the main server?`)
}

func main() {
	if p := os.Getenv("CALLMEOW_CONFIG"); p != "" {
		cfgPath = p
	}
	if len(os.Args) < 2 {
		usage()
		return
	}
	// relay commands run on another machine and never touch the main config
	switch os.Args[1] {
	case "relay-init":
		relayInit(os.Args[2:])
		return
	case "relay":
		if len(os.Args) != 3 {
			usage()
			os.Exit(1)
		}
		runRelay(os.Args[2])
		return
	case "relay-check":
		if len(os.Args) != 3 {
			usage()
			os.Exit(1)
		}
		relayCheck(os.Args[2])
		return
	}
	var err error
	cfg, err = loadConfig()
	if err != nil {
		log.Fatalf("config: %v", err)
	}
	switch os.Args[1] {
	case "serve":
		serve()
	case "version":
		fmt.Println(Version)
	case "set-admin":
		if len(os.Args) != 4 || len(os.Args[3]) < 6 {
			log.Fatal("usage: set-admin USER PASS (password at least 6 characters)")
		}
		h, _ := bcrypt.GenerateFromPassword([]byte(os.Args[3]), bcrypt.DefaultCost)
		if err := updateCfg(func(c *Config) { c.AdminUser = os.Args[2]; c.AdminPassHash = string(h) }); err != nil {
			log.Fatal(err)
		}
		fmt.Println("ok")
	case "set":
		if len(os.Args) != 4 {
			usage()
			os.Exit(1)
		}
		k, v := os.Args[2], os.Args[3]
		err := updateCfg(func(c *Config) {
			switch k {
			case "domain":
				c.Domain = v
			case "public_ip":
				c.PublicIP = v
			case "cert_file":
				c.CertFile = v
			case "key_file":
				c.KeyFile = v
			case "listen":
				c.Listen = v
			case "relay_only":
				c.RelayOnly = v == "true"
			case "turn_port":
				c.TurnPort, _ = strconv.Atoi(v)
			case "turn_tls_port":
				c.TurnTLSPort, _ = strconv.Atoi(v)
			case "default_cc":
				c.DefaultCC = strings.TrimPrefix(v, "+")
			case "max_file_mb":
				c.MaxFileMB, _ = strconv.Atoi(v)
			case "weekly_quota_mb":
				if n, err := strconv.Atoi(v); err == nil && n >= 1 {
					c.WeeklyQuotaMB = n
				} else {
					log.Fatal("weekly_quota_mb must be a whole number of megabytes, at least 1")
				}
			case "weekly_quota_gb": // before 0.9.0; kept as an alias, the value is still in GB
				if n, err := strconv.Atoi(v); err == nil && n >= 1 {
					c.WeeklyQuotaMB = n * 1024
					fmt.Printf("weekly_quota_mb = %d (weekly_quota_gb is old; use weekly_quota_mb)\n", c.WeeklyQuotaMB)
				} else {
					log.Fatal("weekly_quota_gb must be a whole number, at least 1")
				}
			case "saved_quota_mb":
				c.SavedQuotaMB, _ = strconv.Atoi(v)
			case "web_app":
				c.WebApp = v == "true" || v == "on" || v == "1"
			case "file_retention_days":
				c.FileRetentionDays, _ = strconv.Atoi(v)
			case "max_room_size":
				c.MaxRoomSize, _ = strconv.Atoi(v)
			case "sfu_port":
				c.SFUPort, _ = strconv.Atoi(v)
			case "panel_path":
				c.PanelPath = "/" + strings.Trim(v, "/")
			default:
				log.Fatalf("unknown key %s", k)
			}
		})
		if err != nil {
			log.Fatal(err)
		}
		fmt.Println("ok")
	case "info":
		c := getCfg()
		b, _ := json.MarshalIndent(map[string]any{
			"version": Version, "panel_url": serverURL() + c.PanelPath + "/", "server_url": serverURL(),
			"admin_user": c.AdminUser, "domain": c.Domain, "tls": c.CertFile != "", "relay_only": c.RelayOnly,
			"turn_secret": c.TurnSecret, "turn_port": c.TurnPort, "turn_tls_port": c.TurnTLSPort,
			"web_app": c.WebApp, "web_app_url": serverURL() + "/app/",
		}, "", "  ")
		fmt.Println(string(b))
	default:
		usage()
	}
}

func serverURL() string {
	c := getCfg()
	host := c.Domain
	if host == "" {
		host = c.PublicIP
	}
	if host == "" {
		host = "SERVER_IP"
	}
	scheme := "http"
	if c.CertFile != "" {
		scheme = "https"
	}
	port := strings.TrimPrefix(c.Listen, ":")
	if i := strings.LastIndex(c.Listen, ":"); i >= 0 {
		port = c.Listen[i+1:]
	}
	if (scheme == "https" && port == "443") || (scheme == "http" && port == "80") {
		return scheme + "://" + host
	}
	return scheme + "://" + host + ":" + port
}

func apkPath() string { return filepath.Join(getCfg().DataDir, "apk", "callmeow.apk") }

func apkVersion() string {
	b, err := os.ReadFile(filepath.Join(getCfg().DataDir, "apk", "version"))
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

// certReloader re-reads the certificate when the files change (after SSL renewal).
type certReloader struct {
	mu      sync.Mutex
	cert    *tls.Certificate
	modTime time.Time
}

func (cr *certReloader) get(*tls.ClientHelloInfo) (*tls.Certificate, error) {
	c := getCfg()
	st, err := os.Stat(c.CertFile)
	if err != nil {
		return nil, err
	}
	cr.mu.Lock()
	defer cr.mu.Unlock()
	if cr.cert == nil || st.ModTime().After(cr.modTime) {
		crt, err := tls.LoadX509KeyPair(c.CertFile, c.KeyFile)
		if err != nil {
			if cr.cert != nil {
				return cr.cert, nil
			}
			return nil, err
		}
		cr.cert, cr.modTime = &crt, st.ModTime()
	}
	return cr.cert, nil
}

func serve() {
	c := getCfg()
	if err := os.MkdirAll(filepath.Join(c.DataDir, "apk"), 0o755); err != nil {
		log.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(c.DataDir, "files"), 0o750); err != nil {
		log.Fatal(err)
	}
	if err := openDB(c.DataDir); err != nil {
		log.Fatalf("db: %v", err)
	}
	go fileJanitor()
	if _, err := sfu(); err != nil {
		log.Printf("%v (group calls are off until it's free)", err)
	}

	srv := &http.Server{
		Addr:              c.Listen,
		Handler:           securityHeaders(routes(c.PanelPath)),
		ReadHeaderTimeout: 10 * time.Second,
		// no ReadTimeout: a 100 MB upload on a slow phone link can take a while
	}
	log.Printf("CallMeow %s listening on %s (panel %s)", Version, c.Listen, c.PanelPath)
	ln, err := net.Listen("tcp", c.Listen)
	if err != nil {
		log.Fatal(err)
	}
	// the app port also carries TURN for calls through a relay (see tunnel.go)
	sl := newSniffListener(ln)
	if c.CertFile != "" && c.KeyFile != "" {
		cr := &certReloader{}
		srv.TLSConfig = &tls.Config{GetCertificate: cr.get, MinVersion: tls.VersionTLS12}
		log.Fatal(srv.ServeTLS(sl, "", ""))
	}
	log.Fatal(srv.Serve(sl))
}

func routes(pp string) *http.ServeMux {
	mux := http.NewServeMux()
	// app API
	mux.HandleFunc("POST /api/check", handleCheckPhone)
	mux.HandleFunc("POST /api/register", handleRegister)
	mux.HandleFunc("POST /api/login", handleLogin)
	mux.HandleFunc("POST /api/sms", handleSMSRequest)
	mux.HandleFunc("POST /api/logout", auth(handleLogout))
	mux.HandleFunc("/api/me", auth(handleMe))
	mux.HandleFunc("GET /api/friends", auth(handleFriends))
	mux.HandleFunc("POST /api/friends/request", auth(handleFriendRequest))
	mux.HandleFunc("GET /api/friends/requests", auth(handleFriendRequests))
	mux.HandleFunc("POST /api/friends/respond", auth(handleFriendRespond))
	mux.HandleFunc("POST /api/friends/remove", auth(handleUnfriend))
	mux.HandleFunc("POST /api/block", auth(handleBlock))
	mux.HandleFunc("POST /api/mute", auth(handleMute))
	mux.HandleFunc("GET /api/messages", auth(handleMessages))
	mux.HandleFunc("GET /api/ice", auth(handleICE))
	mux.HandleFunc("GET /api/calls", auth(handleCallHistory))
	mux.HandleFunc("GET /api/rooms", auth(handleRooms))
	mux.HandleFunc("GET /api/saved", auth(handleSaved))
	mux.HandleFunc("GET /api/relay/tunnel", handleRelayTunnel)
	mux.HandleFunc("POST /api/files", auth(handleUpload))
	mux.HandleFunc("GET /api/files/{id}", auth(handleDownload))
	mux.HandleFunc("GET /api/app", handleAppInfo)
	mux.HandleFunc("POST /api/relay/hello", handleRelayHello)
	mux.HandleFunc("GET /api/devices", auth(handleDevices))
	mux.HandleFunc("POST /api/devices/signout", auth(handleDeviceSignout))
	mux.HandleFunc("/ws", handleWS)
	// 0.9.0: the browser app (PWA), same origin as the API
	mux.Handle("GET /app", webAppHandler())
	mux.Handle("GET /app/", webAppHandler())
	mux.HandleFunc("GET /download/callmeow.apk", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/vnd.android.package-archive")
		w.Header().Set("Content-Disposition", `attachment; filename="CallMeow.apk"`)
		http.ServeFile(w, r, apkPath())
	})

	// admin API + panel (under the secret panel path only)
	mux.HandleFunc("POST "+pp+"/api/login", handleAdminLogin)
	mux.HandleFunc("POST "+pp+"/api/logout", handleAdminLogout)
	mux.HandleFunc("GET "+pp+"/api/stats", adminAuth(handleAdminStats))
	mux.HandleFunc("GET "+pp+"/api/users", adminAuth(handleAdminUsers))
	mux.HandleFunc("POST "+pp+"/api/user", adminAuth(handleAdminUser))
	mux.HandleFunc(pp+"/api/settings", adminAuth(handleAdminSettings))
	mux.HandleFunc(pp+"/api/blocks", adminAuth(handleAdminBlocks))
	mux.HandleFunc(pp+"/api/relays", adminAuth(handleAdminRelays))
	sub, _ := fs.Sub(panelFS, "panel")
	mux.Handle(pp+"/", http.StripPrefix(pp+"/", http.FileServer(http.FS(sub))))
	mux.HandleFunc("GET "+pp, func(w http.ResponseWriter, r *http.Request) { http.Redirect(w, r, pp+"/", http.StatusFound) })

	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		fmt.Fprintln(w, "CallMeow server "+Version+" =^.^=")
	})

	return mux
}

// desktopOrigins are the origins the Windows app's web view sends (Tauri 2 on Windows and others).
var desktopOrigins = map[string]bool{"http://tauri.localhost": true, "https://tauri.localhost": true, "tauri://localhost": true}

func securityHeaders(h http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Referrer-Policy", "no-referrer")
		// 0.8.2: the Windows app (a Tauri web view) calls the API from its own origin
		if strings.HasPrefix(r.URL.Path, "/api/") && desktopOrigins[r.Header.Get("Origin")] {
			w.Header().Set("Access-Control-Allow-Origin", r.Header.Get("Origin"))
			w.Header().Set("Access-Control-Allow-Headers", "Authorization, Content-Type")
			w.Header().Set("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
			w.Header().Set("Access-Control-Max-Age", "86400")
			w.Header().Set("Vary", "Origin")
			if r.Method == http.MethodOptions {
				w.WriteHeader(http.StatusNoContent)
				return
			}
		}
		if strings.HasPrefix(r.URL.Path, getCfg().PanelPath) {
			// the panel is never reachable through a relay: people abroad must not find it
			if relayFor(r) != nil {
				http.NotFound(w, r)
				return
			}
			w.Header().Set("X-Frame-Options", "DENY")
		}
		h.ServeHTTP(w, r)
	})
}
