package main

// The decision table for folder sync (the Windows and Linux apps), kept free of
// networking and files so it can be tested on its own. syncer.go carries out
// what it decides. These are the same rules as the Mac app's offline copies
// (mac/Sources/HomeDrive/SyncRules.swift).
//
// For each file we compare the server copy now, the local copy now, and the
// baseline (both sides right after the last sync):
//
//   only the server changed   -> download it
//   only this computer changed -> upload it (the old server copy goes to version history)
//   both changed              -> keep both
//   new on this computer      -> upload it
//   deleted on this computer  -> move it to HomeDrive's Trash
//   deleted on the server     -> remove the local copy (unless you edited it: then upload it again)
//
// Nothing is ever deleted on a guess: a file without a baseline is never taken
// as deleted, only as new.

import (
	"fmt"
	"path"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

// fileState: a file as seen on one side.
type fileState struct {
	Modified float64 // seconds; server times as the server sent them
	Size     int64
}

// baseline: what a file looked like on both sides right after it was last in sync.
type baseline struct {
	ServerModified float64 `json:"sm"`
	ServerSize     int64   `json:"ss"`
	LocalModified  int64   `json:"lm"` // nanoseconds, exactly as the file system reports
	LocalSize      int64   `json:"ls"`
}

type syncAction int

const (
	actNothing syncAction = iota
	actWait               // changed in the last couple of seconds: an app may still be saving it
	actDownload
	actUploadEdit
	actUploadNew
	actKeepBoth
	actCompare // both exist but were never synced: the same file if the contents match
	actDeleteOnServer
	actRemoveLocal
	actForget
)

func (a syncAction) String() string {
	return [...]string{"nothing", "wait", "download", "upload-edit", "upload-new", "keep-both", "compare",
		"delete-on-server", "remove-local", "forget"}[a]
}

// localFile: a file as seen on this computer.
type localFile struct {
	ModNanos int64
	Size     int64
}

func (l localFile) seconds() float64 { return float64(l.ModNanos) / 1e9 }

func serverChanged(r fileState, b baseline) bool {
	// Server times come from the same server each time and travel exactly, so
	// any difference is a change (no rounding allowance needed).
	return r.Modified != b.ServerModified || r.Size != b.ServerSize
}

func localChanged(l localFile, b baseline) bool {
	return l.ModNanos != b.LocalModified || l.Size != b.LocalSize
}

// stillWriting: modified in the last 2 seconds. (A time in the future, from a
// wrong clock, doesn't count: otherwise that file would wait forever.)
func stillWriting(l localFile, now time.Time) bool {
	d := now.Sub(time.Unix(0, l.ModNanos))
	return d >= 0 && d < 2*time.Second
}

// decide is the rule for one file. r and l are nil when the file isn't there.
func decide(r *fileState, l *localFile, b *baseline, now time.Time) syncAction {
	if l != nil && stillWriting(*l, now) {
		return actWait
	}
	switch {
	case r != nil && l != nil && b != nil:
		server, local := serverChanged(*r, *b), localChanged(*l, *b)
		switch {
		case server && local:
			return actKeepBoth
		case local:
			return actUploadEdit
		case server:
			return actDownload
		}
		return actNothing
	case r != nil && l != nil: // never synced
		if r.Size == l.Size {
			return actCompare
		}
		return actKeepBoth
	case r != nil && b != nil: // gone from this computer
		if serverChanged(*r, *b) {
			return actDownload // edited on the server meanwhile: keep that edit
		}
		return actDeleteOnServer
	case r != nil:
		return actDownload
	case l != nil && b != nil: // gone from the server
		if localChanged(*l, *b) {
			return actUploadNew // edited here meanwhile: put it back
		}
		return actRemoveLocal
	case l != nil:
		return actUploadNew
	case b != nil:
		return actForget
	}
	return actNothing
}

// tooManyDeletions: lots of files vanishing at once looks like an accident (or
// a drive that came unplugged), so ask first. Up to 10 is fine; in bigger
// folders, up to 30% of the files.
func tooManyDeletions(deletions, knownFiles int) bool {
	return deletions > max(10, knownFiles*3/10)
}

// syncIgnored: names folder sync leaves alone on both sides: hidden files
// (which HomeDrive never shows), Office lock and temp files, and the files
// Windows and macOS sprinkle into folders.
func syncIgnored(name string) bool {
	lower := strings.ToLower(name)
	switch {
	case strings.HasPrefix(name, "."), strings.HasPrefix(name, "~$"):
		return true
	case lower == "desktop.ini", lower == "thumbs.db", lower == "icon\r":
		return true
	case strings.HasPrefix(name, "~") && strings.HasSuffix(lower, ".tmp"): // Office saving
		return true
	case strings.HasSuffix(lower, ".crdownload"), strings.HasSuffix(lower, ".partial"): // browser downloads in progress
		return true
	}
	return false
}

// pathIgnored: any part of the path is ignored.
func pathIgnored(p string) bool {
	for _, part := range strings.Split(p, "/") {
		if syncIgnored(part) {
			return true
		}
	}
	return false
}

var windowsReserved = map[string]bool{"CON": true, "PRN": true, "AUX": true, "NUL": true,
	"COM1": true, "COM2": true, "COM3": true, "COM4": true, "COM5": true, "COM6": true, "COM7": true, "COM8": true, "COM9": true,
	"LPT1": true, "LPT2": true, "LPT3": true, "LPT4": true, "LPT5": true, "LPT6": true, "LPT7": true, "LPT8": true, "LPT9": true}

// windowsNameProblem says why a name can't exist on Windows ("" if it can).
func windowsNameProblem(name string) string {
	if i := strings.IndexAny(name, `<>:"\|?*`); i >= 0 {
		return fmt.Sprintf("Windows doesn't allow %q in names", name[i:i+1])
	}
	for _, c := range name {
		if c < 32 {
			return "Windows doesn't allow control characters in names"
		}
	}
	if strings.HasSuffix(name, " ") || strings.HasSuffix(name, ".") {
		return "Windows doesn't allow names that end with a space or a dot"
	}
	stem := strings.ToUpper(name)
	if i := strings.Index(stem, "."); i >= 0 {
		stem = stem[:i]
	}
	if windowsReserved[strings.TrimRight(stem, " ")] {
		return "Windows reserves that name"
	}
	if utf16Len(name) > 255 {
		return "That name is too long for Windows"
	}
	return ""
}

func utf16Len(s string) int {
	n := 0
	for _, r := range s {
		if r >= 0x10000 {
			n += 2
		} else {
			n++
		}
	}
	return n
}

// localNameProblem: why a server path can't be a file here ("" if it can).
func localNameProblem(p string, windowsNames bool) string {
	if !utf8.ValidString(p) {
		return "The name isn't valid text"
	}
	for _, part := range strings.Split(p, "/") {
		if part == "" || part == "." || part == ".." {
			return "The name isn't usable here"
		}
		if windowsNames {
			if why := windowsNameProblem(part); why != "" {
				return why
			}
		}
	}
	return ""
}

// serverNameProblem: why HomeDrive can't store a name from this computer ("" if it can).
func serverNameProblem(name string) string {
	switch {
	case !utf8.ValidString(name):
		return "The name isn't valid text"
	case strings.Contains(name, `\`):
		return `HomeDrive can't store names with \ in them`
	case len(name) > 255:
		return "The name is too long for HomeDrive"
	}
	for _, c := range name {
		if c < 32 || c == 127 {
			return "HomeDrive can't store names with control characters"
		}
	}
	return ""
}

// uniqueNameOf: name is what HomeDrive calls a copy of want when that name is
// taken ("a.txt" -> "a (1).txt", "Folder" -> "Folder (2)").
func uniqueNameOf(name, want string) bool {
	ext := path.Ext(want)
	stem := strings.TrimSuffix(want, ext)
	if !strings.HasPrefix(name, stem+" (") || !strings.HasSuffix(name, ")"+ext) {
		return false
	}
	n := strings.TrimSuffix(strings.TrimPrefix(name, stem+" ("), ")"+ext)
	_, err := strconv.Atoi(n)
	return err == nil && n != "" && n[0] != '-' && n[0] != '+'
}

// conflictName: "Report.docx" -> "Report (conflict 2026-11-29 21.15).docx",
// and "Report (conflict 2026-11-29 21.15 2).docx" for n = 2.
func conflictName(name string, at time.Time, n int) string {
	stamp := at.Format("2006-01-02 15.04")
	if n > 1 {
		stamp += " " + strconv.Itoa(n)
	}
	ext := path.Ext(name)
	stem := strings.TrimSuffix(name, ext)
	if stem == "" { // ".profile"-style names have no extension
		stem, ext = name, ""
	}
	return fmt.Sprintf("%s (conflict %s)%s", stem, stamp, ext)
}

// topName: the first part of a path ("Photos/2024/a.jpg" -> "Photos").
func topName(p string) string {
	if i := strings.Index(p, "/"); i >= 0 {
		return p[:i]
	}
	return p
}

func parentPath(p string) string {
	if i := strings.LastIndex(p, "/"); i >= 0 {
		return p[:i]
	}
	return ""
}

func baseName(p string) string { return p[strings.LastIndex(p, "/")+1:] }

// under: p is dir itself or inside it ("" is everything).
func under(p, dir string) bool {
	return dir == "" || p == dir || strings.HasPrefix(p, dir+"/")
}

// foldCase: how a case-insensitive file system (Windows, macOS) compares names.
func foldCase(p string) string { return strings.ToLower(p) }
