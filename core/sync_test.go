package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

// ---------------------------------------------------------------- the rules

func TestDecideRules(t *testing.T) {
	now := time.Unix(1_000_000, 0)
	old := int64(900_000) * 1e9
	l := func(mod int64, size int64) *localFile { return &localFile{ModNanos: mod, Size: size} }
	r := func(mod float64, size int64) *fileState { return &fileState{Modified: mod, Size: size} }
	b := &baseline{ServerModified: 500, ServerSize: 10, LocalModified: old, LocalSize: 10}

	cases := []struct {
		name string
		r    *fileState
		l    *localFile
		b    *baseline
		want syncAction
	}{
		{"unchanged", r(500, 10), l(old, 10), b, actNothing},
		{"edited here", r(500, 10), l(old+1, 10), b, actUploadEdit},
		{"edited here, same size", r(500, 10), l(old+5e9, 10), b, actUploadEdit},
		{"edited on server", r(501, 10), l(old, 10), b, actDownload},
		{"edited on server, size only", r(500, 11), l(old, 10), b, actDownload},
		{"edited on server by a few ms", r(500.004, 10), l(old, 10), b, actDownload},
		{"edited both", r(501, 10), l(old+1e9, 12), b, actKeepBoth},
		{"still being saved", r(500, 10), l(now.UnixNano()-1e9, 12), b, actWait},
		{"future time doesn't wait forever", r(500, 10), l(now.UnixNano()+3600e9, 12), b, actUploadEdit},
		{"both new, same size", r(600, 10), l(old, 10), nil, actCompare},
		{"both new, different size", r(600, 10), l(old, 11), nil, actKeepBoth},
		{"deleted here", r(500, 10), nil, b, actDeleteOnServer},
		{"deleted here but edited on server", r(502, 10), nil, b, actDownload},
		{"new on server", r(600, 10), nil, nil, actDownload},
		{"new here", nil, l(old, 10), nil, actUploadNew},
		{"deleted on server", nil, l(old, 10), b, actRemoveLocal},
		{"deleted on server but edited here", nil, l(old+1e9, 10), b, actUploadNew},
		{"gone everywhere", nil, nil, b, actForget},
		{"nothing", nil, nil, nil, actNothing},
	}
	for _, c := range cases {
		if got := decide(c.r, c.l, c.b, now); got != c.want {
			t.Errorf("%s: got %v, want %v", c.name, got, c.want)
		}
	}
}

func TestTooManyDeletions(t *testing.T) {
	if tooManyDeletions(10, 20) || !tooManyDeletions(11, 20) {
		t.Fatal("small folders: up to 10 is fine")
	}
	if tooManyDeletions(300, 1000) || !tooManyDeletions(301, 1000) {
		t.Fatal("big folders: up to 30%")
	}
}

func TestIgnoredNames(t *testing.T) {
	for _, n := range []string{".DS_Store", ".git", "~$Report.docx", "desktop.ini", "Thumbs.db", "~WRL0001.tmp", "big.iso.crdownload", "x.partial"} {
		if !syncIgnored(n) {
			t.Errorf("%q should be ignored", n)
		}
	}
	for _, n := range []string{"Report.docx", "a~b.txt", "notes.tmp", "~notes.txt", "x.part"} {
		if syncIgnored(n) {
			t.Errorf("%q should sync", n)
		}
	}
	if !pathIgnored("Photos/.thumbs/a.jpg") || pathIgnored("Photos/a.jpg") {
		t.Fatal("pathIgnored")
	}
}

func TestWindowsNames(t *testing.T) {
	bad := []string{"a:b.txt", `a"b`, "what?", "star*", "pipe|", "<x>", "CON", "con.txt", "LPT1.log", "Nul", "trailing.", "trailing ", strings.Repeat("x", 256)}
	for _, n := range bad {
		if windowsNameProblem(n) == "" {
			t.Errorf("%q should be refused on Windows", n)
		}
	}
	good := []string{"Report.docx", "console.txt", "COM10", "café ✓.txt", "a.b.c", ".hidden", strings.Repeat("x", 255)}
	for _, n := range good {
		if why := windowsNameProblem(n); why != "" {
			t.Errorf("%q should be fine on Windows: %s", n, why)
		}
	}
	if localNameProblem("a/../b", false) == "" || localNameProblem("a//b", false) == "" || localNameProblem("ok/fine.txt", false) != "" {
		t.Fatal("path parts")
	}
	if localNameProblem("ok/a:b", true) == "" || localNameProblem("ok/a:b", false) != "" {
		t.Fatal("windows-only check")
	}
}

func TestConflictName(t *testing.T) {
	at := time.Date(2026, 11, 29, 21, 15, 0, 0, time.Local)
	for in, want := range map[string]string{
		"Report.docx": "Report (conflict 2026-11-29 21.15).docx",
		"notes":       "notes (conflict 2026-11-29 21.15)",
		".profile":    ".profile (conflict 2026-11-29 21.15)",
		"a.tar.gz":    "a.tar (conflict 2026-11-29 21.15).gz",
	} {
		if got := conflictName(in, at, 1); got != want {
			t.Errorf("%q: got %q want %q", in, got, want)
		}
	}
	if got := conflictName("Report.docx", at, 3); got != "Report (conflict 2026-11-29 21.15 3).docx" {
		t.Fatal(got)
	}
}

func TestCleanServerAddress(t *testing.T) {
	for in, want := range map[string]string{
		"homedrive.tail1234.ts.net":            "https://homedrive.tail1234.ts.net",
		" https://homedrive.tail1234.ts.net/ ": "https://homedrive.tail1234.ts.net",
		"http://192.168.1.20:8093":             "http://192.168.1.20:8093",
		"localhost:8093":                       "http://localhost:8093",
	} {
		if got, err := cleanServerAddress(in); err != nil || got != want {
			t.Errorf("%q: got %q %v, want %q", in, got, err, want)
		}
	}
	for _, in := range []string{"", "http://example.com", "ftp://x", "https://", "https://user:pw@host.ts.net"} {
		if _, err := cleanServerAddress(in); err == nil {
			t.Errorf("%q should be refused", in)
		}
	}
}

// ---------------------------------------------------------------- the server side

func TestSyncTreeEndpoint(t *testing.T) {
	srv, base := testServer(t)
	c := pair(t, base, srv.cfg.DataDir, "max", "admin-pass")
	files := srv.cfg.FilesRoot
	mustWrite(t, filepath.Join(files, "a.txt"), "hello")
	mustWrite(t, filepath.Join(files, "Docs", "b.txt"), "bb")
	mustWrite(t, filepath.Join(files, ".hidden", "x"), "x")
	mustWrite(t, filepath.Join(files, "Docs", ".DS_Store"), "x")
	if err := os.MkdirAll(filepath.Join(files, "Empty"), 0o755); err != nil {
		t.Fatal(err)
	}

	rm := NewRemote(base, c.token, c.device)
	tree, etag, same, err := rm.SyncTree(context.Background(), "")
	if err != nil || same || etag == "" {
		t.Fatalf("tree: %v %v %q", err, same, etag)
	}
	got := map[string]bool{}
	for _, e := range tree.Entries {
		got[fmt.Sprintf("%s:%v", e.Path, e.IsDir)] = true
	}
	for _, want := range []string{"a.txt:false", "Docs:true", "Docs/b.txt:false", "Empty:true", "Shared:true"} {
		if !got[want] {
			t.Errorf("missing %s in %v", want, got)
		}
	}
	for k := range got {
		if strings.Contains(k, ".hidden") || strings.Contains(k, ".DS_Store") || strings.Contains(k, ".trash") {
			t.Errorf("hidden thing listed: %s", k)
		}
	}
	// Asking again with the fingerprint: nothing to download.
	_, etag2, same, err := rm.SyncTree(context.Background(), etag)
	if err != nil || !same || etag2 != etag {
		again, _, _, _ := rm.SyncTree(context.Background(), "")
		t.Fatalf("second ask: %v %v\nfirst:  %+v\nsecond: %+v", err, same, tree.Entries, again.Entries)
	}
	mustWrite(t, filepath.Join(files, "c.txt"), "new")
	if _, _, same, _ := rm.SyncTree(context.Background(), etag); same {
		t.Fatal("a change wasn't noticed")
	}

	// Compressed when asked.
	req, _ := http.NewRequest("GET", base+"/api/sync/tree", nil)
	req.Header.Set("Authorization", "Bearer "+c.token)
	req.Header.Set(deviceHeader, c.device)
	req.Header.Set("Accept-Encoding", "gzip")
	resp, err := (&http.Client{Transport: &http.Transport{DisableCompression: true}}).Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.Header.Get("Content-Encoding") != "gzip" {
		t.Fatal("not compressed")
	}

	// Someone else's view: their own files plus Shared, nothing of others'.
	if _, err := srv.users.Add("mom", "mom-pass-1", false, nil); err != nil {
		t.Fatal(err)
	}
	mustWrite(t, filepath.Join(files, "Shared", "family.txt"), "fam")
	mustWrite(t, filepath.Join(files, "Users", "mom", "mine.txt"), "m")
	mc := pair(t, base, srv.cfg.DataDir, "mom", "mom-pass-1")
	mtree, _, _, err := NewRemote(base, mc.token, mc.device).SyncTree(context.Background(), "")
	if err != nil {
		t.Fatal(err)
	}
	var paths []string
	for _, e := range mtree.Entries {
		paths = append(paths, e.Path)
	}
	if strings.Join(paths, ",") != "Shared,Shared/family.txt,mine.txt" {
		t.Fatalf("mom sees %v", paths)
	}
}

func TestTokenRefreshAndConditionalDelete(t *testing.T) {
	srv, base := testServer(t)
	c := pair(t, base, srv.cfg.DataDir, "max", "admin-pass")
	rm := NewRemote(base, c.token, c.device)
	tok, err := rm.RefreshToken(context.Background())
	if err != nil || tok == "" {
		t.Fatalf("refresh: %v", err)
	}
	rm.setAuth(tok, c.device)
	if _, err := rm.Me(context.Background()); err != nil {
		t.Fatalf("new token doesn't work: %v", err)
	}
	// Without this device's key the token alone does nothing.
	if _, err := NewRemote(base, tok, "").Me(context.Background()); statusOf(err) != 403 {
		t.Fatalf("token without device: %v", err)
	}

	p := filepath.Join(srv.cfg.FilesRoot, "a.txt")
	mustWrite(t, p, "one")
	info, _ := os.Stat(p)
	stale := fileTime(info) - 10
	if err := rm.Delete(context.Background(), "a.txt", &stale); statusOf(err) != 409 {
		t.Fatalf("delete of a changed file: %v", err)
	}
	cur := fileTime(info)
	if err := rm.Delete(context.Background(), "a.txt", &cur); err != nil {
		t.Fatalf("delete: %v", err)
	}
	if _, err := os.Stat(p); !os.IsNotExist(err) {
		t.Fatal("not deleted")
	}
}

// ---------------------------------------------------------------- the engine

type syncEnv struct {
	t      *testing.T
	srv    *Server
	base   string
	remote *Remote
	sy     *Syncer
	root   string
	data   string
	files  string // the server's files (admin sees all of it)
}

func newSyncEnv(t *testing.T) *syncEnv {
	srv, base := testServer(t)
	c := pair(t, base, srv.cfg.DataDir, "max", "admin-pass")
	e := &syncEnv{t: t, srv: srv, base: base, remote: NewRemote(base, c.token, c.device),
		root: filepath.Join(t.TempDir(), "HomeDrive"), data: t.TempDir(), files: srv.cfg.FilesRoot}
	e.restart(nil)
	return e
}

// restart makes a fresh Syncer (as after quitting the app).
func (e *syncEnv) restart(exclude []string) {
	sy, err := NewSyncer(SyncConfig{Root: e.root, Server: e.base + " max", DataDir: e.data, Exclude: exclude}, e.remote)
	if err != nil {
		e.t.Fatal(err)
	}
	// Files written by the test count as settled (not "still being saved").
	sy.now = func() time.Time { return time.Now().Add(10 * time.Second) }
	e.sy = sy
}

func (e *syncEnv) pass() passResult {
	e.t.Helper()
	res, err := e.sy.Pass(context.Background())
	if err != nil {
		e.t.Fatalf("pass: %v", err)
	}
	return res
}

// settle runs passes until nothing more happens.
func (e *syncEnv) settle() {
	e.t.Helper()
	for i := 0; i < 6; i++ {
		if res := e.pass(); !res.Did && !res.Waiting {
			return
		}
	}
	e.t.Fatal("sync didn't settle")
}

func (e *syncEnv) local(p string) string  { return filepath.Join(e.root, filepath.FromSlash(p)) }
func (e *syncEnv) server(p string) string { return filepath.Join(e.files, filepath.FromSlash(p)) }

func mustWrite(t *testing.T, p, content string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, []byte(content), 0o644); err != nil {
		t.Fatal(err)
	}
}

func readOr(p string) string {
	b, err := os.ReadFile(p)
	if err != nil {
		return "<missing>"
	}
	return string(b)
}

// later moves a file's time forward, as an edit a while later would.
func later(t *testing.T, p string, d time.Duration) {
	info, err := os.Stat(p)
	if err != nil {
		t.Fatal(err)
	}
	tm := info.ModTime().Add(d)
	if err := os.Chtimes(p, tm, tm); err != nil {
		t.Fatal(err)
	}
}

func (e *syncEnv) trashCount() int {
	return len(listTrash(e.srv.spaceFor("max", true, false)))
}

func TestSyncDownloadsAndUploads(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("a.txt"), "from server")
	mustWrite(t, e.server("Docs/deep/b.txt"), "bb")
	os.MkdirAll(e.server("Empty Folder"), 0o755)
	mustWrite(t, e.local("mine.txt"), "from laptop")
	mustWrite(t, e.local("Notes/c.txt"), "cc")
	os.MkdirAll(e.local("Empty Here"), 0o755)
	e.settle()

	for p, want := range map[string]string{"a.txt": "from server", "Docs/deep/b.txt": "bb", "mine.txt": "from laptop", "Notes/c.txt": "cc"} {
		if got := readOr(e.local(p)); got != want {
			t.Errorf("here %s = %q", p, got)
		}
		if got := readOr(e.server(p)); got != want {
			t.Errorf("server %s = %q", p, got)
		}
	}
	for _, d := range []string{"Empty Folder", "Empty Here", "Shared"} {
		if !exists(e.local(d)) || !exists(e.server(d)) {
			t.Errorf("folder %s not on both sides", d)
		}
	}
	// A second pass has nothing to do.
	before := e.sy.Counts()
	if res := e.pass(); res.Did {
		t.Fatal("second pass did something")
	}
	if e.sy.Counts() != before {
		t.Fatal("second pass changed counts")
	}
	// Downloaded files carry the server's modified time.
	si, _ := os.Stat(e.server("a.txt"))
	li, _ := os.Stat(e.local("a.txt"))
	if d := si.ModTime().Sub(li.ModTime()); d > time.Millisecond || d < -time.Millisecond {
		t.Errorf("times differ: %v %v", si.ModTime(), li.ModTime())
	}
}

func TestSyncEditsBothWays(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("a.txt"), "v1")
	mustWrite(t, e.server("b.txt"), "v1")
	e.settle()

	mustWrite(t, e.local("a.txt"), "v2 from laptop")
	later(t, e.local("a.txt"), time.Second)
	mustWrite(t, e.server("b.txt"), "v2 from server")
	later(t, e.server("b.txt"), time.Second)
	e.settle()
	if readOr(e.server("a.txt")) != "v2 from laptop" || readOr(e.local("b.txt")) != "v2 from server" {
		t.Fatalf("edits didn't sync: %q %q", readOr(e.server("a.txt")), readOr(e.local("b.txt")))
	}
	// The old server copy of a.txt is in version history.
	real, _ := e.srv.spaceFor("max", true, false).Resolve("a.txt")
	if vs := e.srv.versions.List(e.srv.versionKey(real)); len(vs) != 1 {
		t.Fatalf("version history: %v", vs)
	}
	c := e.sy.Counts()
	if c.Conflicts != 0 {
		t.Fatalf("unexpected conflicts: %+v", c)
	}
}

func TestSyncSameEditSizeIsNoticed(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("a.txt"), "aaaa")
	e.settle()
	mustWrite(t, e.local("a.txt"), "bbbb") // same size
	later(t, e.local("a.txt"), 3*time.Second)
	e.settle()
	if readOr(e.server("a.txt")) != "bbbb" {
		t.Fatal("same-size edit wasn't uploaded")
	}
}

func TestSyncConflictKeepsBoth(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("Report.docx"), "original")
	e.settle()
	mustWrite(t, e.local("Report.docx"), "laptop edit")
	later(t, e.local("Report.docx"), time.Second)
	mustWrite(t, e.server("Report.docx"), "server edit!")
	later(t, e.server("Report.docx"), 2*time.Second)
	e.settle()

	if readOr(e.local("Report.docx")) != "server edit!" || readOr(e.server("Report.docx")) != "server edit!" {
		t.Fatalf("original name: %q / %q", readOr(e.local("Report.docx")), readOr(e.server("Report.docx")))
	}
	found := 0
	entries, _ := os.ReadDir(e.root)
	for _, en := range entries {
		if strings.HasPrefix(en.Name(), "Report (conflict ") && strings.HasSuffix(en.Name(), ").docx") {
			found++
			if readOr(e.local(en.Name())) != "laptop edit" || readOr(e.server(en.Name())) != "laptop edit" {
				t.Fatalf("conflict copy content: %q %q", readOr(e.local(en.Name())), readOr(e.server(en.Name())))
			}
		}
	}
	if found != 1 {
		t.Fatalf("conflict copies: %d", found)
	}
}

func TestSyncMergeExistingFolders(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("same.txt"), "identical")
	mustWrite(t, e.local("same.txt"), "identical")
	mustWrite(t, e.server("diff.txt"), "server copy")
	mustWrite(t, e.local("diff.txt"), "laptop copy")
	mustWrite(t, e.server("samesize.txt"), "AAAA")
	mustWrite(t, e.local("samesize.txt"), "BBBB")
	e.settle()
	c := e.sy.Counts()
	if c.Uploads != 2 || c.Conflicts != 2 {
		t.Fatalf("counts: %+v (want only the two different files kept twice)", c)
	}
	if readOr(e.local("same.txt")) != "identical" || readOr(e.server("same.txt")) != "identical" {
		t.Fatal("same file changed")
	}
	for _, name := range []string{"diff.txt", "samesize.txt"} {
		if readOr(e.local(name)) != readOr(e.server(name)) {
			t.Fatalf("%s differs after sync", name)
		}
	}
}

func TestSyncDeletionsGoToTrash(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("del-here.txt"), "x")
	mustWrite(t, e.server("del-there.txt"), "y")
	mustWrite(t, e.server("edited-here.txt"), "z")
	e.settle()

	os.Remove(e.local("del-here.txt"))
	os.Remove(e.server("del-there.txt"))
	trashItem(e.srv.spaceFor("max", true, false), "edited-here.txt")
	mustWrite(t, e.local("edited-here.txt"), "edited after the server deleted it")
	later(t, e.local("edited-here.txt"), time.Second)
	e.settle()

	if exists(e.server("del-here.txt")) {
		t.Error("deleted here, still on server")
	}
	if exists(e.local("del-there.txt")) {
		t.Error("deleted on server, still here")
	}
	if readOr(e.server("edited-here.txt")) != "edited after the server deleted it" {
		t.Error("an edit made after the server deleted it was lost")
	}
	if e.trashCount() != 2 { // del-here.txt, and the old edited-here.txt
		t.Errorf("trash has %d", e.trashCount())
	}
}

func TestSyncFolderDeletedAsWhole(t *testing.T) {
	e := newSyncEnv(t)
	for i := 0; i < 5; i++ {
		mustWrite(t, e.server(fmt.Sprintf("Trip/day%d.jpg", i)), fmt.Sprint(i))
	}
	os.MkdirAll(e.server("Trip/Empty"), 0o755)
	e.settle()
	before := e.trashCount()
	if err := os.RemoveAll(e.local("Trip")); err != nil {
		t.Fatal(err)
	}
	e.settle()
	if exists(e.server("Trip")) {
		t.Fatal("folder still on server")
	}
	if e.trashCount() != before+1 {
		t.Fatalf("should be one trash item, got %d", e.trashCount()-before)
	}
}

func TestSyncFolderDeletedOnServer(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("Old/a.txt"), "a")
	mustWrite(t, e.server("Old/sub/b.txt"), "b")
	e.settle()
	mustWrite(t, e.local("Old/sub/new-here.txt"), "brand new")
	mustWrite(t, e.local("Old/.DS_Store"), "junk")
	trashItem(e.srv.spaceFor("max", true, false), "Old")
	e.settle()
	if exists(e.local("Old/a.txt")) {
		t.Error("unchanged file wasn't removed")
	}
	if readOr(e.local("Old/sub/new-here.txt")) != "brand new" || readOr(e.server("Old/sub/new-here.txt")) != "brand new" {
		t.Error("a new file in a folder deleted on the server was lost")
	}
	mustWrite(t, e.server("Gone/x.txt"), "x")
	e.settle()
	mustWrite(t, e.local("Gone/.DS_Store"), "junk")
	trashItem(e.srv.spaceFor("max", true, false), "Gone")
	e.settle()
	if exists(e.local("Gone")) {
		t.Error("folder deleted on the server (with only junk left) is still here")
	}
}

func TestSyncManyDeletionsAsk(t *testing.T) {
	e := newSyncEnv(t)
	for i := 0; i < 20; i++ {
		mustWrite(t, e.server(fmt.Sprintf("f%02d.txt", i)), "x")
	}
	e.settle()
	for i := 0; i < 15; i++ {
		os.Remove(e.local(fmt.Sprintf("f%02d.txt", i)))
	}
	e.pass()
	q := e.sy.Status().Question
	if q == nil || q.Where != "here" || q.Count != 15 {
		t.Fatalf("question: %+v", q)
	}
	if !exists(e.server("f00.txt")) {
		t.Fatal("deleted before asking")
	}
	// "Put them back"
	e.sy.Answer("here", false)
	e.settle()
	if !exists(e.local("f00.txt")) || e.sy.Status().Question != nil {
		t.Fatal("not put back")
	}
	// Again, and this time "delete them".
	for i := 0; i < 15; i++ {
		os.Remove(e.local(fmt.Sprintf("f%02d.txt", i)))
	}
	e.pass()
	e.sy.Answer("here", true)
	e.settle()
	if exists(e.server("f00.txt")) || !exists(e.server("f19.txt")) {
		t.Fatal("approved deletions didn't happen (or too many did)")
	}

	// Lots vanishing from the server (say, its drive came unplugged) asks too.
	for i := 15; i < 20; i++ {
		os.Remove(e.server(fmt.Sprintf("f%02d.txt", i)))
	}
	for i := 0; i < 12; i++ {
		mustWrite(t, e.server(fmt.Sprintf("g%02d.txt", i)), "g")
	}
	e.settle()
	for i := 0; i < 12; i++ {
		os.Remove(e.server(fmt.Sprintf("g%02d.txt", i)))
	}
	e.pass()
	if q := e.sy.Status().Question; q == nil || q.Where != "server" || q.Count != 12 {
		t.Fatalf("server question: %+v", q)
	}
	if !exists(e.local("g00.txt")) {
		t.Fatal("removed here before asking")
	}
	e.sy.Answer("server", false)
	e.settle()
	if readOr(e.server("g00.txt")) != "g" {
		t.Fatal("not put back on the server")
	}
}

func TestSyncMissingFolderStops(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("a.txt"), "keep me")
	e.settle()
	os.RemoveAll(e.root)
	if _, err := e.sy.Pass(context.Background()); err != errFolderMissing {
		t.Fatalf("got %v", err)
	}
	if !exists(e.server("a.txt")) || exists(e.root) {
		t.Fatal("a missing folder must change nothing")
	}
}

func TestSyncRenamesHere(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("Photos/2024/a.jpg"), "aaa")
	mustWrite(t, e.server("Photos/2024/b.jpg"), "bbbbb")
	mustWrite(t, e.server("Photos/2024/sub/c.jpg"), "c")
	mustWrite(t, e.server("letter.txt"), "dear")
	e.settle()
	base := e.sy.Counts()

	if err := os.Rename(e.local("Photos/2024"), e.local("Photos/Summer 2024")); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(e.local("Letters"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(e.local("letter.txt"), e.local("Letters/letter to mom.txt")); err != nil {
		t.Fatal(err)
	}
	e.settle()
	c := e.sy.Counts()
	if c.Uploads != base.Uploads || c.ServerDeletes != base.ServerDeletes {
		t.Fatalf("renames were copied instead: %+v", c)
	}
	if c.ServerMoves != base.ServerMoves+2 {
		t.Fatalf("server moves: %+v", c)
	}
	if readOr(e.server("Photos/Summer 2024/sub/c.jpg")) != "c" || exists(e.server("Photos/2024")) {
		t.Fatal("folder not renamed on server")
	}
	if readOr(e.server("Letters/letter to mom.txt")) != "dear" || exists(e.server("letter.txt")) {
		t.Fatal("file not moved on server")
	}
	if res := e.pass(); res.Did {
		t.Fatal("not settled after renames")
	}
}

func TestSyncRenamesOnServer(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("Work/x.txt"), "xx")
	mustWrite(t, e.server("Work/y/z.txt"), "zzz")
	mustWrite(t, e.server("solo.txt"), "solo")
	e.settle()
	base := e.sy.Counts()
	sp := e.srv.spaceFor("max", true, false)
	if _, err := moveItem(sp, "Work", "Archive/Work 2025"); err != nil {
		t.Fatal(err)
	}
	if _, err := moveItem(sp, "solo.txt", "Archive/solo renamed.txt"); err != nil {
		t.Fatal(err)
	}
	e.settle()
	c := e.sy.Counts()
	if c.Downloads != base.Downloads {
		t.Fatalf("renames on the server were downloaded again: %+v", c)
	}
	if readOr(e.local("Archive/Work 2025/y/z.txt")) != "zzz" || exists(e.local("Work")) {
		t.Fatal("folder not renamed here")
	}
	if readOr(e.local("Archive/solo renamed.txt")) != "solo" || exists(e.local("solo.txt")) {
		t.Fatal("file not renamed here")
	}
	if res := e.pass(); res.Did {
		t.Fatal("not settled")
	}
}

func TestSyncWaitsForFilesBeingSaved(t *testing.T) {
	e := newSyncEnv(t)
	e.settle()
	e.sy.now = time.Now
	mustWrite(t, e.local("saving.txt"), "half")
	res := e.pass()
	if !res.Waiting || exists(e.server("saving.txt")) {
		t.Fatal("a file being saved was uploaded")
	}
	e.sy.now = func() time.Time { return time.Now().Add(10 * time.Second) }
	e.settle()
	if readOr(e.server("saving.txt")) != "half" {
		t.Fatal("not uploaded once settled")
	}
}

func TestSyncIgnoredFilesStayPut(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.local(".DS_Store"), "x")
	mustWrite(t, e.local("~$Report.docx"), "lock")
	mustWrite(t, e.local("desktop.ini"), "ini")
	mustWrite(t, e.local("Docs/Thumbs.db"), "t")
	mustWrite(t, e.server("~$Other.docx"), "server lock") // must never be deleted from the server
	e.settle()
	for _, p := range []string{".DS_Store", "~$Report.docx", "desktop.ini", "Docs/Thumbs.db"} {
		if exists(e.server(p)) {
			t.Errorf("%s was uploaded", p)
		}
	}
	if !exists(e.server("~$Other.docx")) || exists(e.local("~$Other.docx")) {
		t.Error("ignored server file was touched")
	}
}

func TestSyncExcludedFolders(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("Movies/big.mkv"), "big")
	mustWrite(t, e.server("Docs/a.txt"), "a")
	e.restart([]string{"Movies"})
	e.settle()
	if exists(e.local("Movies")) || !exists(e.local("Docs/a.txt")) {
		t.Fatal("exclusion not followed")
	}
	// Include it, then exclude Docs: synced copies leave this computer,
	// edited ones stay.
	e.sy.SetExclude(nil)
	e.settle()
	if readOr(e.local("Movies/big.mkv")) != "big" {
		t.Fatal("including a folder didn't download it")
	}
	mustWrite(t, e.local("Docs/b.txt"), "b")
	e.settle()
	mustWrite(t, e.local("Docs/b.txt"), "b edited, not synced yet")
	later(t, e.local("Docs/b.txt"), time.Second)
	e.sy.SetExclude([]string{"Docs"})
	e.settle()
	if exists(e.local("Docs/a.txt")) {
		t.Fatal("synced copy stayed after excluding")
	}
	if readOr(e.local("Docs/b.txt")) != "b edited, not synced yet" {
		t.Fatal("an unsynced edit was removed")
	}
	if readOr(e.server("Docs/a.txt")) != "a" || readOr(e.server("Docs/b.txt")) != "b" {
		t.Fatal("excluding changed the server")
	}
}

func TestSyncSurvivesRestartAndLostState(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("a.txt"), "a")
	mustWrite(t, e.local("b.txt"), "b")
	e.settle()
	e.restart(nil)
	if res := e.pass(); res.Did {
		t.Fatal("after a restart, a pass did something")
	}
	// Lost state: everything is compared, nothing duplicated or deleted.
	os.Remove(filepath.Join(e.data, syncStateFile))
	e.restart(nil)
	e.settle()
	c := e.sy.Counts()
	if c.Uploads+c.Downloads+c.Conflicts+c.ServerDeletes+c.LocalRemoves != 0 {
		t.Fatalf("lost state caused changes: %+v", c)
	}
	// A damaged state file is set aside.
	os.WriteFile(filepath.Join(e.data, syncStateFile), []byte("{not json"), 0o600)
	e.restart(nil)
	e.settle()
	if !exists(filepath.Join(e.data, syncStateFile+".damaged")) {
		t.Fatal("damaged state not kept aside")
	}
}

func TestSyncNamesWindowsCantStore(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("the test server can't make these names on Windows either")
	}
	e := newSyncEnv(t)
	e.sy.cfg.WindowsNames = true
	mustWrite(t, e.server("Docs/a:b.txt"), "colon")
	mustWrite(t, e.server("Docs/fine.txt"), "ok")
	mustWrite(t, e.server("aux.txt"), "reserved")
	e.settle()
	if exists(e.local("Docs/a:b.txt")) || exists(e.local("aux.txt")) {
		t.Fatal("an impossible name was written")
	}
	if !exists(e.local("Docs/fine.txt")) || !exists(e.server("Docs/a:b.txt")) || !exists(e.server("aux.txt")) {
		t.Fatal("other files affected")
	}
	if n := len(e.sy.Status().Problems); n != 2 {
		t.Fatalf("problems: %+v", e.sy.Status().Problems)
	}
}

func TestSyncTypeClash(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("Thing"), "a file on the server")
	mustWrite(t, e.local("Thing/inside.txt"), "a folder here")
	e.pass()
	e.pass()
	if readOr(e.server("Thing")) != "a file on the server" || readOr(e.local("Thing/inside.txt")) != "a folder here" {
		t.Fatal("a file/folder clash lost something")
	}
	if len(e.sy.Status().Problems) == 0 {
		t.Fatal("clash not reported")
	}
}

func TestSyncUnicodeAndOddNames(t *testing.T) {
	e := newSyncEnv(t)
	names := []string{"café ✓.txt", `quote "q".txt`, "back\\slash.txt", "semi;colon=equals&.txt", "  spaces  .txt", "名前.txt"}
	if runtime.GOOS == "windows" {
		names = []string{"café ✓.txt", "semi;colon=equals&.txt", "名前.txt", "  spaces  .txt"}
	}
	for _, n := range names {
		mustWrite(t, e.local("odd/"+n), n)
	}
	e.settle()
	for _, n := range names {
		if strings.Contains(n, `\`) {
			// HomeDrive can't store these: left alone here, reported, nothing else uploaded.
			if readOr(e.local("odd/"+n)) != n || exists(e.server("odd/slash.txt")) || exists(e.server("odd/"+n)) {
				t.Errorf("%q was changed or uploaded under another name", n)
			}
			continue
		}
		if readOr(e.server("odd/"+n)) != n {
			t.Errorf("%q didn't arrive intact", n)
		}
	}
	if runtime.GOOS != "windows" && len(e.sy.Status().Problems) != 1 {
		t.Errorf("problems: %+v", e.sy.Status().Problems)
	}
}

func TestUniqueNameOf(t *testing.T) {
	for _, c := range []struct {
		name, want string
		ok         bool
	}{
		{"a (1).txt", "a.txt", true}, {"a (12).txt", "a.txt", true}, {"Folder (2)", "Folder", true},
		{"slash.txt", "back\\slash.txt", false}, {"a (x).txt", "a.txt", false}, {"a.txt", "a.txt", false},
		{"a (1).doc", "a.txt", false}, {"a (-1).txt", "a.txt", false},
	} {
		if uniqueNameOf(c.name, c.want) != c.ok {
			t.Errorf("uniqueNameOf(%q, %q) should be %v", c.name, c.want, c.ok)
		}
	}
}

func TestSyncDeviceRemovedStops(t *testing.T) {
	e := newSyncEnv(t)
	e.settle()
	for _, d := range e.srv.devices.List("") {
		e.srv.devices.Remove(d.ID)
	}
	_, err := e.sy.Pass(context.Background())
	if !needsPairing(err) {
		t.Fatalf("got %v", err)
	}
}

func TestSyncStateFileIsPrivate(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("no Unix permissions")
	}
	e := newSyncEnv(t)
	mustWrite(t, e.local("a.txt"), "a")
	e.settle()
	info, err := os.Stat(filepath.Join(e.data, syncStateFile))
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("state file: %v %v", err, info)
	}
	var st syncState
	b, _ := os.ReadFile(filepath.Join(e.data, syncStateFile))
	if json.Unmarshal(b, &st) != nil || len(st.Baselines) != 1 {
		t.Fatalf("state: %s", b)
	}
}

func TestSyncRacesAreSafe(t *testing.T) {
	e := newSyncEnv(t)
	mustWrite(t, e.server("a.txt"), "v1")
	e.settle()
	ctx := context.Background()
	b, _ := e.sy.getBaseline("a.txt")
	l, _ := statLocal(e.local("a.txt"))

	// Edited here, but the server changed after the plan was made: keep both.
	mustWrite(t, e.local("a.txt"), "laptop v2")
	later(t, e.local("a.txt"), time.Second)
	l2, _ := statLocal(e.local("a.txt"))
	mustWrite(t, e.server("a.txt"), "server v2")
	later(t, e.server("a.txt"), time.Second)
	if err := e.sy.uploadEdit(ctx, "a.txt", l2, b, fileState{Modified: b.ServerModified, Size: b.ServerSize}); err != nil {
		t.Fatalf("uploadEdit: %v", err)
	}
	if readOr(e.server("a.txt")) != "server v2" || readOr(e.local("a.txt")) != "server v2" {
		t.Fatalf("server's newer edit lost: %q %q", readOr(e.server("a.txt")), readOr(e.local("a.txt")))
	}
	if e.sy.Counts().Conflicts != 1 {
		t.Fatal("no conflict copy")
	}
	_ = l

	// A download decided while nothing was here doesn't overwrite a file that appeared meanwhile.
	mustWrite(t, e.server("b.txt"), "server b")
	mustWrite(t, e.local("b.txt"), "made here meanwhile")
	if err := e.sy.download(ctx, "b.txt", fileState{}, nil); err != errChanged {
		t.Fatalf("download over a new file: %v", err)
	}
	if readOr(e.local("b.txt")) != "made here meanwhile" {
		t.Fatal("overwritten")
	}

	// Removing here what the server deleted, but it was edited here meanwhile: kept.
	e.settle()
	bb, _ := e.sy.getBaseline("b.txt")
	mustWrite(t, e.local("b.txt"), "edited again")
	later(t, e.local("b.txt"), 5*time.Second)
	if err := e.sy.removeLocal("b.txt", bb); err != errChanged || readOr(e.local("b.txt")) != "edited again" {
		t.Fatalf("removeLocal of an edited file: %v", err)
	}

	// Deleting on the server what was deleted here, but someone edited it there meanwhile: kept.
	e.settle()
	bb, _ = e.sy.getBaseline("b.txt")
	mustWrite(t, e.server("b.txt"), "someone else's edit")
	later(t, e.server("b.txt"), 5*time.Second)
	if err := e.sy.deleteOnServer(ctx, "b.txt", bb); err != errChanged || readOr(e.server("b.txt")) != "someone else's edit" {
		t.Fatalf("deleteOnServer of an edited file: %v", err)
	}

	// A new name that got taken on HomeDrive meanwhile: uploaded as "c (1).txt" and renamed here to match.
	mustWrite(t, e.local("c.txt"), "mine")
	lc, _ := statLocal(e.local("c.txt"))
	mustWrite(t, e.server("c.txt"), "theirs")
	if err := e.sy.uploadNew(ctx, "c.txt", lc); err != nil {
		t.Fatal(err)
	}
	if readOr(e.local("c (1).txt")) != "mine" || readOr(e.server("c (1).txt")) != "mine" || readOr(e.server("c.txt")) != "theirs" {
		t.Fatal("name clash not handled")
	}
	e.settle()
	if readOr(e.local("c.txt")) != "theirs" {
		t.Fatal("their file didn't download")
	}
}

func TestSyncCaseInsensitiveFolders(t *testing.T) {
	e := newSyncEnv(t)
	os.MkdirAll(e.root, 0o755)
	if !detectCaseInsensitive(e.root) {
		t.Skip("this folder tells capitals apart (this runs on Windows and macOS)")
	}
	mustWrite(t, e.server("Docs/Report.txt"), "r")
	e.settle()
	// Renaming a folder here in capitals only changes nothing on the server,
	// and new files in it go into the server's folder of that name.
	if err := os.Rename(e.local("Docs"), e.local("docs")); err != nil {
		t.Fatal(err)
	}
	mustWrite(t, e.local("docs/new.txt"), "n")
	before := e.sy.Counts()
	e.settle()
	c := e.sy.Counts()
	if c.ServerDeletes != before.ServerDeletes || c.ServerMoves != before.ServerMoves || c.Uploads != before.Uploads+1 {
		t.Fatalf("capitals-only rename caused changes: %+v -> %+v", before, c)
	}
	entries, _ := os.ReadDir(e.files)
	for _, en := range entries {
		if en.Name() == "docs" {
			t.Fatal("a second folder was made on the server")
		}
	}
	if readOr(e.server("Docs/new.txt")) != "n" || readOr(e.server("Docs/Report.txt")) != "r" {
		t.Fatal("files went to the wrong place")
	}
	// A file renamed in capitals only on the server: nothing to download.
	if err := os.Rename(e.server("Docs/Report.txt"), e.server("Docs/REPORT.txt")); err != nil {
		t.Fatal(err)
	}
	before = e.sy.Counts()
	e.settle()
	if c := e.sy.Counts(); c.Downloads != before.Downloads || c.LocalRemoves != before.LocalRemoves {
		t.Fatalf("capitals-only rename on the server caused changes: %+v -> %+v", before, c)
	}
	if readOr(e.local("docs/report.txt")) != "r" {
		t.Fatal("file lost")
	}
}

func TestSyncUnreadableFoldersAreLeftAlone(t *testing.T) {
	if runtime.GOOS == "windows" || os.Geteuid() == 0 {
		t.Skip("needs Unix permissions and a normal user")
	}
	e := newSyncEnv(t)
	mustWrite(t, e.server("Locked/a.txt"), "a")
	mustWrite(t, e.server("Open/b.txt"), "b")
	e.settle()
	// The server can't read a folder: its files must not be taken as deleted.
	os.Chmod(e.server("Locked"), 0)
	defer os.Chmod(e.server("Locked"), 0o755)
	e.settle()
	if !exists(e.local("Locked/a.txt")) {
		t.Fatal("removed here because the server couldn't read its folder")
	}
	os.Chmod(e.server("Locked"), 0o755)
	// This computer can't read a folder: its files must not be deleted on the server.
	os.Chmod(e.local("Open"), 0)
	defer os.Chmod(e.local("Open"), 0o755)
	e.settle()
	if !exists(e.server("Open/b.txt")) {
		t.Fatal("deleted on the server because this computer couldn't read its folder")
	}
}

func TestSyncSharedFolderForNonAdmins(t *testing.T) {
	srv, base := testServer(t)
	if _, err := srv.users.Add("mom", "mom-pass-1", false, nil); err != nil {
		t.Fatal(err)
	}
	mustWrite(t, filepath.Join(srv.cfg.FilesRoot, "Shared", "family.txt"), "fam")
	mustWrite(t, filepath.Join(srv.cfg.FilesRoot, "Users", "mom", "mine.txt"), "m")
	mustWrite(t, filepath.Join(srv.cfg.FilesRoot, "Users", "max", "secret.txt"), "not mom's")
	c := pair(t, base, srv.cfg.DataDir, "mom", "mom-pass-1")
	root := filepath.Join(t.TempDir(), "HomeDrive")
	excluded := ""
	sy, err := NewSyncer(SyncConfig{Root: root, Server: base + " mom", DataDir: t.TempDir(), Protected: []string{"Shared"},
		AutoExcluded: func(n string) { excluded = n }}, NewRemote(base, c.token, c.device))
	if err != nil {
		t.Fatal(err)
	}
	sy.now = func() time.Time { return time.Now().Add(10 * time.Second) }
	run := func() {
		for i := 0; i < 5; i++ {
			res, err := sy.Pass(context.Background())
			if err != nil {
				t.Fatal(err)
			}
			if !res.Did {
				return
			}
		}
	}
	run()
	if readOr(filepath.Join(root, "Shared", "family.txt")) != "fam" || readOr(filepath.Join(root, "mine.txt")) != "m" {
		t.Fatal("mom's files didn't sync")
	}
	if exists(filepath.Join(root, "Users")) || exists(filepath.Join(root, "secret.txt")) {
		t.Fatal("someone else's files synced")
	}
	mustWrite(t, filepath.Join(root, "Shared", "photo.jpg"), "p")
	run()
	if readOr(filepath.Join(srv.cfg.FilesRoot, "Shared", "photo.jpg")) != "p" {
		t.Fatal("upload to Shared")
	}
	// Removing the whole Shared folder here means "don't sync it here", never
	// "delete everyone's shared files".
	os.RemoveAll(filepath.Join(root, "Shared"))
	run()
	if excluded != "Shared" || !exists(filepath.Join(srv.cfg.FilesRoot, "Shared", "family.txt")) {
		t.Fatalf("Shared: excluded=%q", excluded)
	}
	if exists(filepath.Join(root, "Shared")) {
		t.Fatal("Shared came back after being removed here")
	}
}

func TestSyncBigFile(t *testing.T) {
	e := newSyncEnv(t)
	big := strings.Repeat("0123456789abcdef", 1<<20) // 16 MB
	mustWrite(t, e.local("big.bin"), big)
	e.settle()
	if readOr(e.server("big.bin")) != big {
		t.Fatal("big upload corrupted")
	}
	mustWrite(t, e.server("big2.bin"), big+"!")
	e.settle()
	if readOr(e.local("big2.bin")) != big+"!" {
		t.Fatal("big download corrupted")
	}
	if left := e.sy.Status().BytesLeft; left != 0 {
		t.Fatalf("progress left over: %d", left)
	}
}

func TestSyncRunsInTheBackground(t *testing.T) {
	e := newSyncEnv(t)
	refreshed := ""
	e.sy.cfg.TokenRefreshed = func(tok string) { refreshed = tok }
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan struct{})
	go func() { e.sy.Run(ctx); close(done) }()
	waitFor := func(what string, ok func() bool) {
		t.Helper()
		for i := 0; i < 200; i++ {
			if ok() {
				return
			}
			time.Sleep(100 * time.Millisecond)
		}
		t.Fatalf("timed out waiting for %s (status %+v)", what, e.sy.Status())
	}
	mustWrite(t, e.local("hello.txt"), "hi")
	waitFor("upload", func() bool { return readOr(e.server("hello.txt")) == "hi" })
	mustWrite(t, e.server("from-server.txt"), "yo")
	e.sy.Wake()
	waitFor("download", func() bool { return readOr(e.local("from-server.txt")) == "yo" })
	waitFor("idle", func() bool { return e.sy.Status().State == "idle" })
	if refreshed == "" {
		t.Fatal("the sign-in wasn't renewed")
	}
	e.sy.SetPaused(true)
	waitFor("paused", func() bool { return e.sy.Status().State == "paused" })
	mustWrite(t, e.local("while-paused.txt"), "p")
	time.Sleep(1500 * time.Millisecond)
	if exists(e.server("while-paused.txt")) {
		t.Fatal("synced while paused")
	}
	e.sy.SetPaused(false)
	waitFor("resume", func() bool { return exists(e.server("while-paused.txt")) })
	cancel()
	<-done
}
