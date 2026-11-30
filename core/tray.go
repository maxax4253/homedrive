//go:build !notray

package main

// The menu-bar icon (Mac) / tray icon (Windows, Linux). Keeping the files here:
//
//	HomeDrive is running · reachable from anywhere
//	Open my files
//	Settings and status…
//	Pair a device…
//	Open files folder
//	─────────
//	✓ Start when this computer starts
//	Quit HomeDrive
//
// Connected to a HomeDrive elsewhere, "Open my files" and "Open files folder"
// are replaced by "Open HomeDrive folder", "Open HomeDrive in your browser"
// and "Pause syncing".

import (
	"context"
	_ "embed"
	"os"
	"runtime"
	"time"

	"fyne.io/systray"
)

//go:embed assets/tray-template.png
var trayTemplateIcon []byte

//go:embed assets/tray.png
var trayPNG []byte

//go:embed assets/tray.ico
var trayICO []byte

func trayAvailable() bool {
	if runtime.GOOS == "linux" || runtime.GOOS == "freebsd" {
		// Needs a desktop session (not e.g. a server reached over SSH).
		return (os.Getenv("DISPLAY") != "" || os.Getenv("WAYLAND_DISPLAY") != "") && os.Getenv("DBUS_SESSION_BUS_ADDRESS") != ""
	}
	return true
}

func runTray(ctx context.Context, a *App, quit func()) {
	systray.Run(func() { trayReady(ctx, a) }, quit)
}

func trayReady(ctx context.Context, a *App) {
	switch runtime.GOOS {
	case "darwin":
		systray.SetTemplateIcon(trayTemplateIcon, trayTemplateIcon) // follows light/dark menu bar
	case "windows":
		systray.SetIcon(trayICO)
	default:
		systray.SetIcon(trayPNG)
	}
	systray.SetTooltip("HomeDrive")

	status := systray.AddMenuItem("HomeDrive is starting…", "")
	status.Disable()
	// Keeping the files here:
	files := systray.AddMenuItem("Open my files", "HomeDrive in your browser")
	// Connected to a HomeDrive elsewhere:
	syncFolder := systray.AddMenuItem("Open HomeDrive folder", "The folder that's kept in sync")
	web := systray.AddMenuItem("Open HomeDrive in your browser", "")
	pause := systray.AddMenuItem("Pause syncing", "")
	open := systray.AddMenuItem("Settings and status…", "Status, settings and pairing codes")
	pairItem := systray.AddMenuItem("Pair a device…", "Get a code to sign in on a new device")
	folder := systray.AddMenuItem("Open files folder", "")
	update := systray.AddMenuItem("Update available…", "Install the new version of HomeDrive")
	update.Hide()
	systray.AddSeparator()
	autostart := systray.AddMenuItemCheckbox("Start when this computer starts", "", autostartOn())
	quitItem := systray.AddMenuItem("Quit HomeDrive", "Your devices can't reach your files while it's closed")
	show := func(item *systray.MenuItem, on bool) {
		if on {
			item.Show()
		} else {
			item.Hide()
		}
	}

	refresh := func() {
		text, ok := trayStatus(a)
		status.SetTitle(text)
		connect := a.clientMode()
		show(files, !connect)
		show(folder, !connect)
		show(syncFolder, connect)
		show(web, connect)
		show(pause, connect)
		if connect {
			quitItem.SetTooltip("Your files stop syncing while it's closed")
			if s := a.settings.Load(); s != nil && s.Client != nil && s.Client.Paused {
				pause.SetTitle("Resume syncing")
			} else {
				pause.SetTitle("Pause syncing")
			}
			ready := ok && a.syncer.Load() != nil
			for _, it := range []*systray.MenuItem{syncFolder, pause, pairItem} {
				if ready {
					it.Enable()
				} else {
					it.Disable()
				}
			}
		} else if ok {
			pairItem.Enable()
			folder.Enable()
			files.Enable()
		} else {
			files.Disable()
			pairItem.Disable()
			folder.Disable()
		}
		if rel := a.updates.available(); rel != nil {
			update.SetTitle("Update to version " + rel.Version + "…")
			update.Show()
		} else {
			update.Hide()
		}
		if autostartOn() {
			autostart.Check()
		} else {
			autostart.Uncheck()
		}
	}
	refresh()

	go func() {
		tick := time.NewTicker(3 * time.Second)
		defer tick.Stop()
		for {
			select {
			case <-ctx.Done():
				systray.Quit()
				return
			case <-tick.C:
				refresh()
			case <-files.ClickedCh:
				_ = a.openFiles()
			case <-open.ClickedCh:
				a.showPage()
			case <-pairItem.ClickedCh:
				a.showPage() // the dashboard has the pairing code button
			case <-update.ClickedCh:
				a.showPage() // the page asks first and shows progress
			case <-folder.ClickedCh:
				if s := a.settings.Load(); s != nil && s.FilesRoot != "" {
					_ = openInSystem(s.FilesRoot)
				}
			case <-syncFolder.ClickedCh:
				if s := a.settings.Load(); s != nil && s.Client != nil && s.Client.Folder != "" {
					_ = openInSystem(s.Client.Folder)
				}
			case <-web.ClickedCh:
				if s := a.settings.Load(); s != nil && s.Client != nil {
					_ = openInSystem(s.Client.Server)
				}
			case <-pause.ClickedCh:
				if s := a.settings.Load(); s != nil && s.Client != nil {
					_ = a.setPaused(!s.Client.Paused)
				}
				refresh()
			case <-autostart.ClickedCh:
				_ = setAutostart(!autostartOn())
				refresh()
			case <-quitItem.ClickedCh:
				systray.Quit()
				return
			}
		}
	}()
}

// trayStatus is the one-line status shown at the top of the menu.
func trayStatus(a *App) (string, bool) {
	if !a.SetupDone() {
		return "Not set up yet", false
	}
	if a.clientMode() {
		return a.clientTrayStatus(), true
	}
	d := a.drive.Load()
	if d == nil {
		return "Couldn't start (open HomeDrive for details)", false
	}
	s := a.settings.Load()
	if !s.Tailscale {
		return "Running · this computer only", true
	}
	switch ts := d.tailnetStatus(); ts.State {
	case "running":
		if ts.Funnel {
			return "Running · reachable from anywhere", true
		}
		return "Running · your devices only", true
	case "needs_login":
		return "Needs Tailscale sign-in", true
	case "needs_approval":
		return "Waiting for Tailscale approval", true
	case "certificate":
		return "Almost ready (getting a certificate)", true
	case "error":
		return "Tailscale problem (open HomeDrive)", true
	}
	return "Starting…", true
}
