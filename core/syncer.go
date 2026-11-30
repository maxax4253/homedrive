package main

// Folder sync: keeps a folder on this computer and your HomeDrive the same,
// both ways, like the Dropbox or Google Drive apps. Used when the Windows or
// Linux app is set to "Connect to my HomeDrive".
//
// Each pass compares three things for every file: the server now, this
// computer now, and the baseline (both sides right after the last sync). See
// syncrules.go for the rules. A few promises the code below keeps:
//
//   - Nothing is deleted on a guess. A file is only deleted (on either side)
//     when it was in sync before, is unchanged on the side being deleted from,
//     and is gone from the other side. Deleted things go to HomeDrive's Trash.
//   - Lots of deletions at once (an accident, a drive that came unplugged)
//     wait for a yes from you.
//   - Folders either side couldn't read are left alone, never taken as empty.
//   - If both sides changed, both copies are kept.
//   - Every step is safe to stop half-way (crash, power cut): the next pass
//     picks up from what's actually on disk, comparing contents where unsure.

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"hash/fnv"
	"io"
	"io/fs"
	"log"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	syncStateFile   = "sync-state.json"
	syncWorkDir     = ".homedrive" // inside the synced folder: downloads in progress
	syncRemoteEvery = 30 * time.Second
	syncMinFree     = 1 << 30 // leave at least 1 GB free on this computer
)

// SyncConfig: what to sync where.
type SyncConfig struct {
	Root           string   // the folder on this computer
	Server         string   // which HomeDrive and account (the baselines belong to it)
	Exclude        []string // top-level folders not synced here
	Protected      []string // top-level folders the server won't delete (Shared, for everyone but the admin)
	DataDir        string   // where the sync state is kept
	WindowsNames   bool     // skip names Windows can't store
	TokenRefreshed func(token string)
	AutoExcluded   func(name string) // a protected folder was deleted here: stop syncing it
}

// syncState is saved between runs.
type syncState struct {
	Version   int                 `json:"version"`
	Root      string              `json:"root"`
	Server    string              `json:"server"`
	Baselines map[string]baseline `json:"files"`
	Dirs      map[string]bool     `json:"dirs"`
	Refreshed int64               `json:"token_refreshed"`
}

type SyncActivity struct {
	Time int64  `json:"time"`
	Text string `json:"text"`
}

type SyncProblem struct {
	Path string `json:"path"`
	Text string `json:"text"`
}

// DeleteQuestion: lots of deletions are waiting for a yes.
type DeleteQuestion struct {
	Where    string   `json:"where"` // "here" (deleted on this computer) or "server" (deleted on HomeDrive)
	Count    int      `json:"count"`
	Examples []string `json:"examples"`
}

type SyncStatus struct {
	State     string          `json:"state"` // starting, syncing, idle, paused, offline, error, signin, folder-missing
	Message   string          `json:"message"`
	LastSync  int64           `json:"last_sync"`
	Files     int             `json:"files"`
	Uploads   int             `json:"uploads"`
	Downloads int             `json:"downloads"`
	BytesLeft int64           `json:"bytes_left"`
	Current   string          `json:"current"`
	Activity  []SyncActivity  `json:"activity"`
	Problems  []SyncProblem   `json:"problems"`
	Question  *DeleteQuestion `json:"question,omitempty"`
}

type deleteAnswer struct {
	where  string
	remove bool // true: delete them on the other side too; false: put them back
	count  int
}

// syncCounts: what a pass did (for tests and the activity line).
type syncCounts struct {
	Uploads, Downloads, ServerMoves, LocalMoves, ServerDeletes, LocalRemoves, Conflicts, Mkdirs int
}

type Syncer struct {
	cfg    SyncConfig
	remote *Remote
	now    func() time.Time

	caseInsensitive bool
	caseChecked     bool

	mu       sync.Mutex
	state    syncState
	status   SyncStatus
	answer   *deleteAnswer
	paused   bool
	exclude  []string
	wake     chan struct{}
	counts   syncCounts
	lastSave time.Time
	dirty    bool

	etag  string
	cache *remoteTree

	keptNoted map[string]bool // excluded files with changes, already mentioned
	done      chan struct{}   // closed when Run returns (set by whoever runs it)
}

var (
	errFolderMissing = errors.New("folder missing")
	errChanged       = errors.New("changed while syncing")
)

func NewSyncer(cfg SyncConfig, remote *Remote) (*Syncer, error) {
	sy := &Syncer{cfg: cfg, remote: remote, now: time.Now, wake: make(chan struct{}, 1),
		exclude: append([]string(nil), cfg.Exclude...), keptNoted: map[string]bool{}, done: make(chan struct{})}
	sy.status.State = "starting"
	if err := sy.loadState(); err != nil {
		return nil, err
	}
	return sy, nil
}

// ---------------------------------------------------------------- state

func (sy *Syncer) statePath() string { return filepath.Join(sy.cfg.DataDir, syncStateFile) }

func (sy *Syncer) loadState() error {
	fresh := syncState{Version: 1, Root: sy.cfg.Root, Server: sy.cfg.Server,
		Baselines: map[string]baseline{}, Dirs: map[string]bool{}}
	b, err := os.ReadFile(sy.statePath())
	if errors.Is(err, fs.ErrNotExist) {
		sy.state = fresh
		return nil
	}
	if err != nil {
		return err
	}
	var st syncState
	if err := json.Unmarshal(b, &st); err != nil || st.Baselines == nil {
		// Damaged: start over. Without baselines nothing can be taken as deleted,
		// so the worst case is comparing contents once.
		_ = os.Rename(sy.statePath(), sy.statePath()+".damaged")
		log.Printf("sync: the saved sync state was damaged; starting fresh")
		sy.state = fresh
		return nil
	}
	if st.Root != sy.cfg.Root || st.Server != sy.cfg.Server {
		// Another folder or account: these baselines mean nothing here.
		sy.state = fresh
		return nil
	}
	if st.Dirs == nil {
		st.Dirs = map[string]bool{}
	}
	sy.state = st
	return nil
}

// saveState writes the state if it changed (at most every 2 seconds unless forced).
func (sy *Syncer) saveState(force bool) {
	sy.mu.Lock()
	if !sy.dirty || (!force && time.Since(sy.lastSave) < 2*time.Second) {
		sy.mu.Unlock()
		return
	}
	b, err := json.Marshal(&sy.state)
	sy.dirty = false
	sy.lastSave = time.Now()
	sy.mu.Unlock()
	if err == nil {
		err = writeAtomic(sy.statePath(), b, 0o600)
	}
	if err != nil {
		log.Printf("sync: couldn't save the sync state: %v", err)
		sy.mu.Lock()
		sy.dirty = true
		sy.mu.Unlock()
	}
}

func (sy *Syncer) setBaseline(p string, b *baseline) {
	sy.mu.Lock()
	if b == nil {
		delete(sy.state.Baselines, p)
	} else {
		sy.state.Baselines[p] = *b
	}
	sy.dirty = true
	sy.mu.Unlock()
}

func (sy *Syncer) getBaseline(p string) (baseline, bool) {
	sy.mu.Lock()
	defer sy.mu.Unlock()
	b, ok := sy.state.Baselines[p]
	return b, ok
}

func (sy *Syncer) setDir(p string, on bool) {
	sy.mu.Lock()
	if on {
		sy.state.Dirs[p] = true
	} else {
		delete(sy.state.Dirs, p)
	}
	sy.dirty = true
	sy.mu.Unlock()
}

// forgetUnder drops every baseline and folder record at or under dir.
func (sy *Syncer) forgetUnder(dir string) {
	sy.mu.Lock()
	for p := range sy.state.Baselines {
		if under(p, dir) {
			delete(sy.state.Baselines, p)
		}
	}
	for p := range sy.state.Dirs {
		if under(p, dir) {
			delete(sy.state.Dirs, p)
		}
	}
	sy.dirty = true
	sy.mu.Unlock()
}

// moveUnder re-files every record under from to the same place under to.
func (sy *Syncer) moveUnder(from, to string) {
	sy.mu.Lock()
	for p, b := range sy.state.Baselines {
		if under(p, from) {
			delete(sy.state.Baselines, p)
			sy.state.Baselines[to+strings.TrimPrefix(p, from)] = b
		}
	}
	for p := range sy.state.Dirs {
		if under(p, from) {
			delete(sy.state.Dirs, p)
			sy.state.Dirs[to+strings.TrimPrefix(p, from)] = true
		}
	}
	sy.dirty = true
	sy.mu.Unlock()
}

// ---------------------------------------------------------------- status

func (sy *Syncer) Status() SyncStatus {
	sy.mu.Lock()
	defer sy.mu.Unlock()
	st := sy.status
	st.Files = len(sy.state.Baselines)
	st.Activity = append([]SyncActivity(nil), sy.status.Activity...)
	st.Problems = append([]SyncProblem(nil), sy.status.Problems...)
	if sy.paused && st.State != "signin" && st.State != "folder-missing" {
		st.State = "paused"
	}
	return st
}

func (sy *Syncer) Counts() syncCounts {
	sy.mu.Lock()
	defer sy.mu.Unlock()
	return sy.counts
}

func (sy *Syncer) setState(state, msg string) {
	sy.mu.Lock()
	sy.status.State, sy.status.Message = state, msg
	sy.mu.Unlock()
}

func (sy *Syncer) note(format string, args ...any) {
	text := fmt.Sprintf(format, args...)
	log.Printf("sync: %s", text)
	sy.mu.Lock()
	sy.status.Activity = append([]SyncActivity{{Time: sy.now().Unix(), Text: text}}, sy.status.Activity...)
	if len(sy.status.Activity) > 50 {
		sy.status.Activity = sy.status.Activity[:50]
	}
	sy.mu.Unlock()
}

func (sy *Syncer) count(f func(*syncCounts)) {
	sy.mu.Lock()
	f(&sy.counts)
	sy.mu.Unlock()
}

// ---------------------------------------------------------------- controls

func (sy *Syncer) Wake() {
	select {
	case sy.wake <- struct{}{}:
	default:
	}
}

func (sy *Syncer) SetPaused(p bool) {
	sy.mu.Lock()
	sy.paused = p
	sy.mu.Unlock()
	sy.Wake()
}

func (sy *Syncer) Paused() bool {
	sy.mu.Lock()
	defer sy.mu.Unlock()
	return sy.paused
}

func (sy *Syncer) SetExclude(names []string) {
	sy.mu.Lock()
	sy.exclude = append([]string(nil), names...)
	sy.mu.Unlock()
	sy.Wake()
}

// Answer the delete question: remove=true deletes them on the other side
// too, false puts them back.
func (sy *Syncer) Answer(where string, remove bool) {
	sy.mu.Lock()
	if q := sy.status.Question; q != nil && q.Where == where {
		sy.answer = &deleteAnswer{where: where, remove: remove, count: q.Count}
		sy.status.Question = nil
	}
	sy.mu.Unlock()
	sy.Wake()
}

func (sy *Syncer) excluded(name string, list []string) bool {
	for _, e := range list {
		if e == name || (sy.caseInsensitive && strings.EqualFold(e, name)) {
			return true
		}
	}
	return false
}

// ---------------------------------------------------------------- the local folder

func (sy *Syncer) local(p string) string {
	return filepath.Join(sy.cfg.Root, filepath.FromSlash(p))
}

func (sy *Syncer) workDir() string { return filepath.Join(sy.cfg.Root, syncWorkDir) }

type localScan struct {
	files      map[string]localFile
	dirs       map[string]bool
	unreadable []string
	signature  uint64
}

// scanLocal lists everything in the synced folder, skipping ignored names,
// excluded top-level folders, links and HomeDrive's own work folder.
func scanLocal(root string, skipTop func(string) bool) localScan {
	sc := localScan{files: map[string]localFile{}, dirs: map[string]bool{}}
	h := fnv.New64a()
	_ = filepath.WalkDir(root, func(p string, d fs.DirEntry, err error) error {
		if p == root {
			if err != nil {
				sc.unreadable = append(sc.unreadable, "")
				return filepath.SkipDir
			}
			return nil
		}
		rel, rerr := filepath.Rel(root, p)
		if rerr != nil {
			return nil
		}
		rel = filepath.ToSlash(rel)
		name := d.Name()
		if rel == syncWorkDir || syncIgnored(name) || (!strings.Contains(rel, "/") && skipTop(name)) {
			if d.IsDir() {
				return filepath.SkipDir
			}
			return nil
		}
		if err != nil {
			if d != nil && d.IsDir() {
				sc.unreadable = append(sc.unreadable, rel)
				return filepath.SkipDir
			}
			return nil // gone since its folder was read
		}
		switch {
		case d.IsDir():
			sc.dirs[rel] = true
			_, _ = io.WriteString(h, "d"+rel+"\x00")
		case d.Type().IsRegular():
			info, err := entryInfo(p, d)
			if err != nil || !info.Mode().IsRegular() {
				return nil
			}
			lf := localFile{ModNanos: info.ModTime().UnixNano(), Size: info.Size()}
			sc.files[rel] = lf
			_, _ = io.WriteString(h, "f"+rel+"\x00"+strconv.FormatInt(lf.ModNanos, 10)+":"+strconv.FormatInt(lf.Size, 10)+"\x00")
		}
		return nil
	})
	sc.signature = h.Sum64()
	return sc
}

func statLocal(path string) (localFile, bool) {
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() {
		return localFile{}, false
	}
	return localFile{ModNanos: info.ModTime().UnixNano(), Size: info.Size()}, true
}

// detectCaseInsensitive: Windows and macOS folders usually treat "a" and "A" as the same name.
func detectCaseInsensitive(dir string) bool {
	name := "Case-Check-" + randomHex(4)
	p := filepath.Join(dir, name)
	f, err := os.Create(p)
	if err != nil {
		return runtime.GOOS == "windows" || runtime.GOOS == "darwin"
	}
	f.Close()
	defer os.Remove(p)
	_, err = os.Stat(filepath.Join(dir, strings.ToUpper(name)))
	return err == nil
}

func sha256Local(path string) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

// junkFiles: what Windows and macOS leave in folders, removed together with a
// folder that was deleted on HomeDrive.
func junkFile(name string) bool {
	l := strings.ToLower(name)
	return l == ".ds_store" || l == "thumbs.db" || l == "desktop.ini" || l == "icon\r"
}

// removeEmptyDirs removes dir and the folders inside it that are empty (apart
// from junk files). Anything else in them stays, and so do they.
func removeEmptyDirs(dir string) bool {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return false
	}
	empty := true
	for _, e := range entries {
		p := filepath.Join(dir, e.Name())
		switch {
		case e.IsDir() && e.Type()&fs.ModeSymlink == 0:
			if !removeEmptyDirs(p) {
				empty = false
			}
		case junkFile(e.Name()):
		default:
			empty = false
		}
	}
	if !empty {
		return false
	}
	for _, e := range entries {
		if junkFile(e.Name()) {
			_ = os.Remove(filepath.Join(dir, e.Name()))
		}
	}
	return os.Remove(dir) == nil
}

// ---------------------------------------------------------------- one pass

// plan is everything one pass decided, before doing it.
type plan struct {
	remote      map[string]fileState
	rdirs       map[string]bool
	local       map[string]localFile
	ldirs       map[string]bool
	actions     map[string]syncAction
	waiting     bool
	problems    []SyncProblem
	question    *DeleteQuestion
	exclude     []string
	baselines   map[string]baseline
	bdirs       map[string]bool
	dirDeletes  []string    // folders to move to HomeDrive's Trash as a whole
	localRm     []string    // folders deleted on HomeDrive: remove here once empty
	serverMk    []string    // new folders here: make them on HomeDrive
	localMk     []string    // new folders on HomeDrive: make them here
	dirMoves    [][2]string // folders renamed here: rename on HomeDrive
	localDirMv  [][2]string // folders renamed on HomeDrive: rename here
	fileMoves   [][2]string // files renamed here
	localFileMv [][2]string // files renamed on HomeDrive
	autoExclude []string
}

type passResult struct {
	Did     bool // something was done (another pass soon confirms it all settled)
	Waiting bool // a file is still being written
}

// Pass syncs once.
func (sy *Syncer) Pass(ctx context.Context) (passResult, error) {
	var res passResult
	root := sy.cfg.Root
	if info, err := os.Stat(root); err != nil || !info.IsDir() {
		sy.mu.Lock()
		known := len(sy.state.Baselines) + len(sy.state.Dirs)
		sy.mu.Unlock()
		if known > 0 {
			// Never recreate it empty and sync that: it would look like
			// everything was deleted.
			return res, errFolderMissing
		}
		if err := os.MkdirAll(root, 0o755); err != nil {
			return res, err
		}
	}
	if err := os.MkdirAll(sy.workDir(), 0o755); err != nil {
		return res, fmt.Errorf("can't write in %s: %w", root, err)
	}
	hideFile(sy.workDir())
	if !sy.caseChecked {
		sy.caseInsensitive = detectCaseInsensitive(sy.workDir())
		sy.caseChecked = true
	}
	sy.cleanWorkDir()

	sy.mu.Lock()
	exclude := append([]string(nil), sy.exclude...)
	sy.mu.Unlock()

	// Folders you stopped syncing here: remove the copies that are safely on HomeDrive.
	if sy.cleanExcluded(exclude) {
		res.Did = true
	}

	tree, err := sy.fetchTree(ctx)
	if err != nil {
		return res, err
	}
	scan := scanLocal(root, func(name string) bool { return sy.excluded(name, exclude) })

	pl := sy.makePlan(tree, scan, exclude)
	res.Waiting = pl.waiting

	work := len(pl.actions) + len(pl.dirDeletes) + len(pl.localRm) + len(pl.serverMk) + len(pl.localMk) +
		len(pl.dirMoves) + len(pl.localDirMv) + len(pl.fileMoves) + len(pl.localFileMv) + len(pl.autoExclude)
	sy.mu.Lock()
	if work > 0 {
		sy.status.State, sy.status.Message = "syncing", ""
	}
	sy.status.Problems = pl.problems
	sy.status.Question = pl.question
	uploads, downloads := 0, 0
	var left int64
	for p, a := range pl.actions {
		switch a {
		case actUploadEdit, actUploadNew, actKeepBoth:
			uploads++
			left += pl.local[p].Size
		case actDownload:
			downloads++
			left += pl.remote[p].Size
		}
	}
	sy.status.Uploads, sy.status.Downloads, sy.status.BytesLeft = uploads, downloads, left
	sy.mu.Unlock()

	did, err := sy.carryOut(ctx, pl)
	res.Did = res.Did || did
	sy.saveState(true)
	sy.mu.Lock()
	sy.status.Uploads, sy.status.Downloads, sy.status.BytesLeft, sy.status.Current = 0, 0, 0, ""
	sy.mu.Unlock()
	if err != nil {
		return res, err
	}
	return res, nil
}

func (sy *Syncer) cleanWorkDir() {
	entries, err := os.ReadDir(sy.workDir())
	if err != nil {
		return
	}
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), "dl-") {
			_ = os.Remove(filepath.Join(sy.workDir(), e.Name()))
		}
	}
}

func (sy *Syncer) fetchTree(ctx context.Context) (*remoteTree, error) {
	tree, etag, same, err := sy.remote.SyncTree(ctx, sy.etag)
	if err != nil {
		if statusOf(err) == 404 {
			return nil, &remoteError{Status: 404, Msg: "Your HomeDrive needs an update for folder sync. Update HomeDrive on the computer it runs on."}
		}
		return nil, err
	}
	if same && sy.cache != nil {
		return sy.cache, nil
	}
	if same { // shouldn't happen without a cache: ask again in full
		sy.etag = ""
		return sy.fetchTree(ctx)
	}
	sy.cache, sy.etag = &tree, etag
	return &tree, nil
}

// cleanExcluded: for folders no longer synced here, remove local copies that
// are exactly what's on HomeDrive, and forget them. Copies with changes stay
// (and are remembered, so they're never mistaken for anything else).
func (sy *Syncer) cleanExcluded(exclude []string) bool {
	sy.mu.Lock()
	var paths []string
	for p := range sy.state.Baselines {
		if sy.excluded(topName(p), exclude) {
			paths = append(paths, p)
		}
	}
	var dirs []string
	for p := range sy.state.Dirs {
		if sy.excluded(topName(p), exclude) {
			dirs = append(dirs, p)
		}
	}
	sy.mu.Unlock()
	if len(paths) == 0 && len(dirs) == 0 {
		return false
	}
	did, kept := false, 0
	for _, p := range paths {
		b, _ := sy.getBaseline(p)
		l, ok := statLocal(sy.local(p))
		switch {
		case !ok:
			sy.setBaseline(p, nil)
			did = true
		case !localChanged(l, b):
			if err := os.Remove(sy.local(p)); err == nil || errors.Is(err, fs.ErrNotExist) {
				sy.setBaseline(p, nil)
				did = true
			}
		default:
			if !sy.keptNoted[p] {
				kept++
				sy.keptNoted[p] = true
			}
		}
	}
	sort.Sort(sort.Reverse(sort.StringSlice(dirs)))
	for _, d := range dirs {
		if removeEmptyDirs(sy.local(d)) {
			did = true
		}
		if _, err := os.Lstat(sy.local(d)); errors.Is(err, fs.ErrNotExist) {
			sy.setDir(d, false)
		}
	}
	if kept > 0 {
		sy.note("%d files in folders you stopped syncing had changes that aren't on HomeDrive, so they were left on this computer", kept)
	}
	sy.saveState(true)
	return did
}

func (sy *Syncer) makePlan(tree *remoteTree, scan localScan, exclude []string) *plan {
	now := sy.now()
	pl := &plan{remote: map[string]fileState{}, rdirs: map[string]bool{}, local: map[string]localFile{},
		ldirs: map[string]bool{}, actions: map[string]syncAction{}, exclude: exclude}
	sy.mu.Lock()
	pl.baselines = make(map[string]baseline, len(sy.state.Baselines))
	for p, b := range sy.state.Baselines {
		pl.baselines[p] = b
	}
	pl.bdirs = make(map[string]bool, len(sy.state.Dirs))
	for p := range sy.state.Dirs {
		pl.bdirs[p] = true
	}
	answer := sy.answer
	sy.mu.Unlock()

	problem := func(p, text string) { pl.problems = append(pl.problems, SyncProblem{Path: p, Text: text}) }
	skippedTop := func(p string) bool { return sy.excluded(topName(p), exclude) }

	// Unreadable folders on either side: nothing under them is decided this time.
	var blocked []string
	for _, u := range tree.Unreadable {
		blocked = append(blocked, u)
		problem(u, "HomeDrive couldn't read this folder on its computer, so it's skipped for now.")
	}
	for _, u := range scan.unreadable {
		blocked = append(blocked, u)
		problem(u, "This folder couldn't be read on this computer, so it's skipped for now.")
	}
	isBlocked := func(p string) bool {
		for _, b := range blocked {
			if under(p, b) {
				return true
			}
		}
		return false
	}

	// The server's side. On a case-insensitive folder, two server names that
	// differ only in capitals can't both exist here: the first one wins.
	seenFold := map[string]string{}
	for _, e := range tree.Entries {
		p := e.Path
		if p == "" || pathIgnored(p) || skippedTop(p) {
			continue
		}
		if why := localNameProblem(p, sy.cfg.WindowsNames); why != "" {
			problem(p, why+", so it isn't synced to this computer. Rename it on HomeDrive to sync it.")
			blocked = append(blocked, p)
			continue
		}
		if sy.caseInsensitive {
			f := foldCase(p)
			if other, ok := seenFold[f]; ok && other != p {
				problem(p, "Its name differs from “"+baseName(other)+"” only in capital letters, which this computer can't keep apart, so it isn't synced here.")
				blocked = append(blocked, p)
				continue
			}
			seenFold[f] = p
		}
		if e.IsDir {
			pl.rdirs[p] = true
		} else {
			pl.remote[p] = fileState{Modified: e.Modified, Size: e.Size}
		}
	}

	// This computer's side, spelled like the server where only capitals differ.
	canon := func(p string) string { return p }
	if sy.caseInsensitive {
		known := map[string]string{}
		add := func(p string) {
			if _, ok := known[foldCase(p)]; !ok {
				known[foldCase(p)] = p
			}
		}
		for p := range pl.remote {
			add(p)
		}
		for p := range pl.rdirs {
			add(p)
		}
		for p := range pl.baselines {
			add(p)
		}
		for p := range pl.bdirs {
			add(p)
		}
		canon = func(p string) string {
			parts := strings.Split(p, "/")
			cur := ""
			for _, part := range parts {
				next := part
				if cur != "" {
					next = cur + "/" + part
				}
				if k, ok := known[foldCase(next)]; ok {
					next = k
				}
				cur = next
			}
			return cur
		}
	}
	localName := func(p string) bool {
		for _, part := range strings.Split(p, "/") {
			if why := serverNameProblem(part); why != "" {
				problem(p, why+", so it isn't synced.")
				blocked = append(blocked, p)
				return false
			}
		}
		return true
	}
	for p, l := range scan.files {
		if c := canon(p); localName(c) {
			pl.local[c] = l
		}
	}
	for p := range scan.dirs {
		if c := canon(p); localName(c) {
			pl.ldirs[c] = true
		}
	}

	// Decide every file.
	all := map[string]bool{}
	for p := range pl.remote {
		all[p] = true
	}
	for p := range pl.local {
		all[p] = true
	}
	for p := range pl.baselines {
		if !skippedTop(p) {
			all[p] = true
		}
	}
	for p := range all {
		if isBlocked(p) {
			continue
		}
		var r *fileState
		var l *localFile
		var b *baseline
		if v, ok := pl.remote[p]; ok {
			r = &v
		}
		if v, ok := pl.local[p]; ok {
			l = &v
		}
		if v, ok := pl.baselines[p]; ok {
			b = &v
		}
		// A file on one side where the other side has a folder of that name.
		if r != nil && l == nil && pl.ldirs[p] {
			problem(p, "This is a file on HomeDrive but a folder on this computer. Rename one of them.")
			continue
		}
		if l != nil && r == nil && pl.rdirs[p] {
			problem(p, "This is a file on this computer but a folder on HomeDrive. Rename one of them.")
			continue
		}
		a := decide(r, l, b, now)
		if a == actWait {
			pl.waiting = true
			continue
		}
		if a != actNothing {
			pl.actions[p] = a
		}
	}

	sy.planFolders(pl, isBlocked)
	sy.planRenames(pl)
	sy.guardDeletions(pl, answer)
	sy.checkSpace(pl)
	sort.Slice(pl.problems, func(i, j int) bool { return pl.problems[i].Path < pl.problems[j].Path })
	return pl
}

// planFolders decides what happens to folders (files are decided already).
func (sy *Syncer) planFolders(pl *plan, isBlocked func(string) bool) {
	protected := map[string]bool{}
	for _, p := range sy.cfg.Protected {
		protected[p] = true
	}
	inDelete := func(p string) bool {
		for _, d := range pl.dirDeletes {
			if under(p, d) {
				return true
			}
		}
		return false
	}
	var bdirs []string
	for d := range pl.bdirs {
		bdirs = append(bdirs, d)
	}
	sort.Strings(bdirs) // parents before what's inside them
	for _, d := range bdirs {
		if isBlocked(d) || sy.excluded(topName(d), pl.exclude) || inDelete(d) {
			continue
		}
		r, l := pl.rdirs[d], pl.ldirs[d]
		switch {
		case r && !l: // deleted on this computer
			if protected[d] {
				pl.autoExclude = append(pl.autoExclude, d)
				continue
			}
			if sy.wholeFolderDeletedHere(pl, d) {
				pl.dirDeletes = append(pl.dirDeletes, d)
			}
		case !r && l: // deleted on HomeDrive
			pl.localRm = append(pl.localRm, d)
		case !r && !l:
			sy.setDir(d, false)
		}
	}
	for _, d := range pl.autoExclude {
		for p := range pl.actions {
			if under(p, d) {
				delete(pl.actions, p)
			}
		}
	}
	// Files inside folders being deleted as a whole are handled with the folder.
	if len(pl.dirDeletes) > 0 {
		for p, a := range pl.actions {
			if a == actDeleteOnServer && inDelete(p) {
				delete(pl.actions, p)
			}
		}
	}
	// New folders on either side.
	for d := range pl.ldirs {
		if !pl.rdirs[d] && !pl.bdirs[d] && !isBlocked(d) {
			pl.serverMk = append(pl.serverMk, d)
		}
	}
	for d := range pl.rdirs {
		if !pl.ldirs[d] && !pl.bdirs[d] && !isBlocked(d) {
			pl.localMk = append(pl.localMk, d)
		}
	}
	for d := range pl.rdirs {
		if pl.ldirs[d] && !pl.bdirs[d] {
			sy.setDir(d, true) // on both sides: in sync
		}
	}
	sort.Strings(pl.serverMk)
	sort.Strings(pl.localMk)
	sort.Sort(sort.Reverse(sort.StringSlice(pl.localRm))) // innermost first
}

// wholeFolderDeletedHere: the folder is gone here, and everything in it on
// HomeDrive is what this computer last saw (nothing new or changed there).
func (sy *Syncer) wholeFolderDeletedHere(pl *plan, d string) bool {
	for p := range pl.remote {
		if under(p, d) && pl.actions[p] != actDeleteOnServer {
			return false
		}
	}
	for p := range pl.rdirs {
		if under(p, d) && !pl.bdirs[p] {
			return false
		}
	}
	for p := range pl.local {
		if under(p, d) {
			return false
		}
	}
	return true
}

type renameKey struct {
	size int64
	mod  string
}

// planRenames spots things that were renamed or moved (on either side), so
// they're renamed on the other side instead of copied again and deleted.
func (sy *Syncer) planRenames(pl *plan) {
	// Folders first: one rename instead of one per file.
	sy.planFolderRenames(pl)

	// Single files: a deletion and a new file with the same size and modified
	// time, and no other file like that. (Renaming keeps the modified time.)
	type side struct{ from, to map[renameKey][]string }
	here := side{map[renameKey][]string{}, map[renameKey][]string{}}
	there := side{map[renameKey][]string{}, map[renameKey][]string{}}
	for p, a := range pl.actions {
		b, hasB := pl.baselines[p]
		switch {
		case a == actDeleteOnServer:
			k := renameKey{b.LocalSize, strconv.FormatInt(b.LocalModified, 10)}
			here.from[k] = append(here.from[k], p)
		case a == actUploadNew && !hasB:
			l := pl.local[p]
			k := renameKey{l.Size, strconv.FormatInt(l.ModNanos, 10)}
			here.to[k] = append(here.to[k], p)
		case a == actRemoveLocal:
			k := renameKey{b.ServerSize, strconv.FormatFloat(b.ServerModified, 'g', -1, 64)}
			there.from[k] = append(there.from[k], p)
		case a == actDownload && !hasB:
			if _, l := pl.local[p]; !l {
				r := pl.remote[p]
				k := renameKey{r.Size, strconv.FormatFloat(r.Modified, 'g', -1, 64)}
				there.to[k] = append(there.to[k], p)
			}
		}
	}
	for k, from := range here.from {
		if to := here.to[k]; len(from) == 1 && len(to) == 1 {
			pl.fileMoves = append(pl.fileMoves, [2]string{from[0], to[0]})
			delete(pl.actions, from[0])
			delete(pl.actions, to[0])
		}
	}
	for k, from := range there.from {
		if to := there.to[k]; len(from) == 1 && len(to) == 1 {
			pl.localFileMv = append(pl.localFileMv, [2]string{from[0], to[0]})
			delete(pl.actions, from[0])
			delete(pl.actions, to[0])
		}
	}
	sort.Slice(pl.fileMoves, func(i, j int) bool { return pl.fileMoves[i][0] < pl.fileMoves[j][0] })
	sort.Slice(pl.localFileMv, func(i, j int) bool { return pl.localFileMv[i][0] < pl.localFileMv[j][0] })
}

// folderSignature: the files inside a folder (relative names, sizes, times),
// in a form that's equal for two folders with exactly the same files.
func folderSignature(dir string, files map[string]string) string {
	var lines []string
	for p, sig := range files {
		if under(p, dir) && p != dir {
			lines = append(lines, strings.TrimPrefix(p, dir+"/")+"\x00"+sig)
		}
	}
	if len(lines) == 0 {
		return ""
	}
	sort.Strings(lines)
	return strings.Join(lines, "\x01")
}

func topMost(dirs []string) []string {
	sort.Strings(dirs)
	var out []string
	for _, d := range dirs {
		if len(out) > 0 && under(d, out[len(out)-1]) {
			continue
		}
		out = append(out, d)
	}
	return out
}

func (sy *Syncer) planFolderRenames(pl *plan) {
	// Renamed here: a folder deleted as a whole here, and a new folder here
	// holding exactly the same files.
	if len(pl.dirDeletes) > 0 {
		gone := map[string]string{} // files under deleted folders, as last seen here
		for p, b := range pl.baselines {
			gone[p] = strconv.FormatInt(b.LocalSize, 10) + ":" + strconv.FormatInt(b.LocalModified, 10)
		}
		fresh := map[string]string{} // new files here
		var newDirs []string
		for p, a := range pl.actions {
			if a == actUploadNew {
				if _, hasB := pl.baselines[p]; !hasB {
					l := pl.local[p]
					fresh[p] = strconv.FormatInt(l.Size, 10) + ":" + strconv.FormatInt(l.ModNanos, 10)
				}
			}
		}
		for _, d := range pl.serverMk {
			newDirs = append(newDirs, d)
		}
		newDirs = topMost(newDirs)
		bySig := map[string][]string{}
		for _, n := range newDirs {
			// Every file in it must be new (none known from before).
			ok := true
			for p := range pl.local {
				if under(p, n) {
					if _, isNew := fresh[p]; !isNew {
						ok = false
						break
					}
				}
			}
			if sig := folderSignature(n, fresh); ok && sig != "" {
				bySig[sig] = append(bySig[sig], n)
			}
		}
		used := map[string]bool{}
		var keep []string
		for _, d := range pl.dirDeletes {
			sig := folderSignature(d, gone)
			if targets := bySig[sig]; sig != "" && len(targets) == 1 && !used[targets[0]] {
				n := targets[0]
				used[n] = true
				pl.dirMoves = append(pl.dirMoves, [2]string{d, n})
				for p := range pl.actions {
					if under(p, n) {
						delete(pl.actions, p)
					}
				}
				continue
			}
			keep = append(keep, d)
		}
		pl.dirDeletes = keep
		if len(used) > 0 {
			var mk []string
			for _, d := range pl.serverMk {
				moved := false
				for n := range used {
					if under(d, n) {
						moved = true
					}
				}
				if !moved {
					mk = append(mk, d)
				}
			}
			pl.serverMk = mk
		}
	}

	// Renamed on HomeDrive: a folder deleted there (everything in it unchanged
	// here), and a new folder there holding exactly the same files.
	if len(pl.localRm) > 0 {
		gone := map[string]string{}
		for p, b := range pl.baselines {
			gone[p] = strconv.FormatInt(b.ServerSize, 10) + ":" + strconv.FormatFloat(b.ServerModified, 'g', -1, 64)
		}
		fresh := map[string]string{}
		for p, a := range pl.actions {
			if a == actDownload {
				if _, hasB := pl.baselines[p]; !hasB {
					if _, l := pl.local[p]; !l {
						r := pl.remote[p]
						fresh[p] = strconv.FormatInt(r.Size, 10) + ":" + strconv.FormatFloat(r.Modified, 'g', -1, 64)
					}
				}
			}
		}
		bySig := map[string][]string{}
		for _, n := range topMost(append([]string(nil), pl.localMk...)) {
			ok := true
			for p := range pl.remote {
				if under(p, n) {
					if _, isNew := fresh[p]; !isNew {
						ok = false
						break
					}
				}
			}
			if sig := folderSignature(n, fresh); ok && sig != "" {
				bySig[sig] = append(bySig[sig], n)
			}
		}
		used := map[string]bool{}
		var keepRm []string
		for _, d := range topMost(append([]string(nil), pl.localRm...)) {
			// Everything in it here must be unchanged since the last sync.
			ok := true
			for p := range pl.local {
				if under(p, d) && pl.actions[p] != actRemoveLocal {
					ok = false
					break
				}
			}
			for p := range pl.ldirs {
				if under(p, d) && !pl.bdirs[p] {
					ok = false
				}
			}
			sig := folderSignature(d, gone)
			if targets := bySig[sig]; ok && sig != "" && len(targets) == 1 && !used[targets[0]] {
				n := targets[0]
				used[n] = true
				pl.localDirMv = append(pl.localDirMv, [2]string{d, n})
				for p := range pl.actions {
					if under(p, n) || under(p, d) {
						delete(pl.actions, p)
					}
				}
				continue
			}
		}
		for _, d := range pl.localRm {
			moved := false
			for _, mv := range pl.localDirMv {
				if under(d, mv[0]) {
					moved = true
				}
			}
			if !moved {
				keepRm = append(keepRm, d)
			}
		}
		pl.localRm = keepRm
		if len(used) > 0 {
			var mk []string
			for _, d := range pl.localMk {
				moved := false
				for n := range used {
					if under(d, n) {
						moved = true
					}
				}
				if !moved {
					mk = append(mk, d)
				}
			}
			pl.localMk = mk
		}
	}
}

// guardDeletions holds back lots of deletions at once until you say yes.
func (sy *Syncer) guardDeletions(pl *plan, answer *deleteAnswer) {
	known := len(pl.baselines)
	filesUnder := func(dirs []string) []string {
		var out []string
		for p := range pl.baselines {
			for _, d := range dirs {
				if under(p, d) {
					out = append(out, p)
					break
				}
			}
		}
		return out
	}
	var here, there []string
	for p, a := range pl.actions {
		switch a {
		case actDeleteOnServer:
			here = append(here, p)
		case actRemoveLocal:
			there = append(there, p)
		}
	}
	here = append(here, filesUnder(pl.dirDeletes)...)
	sort.Strings(here)
	sort.Strings(there)

	apply := func(where string, paths []string) (hold bool) {
		if !tooManyDeletions(len(paths), known) {
			return false
		}
		if answer != nil && answer.where == where && len(paths) <= answer.count+max(5, answer.count/10) {
			sy.mu.Lock()
			sy.answer = nil
			sy.mu.Unlock()
			if answer.remove {
				return false // go ahead
			}
			// Put them back: the deleted side gets them again.
			for _, p := range paths {
				if where == "here" {
					if _, ok := pl.remote[p]; ok {
						pl.actions[p] = actDownload
					}
				} else if _, ok := pl.local[p]; ok {
					pl.actions[p] = actUploadNew
				}
			}
			// And the folders, empty ones included.
			if where == "here" {
				for _, d := range pl.dirDeletes {
					for b := range pl.bdirs {
						if under(b, d) {
							pl.localMk = append(pl.localMk, b)
						}
					}
				}
				sort.Strings(pl.localMk)
				pl.dirDeletes = nil
			} else {
				for _, d := range pl.localRm {
					pl.serverMk = append(pl.serverMk, d)
				}
				sort.Strings(pl.serverMk)
				pl.localRm = nil
			}
			sy.note("Putting back %d files that were deleted %s", len(paths), map[string]string{"here": "on this computer", "server": "on HomeDrive"}[where])
			return false
		}
		examples := paths
		if len(examples) > 5 {
			examples = examples[:5]
		}
		pl.question = &DeleteQuestion{Where: where, Count: len(paths), Examples: examples}
		return true
	}
	if apply("here", here) {
		for _, p := range here {
			if pl.actions[p] == actDeleteOnServer {
				delete(pl.actions, p)
			}
		}
		pl.dirDeletes = nil
	}
	if pl.question == nil && apply("server", there) {
		for _, p := range there {
			if pl.actions[p] == actRemoveLocal {
				delete(pl.actions, p)
			}
		}
		pl.localRm = nil
	} else if pl.question != nil && tooManyDeletions(len(there), known) {
		for _, p := range there { // one question at a time; these wait too
			if pl.actions[p] == actRemoveLocal {
				delete(pl.actions, p)
			}
		}
		pl.localRm = nil
	}
}

// checkSpace: don't fill this computer's disk. Downloads that don't fit wait.
func (sy *Syncer) checkSpace(pl *plan) {
	var need int64
	var downloads []string
	for p, a := range pl.actions {
		if a == actDownload {
			downloads = append(downloads, p)
			need += pl.remote[p].Size
		}
	}
	if need == 0 {
		return
	}
	_, _, free := diskSpace(sy.cfg.Root)
	if free == 0 { // unknown
		return
	}
	room := free - syncMinFree
	if need <= room {
		return
	}
	sort.Slice(downloads, func(i, j int) bool { return pl.remote[downloads[i]].Size < pl.remote[downloads[j]].Size })
	skipped := 0
	for _, p := range downloads {
		if s := pl.remote[p].Size; s <= room {
			room -= s
		} else {
			delete(pl.actions, p)
			skipped++
		}
	}
	pl.problems = append(pl.problems, SyncProblem{Text: fmt.Sprintf(
		"This computer is almost out of space, so %d files from HomeDrive are waiting. Free up space, or stop syncing some folders.", skipped)})
}

// ---------------------------------------------------------------- doing it

// carryOut does what the plan says. Problems with single files are noted and
// skipped; losing the connection or the sign-in stops the pass.
func (sy *Syncer) carryOut(ctx context.Context, pl *plan) (bool, error) {
	did := false
	var problems []SyncProblem
	// stop: errors that end the pass (no connection, signed out).
	stop := func(p string, err error) error {
		if err == nil {
			did = true
			return nil
		}
		if errors.Is(err, context.Canceled) || offline(err) || statusOf(err) == 401 || needsPairing(err) || statusOf(err) == 503 {
			return err
		}
		if !errors.Is(err, errChanged) {
			problems = append(problems, SyncProblem{Path: p, Text: friendlyFileError(err)})
		}
		return nil
	}
	defer func() {
		if len(problems) > 0 {
			sy.mu.Lock()
			sy.status.Problems = append(sy.status.Problems, problems...)
			sy.mu.Unlock()
		}
	}()

	for _, name := range pl.autoExclude {
		sy.forgetUnder(name)
		sy.mu.Lock()
		sy.exclude = append(sy.exclude, name)
		sy.mu.Unlock()
		if sy.cfg.AutoExcluded != nil {
			sy.cfg.AutoExcluded(name)
		}
		sy.note("“%s” was removed from this computer, so it's no longer synced here. Nothing was deleted from HomeDrive.", name)
		did = true
	}

	// Renames first: they're cheap and save copying.
	for _, mv := range pl.localDirMv {
		if err := stop(mv[0], sy.renameLocal(mv[0], mv[1], true)); err != nil {
			return did, err
		}
	}
	for _, mv := range pl.localFileMv {
		if err := sy.renameLocal(mv[0], mv[1], false); err != nil {
			if err := stop(mv[0], err); err != nil {
				return did, err
			}
		}
	}
	for _, mv := range pl.dirMoves {
		if err := sy.moveOnServer(ctx, mv[0], mv[1], true); err != nil {
			if statusOf(err) == 404 || statusOf(err) == 409 {
				// Do it the long way next time (upload the new, delete the old).
				pl.problems = append(pl.problems, SyncProblem{Path: mv[1], Text: "Couldn't rename it on HomeDrive; it will be copied instead."})
				continue
			}
			if err := stop(mv[0], err); err != nil {
				return did, err
			}
		}
	}
	for _, mv := range pl.fileMoves {
		if err := sy.moveOnServer(ctx, mv[0], mv[1], false); err != nil {
			if statusOf(err) == 404 || statusOf(err) == 409 {
				pl.actions[mv[1]] = actUploadNew // fall back: upload the new name, delete the old one
				if _, ok := pl.remote[mv[0]]; ok {
					pl.actions[mv[0]] = actDeleteOnServer
				}
				continue
			}
			if err := stop(mv[0], err); err != nil {
				return did, err
			}
		}
	}

	// Deletions next (frees space before downloads).
	for _, d := range pl.dirDeletes {
		err := sy.remote.Delete(ctx, d, nil)
		if err == nil || statusOf(err) == 404 {
			sy.forgetUnder(d)
			sy.count(func(c *syncCounts) { c.ServerDeletes++ })
			sy.note("Deleted the folder “%s” from HomeDrive (it's in HomeDrive's Trash)", d)
			err = nil
		}
		if err := stop(d, err); err != nil {
			return did, err
		}
		sy.saveState(false)
	}
	order := func(kinds ...syncAction) []string {
		var ps []string
		for p, a := range pl.actions {
			for _, k := range kinds {
				if a == k {
					ps = append(ps, p)
				}
			}
		}
		sort.Strings(ps)
		return ps
	}
	for _, p := range order(actDeleteOnServer) {
		if err := stop(p, sy.deleteOnServer(ctx, p, pl.baselines[p])); err != nil {
			return did, err
		}
		sy.saveState(false)
	}
	for _, p := range order(actRemoveLocal) {
		if err := stop(p, sy.removeLocal(p, pl.baselines[p])); err != nil {
			return did, err
		}
	}
	for _, d := range pl.localRm {
		if removeEmptyDirs(sy.local(d)) {
			did = true
		}
		if _, err := os.Stat(sy.local(d)); errors.Is(err, fs.ErrNotExist) {
			sy.setDir(d, false)
		}
	}
	for _, p := range order(actForget) {
		sy.setBaseline(p, nil)
	}

	// New folders.
	for _, d := range pl.serverMk {
		err := sy.remote.Mkdir(ctx, d)
		if err == nil {
			sy.setDir(d, true)
			sy.count(func(c *syncCounts) { c.Mkdirs++ })
		}
		if err := stop(d, err); err != nil {
			return did, err
		}
	}
	for _, d := range pl.localMk {
		err := os.MkdirAll(sy.local(d), 0o755)
		if err == nil {
			sy.setDir(d, true)
			sy.count(func(c *syncCounts) { c.Mkdirs++ })
		}
		if err := stop(d, err); err != nil {
			return did, err
		}
	}

	// Files that need a look, then uploads, then downloads (smallest first, so
	// lots of little files are done quickly).
	for _, p := range order(actCompare) {
		if err := stop(p, sy.compare(ctx, p, pl.remote[p], pl.local[p])); err != nil {
			return did, err
		}
		sy.saveState(false)
	}
	bySize := func(ps []string, size func(string) int64) []string {
		sort.SliceStable(ps, func(i, j int) bool { return size(ps[i]) < size(ps[j]) })
		return ps
	}
	ups := bySize(order(actUploadNew, actUploadEdit, actKeepBoth), func(p string) int64 { return pl.local[p].Size })
	for _, p := range ups {
		var err error
		switch pl.actions[p] {
		case actUploadNew:
			err = sy.uploadNew(ctx, p, pl.local[p])
		case actUploadEdit:
			err = sy.uploadEdit(ctx, p, pl.local[p], pl.baselines[p], pl.remote[p])
		case actKeepBoth:
			err = sy.keepBoth(ctx, p, pl.local[p], pl.remote[p])
		}
		if err := stop(p, err); err != nil {
			return did, err
		}
		sy.saveState(false)
	}
	downs := bySize(order(actDownload), func(p string) int64 { return pl.remote[p].Size })
	for _, p := range downs {
		var expect *localFile
		if l, ok := pl.local[p]; ok {
			expect = &l
		}
		if err := stop(p, sy.download(ctx, p, pl.remote[p], expect)); err != nil {
			return did, err
		}
		sy.saveState(false)
	}
	return did, nil
}

// friendlyFileError: a problem with one file, for people.
func friendlyFileError(err error) string {
	var pe *fs.PathError
	switch {
	case errors.Is(err, fs.ErrPermission):
		return "This computer didn't allow HomeDrive to change it. If it's open in another app, close it."
	case errors.As(err, &pe) && runtime.GOOS == "windows" && strings.Contains(strings.ToLower(pe.Err.Error()), "used by another process"):
		return "It's open in another app. It will sync when you close it."
	case statusOf(err) == 413 || statusOf(err) == 507:
		return err.Error()
	case statusOf(err) != 0:
		return "HomeDrive said: " + err.Error()
	}
	return err.Error()
}

func (sy *Syncer) setCurrent(text string) {
	sy.mu.Lock()
	sy.status.Current = text
	sy.mu.Unlock()
}

func (sy *Syncer) progress(n int64) {
	sy.mu.Lock()
	sy.status.BytesLeft -= n
	if sy.status.BytesLeft < 0 {
		sy.status.BytesLeft = 0
	}
	sy.mu.Unlock()
}

// download brings the server's copy here. expect is what was here when this
// was decided (nil: nothing); if that changed meanwhile, it waits for the next pass.
func (sy *Syncer) download(ctx context.Context, p string, r fileState, expect *localFile) error {
	dest := sy.local(p)
	if info, err := os.Lstat(dest); err == nil && !info.Mode().IsRegular() {
		return fmt.Errorf("something that isn't a file is in the way here")
	}
	sy.setCurrent("Downloading " + p)
	tmp, err := os.CreateTemp(sy.workDir(), "dl-")
	if err != nil {
		return err
	}
	tmpPath := tmp.Name()
	done := false
	defer func() {
		if !done {
			tmp.Close()
			_ = os.Remove(tmpPath)
		}
	}()
	modified, n, err := sy.remote.Download(ctx, p, tmp, sy.progress)
	if err != nil {
		if statusOf(err) == 404 {
			return errChanged // gone meanwhile: the next pass sees that
		}
		return err
	}
	if err := tmp.Sync(); err != nil {
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if modified == 0 {
		modified = r.Modified // a server without the exact-time header
	}
	t := time.Unix(0, int64(modified*1e9))
	_ = os.Chtimes(tmpPath, t, t)
	cur, exists := statLocal(dest)
	if (expect == nil && exists) || (expect != nil && (!exists || cur != *expect)) {
		return errChanged // edited here meanwhile: decide again next pass
	}
	if err := os.MkdirAll(filepath.Dir(dest), 0o755); err != nil {
		return err
	}
	if err := os.Rename(tmpPath, dest); err != nil {
		return err
	}
	done = true
	l, ok := statLocal(dest)
	if !ok {
		return errChanged
	}
	sy.setBaseline(p, &baseline{ServerModified: modified, ServerSize: n, LocalModified: l.ModNanos, LocalSize: l.Size})
	sy.count(func(c *syncCounts) { c.Downloads++ })
	if expect == nil {
		sy.note("Downloaded “%s”", p)
	} else {
		sy.note("Updated “%s” with the newer version from HomeDrive", p)
	}
	return nil
}

// openForUpload opens a local file and checks it's still what was decided on.
func (sy *Syncer) openForUpload(p string, l localFile) (*os.File, error) {
	f, err := os.Open(sy.local(p))
	if err != nil {
		if errors.Is(err, fs.ErrNotExist) {
			return nil, errChanged
		}
		return nil, err
	}
	info, err := f.Stat()
	if err != nil || info.Size() != l.Size || info.ModTime().UnixNano() != l.ModNanos {
		f.Close()
		return nil, errChanged
	}
	return f, nil
}

// recordUpload notes what was uploaded. If the file changed while it was being
// sent, or the server got different bytes, the baseline is marked so the next
// pass sends it again.
func (sy *Syncer) recordUpload(p string, l localFile, saved savedFile, sent string) {
	b := baseline{ServerModified: saved.Modified, ServerSize: saved.Size, LocalModified: l.ModNanos, LocalSize: l.Size}
	after, ok := statLocal(sy.local(p))
	if !ok || after != l || (saved.SHA256 != "" && saved.SHA256 != sent) {
		b.LocalModified = 0 // looks changed here: uploaded again next time
	}
	sy.setBaseline(p, &b)
}

func (sy *Syncer) uploadNew(ctx context.Context, p string, l localFile) error {
	f, err := sy.openForUpload(p, l)
	if err != nil {
		return err
	}
	defer f.Close()
	folder := parentPath(p)
	if folder != "" {
		if err := sy.remote.Mkdir(ctx, folder); err != nil {
			return err
		}
	}
	sy.setCurrent("Uploading " + p)
	saved, sent, err := sy.remote.Upload(ctx, folder, baseName(p), f, l.Size, false, nil, sy.progress)
	f.Close()
	if err != nil {
		return err
	}
	final := p
	if saved.Path != p && (parentPath(saved.Path) != parentPath(p) || !uniqueNameOf(baseName(saved.Path), baseName(p))) {
		_ = sy.remote.Delete(ctx, saved.Path, nil) // not what was meant: undo
		return fmt.Errorf("HomeDrive saved it as “%s”, so it was taken back", saved.Path)
	}
	if saved.Path != p {
		// Something with that name appeared on HomeDrive meanwhile, so it got
		// another name there. Use that name here too, or this file would look
		// new again and be uploaded again.
		final = saved.Path
		target := sy.local(final)
		if _, err := os.Lstat(target); err == nil {
			_ = sy.remote.Delete(ctx, saved.Path, nil)
			return fmt.Errorf("a file named “%s” is in the way here", baseName(final))
		}
		if err := os.Rename(sy.local(p), target); err != nil {
			_ = sy.remote.Delete(ctx, saved.Path, nil) // undo, so it isn't uploaded twice
			return err
		}
		sy.note("“%s” was uploaded as “%s”, because HomeDrive already had a file with that name", p, baseName(final))
	} else {
		sy.note("Uploaded “%s”", p)
	}
	sy.recordUpload(final, l, saved, sent)
	sy.count(func(c *syncCounts) { c.Uploads++ })
	return nil
}

func (sy *Syncer) uploadEdit(ctx context.Context, p string, l localFile, b baseline, r fileState) error {
	f, err := sy.openForUpload(p, l)
	if err != nil {
		return err
	}
	defer f.Close()
	sy.setCurrent("Uploading " + p)
	sm := b.ServerModified
	saved, sent, err := sy.remote.Upload(ctx, parentPath(p), baseName(p), f, l.Size, true, &sm, sy.progress)
	f.Close()
	switch {
	case statusOf(err) == 409:
		// Changed on HomeDrive too since this computer last saw it: keep both.
		return sy.keepBoth(ctx, p, l, r)
	case statusOf(err) == 404:
		sy.setBaseline(p, nil) // gone from HomeDrive meanwhile: it's uploaded as new next pass
		return errChanged
	case err != nil:
		return err
	}
	sy.recordUpload(p, l, saved, sent)
	sy.count(func(c *syncCounts) { c.Uploads++ })
	sy.note("Uploaded your changes to “%s”", p)
	return nil
}

// compare: the same file on both sides that was never synced. Same contents:
// just note it. Different: keep both.
func (sy *Syncer) compare(ctx context.Context, p string, r fileState, l localFile) error {
	same, err := sy.sameContents(ctx, p, l)
	if err != nil {
		return err
	}
	if same {
		sy.setBaseline(p, &baseline{ServerModified: r.Modified, ServerSize: r.Size, LocalModified: l.ModNanos, LocalSize: l.Size})
		return nil
	}
	return sy.keepBoth(ctx, p, l, r)
}

func (sy *Syncer) sameContents(ctx context.Context, p string, l localFile) (bool, error) {
	remote, err := sy.remote.Hash(ctx, p)
	if err != nil {
		if statusOf(err) == 404 {
			return false, errChanged
		}
		return false, err
	}
	local, err := sha256Local(sy.local(p))
	if err != nil {
		return false, err
	}
	if cur, ok := statLocal(sy.local(p)); !ok || cur != l {
		return false, errChanged
	}
	return remote == local, nil
}

// keepBoth: both sides changed. This computer's version is renamed to a
// "(conflict …)" copy and uploaded under that name, and HomeDrive's version
// downloads under the original name. Nothing is lost.
func (sy *Syncer) keepBoth(ctx context.Context, p string, l localFile, r fileState) error {
	same, err := sy.sameContents(ctx, p, l)
	if err != nil {
		return err
	}
	if same { // e.g. an upload finished but wasn't recorded before a crash
		cur, _ := statLocal(sy.local(p))
		sy.setBaseline(p, &baseline{ServerModified: r.Modified, ServerSize: r.Size, LocalModified: cur.ModNanos, LocalSize: cur.Size})
		return nil
	}
	copyPath := ""
	for n := 1; n <= 50 && copyPath == ""; n++ {
		c := conflictName(baseName(p), sy.now(), n)
		if dir := parentPath(p); dir != "" {
			c = dir + "/" + c
		}
		if _, err := os.Lstat(sy.local(c)); errors.Is(err, fs.ErrNotExist) {
			copyPath = c
		}
	}
	if copyPath == "" {
		return errors.New("too many conflict copies of this file")
	}
	// Forget the original first (and save that), so if this stops half-way the
	// original can never look "deleted here".
	old, hadBaseline := sy.getBaseline(p)
	sy.setBaseline(p, nil)
	sy.saveState(true)
	if err := os.Rename(sy.local(p), sy.local(copyPath)); err != nil {
		if hadBaseline {
			sy.setBaseline(p, &old)
		}
		return err
	}
	sy.count(func(c *syncCounts) { c.Conflicts++ })
	sy.note("“%s” changed both here and on HomeDrive, so both were kept: yours is “%s”", p, baseName(copyPath))
	cl, ok := statLocal(sy.local(copyPath))
	if !ok {
		return errChanged
	}
	if err := sy.uploadNew(ctx, copyPath, cl); err != nil {
		return err // the copy is a new file here now: it's uploaded next pass
	}
	return sy.download(ctx, p, r, nil)
}

func (sy *Syncer) deleteOnServer(ctx context.Context, p string, b baseline) error {
	sm := b.ServerModified
	err := sy.remote.Delete(ctx, p, &sm)
	switch {
	case err == nil:
		sy.setBaseline(p, nil)
		sy.count(func(c *syncCounts) { c.ServerDeletes++ })
		sy.note("Deleted “%s” from HomeDrive (it's in HomeDrive's Trash)", p)
		return nil
	case statusOf(err) == 404:
		sy.setBaseline(p, nil)
		return nil
	case statusOf(err) == 409:
		return errChanged // edited on HomeDrive meanwhile: that version downloads next pass
	}
	return err
}

func (sy *Syncer) removeLocal(p string, b baseline) error {
	path := sy.local(p)
	cur, ok := statLocal(path)
	if !ok {
		sy.setBaseline(p, nil)
		return nil
	}
	if localChanged(cur, b) {
		return errChanged // edited here meanwhile: it's uploaded again next pass
	}
	if err := os.Remove(path); err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	sy.setBaseline(p, nil)
	sy.count(func(c *syncCounts) { c.LocalRemoves++ })
	sy.note("Removed “%s” from this computer (it was deleted on HomeDrive, and is in its Trash)", p)
	return nil
}

// renameLocal: something was renamed or moved on HomeDrive; do the same here.
func (sy *Syncer) renameLocal(from, to string, isDir bool) error {
	src, dst := sy.local(from), sy.local(to)
	if _, err := os.Lstat(dst); err == nil {
		return errChanged
	}
	if !isDir {
		b, ok := sy.getBaseline(from)
		cur, exists := statLocal(src)
		if !ok || !exists || localChanged(cur, b) {
			return errChanged
		}
	}
	if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
		return err
	}
	if err := os.Rename(src, dst); err != nil {
		return err
	}
	sy.moveUnder(from, to)
	if !isDir {
		// The server's time and size are those of the renamed file there.
		if b, ok := sy.getBaseline(to); ok {
			if r, ok := sy.cachedRemote(to); ok {
				b.ServerModified, b.ServerSize = r.Modified, r.Size
				sy.setBaseline(to, &b)
			}
		}
	} else {
		sy.mu.Lock()
		if sy.cache != nil {
			for p, b := range sy.state.Baselines {
				if under(p, to) {
					if r, ok := treeLookup(sy.cache, p); ok {
						b.ServerModified, b.ServerSize = r.Modified, r.Size
						sy.state.Baselines[p] = b
					}
				}
			}
		}
		sy.mu.Unlock()
	}
	sy.count(func(c *syncCounts) { c.LocalMoves++ })
	sy.note("“%s” was renamed or moved on HomeDrive to “%s”, so it was here too", from, to)
	return nil
}

func treeLookup(t *remoteTree, p string) (fileState, bool) {
	i := sort.Search(len(t.Entries), func(i int) bool { return t.Entries[i].Path >= p })
	if i < len(t.Entries) && t.Entries[i].Path == p && !t.Entries[i].IsDir {
		return fileState{Modified: t.Entries[i].Modified, Size: t.Entries[i].Size}, true
	}
	return fileState{}, false
}

func (sy *Syncer) cachedRemote(p string) (fileState, bool) {
	sy.mu.Lock()
	defer sy.mu.Unlock()
	if sy.cache == nil {
		return fileState{}, false
	}
	return treeLookup(sy.cache, p)
}

// moveOnServer: something was renamed or moved here; do the same on HomeDrive.
func (sy *Syncer) moveOnServer(ctx context.Context, from, to string, isDir bool) error {
	if err := sy.remote.Move(ctx, from, to); err != nil {
		return err
	}
	sy.moveUnder(from, to)
	if isDir {
		sy.setDir(to, true)
	}
	sy.count(func(c *syncCounts) { c.ServerMoves++ })
	sy.note("Renamed or moved “%s” to “%s” on HomeDrive", from, to)
	return nil
}

// ---------------------------------------------------------------- running

// Run keeps syncing until ctx ends: right away, then whenever something
// changes here (checked every few seconds) or on HomeDrive (every 30 seconds).
func (sy *Syncer) Run(ctx context.Context) {
	var backoff time.Duration
	lastRemote := time.Time{}
	var lastSig uint64
	for ctx.Err() == nil {
		if sy.Paused() {
			select {
			case <-ctx.Done():
				return
			case <-sy.wake:
			}
			continue
		}
		sy.maybeRefreshToken(ctx)
		res, err := sy.Pass(ctx)
		lastRemote = time.Now()
		wait := time.Duration(0)
		switch {
		case ctx.Err() != nil:
			return
		case errors.Is(err, errFolderMissing):
			sy.setState("folder-missing", "Your HomeDrive folder ("+sy.cfg.Root+") is missing. Put it back, or choose another folder.")
			wait = time.Minute
		case statusOf(err) == 401 || needsPairing(err):
			sy.setState("signin", friendlyRemoteError(err))
			select { // until signed in again
			case <-ctx.Done():
				return
			case <-sy.wake:
			}
			continue
		case err != nil:
			if backoff == 0 {
				backoff = 5 * time.Second
			} else {
				backoff = min(backoff*2, 5*time.Minute)
			}
			state := "error"
			if offline(err) || statusOf(err) == 503 || statusOf(err) == 502 || statusOf(err) == 504 {
				state = "offline"
			}
			sy.setState(state, friendlyRemoteError(err))
			wait = backoff
		default:
			backoff = 0
			sy.mu.Lock()
			sy.status.LastSync = sy.now().Unix()
			sy.mu.Unlock()
			sy.setState("idle", "")
			if res.Did || res.Waiting {
				wait = 2 * time.Second
			}
		}
		if wait > 0 {
			select {
			case <-ctx.Done():
				return
			case <-sy.wake:
			case <-time.After(wait):
			}
			continue
		}
		// Idle: watch this folder, and ask HomeDrive every 30 seconds.
		sy.mu.Lock()
		exclude := append([]string(nil), sy.exclude...)
		sy.mu.Unlock()
		skip := func(name string) bool { return sy.excluded(name, exclude) }
		started := time.Now()
		lastSig = scanLocal(sy.cfg.Root, skip).signature
		interval := max(5*time.Second, 5*time.Since(started))
	watch:
		for {
			select {
			case <-ctx.Done():
				return
			case <-sy.wake:
				break watch
			case <-time.After(interval):
				if time.Since(lastRemote) >= syncRemoteEvery {
					break watch
				}
				if scanLocal(sy.cfg.Root, skip).signature != lastSig {
					break watch
				}
			}
		}
	}
}

// maybeRefreshToken renews the sign-in once a day, so it never runs out while
// this computer is in use.
func (sy *Syncer) maybeRefreshToken(ctx context.Context) {
	sy.mu.Lock()
	last := sy.state.Refreshed
	sy.mu.Unlock()
	if time.Since(time.Unix(last, 0)) < 24*time.Hour {
		return
	}
	token, err := sy.remote.RefreshToken(ctx)
	if err != nil {
		if statusOf(err) == 404 { // an older HomeDrive: try again tomorrow
			sy.mu.Lock()
			sy.state.Refreshed = time.Now().Unix()
			sy.dirty = true
			sy.mu.Unlock()
		}
		return
	}
	_, device := sy.remote.auth()
	sy.remote.setAuth(token, device)
	if sy.cfg.TokenRefreshed != nil {
		sy.cfg.TokenRefreshed(token)
	}
	sy.mu.Lock()
	sy.state.Refreshed = time.Now().Unix()
	sy.dirty = true
	sy.mu.Unlock()
	sy.saveState(true)
}
