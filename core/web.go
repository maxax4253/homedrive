package main

// The browser version of HomeDrive (for Windows, Linux, phones, any browser).
//
// Browsers sign in with cookies instead of the Authorization and device
// headers the apps use, so downloads and pictures work as plain links. The
// cookies are HttpOnly (page scripts can't read them) and SameSite=Strict
// (other sites can't send them). Requests that change something must also
// carry the X-HomeDrive-Web header, which other sites can't add.

import (
	"embed"
	"io/fs"
	"net/http"
	"path"
	"strings"
	"time"
)

//go:embed web/drive
var driveFiles embed.FS

const (
	sessionCookie = "hd_session"
	deviceCookie  = "hd_device"
	webHeader     = "X-HomeDrive-Web"
	deviceDays    = 400 // the longest browsers keep a cookie
)

// isWeb: the request comes from the browser version (it asks for cookies).
func isWeb(r *http.Request) bool { return r.Header.Get(webHeader) != "" }

func setCookie(w http.ResponseWriter, r *http.Request, name, value string, maxAge int) {
	http.SetCookie(w, &http.Cookie{Name: name, Value: value, Path: "/", MaxAge: maxAge,
		HttpOnly: true, Secure: r.TLS != nil, SameSite: http.SameSiteStrictMode})
}

// signInBrowser stores the sign-in (and the device key, when there's a new one)
// in cookies and takes them out of the JSON reply.
func (srv *Server) signInBrowser(w http.ResponseWriter, r *http.Request, out map[string]any) map[string]any {
	if t, _ := out["token"].(string); t != "" {
		setCookie(w, r, sessionCookie, t, srv.cfg.TokenDays*86400)
	}
	if k, _ := out["device_key"].(string); k != "" {
		setCookie(w, r, deviceCookie, k, deviceDays*86400)
	} else if c, err := r.Cookie(deviceCookie); err == nil {
		setCookie(w, r, deviceCookie, c.Value, deviceDays*86400) // keep it from running out
	}
	delete(out, "token")
	delete(out, "device_key")
	return out
}

// credentials: the sign-in token and device key, from the headers (apps) or
// the cookies (browsers).
func credentials(r *http.Request) (token, device string, fromCookie bool) {
	if h := r.Header.Get("Authorization"); len(h) > 7 && strings.EqualFold(h[:7], "bearer ") {
		return h[7:], r.Header.Get(deviceHeader), false
	}
	if c, err := r.Cookie(sessionCookie); err == nil {
		token, fromCookie = c.Value, true
	}
	device = r.Header.Get(deviceHeader)
	if device == "" {
		if c, err := r.Cookie(deviceCookie); err == nil {
			device = c.Value
		}
	}
	return token, device, fromCookie
}

func safeMethod(r *http.Request) bool {
	return r.Method == http.MethodGet || r.Method == http.MethodHead
}

// webRoutes: the browser version's page and files, and signing out.
func (srv *Server) webRoutes(mux *http.ServeMux) {
	files, _ := fs.Sub(driveFiles, "web/drive")
	index, _ := fs.ReadFile(files, "index.html")
	started := time.Now()

	headers := func(w http.ResponseWriter) {
		h := w.Header()
		h.Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; "+
			"img-src 'self' blob: data:; media-src 'self' blob:; connect-src 'self'; manifest-src 'self'; "+
			"frame-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
		h.Set("X-Content-Type-Options", "nosniff")
		h.Set("Referrer-Policy", "no-referrer")
		h.Set("X-Frame-Options", "DENY")
	}
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, r *http.Request) {
		headers(w)
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Cache-Control", "no-cache")
		_, _ = w.Write(index)
	})
	mux.HandleFunc("GET /web/{file}", func(w http.ResponseWriter, r *http.Request) {
		name := path.Clean(r.PathValue("file"))
		f, err := files.Open(name)
		if err != nil || name == "index.html" {
			http.NotFound(w, r)
			return
		}
		defer f.Close()
		headers(w)
		w.Header().Set("Cache-Control", "no-cache")
		rs, ok := f.(interface {
			Read([]byte) (int, error)
			Seek(int64, int) (int64, error)
		})
		if !ok {
			http.NotFound(w, r)
			return
		}
		http.ServeContent(w, r, name, started, rs)
	})
	// Whether this browser is paired yet, so the sign-in page knows to ask
	// for a pairing code up front.
	mux.HandleFunc("GET /api/web/device", srv.open(func(w http.ResponseWriter, r *http.Request) (any, error) {
		paired := !srv.cfg.RequirePairing
		if c, err := r.Cookie(deviceCookie); err == nil && !paired {
			paired = srv.devices.Check(c.Value, clientIP(r)) != nil
		}
		return map[string]any{"paired": paired, "name": "HomeDrive", "version": Version}, nil
	}))
	mux.HandleFunc("POST /api/logout", srv.open(func(w http.ResponseWriter, r *http.Request) (any, error) {
		if !isWeb(r) {
			return nil, fail(403, "Not allowed from here.")
		}
		setCookie(w, r, sessionCookie, "", -1)
		return nil, nil
	}))
}

// inlineSafe: file types a browser may show in the page instead of saving.
// Anything that could run code on this site (web pages, SVG pictures) is
// always saved instead.
func inlineSafe(mime string) bool {
	switch {
	case mime == "image/svg+xml":
		return false
	case strings.HasPrefix(mime, "image/"), strings.HasPrefix(mime, "video/"), strings.HasPrefix(mime, "audio/"):
		return true
	}
	return mime == "application/pdf" || mime == "text/plain"
}
