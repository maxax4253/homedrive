# Installs HomeDrive on a Windows PC. Open PowerShell (Start menu, type
# "PowerShell") and run:
#
#   irm https://raw.githubusercontent.com/maxax4253/homedrive/main/install-windows.ps1 | iex
#
# Then follow the setup page that opens. Nothing else to install: Tailscale is
# built in. Running this again updates HomeDrive; your files and setup are kept.
# HomeDrive goes in your user's Programs folder (no admin needed) and gets a
# Start menu entry. Installing this way also avoids the "Windows protected your
# PC" warning that a downloaded .exe gets.

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'   # much faster downloads
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$Repo = 'maxax4253/homedrive'
$Dir = Join-Path $env:LOCALAPPDATA 'Programs\HomeDrive'
$Exe = Join-Path $Dir 'HomeDrive Server.exe'
$Shortcut = Join-Path ([Environment]::GetFolderPath('Programs')) 'HomeDrive.lnk'

function Fail($msg) { Write-Host "Error: $msg" -ForegroundColor Red; throw $msg }

$arch = if ($env:PROCESSOR_ARCHITECTURE -eq 'ARM64' -or $env:PROCESSOR_ARCHITEW6432 -eq 'ARM64') { 'arm64' } else { 'x64' }
$file = "HomeDrive-Server-windows-$arch.zip"

Write-Host 'Finding the latest HomeDrive...'
try {
  $releases = Invoke-RestMethod -UseBasicParsing "https://api.github.com/repos/$Repo/releases?per_page=40"
} catch { Fail "Couldn't reach GitHub. Check the internet connection and try again." }
$server = @($releases | Where-Object { $_.tag_name -like 'server-v*' -and -not $_.draft })
if ($server.Count -eq 0) { Fail "There's no HomeDrive release to install yet." }
# Test builds count only when there's no regular release yet, or with $env:HOMEDRIVE_BETA = '1'.
$release = $null
if ($env:HOMEDRIVE_BETA -ne '1') { $release = $server | Where-Object { -not $_.prerelease } | Select-Object -First 1 }
if (-not $release) { $release = $server[0] }
$version = $release.tag_name -replace '^server-v', ''
$zipUrl = ($release.assets | Where-Object { $_.name -eq $file }).browser_download_url
$sumsUrl = ($release.assets | Where-Object { $_.name -eq 'SHA256SUMS' }).browser_download_url
if (-not $zipUrl -or -not $sumsUrl) { Fail "HomeDrive $version has no download for this PC ($arch)." }

$tmp = Join-Path ([IO.Path]::GetTempPath()) ('homedrive-' + [Guid]::NewGuid())
New-Item -ItemType Directory -Path $tmp | Out-Null
try {
  Write-Host "Downloading HomeDrive $version..."
  $zip = Join-Path $tmp $file
  Invoke-WebRequest -UseBasicParsing $zipUrl -OutFile $zip
  $sums = (Invoke-WebRequest -UseBasicParsing $sumsUrl).Content
  if ($sums -is [byte[]]) { $sums = [Text.Encoding]::UTF8.GetString($sums) }
  $want = ($sums -split "`n" | Where-Object { $_ -match "^([0-9a-f]{64})\s+\*?$([regex]::Escape($file))\s*$" } |
    ForEach-Object { ($_ -split '\s+')[0] } | Select-Object -First 1)
  $got = (Get-FileHash -Algorithm SHA256 $zip).Hash.ToLower()
  if (-not $want -or $want -ne $got) { Fail "The download doesn't match its fingerprint. Nothing was changed; try again later." }

  $out = Join-Path $tmp 'out'
  Expand-Archive -Path $zip -DestinationPath $out
  $newExe = Join-Path $out 'HomeDrive Server.exe'
  if (-not (Test-Path $newExe)) { Fail 'The download is missing HomeDrive Server.exe.' }

  # Stop the running copy so it can be replaced (it starts again below).
  $running = Get-Process -Name 'HomeDrive Server' -ErrorAction SilentlyContinue
  if ($running) {
    Write-Host 'Stopping the running HomeDrive...'
    $running | Stop-Process -Force
    Start-Sleep -Seconds 2
  }

  New-Item -ItemType Directory -Force -Path $Dir | Out-Null
  Copy-Item -Force $newExe $Exe
  Unblock-File -Path $Exe -ErrorAction SilentlyContinue
  Remove-Item -Force -ErrorAction SilentlyContinue "$Exe.old"

  $shell = New-Object -ComObject WScript.Shell
  $lnk = $shell.CreateShortcut($Shortcut)
  $lnk.TargetPath = $Exe
  $lnk.WorkingDirectory = $Dir
  $lnk.Description = 'Your own Google Drive, on this PC'
  $lnk.Save()
} finally {
  Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $tmp
}

Write-Host "Installed HomeDrive $version." -ForegroundColor Green
if ($env:NO_OPEN -ne '1') {
  Start-Process -FilePath $Exe -WorkingDirectory $Dir
  Write-Host 'HomeDrive is starting: its setup window opens in a moment.'
  Write-Host 'After that, find HomeDrive in the Start menu, or its icon in the taskbar tray.'
}
