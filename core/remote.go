package main

// Remote talks to a HomeDrive server as an app does (with a sign-in token and
// this device's key). Used by folder sync on Windows and Linux.

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

// remoteError: the server answered, but with an error.
type remoteError struct {
	Status int
	Msg    string
}

func (e *remoteError) Error() string { return e.Msg }

func statusOf(err error) int {
	var re *remoteError
	if errors.As(err, &re) {
		return re.Status
	}
	return 0
}

// offline: the server couldn't be reached at all (no answer).
func offline(err error) bool {
	return err != nil && statusOf(err) == 0 && !errors.Is(err, context.Canceled)
}

// needsPairing: this device was removed from HomeDrive (or never paired).
func needsPairing(err error) bool {
	var re *remoteError
	return errors.As(err, &re) && re.Status == 403 && strings.Contains(strings.ToLower(re.Msg), "paired")
}

type Remote struct {
	base   string
	client *http.Client

	mu     sync.Mutex
	token  string
	device string
}

// cleanServerAddress turns what someone typed into a server address:
// "homedrive.tail1234.ts.net" -> "https://homedrive.tail1234.ts.net".
func cleanServerAddress(s string) (string, error) {
	s = strings.TrimSpace(s)
	if s == "" {
		return "", errors.New("Type your HomeDrive's address.")
	}
	if !strings.Contains(s, "://") {
		host := s
		if i := strings.IndexAny(host, "/:"); i >= 0 {
			host = host[:i]
		}
		if host == "localhost" || net.ParseIP(host) != nil {
			s = "http://" + s
		} else {
			s = "https://" + s
		}
	}
	u, err := url.Parse(s)
	if err != nil || u.Hostname() == "" || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil {
		return "", errors.New("That doesn't look like a HomeDrive address. It looks like https://homedrive.….ts.net")
	}
	if u.Scheme == "http" && !localHost(u.Hostname()) {
		return "", errors.New("Use the https:// address of your HomeDrive.")
	}
	u.Path, u.RawPath, u.RawQuery, u.Fragment = strings.TrimRight(u.Path, "/"), "", "", ""
	return u.String(), nil
}

// localHost: plain http is only allowed to this computer or a home network
// address (the connection to a server elsewhere must be encrypted).
func localHost(h string) bool {
	if h == "localhost" {
		return true
	}
	ip := net.ParseIP(h)
	return ip != nil && (ip.IsLoopback() || ip.IsPrivate())
}

func NewRemote(base, token, device string) *Remote {
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.ResponseHeaderTimeout = 2 * time.Minute // the server hashes big uploads before answering
	tr.MaxIdleConnsPerHost = 4
	return &Remote{base: strings.TrimRight(base, "/"), client: &http.Client{Transport: tr}, token: token, device: device}
}

func (rm *Remote) setAuth(token, device string) {
	rm.mu.Lock()
	rm.token, rm.device = token, device
	rm.mu.Unlock()
}

func (rm *Remote) auth() (string, string) {
	rm.mu.Lock()
	defer rm.mu.Unlock()
	return rm.token, rm.device
}

func (rm *Remote) newRequest(ctx context.Context, method, p string, q url.Values, body io.Reader) (*http.Request, error) {
	u := rm.base + p
	if len(q) > 0 {
		u += "?" + q.Encode()
	}
	req, err := http.NewRequestWithContext(ctx, method, u, body)
	if err != nil {
		return nil, err
	}
	token, device := rm.auth()
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if device != "" {
		req.Header.Set(deviceHeader, device)
	}
	req.Header.Set("User-Agent", "HomeDrive/"+Version)
	return req, nil
}

// do sends a request and returns the response if it's a success (the caller
// closes it); errors come back as *remoteError.
func (rm *Remote) do(req *http.Request) (*http.Response, error) {
	resp, err := rm.client.Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode >= 400 {
		defer resp.Body.Close()
		var e struct {
			Detail string `json:"detail"`
		}
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
		_ = json.Unmarshal(raw, &e)
		if e.Detail == "" {
			e.Detail = fmt.Sprintf("HomeDrive answered %d", resp.StatusCode)
			if resp.StatusCode == 404 && !strings.Contains(resp.Header.Get("Content-Type"), "json") {
				e.Detail = "That address doesn't look like a HomeDrive."
			}
		}
		return nil, &remoteError{Status: resp.StatusCode, Msg: e.Detail}
	}
	return resp, nil
}

// call sends JSON and decodes the JSON answer into out (if not nil).
func (rm *Remote) call(ctx context.Context, method, p string, q url.Values, in, out any) error {
	var body io.Reader
	if in != nil {
		b, err := json.Marshal(in)
		if err != nil {
			return err
		}
		body = bytes.NewReader(b)
	}
	req, err := rm.newRequest(ctx, method, p, q, body)
	if err != nil {
		return err
	}
	if in != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := rm.do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if out == nil || resp.StatusCode == http.StatusNoContent {
		_, _ = io.Copy(io.Discard, resp.Body)
		return nil
	}
	return json.NewDecoder(resp.Body).Decode(out)
}

type remoteHealth struct {
	Name    string `json:"name"`
	Version string `json:"version"`
	Pairing bool   `json:"pairing"`
	Sync    bool   `json:"sync"`
}

func (rm *Remote) Health(ctx context.Context) (remoteHealth, error) {
	var h remoteHealth
	err := rm.call(ctx, "GET", "/api/health", nil, nil, &h)
	if err == nil && h.Name != "HomeDrive" {
		err = errors.New("That address doesn't look like a HomeDrive.")
	}
	return h, err
}

type signIn struct {
	Token     string `json:"token"`
	DeviceKey string `json:"device_key"`
	DeviceID  string `json:"device_id"`
	Username  string `json:"username"`
	IsAdmin   bool   `json:"is_admin"`
}

func (rm *Remote) Login(ctx context.Context, username, password string) (signIn, error) {
	var out signIn
	err := rm.call(ctx, "POST", "/api/login", nil, map[string]string{"username": username, "password": password}, &out)
	return out, err
}

func (rm *Remote) Pair(ctx context.Context, code, username, password, deviceName string) (signIn, error) {
	var out signIn
	err := rm.call(ctx, "POST", "/api/pair", nil, map[string]string{"code": code, "username": username,
		"password": password, "device_name": deviceName}, &out)
	return out, err
}

func (rm *Remote) RefreshToken(ctx context.Context) (string, error) {
	var out struct {
		Token string `json:"token"`
	}
	if err := rm.call(ctx, "POST", "/api/token/refresh", nil, nil, &out); err != nil {
		return "", err
	}
	if out.Token == "" {
		return "", errors.New("no token in the answer")
	}
	return out.Token, nil
}

type remoteMe struct {
	Username string `json:"username"`
	IsAdmin  bool   `json:"is_admin"`
	Address  string `json:"address"`
}

func (rm *Remote) Me(ctx context.Context) (remoteMe, error) {
	var out remoteMe
	err := rm.call(ctx, "GET", "/api/me", nil, nil, &out)
	return out, err
}

type remoteTree struct {
	Entries    []syncEntry `json:"entries"`
	Unreadable []string    `json:"unreadable"`
}

// SyncTree fetches everything on the server. With the ETag of the last answer,
// notModified says nothing changed (and tree is empty).
func (rm *Remote) SyncTree(ctx context.Context, etag string) (tree remoteTree, newETag string, notModified bool, err error) {
	req, err := rm.newRequest(ctx, "GET", "/api/sync/tree", nil, nil)
	if err != nil {
		return tree, "", false, err
	}
	if etag != "" {
		req.Header.Set("If-None-Match", etag)
	}
	// Go asks for gzip and unpacks it by itself.
	resp, err := rm.do(req)
	if err != nil {
		return tree, "", false, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotModified {
		return tree, etag, true, nil
	}
	if err := json.NewDecoder(resp.Body).Decode(&tree); err != nil {
		return tree, "", false, fmt.Errorf("the list of files from HomeDrive was cut off: %w", err)
	}
	return tree, resp.Header.Get("ETag"), false, nil
}

// Download writes a file to w and returns the server's exact modified time
// and the number of bytes.
func (rm *Remote) Download(ctx context.Context, p string, w io.Writer, progress func(int64)) (float64, int64, error) {
	req, err := rm.newRequest(ctx, "GET", "/api/download", url.Values{"path": {p}}, nil)
	if err != nil {
		return 0, 0, err
	}
	req.Header.Set("Accept-Encoding", "identity")
	resp, err := rm.do(req)
	if err != nil {
		return 0, 0, err
	}
	defer resp.Body.Close()
	modified, _ := strconv.ParseFloat(resp.Header.Get("X-HomeDrive-Modified"), 64)
	n, err := io.Copy(w, &progressReader{r: resp.Body, fn: progress})
	if err != nil {
		return 0, n, err
	}
	if resp.ContentLength >= 0 && n != resp.ContentLength {
		return 0, n, io.ErrUnexpectedEOF
	}
	return modified, n, nil
}

type savedFile struct {
	Path     string  `json:"path"`
	Size     int64   `json:"size"`
	Modified float64 `json:"modified"`
	SHA256   string  `json:"sha256"`
}

// Upload sends one file. With replace, it overwrites name in folder (the old
// copy goes to version history), but only if the server's copy still has the
// modified time ifModified; otherwise the server says 409. Without replace,
// the server may pick a new name if one is taken (see savedFile.Path).
// The returned hash is of the bytes actually sent, to compare with the server's.
func (rm *Remote) Upload(ctx context.Context, folder, name string, f *os.File, size int64,
	replace bool, ifModified *float64, progress func(int64)) (savedFile, string, error) {
	boundary := "homedrive" + randomHex(12)
	disposition := mime.FormatMediaType("form-data", map[string]string{"name": "files", "filename": name})
	if disposition == "" { // names FormatMediaType can't write (shouldn't happen for real names)
		disposition = `form-data; name="files"; filename="` + strings.NewReplacer(`\`, `\\`, `"`, `\"`).Replace(name) + `"`
	}
	head := "--" + boundary + "\r\nContent-Disposition: " + disposition + "\r\nContent-Type: application/octet-stream\r\n\r\n"
	tail := "\r\n--" + boundary + "--\r\n"
	hasher := sha256.New()
	content := io.TeeReader(io.LimitReader(f, size), hasher)
	body := io.MultiReader(strings.NewReader(head), &progressReader{r: content, fn: progress}, strings.NewReader(tail))

	q := url.Values{"path": {folder}}
	if replace {
		q.Set("replace", "true")
		if ifModified != nil {
			q.Set("if_modified", strconv.FormatFloat(*ifModified, 'g', -1, 64))
		}
	}
	req, err := rm.newRequest(ctx, "POST", "/api/upload", q, body)
	if err != nil {
		return savedFile{}, "", err
	}
	req.ContentLength = int64(len(head)) + size + int64(len(tail))
	req.Header.Set("Content-Type", "multipart/form-data; boundary="+boundary)
	resp, err := rm.do(req)
	if err != nil {
		return savedFile{}, "", err
	}
	defer resp.Body.Close()
	var out struct {
		Saved []savedFile `json:"saved"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		return savedFile{}, "", err
	}
	if len(out.Saved) != 1 {
		return savedFile{}, "", errors.New("HomeDrive didn't confirm the upload")
	}
	return out.Saved[0], hex.EncodeToString(hasher.Sum(nil)), nil
}

func (rm *Remote) Mkdir(ctx context.Context, p string) error {
	err := rm.call(ctx, "POST", "/api/mkdir", nil, map[string]string{"path": p}, nil)
	if statusOf(err) == 409 {
		return nil // already there
	}
	return err
}

func (rm *Remote) Move(ctx context.Context, src, dst string) error {
	return rm.call(ctx, "POST", "/api/move", nil, map[string]string{"src": src, "dst": dst}, nil)
}

// Delete moves something to HomeDrive's Trash. With ifModified (files), only if
// it's still the version this computer saw.
func (rm *Remote) Delete(ctx context.Context, p string, ifModified *float64) error {
	body := map[string]any{"path": p}
	if ifModified != nil {
		body["if_modified"] = *ifModified
	}
	return rm.call(ctx, "POST", "/api/delete", nil, body, nil)
}

func (rm *Remote) Hash(ctx context.Context, p string) (string, error) {
	var out struct {
		SHA256 string `json:"sha256"`
	}
	err := rm.call(ctx, "GET", "/api/hash", url.Values{"path": {p}}, nil, &out)
	return out.SHA256, err
}

type remotePairCode struct {
	Code    string `json:"code"`
	Expires int64  `json:"expires"`
}

func (rm *Remote) NewPairCode(ctx context.Context) (remotePairCode, error) {
	var out remotePairCode
	err := rm.call(ctx, "POST", "/api/devices/code", nil, map[string]string{}, &out)
	return out, err
}

func (rm *Remote) RemoveDevice(ctx context.Context, id string) error {
	return rm.call(ctx, "DELETE", "/api/devices/"+url.PathEscape(id), nil, nil, nil)
}

type progressReader struct {
	r  io.Reader
	fn func(int64)
}

func (p *progressReader) Read(b []byte) (int, error) {
	n, err := p.r.Read(b)
	if n > 0 && p.fn != nil {
		p.fn(int64(n))
	}
	return n, err
}

// friendlyRemoteError: an error to show to a person.
func friendlyRemoteError(err error) string {
	switch {
	case err == nil:
		return ""
	case needsPairing(err):
		return "This computer was removed from your HomeDrive. Sign in again to keep syncing."
	case statusOf(err) == 401:
		return "Your sign-in ran out. Sign in again to keep syncing."
	case statusOf(err) != 0:
		return err.Error()
	case errors.Is(err, context.DeadlineExceeded):
		return "HomeDrive took too long to answer."
	}
	var ne net.Error
	if errors.As(err, &ne) || strings.Contains(err.Error(), "connect") || strings.Contains(err.Error(), "no such host") {
		return "Can't reach your HomeDrive. Check the internet connection, and that the HomeDrive computer is on."
	}
	return err.Error()
}
