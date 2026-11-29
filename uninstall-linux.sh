#!/usr/bin/env bash
# Removes HomeDrive from this Linux computer:
#
#   curl -fsSL https://raw.githubusercontent.com/maxax4253/homedrive/main/uninstall-linux.sh | bash
#
# Your files are NOT deleted: the folder HomeDrive kept them in stays as it is.
# HomeDrive's settings (accounts, devices, share links, Tailscale sign-in) are
# removed, so installing again starts fresh.
set -euo pipefail

BIN="$HOME/.local/bin/homedrive-server"
DATA="${XDG_CONFIG_HOME:-$HOME/.config}/HomeDrive Server"

[ "$(uname -s)" = "Linux" ] || { echo "This is for Linux."; exit 1; }

pkill -u "$(id -u)" -f "$BIN" 2>/dev/null || true
sleep 1
files=""
if [ -f "$DATA/app.json" ]; then
  files=$(grep -o '"files_root": *"[^"]*"' "$DATA/app.json" | sed 's/.*"\([^"]*\)"$/\1/' || true)
fi
rm -f "$BIN" "$BIN.old" "$HOME/.local/share/applications/homedrive.desktop" \
  "$HOME/.local/share/icons/hicolor/512x512/apps/homedrive.png" \
  "${XDG_CONFIG_HOME:-$HOME/.config}/autostart/homedrive-server.desktop"
rm -rf "$DATA"

echo "HomeDrive is removed."
[ -z "$files" ] || echo "Your files are still in: $files"
