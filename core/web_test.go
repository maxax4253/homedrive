package main

import (
	"bytes"
	"encoding/json"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/cookiejar"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// browser: a client with a cookie jar that acts like the web page.
type browser struct {
	t    *testing.T
	base string
	http *http.Client
	web  bool // send the page's header
}

func newBrowser(t *testing.T, base string) *browser {
	jar, _ := cookiejar.New(nil)
	return &browser{t: t, base: base, http: &http.Client{Jar: jar, CheckRedirect: func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	}}, web: true}
}

func (b *browser) req(method, path string, body io.Reader, ctype string) (*http.Response, map[string]any) {
	req, _ := http.NewRequest(method, b.base+path, body)
	if ctype != "" {
		req.Header.Set("Content-Type", ctype)
	}
	if b.web {
		req.Header.Set(webHeader, "1")
	}
	resp, err := b.http.Do(req)
	if err != nil {
		b.t.Fatal(err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	out := map[string]any{}
	_ = json.Unmarshal(raw, &out)
	out["_raw"] = string(raw)
	return resp, out
}

func (b *browser) do(method, path string, body any) (int, map[string]any) {
	var buf bytes.Buffer
	if body != nil {
		_ = json.NewEncoder(&buf).Encode(body)
	}
	resp, out := b.req(method, path, &buf, "application/json")
	return resp.StatusCode, out
}

func (b *browser) pair(dataDir, user, pw string) {
	code, _, err := NewCode(dataDir, user)
	if err != nil {
		b.t.Fatal(err)
	}
	st, out := b.do("POST", "/api/pair", map[string]string{"code": code, "username": user, "password": pw, "device_name": "Chrome on Windows"})
	if st != 200 {
		b.t.Fatalf("browser pairing failed: %d %v", st, out)
	}
	if _, ok := out["token"]; ok {
		b.t.Fatal("the sign-in token was given to the page's script")
	}
	if _, ok := out["device_key"]; ok {
		b.t.Fatal("the device key was given to the page's script")
	}
}

func TestBrowserSignInUsesCookies(t *testing.T) {
	srv, base := testServer(t)
	b := newBrowser(t, base)

	if st, out := b.do("GET", "/api/web/device", nil); st != 200 || out["paired"] != false {
		t.Fatalf("new browser should be unpaired: %d %v", st, out)
	}
	if st, _ := b.do("POST", "/api/login", map[string]string{"username": "max", "password": "admin-pass"}); st != 403 {
		t.Fatalf("an unpaired browser signed in with just a password: %d", st)
	}
	b.pair(srv.cfg.DataDir, "max", "admin-pass")
	if st, out := b.do("GET", "/api/web/device", nil); out["paired"] != true {
		t.Fatalf("paired browser not seen as paired: %d %v", st, out)
	}
	if st, out := b.do("GET", "/api/me", nil); st != 200 || out["username"] != "max" {
		t.Fatalf("cookie sign-in didn't work: %d %v", st, out)
	}

	// The cookies can't be read by scripts and aren't sent by other sites.
	u, _ := http.NewRequest("GET", base+"/", nil)
	for _, c := range b.http.Jar.Cookies(u.URL) {
		if c.Name == sessionCookie || c.Name == deviceCookie {
			continue
		}
		t.Fatalf("unexpected cookie %s", c.Name)
	}
	resp, _ := b.req("POST", "/api/logout", nil, "")
	for _, c := range resp.Cookies() {
		if c.Name == sessionCookie && c.MaxAge >= 0 {
			t.Fatal("sign out didn't remove the sign-in cookie")
		}
	}
	if st, _ := b.do("GET", "/api/me", nil); st != 401 {
		t.Fatalf("still signed in after signing out: %d", st)
	}
	// Signed out but still paired: the password alone signs in again.
	if st, out := b.do("POST", "/api/login", map[string]string{"username": "max", "password": "admin-pass"}); st != 200 || out["token"] != nil {
		t.Fatalf("re-sign-in on a paired browser: %d %v", st, out)
	}
	if st, _ := b.do("GET", "/api/me", nil); st != 200 {
		t.Fatal("not signed in again")
	}
}

func TestCookieFlags(t *testing.T) {
	srv, base := testServer(t)
	code, _, _ := NewCode(srv.cfg.DataDir, "max")
	body := `{"code":"` + code + `","username":"max","password":"admin-pass"}`
	req, _ := http.NewRequest("POST", base+"/api/pair", strings.NewReader(body))
	req.Header.Set(webHeader, "1")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	seen := 0
	for _, c := range resp.Cookies() {
		if c.Name != sessionCookie && c.Name != deviceCookie {
			continue
		}
		seen++
		if !c.HttpOnly || c.SameSite != http.SameSiteStrictMode || c.Path != "/" {
			t.Fatalf("cookie %s isn't locked down: %+v", c.Name, c)
		}
	}
	if seen != 2 {
		t.Fatalf("expected 2 cookies, got %d", seen)
	}
}

// Another site can make a browser send the cookies, but not the header.
func TestCookiesAloneCantChangeThings(t *testing.T) {
	srv, base := testServer(t)
	b := newBrowser(t, base)
	b.pair(srv.cfg.DataDir, "max", "admin-pass")
	b.web = false
	if st, _ := b.do("POST", "/api/mkdir", map[string]string{"path": "Evil"}); st != 403 {
		t.Fatalf("change without the page's header: %d", st)
	}
	if _, err := os.Stat(filepath.Join(srv.cfg.FilesRoot, "Evil")); err == nil {
		t.Fatal("folder was made")
	}
	if st, _ := b.do("POST", "/api/logout", nil); st != 403 {
		t.Fatalf("sign out without the header: %d", st)
	}
	// Reading (downloads, pictures) works as plain links.
	if st, _ := b.do("GET", "/api/list", nil); st != 200 {
		t.Fatalf("plain GET with cookies: %d", st)
	}
	b.web = true
	if st, _ := b.do("POST", "/api/mkdir", map[string]string{"path": "Fine"}); st != 200 {
		t.Fatalf("change from the page: %d", st)
	}
}

func TestBrowserUploadDownloadAndInline(t *testing.T) {
	srv, base := testServer(t)
	b := newBrowser(t, base)
	b.pair(srv.cfg.DataDir, "max", "admin-pass")

	send := func(name, content string) int {
		var buf bytes.Buffer
		mw := multipart.NewWriter(&buf)
		fw, _ := mw.CreateFormFile("files", name)
		_, _ = fw.Write([]byte(content))
		mw.Close()
		resp, _ := b.req("POST", "/api/upload?path=", &buf, mw.FormDataContentType())
		return resp.StatusCode
	}
	if st := send("note.txt", "hello"); st != 200 {
		t.Fatalf("upload: %d", st)
	}
	if st := send("page.html", "<script>alert(1)</script>"); st != 200 {
		t.Fatalf("upload: %d", st)
	}
	if st := send("pic.svg", "<svg onload='alert(1)'/>"); st != 200 {
		t.Fatalf("upload: %d", st)
	}

	resp, out := b.req("GET", "/api/download?path=note.txt&inline=true", nil, "")
	if resp.StatusCode != 200 || out["_raw"] != "hello" || resp.Header.Get("Content-Disposition") != "inline" {
		t.Fatalf("inline text: %d %q %q", resp.StatusCode, out["_raw"], resp.Header.Get("Content-Disposition"))
	}
	if resp.Header.Get("X-Content-Type-Options") != "nosniff" {
		t.Fatal("inline file without nosniff")
	}
	// Web pages and SVGs could run code on this site: always saved, never shown.
	for _, name := range []string{"page.html", "pic.svg"} {
		resp, _ = b.req("GET", "/api/download?path="+name+"&inline=true", nil, "")
		if !strings.HasPrefix(resp.Header.Get("Content-Disposition"), "attachment") {
			t.Fatalf("%s was shown inline: %q", name, resp.Header.Get("Content-Disposition"))
		}
	}
}

func TestWebPageIsServedWithLockedDownHeaders(t *testing.T) {
	_, base := testServer(t)
	for _, p := range []string{"/", "/web/drive.js", "/web/drive.css", "/web/manifest.webmanifest"} {
		resp, err := http.Get(base + p)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != 200 {
			t.Fatalf("%s: %d", p, resp.StatusCode)
		}
		csp := resp.Header.Get("Content-Security-Policy")
		if !strings.Contains(csp, "script-src 'self'") || strings.Contains(csp, "unsafe") || !strings.Contains(csp, "frame-ancestors 'none'") {
			t.Fatalf("%s: weak CSP %q", p, csp)
		}
	}
	for _, p := range []string{"/web/index.html", "/web/../web_test.go", "/web/nope.js", "/nothing"} {
		resp, err := http.Get(base + p)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != 404 {
			t.Fatalf("%s: %d", p, resp.StatusCode)
		}
	}
}

// The page must never put file names into the page as HTML.
func TestPageScriptAvoidsHTMLInjection(t *testing.T) {
	js, err := driveFiles.ReadFile("web/drive/drive.js")
	if err != nil {
		t.Fatal(err)
	}
	src := string(js)
	if n := strings.Count(src, "innerHTML"); n != 1 || !strings.Contains(src, "s.innerHTML = ICONS[name]") {
		t.Fatalf("innerHTML used %d times; only the fixed icons may use it", n)
	}
	for _, bad := range []string{"outerHTML", "insertAdjacentHTML", "document.write", "eval(", "new Function"} {
		if strings.Contains(src, bad) {
			t.Fatalf("drive.js uses %s", bad)
		}
	}
}

// On the HomeDrive computer, "Open my files" signs the browser in without a code,
// with a ticket that works once.
func TestOpenFilesTicket(t *testing.T) {
	a, c := testApp(t)
	c.open(a)
	c.req("POST", "/app/api/setup", map[string]string{"files_root": t.TempDir() + "/f", "username": "max", "password": "longpassword"}, nil)
	setTicket := func(v string) {
		a.ticketMu.Lock()
		a.ticket, a.ticketUntil = v, time.Now().Add(time.Minute)
		a.ticketMu.Unlock()
	}

	b := newBrowser(t, c.base)
	if resp, _ := b.req("GET", "/app/files?t=guess", nil, ""); resp.StatusCode != 403 {
		t.Fatalf("a made-up ticket worked: %d", resp.StatusCode)
	}
	setTicket("tick")
	resp, _ := b.req("GET", "/app/files?t=tick", nil, "")
	if resp.StatusCode != 303 || resp.Header.Get("Location") != "/" {
		t.Fatalf("ticket: %d %s", resp.StatusCode, resp.Header.Get("Location"))
	}
	if st, out := b.do("GET", "/api/me", nil); st != 200 || out["username"] != "max" {
		t.Fatalf("not signed in after the ticket: %d %v", st, out)
	}
	if resp, _ := newBrowser(t, c.base).req("GET", "/app/files?t=tick", nil, ""); resp.StatusCode != 403 {
		t.Fatal("a ticket worked twice")
	}
	// An old ticket doesn't work.
	setTicket("old")
	a.ticketMu.Lock()
	a.ticketUntil = time.Now().Add(-time.Second)
	a.ticketMu.Unlock()
	if resp, _ := newBrowser(t, c.base).req("GET", "/app/files?t=old", nil, ""); resp.StatusCode != 403 {
		t.Fatal("an expired ticket worked")
	}
	// Opening it again from the same browser doesn't pile up devices.
	n := len(a.drive.Load().devices.List(""))
	setTicket("tock")
	b.req("GET", "/app/files?t=tock", nil, "")
	if m := len(a.drive.Load().devices.List("")); m != n {
		t.Fatalf("devices went from %d to %d", n, m)
	}
	// The ticket can only be asked for by the setup page.
	if st, _ := (&appClient{t: t, base: c.base, http: &http.Client{}}).req("POST", "/app/api/open-files", map[string]string{}, nil); st != 403 {
		t.Fatalf("open-files without the page: %d", st)
	}
}
