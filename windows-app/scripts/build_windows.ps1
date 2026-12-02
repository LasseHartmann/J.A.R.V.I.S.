<#
.SYNOPSIS
  Builds a standalone J.A.R.V.I.S. for Windows package:
    1. Freezes Python 3.11 core + shared ONNX wake-word & SpeakerNet models via PyInstaller
    2. Builds React/Vite + Electron TypeScript shell
    3. Produces Windows Portable .exe and NSIS Installer .exe via electron-builder
#>
param(
    [switch]$SkipPyInstaller
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$RepoRoot = Split-Path -Parent $Root
$BackendDir = Join-Path $Root "backend"
$UiDir = Join-Path $Root "ui"
$AssetsDir = Join-Path $RepoRoot "app\src\main\assets"
$VenvPy = Join-Path $BackendDir ".venv\Scripts\python.exe"

if (-not (Test-Path $VenvPy)) {
    throw "Python venv not found at $VenvPy. Run dev.ps1 or pip install -r requirements.txt first."
}

if (-not $SkipPyInstaller) {
    Write-Host "[1/3] Ensuring PyInstaller is installed..." -ForegroundColor Cyan
    & $VenvPy -m pip install --quiet pyinstaller

    Write-Host "[2/3] Freezing Python core + shared ONNX models into jarvis-backend.exe..." -ForegroundColor Cyan
    Push-Location $BackendDir
    & $VenvPy -m PyInstaller `
        --noconfirm `
        --clean `
        --onedir `
        --noconsole `
        --name "jarvis-backend" `
        --add-data "$AssetsDir;assets" `
        --collect-submodules "jarvis_win" `
        --collect-all "onnxruntime" `
        --collect-all "_sounddevice_data" `
        --collect-all "cv2" `
        --collect-all "zeroconf" `
        --collect-all "uvicorn" `
        --hidden-import "sounddevice" `
        --hidden-import "pycaw.pycaw" `
        --hidden-import "comtypes.stream" `
        --hidden-import "screen_brightness_control" `
        --hidden-import "uiautomation" `
        "run_backend.py"
    Pop-Location
}

Write-Host "[3/3] Building Electron UI and Windows Portable + NSIS Installer (.exe)..." -ForegroundColor Cyan
Push-Location $UiDir
npm run dist:win
Pop-Location

Write-Host ""
Write-Host "Build complete! Output files in: $UiDir\release" -ForegroundColor Green
Get-ChildItem (Join-Path $UiDir "release") -Filter "*.exe" | Format-Table Name, @{n="Size (MB)";e={[math]::Round($_.Length/1MB,1)}}
