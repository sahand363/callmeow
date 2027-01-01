package main

import (
	"embed"
	"io/fs"
	"net/http"
	"strings"
)

// The browser app (0.9.0): the same UI as the Windows app, served at /app/ from the binary.
// It talks to this server's own origin, so it needs no CORS. The panel can turn it off.
//
//go:embed webapp
var webappFS embed.FS

// webCSP keeps the web app to its own origin: no CDN, no outside fonts or scripts.
const webCSP = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
	"img-src 'self' blob: data:; media-src 'self' blob:; connect-src 'self' ws: wss:; " +
	"worker-src 'self'; manifest-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"

func webAppHandler() http.Handler {
	sub, _ := fs.Sub(webappFS, "webapp")
	files := http.StripPrefix("/app/", http.FileServer(http.FS(sub)))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !getCfg().WebApp {
			http.NotFound(w, r)
			return
		}
		if r.URL.Path == "/app" {
			http.Redirect(w, r, "/app/", http.StatusFound)
			return
		}
		h := w.Header()
		h.Set("Content-Security-Policy", webCSP)
		h.Set("X-Frame-Options", "DENY")
		h.Set("Permissions-Policy", "camera=(self), microphone=(self), geolocation=()")
		name := strings.TrimPrefix(r.URL.Path, "/app/")
		switch {
		case name == "" || name == "index.html" || name == "sw.js" || name == "manifest.webmanifest" || name == "app.js" || name == "style.css":
			// the app shell: always check for a new version (the service worker serves it offline)
			h.Set("Cache-Control", "no-cache")
		default:
			h.Set("Cache-Control", "public, max-age=86400")
		}
		if name == "manifest.webmanifest" {
			h.Set("Content-Type", "application/manifest+json")
		}
		if name == "sw.js" {
			h.Set("Service-Worker-Allowed", "/app/")
		}
		files.ServeHTTP(w, r)
	})
}
