package main

// What the server offers for folder sync (the Windows and Linux apps, and the
// Android app's photo backup):
//
//   GET  /api/sync/tree      every file and folder in your HomeDrive, in one go
//   POST /api/token/refresh  a fresh sign-in, so a device in daily use never
//                            gets signed out after 30 days
//
// The tree is sent compressed, and with a fingerprint (ETag): asking again with
// the same fingerprint costs a 304 and no download when nothing changed.

import (
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
)

// entryInfo: a file's size and modified time while walking a folder. On
// Windows the folder listing can lag behind a file's real times (they're
// updated lazily), so the file itself is asked, as everywhere else.
func entryInfo(p string, d fs.DirEntry) (fs.FileInfo, error) {
	if runtime.GOOS == "windows" {
		return os.Lstat(p)
	}
	return d.Info()
}

// syncEntry is one file or folder in the sync tree.
type syncEntry struct {
	Path     string  `json:"path"`
	IsDir    bool    `json:"is_dir"`
	Size     int64   `json:"size"`
	Modified float64 `json:"modified"`
}

// syncTree lists everything someone can see, as paths relative to their
// drive. Folders it couldn't read are listed in unreadable: a sync client must
// not take files missing from there as deleted.
func syncTree(s *Space) (entries []syncEntry, unreadable []string) {
	entries = []syncEntry{}
	unreadable = []string{}
	for _, base := range s.Roots() {
		_ = filepath.WalkDir(base, func(p string, d fs.DirEntry, err error) error {
			if p == base {
				if err != nil {
					unreadable = append(unreadable, s.Rel(base))
					return filepath.SkipDir
				}
				if s.mapped && base == s.Shared {
					entries = append(entries, syncEntry{Path: s.Rel(base), IsDir: true})
				}
				return nil
			}
			if err != nil {
				if d != nil && d.IsDir() {
					unreadable = append(unreadable, s.Rel(p))
					return filepath.SkipDir
				}
				return nil // gone since its folder was read
			}
			name := d.Name()
			if strings.HasPrefix(name, ".") { // hidden things, the trash, uploads in progress
				if d.IsDir() {
					return filepath.SkipDir
				}
				return nil
			}
			if s.mapped && base == s.Home && filepath.Dir(p) == s.Home && name == sharedName {
				return filepath.SkipDir // hidden behind the real Shared folder
			}
			if d.IsDir() {
				// Folders are listed without times: only whether they exist
				// matters, and Windows reports folder times lazily, which would
				// change the fingerprint for nothing.
				entries = append(entries, syncEntry{Path: s.Rel(p), IsDir: true})
				return nil
			}
			if !d.Type().IsRegular() { // links and the like aren't synced
				return nil
			}
			info, err := entryInfo(p, d)
			if err != nil {
				return nil
			}
			entries = append(entries, syncEntry{Path: s.Rel(p), Size: info.Size(), Modified: fileTime(info)})
			return nil
		})
	}
	sort.Slice(entries, func(i, j int) bool { return entries[i].Path < entries[j].Path })
	sort.Strings(unreadable)
	return entries, unreadable
}

func (srv *Server) syncTreeHandler(w http.ResponseWriter, r *http.Request, s *session) (any, error) {
	if !isDir(s.space.Home) {
		// The files folder is missing (say, an external drive came unplugged).
		// An empty list here would look like everything was deleted.
		return nil, fail(503, "HomeDrive can't find its files folder right now.")
	}
	entries, unreadable := syncTree(s.space)
	body, err := json.Marshal(map[string]any{"entries": entries, "unreadable": unreadable})
	if err != nil {
		return nil, err
	}
	sum := sha256.Sum256(body)
	etag := `W/"` + hex.EncodeToString(sum[:16]) + `"`
	h := w.Header()
	h.Set("ETag", etag)
	h.Set("Cache-Control", "no-cache")
	h.Set("Vary", "Accept-Encoding")
	if etagMatches(r.Header.Get("If-None-Match"), etag) {
		w.WriteHeader(http.StatusNotModified)
		return handled{}, nil
	}
	h.Set("Content-Type", "application/json")
	if strings.Contains(r.Header.Get("Accept-Encoding"), "gzip") {
		var buf bytes.Buffer
		zw := gzip.NewWriter(&buf)
		_, _ = zw.Write(body)
		_ = zw.Close()
		h.Set("Content-Encoding", "gzip")
		h.Set("Content-Length", strconv.Itoa(buf.Len()))
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(buf.Bytes())
		return handled{}, nil
	}
	h.Set("Content-Length", strconv.Itoa(len(body)))
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(body)
	return handled{}, nil
}

// etagMatches compares an If-None-Match header with an ETag, ignoring the weak marker.
func etagMatches(header, etag string) bool {
	want := strings.TrimPrefix(etag, "W/")
	for _, part := range strings.Split(header, ",") {
		part = strings.TrimSpace(part)
		if part == "*" || strings.TrimPrefix(part, "W/") == want {
			return true
		}
	}
	return false
}

func (srv *Server) refreshToken(w http.ResponseWriter, r *http.Request, s *session) (any, error) {
	if isWeb(r) {
		return nil, fail(403, "Not allowed from here.") // browsers renew by signing in
	}
	return map[string]any{"token": makeToken(s.user.Username, s.user.TokenVersion, srv.cfg.Secret, srv.cfg.TokenDays),
		"days": srv.cfg.TokenDays}, nil
}

func (srv *Server) syncRoutes(mux *http.ServeMux) {
	a := func(h handler) http.HandlerFunc { return srv.authed(false, h) }
	mux.HandleFunc("GET /api/sync/tree", a(srv.syncTreeHandler))
	mux.HandleFunc("POST /api/token/refresh", a(srv.refreshToken))
}
