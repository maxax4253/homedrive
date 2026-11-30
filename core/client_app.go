package main

// "Connect to my HomeDrive": the Windows and Linux app set up to keep a folder
// on this computer in sync with a HomeDrive somewhere else (instead of keeping
// the files here). Same app, the other choice in the setup window.
//
// What's kept (all in the app's data folder):
//   app.json          mode "connect" plus the server, account and folder
//   client-auth.json  this computer's sign-in and device key (private to you)
//   sync-state.json   what every file looked like at the last sync

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"sort"
	"strings"
	"time"
)

const clientAuthFile = "client-auth.json"

// ClientSettings: the connection, when this computer syncs with another HomeDrive.
type ClientSettings struct {
	Server   string   `json:"server"`
	Username string   `json:"username"`
	IsAdmin  bool     `json:"is_admin"`
	DeviceID string   `json:"device_id"`
	Folder   string   `json:"folder"` // "" until chosen
	Exclude  []string `json:"exclude"`
	Paused   bool     `json:"paused"`
}

type clientAuth struct {
	Token     string `json:"token"`
	DeviceKey string `json:"device_key"`
}

func (a *App) clientMode() bool {
	s := a.settings.Load()
	return s != nil && s.Mode == modeConnect
}

func (a *App) loadClientAuth() (clientAuth, error) {
	var ca clientAuth
	b, err := os.ReadFile(filepath.Join(a.dataDir, clientAuthFile))
	if err != nil {
		return ca, err
	}
	err = json.Unmarshal(b, &ca)
	return ca, err
}

func (a *App) saveClientAuth(ca clientAuth) error {
	b, _ := json.Marshal(ca)
	return writeAtomic(filepath.Join(a.dataDir, clientAuthFile), b, 0o600)
}

// saveSettings stores the settings (and makes them current).
func (a *App) saveSettings(s *AppSettings) error {
	b, _ := json.MarshalIndent(s, "", "  ")
	if err := writeAtomic(filepath.Join(a.dataDir, appSettings), b, 0o600); err != nil {
		return err
	}
	a.settings.Store(s)
	return nil
}

// updateClient changes the saved connection settings.
func (a *App) updateClient(change func(*ClientSettings)) error {
	s := a.settings.Load()
	if s == nil || s.Client == nil {
		return errors.New("not connected")
	}
	next := *s
	c := *s.Client
	c.Exclude = append([]string(nil), s.Client.Exclude...)
	change(&c)
	next.Client = &c
	return a.saveSettings(&next)
}

func deviceNameHere() string {
	host, _ := os.Hostname()
	if i := strings.Index(host, "."); i > 0 {
		host = host[:i]
	}
	if r := []rune(host); len(r) > 40 {
		host = string(r[:40])
	}
	osName := map[string]string{"windows": "Windows", "linux": "Linux", "darwin": "Mac"}[runtime.GOOS]
	if osName == "" {
		osName = runtime.GOOS
	}
	if host == "" {
		return "Computer (" + osName + ")"
	}
	return host + " (" + osName + ")"
}

// defaultSyncFolder: ~/HomeDrive, or the next free name if that's in use.
func defaultSyncFolder() string {
	home, err := os.UserHomeDir()
	if err != nil {
		return ""
	}
	for _, name := range []string{"HomeDrive", "HomeDrive 2", "HomeDrive 3", "HomeDrive 4"} {
		p := filepath.Join(home, name)
		if len(folderContents(p, 1)) == 0 {
			return p
		}
	}
	return filepath.Join(home, "HomeDrive "+randomHex(2))
}

// startClient starts syncing with the saved settings.
func (a *App) startClient() error {
	s := a.settings.Load()
	if s == nil || s.Client == nil {
		return errors.New("not connected")
	}
	c := s.Client
	ca, err := a.loadClientAuth()
	if err != nil {
		return fmt.Errorf("this computer's HomeDrive sign-in is missing: %w", err)
	}
	rm := NewRemote(c.Server, ca.Token, ca.DeviceKey)
	a.clientRemote.Store(rm)
	if c.Folder == "" {
		return nil // still choosing where the files go
	}
	var protected []string
	if !c.IsAdmin {
		protected = []string{sharedName}
	}
	cfg := SyncConfig{Root: c.Folder, Server: c.Server + " " + c.Username, Exclude: c.Exclude, Protected: protected,
		DataDir: a.dataDir, WindowsNames: runtime.GOOS == "windows",
		TokenRefreshed: func(token string) {
			if cur, err := a.loadClientAuth(); err == nil {
				cur.Token = token
				_ = a.saveClientAuth(cur)
			}
		},
		AutoExcluded: func(name string) {
			_ = a.updateClient(func(c *ClientSettings) {
				for _, e := range c.Exclude {
					if e == name {
						return
					}
				}
				c.Exclude = append(c.Exclude, name)
			})
		}}
	sy, err := NewSyncer(cfg, rm)
	if err != nil {
		return err
	}
	sy.SetPaused(c.Paused)
	ctx, cancel := context.WithCancel(a.ctx)
	a.clientMu.Lock()
	a.clientStop = func() {
		cancel()
		<-sy.done
	}
	a.clientMu.Unlock()
	a.syncer.Store(sy)
	go func() {
		sy.Run(ctx)
		close(sy.done)
	}()
	log.Printf("HomeDrive %s is syncing %s with %s", Version, c.Folder, c.Server)
	return nil
}

// stopClient stops syncing (waiting for the current step to finish).
func (a *App) stopClient() {
	a.clientMu.Lock()
	stop := a.clientStop
	a.clientStop = nil
	a.clientMu.Unlock()
	if stop != nil {
		stop()
	}
	a.syncer.Store(nil)
}

var codeDigits = regexp.MustCompile(`\D`)

// connect signs this computer in to a HomeDrive (with a pairing code).
func (a *App) connect(r *http.Request) (any, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.SetupDone() {
		return nil, fail(409, "HomeDrive is already set up on this computer.")
	}
	if a.setupTries++; a.setupTries > appSetupLimit {
		return nil, fail(429, "Too many tries. Quit HomeDrive and open it again.")
	}
	var body struct {
		Server   string `json:"server"`
		Username string `json:"username"`
		Password string `json:"password"`
		Code     string `json:"code"`
	}
	if err := decode(r, &body); err != nil {
		return nil, err
	}
	server, err := cleanServerAddress(body.Server)
	if err != nil {
		return nil, fail(400, err.Error())
	}
	user := strings.ToLower(strings.TrimSpace(body.Username))
	if user == "" || body.Password == "" {
		return nil, fail(400, "Type your name and password.")
	}
	ctx, cancel := context.WithTimeout(r.Context(), 45*time.Second)
	defer cancel()
	rm := NewRemote(server, "", "")
	h, err := rm.Health(ctx)
	if err != nil {
		return nil, fail(400, connectError(err))
	}
	if !h.Sync {
		return nil, fail(400, "That HomeDrive needs an update first: open HomeDrive on the computer it runs on and update it.")
	}
	code := codeDigits.ReplaceAllString(body.Code, "")
	var in signIn
	if h.Pairing {
		if len(code) != 6 {
			return nil, fail(400, "Type the 6-digit pairing code. Get one on a device that's already signed in: Settings → Devices → Add a device.")
		}
		in, err = rm.Pair(ctx, code, user, body.Password, deviceNameHere())
	} else {
		in, err = rm.Login(ctx, user, body.Password)
	}
	if err != nil {
		return nil, fail(400, connectError(err))
	}
	if err := a.saveClientAuth(clientAuth{Token: in.Token, DeviceKey: in.DeviceKey}); err != nil {
		return nil, err
	}
	a.setupTries = 0
	s := &AppSettings{Mode: modeConnect, Client: &ClientSettings{Server: server, Username: in.Username, IsAdmin: in.IsAdmin,
		DeviceID: in.DeviceID}}
	if in.IsAdmin {
		s.Client.Exclude = []string{usersDir} // everyone else's files: not here, unless asked for
	}
	if err := a.saveSettings(s); err != nil {
		return nil, err
	}
	if err := a.startClient(); err != nil {
		return nil, err
	}
	return a.state(), nil
}

func connectError(err error) string {
	switch {
	case statusOf(err) == 401:
		return "That name or password isn't right."
	case statusOf(err) == 403 && strings.Contains(strings.ToLower(err.Error()), "code"):
		return err.Error()
	case statusOf(err) != 0:
		return err.Error()
	}
	return "Can't reach that address. Check it, and that the HomeDrive computer is on and connected."
}

type topFolder struct {
	Name  string `json:"name"`
	Size  int64  `json:"size"`
	Files int    `json:"files"`
}

// clientFolders lists what's at the top of the HomeDrive, with sizes, for
// choosing what to sync here.
func (a *App) clientFolders(r *http.Request) (any, error) {
	rm := a.clientRemote.Load()
	if rm == nil {
		return nil, fail(409, "Not connected.")
	}
	var body struct {
		Folder string `json:"folder"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	ctx, cancel := context.WithTimeout(r.Context(), 2*time.Minute)
	defer cancel()
	tree, _, _, err := rm.SyncTree(ctx, "")
	if err != nil {
		return nil, fail(502, friendlyRemoteError(err))
	}
	tops := map[string]*topFolder{}
	var looseSize int64
	looseFiles := 0
	for _, e := range tree.Entries {
		if pathIgnored(e.Path) {
			continue
		}
		top := topName(e.Path)
		if top == e.Path && !e.IsDir {
			looseSize += e.Size
			looseFiles++
			continue
		}
		t := tops[top]
		if t == nil {
			t = &topFolder{Name: top}
			tops[top] = t
		}
		if !e.IsDir {
			t.Size += e.Size
			t.Files++
		}
	}
	list := []topFolder{}
	for _, t := range tops {
		list = append(list, *t)
	}
	sort.Slice(list, func(i, j int) bool { return strings.ToLower(list[i].Name) < strings.ToLower(list[j].Name) })
	where := body.Folder
	if where == "" {
		if s := a.settings.Load(); s != nil && s.Client != nil && s.Client.Folder != "" {
			where = s.Client.Folder
		} else {
			where = defaultSyncFolder()
		}
	}
	free := freeSpaceNear(where)
	return map[string]any{"folders": list, "loose_size": looseSize, "loose_files": looseFiles, "free": free}, nil
}

// freeSpaceNear: free space on the disk a folder is (or will be) on.
func freeSpaceNear(p string) int64 {
	for p != "" {
		if _, _, free := diskSpace(p); free > 0 {
			return free
		}
		parent := filepath.Dir(p)
		if parent == p {
			break
		}
		p = parent
	}
	return 0
}

// clientStart picks the folder (and what to sync) and starts syncing.
func (a *App) clientStart(r *http.Request) (any, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	s := a.settings.Load()
	if s == nil || s.Client == nil {
		return nil, fail(409, "Connect to your HomeDrive first.")
	}
	var body struct {
		Folder      string   `json:"folder"`
		Exclude     []string `json:"exclude"`
		UseExisting bool     `json:"use_existing"`
	}
	if err := decode(r, &body); err != nil {
		return nil, err
	}
	root, err := a.checkSyncFolder(body.Folder)
	if err != nil {
		return nil, err
	}
	if ask := existingFolderCheck(root, body.UseExisting); ask != nil {
		ask["merge"] = true
		return ask, nil
	}
	if err := os.MkdirAll(root, 0o755); err != nil {
		return nil, fail(400, "Can't use that folder: "+err.Error())
	}
	a.stopClient()
	_ = os.Remove(filepath.Join(a.dataDir, syncStateFile)) // a new folder starts fresh
	if err := a.updateClient(func(c *ClientSettings) {
		c.Folder = root
		if body.Exclude != nil {
			c.Exclude = cleanExclude(body.Exclude)
		}
	}); err != nil {
		return nil, err
	}
	if err := a.startClient(); err != nil {
		return nil, err
	}
	if a.autostartOnSetup && !autostartOn() {
		if err := setAutostart(true); err != nil {
			log.Printf("couldn't turn on start-at-login: %v", err)
		}
	}
	return a.state(), nil
}

func cleanExclude(names []string) []string {
	out := []string{}
	seen := map[string]bool{}
	for _, n := range names {
		n = strings.Trim(n, "/")
		if n == "" || strings.Contains(n, "/") || seen[n] {
			continue
		}
		seen[n] = true
		out = append(out, n)
	}
	sort.Strings(out)
	return out
}

func (a *App) checkSyncFolder(typed string) (string, error) {
	root, err := cleanFolder(typed)
	if err != nil {
		return "", fail(400, err.Error())
	}
	if within(root, a.dataDir) || within(a.dataDir, root) {
		return "", fail(400, "Pick a different folder: that one is where HomeDrive keeps its own settings.")
	}
	return root, nil
}

func (a *App) clientRoutes(mux *http.ServeMux) {
	route := func(pattern string, h func(*http.Request) (any, error)) {
		mux.HandleFunc(pattern, a.only(a.api(h)))
	}
	route("POST /app/api/connect", a.connect)
	route("POST /app/api/client/folders", a.clientFolders)
	route("POST /app/api/client/start", a.clientStart)
	route("POST /app/api/client/exclude", func(r *http.Request) (any, error) {
		var body struct {
			Exclude []string `json:"exclude"`
		}
		if err := decode(r, &body); err != nil {
			return nil, err
		}
		ex := cleanExclude(body.Exclude)
		if err := a.updateClient(func(c *ClientSettings) { c.Exclude = ex }); err != nil {
			return nil, fail(409, err.Error())
		}
		if sy := a.syncer.Load(); sy != nil {
			sy.SetExclude(ex)
		}
		return a.state(), nil
	})
	route("POST /app/api/client/pause", func(r *http.Request) (any, error) {
		var body struct {
			Paused bool `json:"paused"`
		}
		if err := decode(r, &body); err != nil {
			return nil, err
		}
		if err := a.setPaused(body.Paused); err != nil {
			return nil, fail(409, err.Error())
		}
		return a.state(), nil
	})
	route("POST /app/api/client/sync-now", func(r *http.Request) (any, error) {
		if sy := a.syncer.Load(); sy != nil {
			sy.Wake()
		}
		return nil, nil
	})
	route("POST /app/api/client/answer", func(r *http.Request) (any, error) {
		var body struct {
			Where  string `json:"where"`
			Remove bool   `json:"remove"`
		}
		if err := decode(r, &body); err != nil {
			return nil, err
		}
		if sy := a.syncer.Load(); sy != nil {
			sy.Answer(body.Where, body.Remove)
		}
		return a.state(), nil
	})
	route("POST /app/api/client/open-folder", func(r *http.Request) (any, error) {
		if s := a.settings.Load(); s != nil && s.Client != nil && s.Client.Folder != "" {
			return nil, openInSystem(s.Client.Folder)
		}
		return nil, fail(409, "No folder yet.")
	})
	route("POST /app/api/client/open-web", func(r *http.Request) (any, error) {
		if s := a.settings.Load(); s != nil && s.Client != nil {
			return nil, openInSystem(s.Client.Server)
		}
		return nil, fail(409, "Not connected.")
	})
	route("POST /app/api/client/pair-code", func(r *http.Request) (any, error) {
		rm := a.clientRemote.Load()
		if rm == nil {
			return nil, fail(409, "Not connected.")
		}
		code, err := rm.NewPairCode(r.Context())
		if err != nil {
			return nil, fail(502, friendlyRemoteError(err))
		}
		s := a.settings.Load()
		return map[string]any{"code": code.Code, "expires": code.Expires, "username": s.Client.Username}, nil
	})
	route("POST /app/api/client/signin", a.clientSignIn)
	route("POST /app/api/client/change-folder", func(r *http.Request) (any, error) {
		var body struct {
			Folder      string `json:"folder"`
			UseExisting bool   `json:"use_existing"`
		}
		if err := decode(r, &body); err != nil {
			return nil, err
		}
		s := a.settings.Load()
		if s == nil || s.Client == nil {
			return nil, fail(409, "Not connected.")
		}
		root, err := a.checkSyncFolder(body.Folder)
		if err != nil {
			return nil, err
		}
		if strings.EqualFold(root, s.Client.Folder) {
			return nil, fail(400, "HomeDrive already uses that folder.")
		}
		if ask := existingFolderCheck(root, body.UseExisting); ask != nil {
			ask["merge"] = true
			return ask, nil
		}
		if err := os.MkdirAll(root, 0o755); err != nil {
			return nil, fail(400, "Can't use that folder: "+err.Error())
		}
		a.stopClient()
		_ = os.Remove(filepath.Join(a.dataDir, syncStateFile))
		if err := a.updateClient(func(c *ClientSettings) { c.Folder = root }); err != nil {
			return nil, err
		}
		if err := a.startClient(); err != nil {
			return nil, err
		}
		return a.state(), nil
	})
	route("POST /app/api/client/disconnect", func(r *http.Request) (any, error) {
		a.mu.Lock()
		defer a.mu.Unlock()
		s := a.settings.Load()
		if s == nil || s.Client == nil {
			return nil, fail(409, "Not connected.")
		}
		a.stopClient()
		if rm := a.clientRemote.Load(); rm != nil && s.Client.DeviceID != "" {
			ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
			_ = rm.RemoveDevice(ctx, s.Client.DeviceID) // best effort: it's removed here either way
			cancel()
		}
		a.clientRemote.Store(nil)
		for _, f := range []string{clientAuthFile, syncStateFile, appSettings} {
			if err := os.Remove(filepath.Join(a.dataDir, f)); err != nil && !errors.Is(err, fs.ErrNotExist) {
				return nil, err
			}
		}
		a.settings.Store(nil)
		log.Printf("signed out of %s; the files in %s were left as they are", s.Client.Server, s.Client.Folder)
		return a.state(), nil
	})
}

func (a *App) setPaused(p bool) error {
	if err := a.updateClient(func(c *ClientSettings) { c.Paused = p }); err != nil {
		return err
	}
	if sy := a.syncer.Load(); sy != nil {
		sy.SetPaused(p)
	}
	return nil
}

// clientSignIn: the sign-in ran out or this computer was removed: sign in
// again (with a new pairing code if it was removed).
func (a *App) clientSignIn(r *http.Request) (any, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	s := a.settings.Load()
	if s == nil || s.Client == nil {
		return nil, fail(409, "Not connected.")
	}
	if a.setupTries++; a.setupTries > appSetupLimit {
		return nil, fail(429, "Too many tries. Quit HomeDrive and open it again.")
	}
	var body struct {
		Password string `json:"password"`
		Code     string `json:"code"`
	}
	if err := decode(r, &body); err != nil {
		return nil, err
	}
	ca, _ := a.loadClientAuth()
	ctx, cancel := context.WithTimeout(r.Context(), 45*time.Second)
	defer cancel()
	rm := NewRemote(s.Client.Server, "", ca.DeviceKey)
	var in signIn
	var err error
	code := codeDigits.ReplaceAllString(body.Code, "")
	if code != "" {
		rm.setAuth("", "")
		in, err = rm.Pair(ctx, code, s.Client.Username, body.Password, deviceNameHere())
	} else {
		in, err = rm.Login(ctx, s.Client.Username, body.Password)
		in.DeviceKey, in.DeviceID = ca.DeviceKey, s.Client.DeviceID
	}
	if err != nil {
		if needsPairing(err) {
			return map[string]any{"needs_code": true}, nil
		}
		return nil, fail(400, connectError(err))
	}
	// Login alone doesn't check the device: make sure this one still counts.
	check := NewRemote(s.Client.Server, in.Token, in.DeviceKey)
	if _, err := check.Me(ctx); needsPairing(err) {
		return map[string]any{"needs_code": true}, nil
	}
	if err := a.saveClientAuth(clientAuth{Token: in.Token, DeviceKey: in.DeviceKey}); err != nil {
		return nil, err
	}
	if in.DeviceID != s.Client.DeviceID {
		_ = a.updateClient(func(c *ClientSettings) { c.DeviceID = in.DeviceID })
	}
	a.setupTries = 0
	if rm := a.clientRemote.Load(); rm != nil {
		rm.setAuth(in.Token, in.DeviceKey)
	}
	if sy := a.syncer.Load(); sy != nil {
		sy.Wake()
	}
	return a.state(), nil
}

// clientState: what the page shows when connected.
func (a *App) clientState(out map[string]any, s *AppSettings) {
	c := s.Client
	cs := map[string]any{"server": c.Server, "username": c.Username, "is_admin": c.IsAdmin, "folder": c.Folder,
		"exclude": c.Exclude, "paused": c.Paused, "needs_folder": c.Folder == ""}
	if c.Folder == "" {
		cs["default_folder"] = defaultSyncFolder()
	}
	if sy := a.syncer.Load(); sy != nil {
		cs["status"] = sy.Status()
	}
	if c.Folder != "" {
		cs["free"] = freeSpaceNear(c.Folder)
	}
	out["client"] = cs
}

// clientTrayStatus: the one-line status in the tray menu.
func (a *App) clientTrayStatus() string {
	s := a.settings.Load()
	if s == nil || s.Client == nil || s.Client.Folder == "" {
		return "Choose a folder to finish setting up"
	}
	sy := a.syncer.Load()
	if sy == nil {
		return "Not syncing (open HomeDrive for details)"
	}
	st := sy.Status()
	switch st.State {
	case "syncing":
		if n := st.Uploads + st.Downloads; n > 0 {
			return fmt.Sprintf("Syncing %d %s…", n, plural(n, "file", "files"))
		}
		return "Syncing…"
	case "idle":
		if st.Question != nil {
			return "Waiting for you (open HomeDrive)"
		}
		return "Up to date"
	case "paused":
		return "Paused"
	case "offline":
		return "Can't reach HomeDrive right now"
	case "signin":
		return "Sign in again (open HomeDrive)"
	case "folder-missing":
		return "Your HomeDrive folder is missing"
	case "error":
		return "Problem syncing (open HomeDrive)"
	}
	return "Starting…"
}

func plural(n int, one, many string) string {
	if n == 1 {
		return one
	}
	return many
}
