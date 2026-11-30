package main

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

// The whole "Connect to my HomeDrive" flow, through the app's own page API.
func TestConnectModeEndToEnd(t *testing.T) {
	srv, base := testServer(t)
	mustWrite(t, filepath.Join(srv.cfg.FilesRoot, "Docs", "hello.txt"), "hello")
	mustWrite(t, filepath.Join(srv.cfg.FilesRoot, "Movies", "big.mkv"), "lots of bytes")
	mustWrite(t, filepath.Join(srv.cfg.FilesRoot, "Users", "mom", "hers.txt"), "mom's")

	a, c := testApp(t)
	t.Cleanup(a.stopClient)
	c.open(a)

	st, out := c.req("GET", "/app/api/state", nil, nil)
	if st != 200 || out["setup_done"] != false {
		t.Fatalf("state: %d %v", st, out)
	}
	// Wrong things first.
	if st, out := c.req("POST", "/app/api/connect", map[string]string{"server": base, "username": "max", "password": "admin-pass"}, nil); st != 400 {
		t.Fatalf("no code: %d %v", st, out)
	}
	code, _, _ := NewCode(srv.cfg.DataDir, "max")
	if st, out := c.req("POST", "/app/api/connect", map[string]string{"server": base, "username": "max", "password": "wrong", "code": code}, nil); st != 400 {
		t.Fatalf("wrong password: %d %v", st, out)
	}
	if st, _ := c.req("POST", "/app/api/connect", map[string]string{"server": "http://example.com", "username": "max", "password": "x", "code": "123456"}, nil); st != 400 {
		t.Fatal("plain http to the internet should be refused")
	}
	code, _, _ = NewCode(srv.cfg.DataDir, "max")
	st, out = c.req("POST", "/app/api/connect", map[string]string{"server": base, "username": "max", "password": "admin-pass", "code": code[:3] + " " + code[3:]}, nil)
	if st != 200 || out["mode"] != modeConnect {
		t.Fatalf("connect: %d %v", st, out)
	}
	cl := out["client"].(map[string]any)
	if cl["needs_folder"] != true || cl["is_admin"] != true {
		t.Fatalf("client: %v", cl)
	}
	// The admin doesn't get everyone's files by default.
	if ex := cl["exclude"].([]any); len(ex) != 1 || ex[0] != "Users" {
		t.Fatalf("exclude: %v", ex)
	}
	if len(srv.devices.List("max")) != 1 {
		t.Fatal("this computer wasn't added as a device")
	}

	st, out = c.req("POST", "/app/api/client/folders", map[string]string{}, nil)
	if st != 200 {
		t.Fatalf("folders: %d %v", st, out)
	}
	names := map[string]bool{}
	for _, f := range out["folders"].([]any) {
		names[f.(map[string]any)["name"].(string)] = true
	}
	if !names["Docs"] || !names["Movies"] || !names["Users"] || !names["Shared"] {
		t.Fatalf("folders: %v", names)
	}

	folder := filepath.Join(t.TempDir(), "HomeDrive")
	st, out = c.req("POST", "/app/api/client/start", map[string]any{"folder": folder, "exclude": []string{"Users", "Movies"}}, nil)
	if st != 200 || out["client"].(map[string]any)["needs_folder"] != false {
		t.Fatalf("start: %d %v", st, out)
	}
	waitFor := func(what string, ok func() bool) {
		t.Helper()
		for i := 0; i < 150; i++ {
			if ok() {
				return
			}
			time.Sleep(100 * time.Millisecond)
		}
		_, out := c.req("GET", "/app/api/state", nil, nil)
		t.Fatalf("timed out waiting for %s: %v", what, out)
	}
	waitFor("first sync", func() bool { return readOr(filepath.Join(folder, "Docs", "hello.txt")) == "hello" })
	if exists(filepath.Join(folder, "Movies")) || exists(filepath.Join(folder, "Users")) {
		t.Fatal("excluded folders synced")
	}
	mustWrite(t, filepath.Join(folder, "Docs", "from-laptop.txt"), "hi")
	// (written now: the sync waits a couple of seconds until it's settled)
	waitFor("upload", func() bool {
		return readOr(filepath.Join(srv.cfg.FilesRoot, "Docs", "from-laptop.txt")) == "hi"
	})

	// Include Movies again.
	if st, out := c.req("POST", "/app/api/client/exclude", map[string]any{"exclude": []string{"Users"}}, nil); st != 200 {
		t.Fatalf("exclude: %d %v", st, out)
	}
	waitFor("Movies", func() bool { return readOr(filepath.Join(folder, "Movies", "big.mkv")) == "lots of bytes" })

	// Pause and resume.
	if st, _ := c.req("POST", "/app/api/client/pause", map[string]bool{"paused": true}, nil); st != 200 {
		t.Fatal("pause")
	}
	waitFor("paused", func() bool {
		_, out := c.req("GET", "/app/api/state", nil, nil)
		return out["client"].(map[string]any)["status"].(map[string]any)["state"] == "paused"
	})
	if st, _ := c.req("POST", "/app/api/client/pause", map[string]bool{"paused": false}, nil); st != 200 {
		t.Fatal("resume")
	}

	// A pairing code for another device, made by this computer.
	if st, out := c.req("POST", "/app/api/client/pair-code", map[string]string{}, nil); st != 200 || len(out["code"].(string)) != 6 {
		t.Fatalf("pair code: %d %v", st, out)
	}

	// This computer gets removed on the server: sync stops and asks to sign in again.
	var me *Device
	for _, d := range srv.devices.List("max") {
		if d.Name == deviceNameHere() {
			me = d
		}
	}
	if me == nil {
		t.Fatal("device not found by name")
	}
	srv.devices.Remove(me.ID)
	c.req("POST", "/app/api/client/sync-now", map[string]string{}, nil)
	waitFor("sign-in needed", func() bool {
		_, out := c.req("GET", "/app/api/state", nil, nil)
		return out["client"].(map[string]any)["status"].(map[string]any)["state"] == "signin"
	})
	st, out = c.req("POST", "/app/api/client/signin", map[string]string{"password": "admin-pass"}, nil)
	if st != 200 || out["needs_code"] != true {
		t.Fatalf("sign in without a code after removal: %d %v", st, out)
	}
	code, _, _ = NewCode(srv.cfg.DataDir, "max")
	st, out = c.req("POST", "/app/api/client/signin", map[string]string{"password": "admin-pass", "code": code}, nil)
	if st != 200 || out["needs_code"] != nil {
		t.Fatalf("sign in with a code: %d %v", st, out)
	}
	mustWrite(t, filepath.Join(srv.cfg.FilesRoot, "Docs", "after.txt"), "after")
	c.req("POST", "/app/api/client/sync-now", map[string]string{}, nil)
	waitFor("syncing again", func() bool { return readOr(filepath.Join(folder, "Docs", "after.txt")) == "after" })

	// Sign out: files stay, the device is removed, setup starts over.
	st, out = c.req("POST", "/app/api/client/disconnect", map[string]string{}, nil)
	if st != 200 || out["setup_done"] != false {
		t.Fatalf("disconnect: %d %v", st, out)
	}
	if readOr(filepath.Join(folder, "Docs", "hello.txt")) != "hello" {
		t.Fatal("signing out touched the files")
	}
	for _, f := range []string{clientAuthFile, syncStateFile, appSettings} {
		if exists(filepath.Join(a.dataDir, f)) {
			t.Errorf("%s left behind", f)
		}
	}
	for _, d := range srv.devices.List("max") {
		if d.Name == deviceNameHere() {
			t.Fatal("device still on the server after signing out")
		}
	}
	if _, err := os.Stat(filepath.Join(srv.cfg.FilesRoot, "Docs", "hello.txt")); err != nil {
		t.Fatal("signing out touched the server")
	}
}

func TestConnectModeRestartsSyncing(t *testing.T) {
	srv, base := testServer(t)
	a, c := testApp(t)
	c.open(a)
	code, _, _ := NewCode(srv.cfg.DataDir, "max")
	if st, out := c.req("POST", "/app/api/connect", map[string]string{"server": base, "username": "max", "password": "admin-pass", "code": code}, nil); st != 200 {
		t.Fatalf("connect: %v", out)
	}
	folder := filepath.Join(t.TempDir(), "HD")
	if st, out := c.req("POST", "/app/api/client/start", map[string]any{"folder": folder}, nil); st != 200 {
		t.Fatalf("start: %v", out)
	}
	a.stopClient()

	// Quit and open again: same settings, syncing again without signing in.
	b, err := NewApp(a.ctx, a.dataDir, "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	if !b.clientMode() {
		t.Fatal("mode not kept")
	}
	if err := b.startClient(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(b.stopClient)
	mustWrite(t, filepath.Join(srv.cfg.FilesRoot, "x.txt"), "x")
	b.syncer.Load().Wake()
	for i := 0; i < 100 && readOr(filepath.Join(folder, "x.txt")) != "x"; i++ {
		time.Sleep(100 * time.Millisecond)
	}
	if readOr(filepath.Join(folder, "x.txt")) != "x" {
		t.Fatal("not syncing after a restart")
	}
	if tray := b.clientTrayStatus(); tray == "" {
		t.Fatal("tray status")
	}
}
