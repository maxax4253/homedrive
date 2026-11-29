# Removes HomeDrive from this PC. In PowerShell, run:
#
#   irm https://raw.githubusercontent.com/maxax4253/homedrive/main/uninstall-windows.ps1 | iex
#
# Your files are NOT deleted: the folder HomeDrive kept them in stays as it is.
# HomeDrive's settings (accounts, devices, share links, Tailscale sign-in) are
# removed, so installing again starts fresh.

$ErrorActionPreference = 'Continue'
$Dir = Join-Path $env:LOCALAPPDATA 'Programs\HomeDrive'
$Data = Join-Path $env:APPDATA 'HomeDrive Server'
$Shortcut = Join-Path ([Environment]::GetFolderPath('Programs')) 'HomeDrive.lnk'

Get-Process -Name 'HomeDrive Server' -ErrorAction SilentlyContinue | Stop-Process -Force
Start-Sleep -Seconds 2

$files = $null
$settings = Join-Path $Data 'app.json'
if (Test-Path $settings) {
  try { $files = (Get-Content -Raw $settings | ConvertFrom-Json).files_root } catch { }
}

# Start with Windows (set by HomeDrive itself).
Remove-ItemProperty -Path 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run' -Name 'HomeDrive' -ErrorAction SilentlyContinue
Remove-Item -Force -ErrorAction SilentlyContinue $Shortcut
Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $Dir
Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $Data

Write-Host 'HomeDrive is removed.' -ForegroundColor Green
if ($files) { Write-Host "Your files are still in: $files" }
