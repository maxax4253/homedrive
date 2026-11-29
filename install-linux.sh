#!/usr/bin/env bash
# Installs HomeDrive on a Linux computer (Ubuntu, Mint, Fedora, Debian, ...).
# In a terminal, run:
#
#   curl -fsSL https://raw.githubusercontent.com/maxax4253/homedrive/main/install-linux.sh | bash
#
# Then follow the setup page that opens. Nothing else to install: Tailscale is
# built in. Running this again updates HomeDrive; your files and setup are kept.
# HomeDrive goes in ~/.local/bin and shows up in your apps menu.
set -euo pipefail

REPO="maxax4253/homedrive"
BIN="$HOME/.local/bin/homedrive-server"
APPS="$HOME/.local/share/applications"
ICON="$HOME/.local/share/icons/hicolor/512x512/apps/homedrive.png"

say()  { printf '%s\n' "$*"; }
fail() { printf 'Error: %s\n' "$*" >&2; exit 1; }

[ "$(uname -s)" = "Linux" ] || fail "This is for Linux. On a Mac use install-mac.sh; on Windows, install-windows.ps1."
[ "$(id -u)" -ne 0 ] || fail "Run this as your normal user, not root (no sudo needed)."
command -v curl >/dev/null || fail "curl is needed: sudo apt install curl (or your system's equivalent)."
command -v sha256sum >/dev/null || fail "sha256sum is needed (it's part of coreutils)."

case "$(uname -m)" in
  x86_64 | amd64) arch=x64 ;;
  aarch64 | arm64) arch=arm64 ;;
  *) fail "HomeDrive doesn't have a build for this computer ($(uname -m)) yet." ;;
esac

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

# The newest server release (tagged server-v<version>). Test builds count only
# when there's no regular release yet, or with HOMEDRIVE_BETA=1.
say "Finding the latest HomeDrive..."
auth=()
[ -z "${GITHUB_TOKEN:-}" ] || auth=(-H "Authorization: Bearer $GITHUB_TOKEN")
if curl -fsSL "${auth[@]}" "https://api.github.com/repos/$REPO/releases?per_page=40" -o "$tmp/releases.json" 2>/dev/null; then
  tags=$(grep -o '"tag_name": *"server-v[^"]*"' "$tmp/releases.json" | sed 's/.*"\(server-v[^"]*\)"$/\1/')
else
  # GitHub limits how often its API can be asked; the releases feed has the
  # same list (newest first).
  curl -fsSL "https://github.com/$REPO/releases.atom" -o "$tmp/releases.atom" ||
    fail "Couldn't reach GitHub. Check the internet connection and try again."
  tags=$(grep -o 'releases/tag/server-v[^"<]*' "$tmp/releases.atom" | sed 's|releases/tag/||' | awk '!seen[$0]++')
fi
[ -n "$tags" ] || fail "There's no HomeDrive release to install yet."
tag=""
if [ "${HOMEDRIVE_BETA:-0}" != "1" ]; then
  tag=$(printf '%s\n' "$tags" | grep -v -- '-' | head -1 || true)
fi
[ -n "$tag" ] || tag=$(printf '%s\n' "$tags" | head -1)
version="${tag#server-v}"
file="HomeDrive-Server-linux-$arch.tar.gz"
base="https://github.com/$REPO/releases/download/$tag"

say "Downloading HomeDrive $version..."
curl -fsSL -o "$tmp/$file" "$base/$file" || fail "Couldn't download $file."
curl -fsSL -o "$tmp/SHA256SUMS" "$base/SHA256SUMS" || fail "Couldn't download the fingerprints (SHA256SUMS)."
want=$(awk -v f="$file" '$2 == f || $2 == "*" f { print $1 }' "$tmp/SHA256SUMS")
got=$(sha256sum "$tmp/$file" | awk '{ print $1 }')
[ -n "$want" ] && [ "$want" = "$got" ] || fail "The download doesn't match its fingerprint. Nothing was changed; try again later."
tar -C "$tmp" -xzf "$tmp/$file" homedrive-server

# Stop the running copy so it can be replaced (it starts again below).
if pgrep -u "$(id -u)" -f "$BIN app" >/dev/null 2>&1; then
  say "Stopping the running HomeDrive..."
  pkill -u "$(id -u)" -f "$BIN app" || true
  for _ in 1 2 3 4 5 6 7 8 9 10; do
    pgrep -u "$(id -u)" -f "$BIN app" >/dev/null 2>&1 || break
    sleep 0.5
  done
fi

mkdir -p "$(dirname "$BIN")" "$APPS" "$(dirname "$ICON")"
install -m 755 "$tmp/homedrive-server" "$BIN"
curl -fsSL -o "$ICON" "https://raw.githubusercontent.com/$REPO/main/mac/AppIcon.iconset/icon_512x512.png" 2>/dev/null || true

cat > "$APPS/homedrive.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=HomeDrive
Comment=Your own Google Drive, on this computer
Exec="$BIN" app
Icon=$ICON
Terminal=false
Categories=Utility;FileTools;Network;
StartupNotify=false
EOF
command -v update-desktop-database >/dev/null && update-desktop-database "$APPS" >/dev/null 2>&1 || true

say "Installed HomeDrive $version."
if [ -z "${DISPLAY:-}${WAYLAND_DISPLAY:-}" ]; then
  say ""
  say "This computer has no screen session, so the setup page can't open here."
  say "Start HomeDrive with:  $BIN app -no-tray"
  say "and open the link it prints in a browser on this computer."
  exit 0
fi
if [ "${NO_OPEN:-0}" != "1" ]; then
  nohup "$BIN" app >/dev/null 2>&1 &
  say "HomeDrive is starting. Its setup page opens in your browser in a moment;"
  say "after that, find HomeDrive in your apps menu or its icon in the system tray."
fi
