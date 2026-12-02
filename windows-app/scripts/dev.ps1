<#
.SYNOPSIS
  Launches J.A.R.V.I.S. for Windows in development mode (Python 3.11 Core + Electron HUD & 3D Orb).
#>
param(
    [int]$Port = 8765
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$BackendDir = Join-Path $Root "backend"
$UiDir = Join-Path $Root "ui"
$VenvPy = Join-Path $BackendDir ".venv\Scripts\python.exe"

if (-not (Test-Path $VenvPy)) {
    Write-Host "Creating Python 3.11 virtual environment..." -ForegroundColor Cyan
    Push-Location $BackendDir
    python -m venv .venv
    & $VenvPy -m pip install -r requirements.txt
    Pop-Location
}

Write-Host "Building Electron TypeScript & React UI..." -ForegroundColor Cyan
Push-Location $UiDir
npm run build
$env:JARVIS_PORT = "$Port"
Write-Host "Starting J.A.R.V.I.S. for Windows (HUD + System Tray + Alt+Space Overlay)..." -ForegroundColor Yellow
.\node_modules\.bin\electron.cmd .
Pop-Location
