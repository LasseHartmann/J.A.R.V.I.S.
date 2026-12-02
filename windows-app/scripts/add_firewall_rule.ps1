<#
.SYNOPSIS
  Optional Administrator helper: adds Windows Defender Firewall inbound rules for
  J.A.R.V.I.S. for Windows Phone Link (TCP 8765 + mDNS UDP 5353) on Private & Public LANs.
#>
param([int]$Port = 8765)

$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Write-Host "Re-launching with Administrator privileges to add Windows Firewall rules..." -ForegroundColor Yellow
    Start-Process powershell -Verb RunAs -ArgumentList "-NoProfile -ExecutionPolicy Bypass -File `"$PSCommandPath`" -Port $Port"
    exit 0
}

$ErrorActionPreference = "Stop"
$ruleTcp = "Jarvis Windows Link (TCP $Port)"
$ruleMdns = "Jarvis Windows mDNS (UDP 5353)"

Remove-NetFirewallRule -DisplayName $ruleTcp -ErrorAction SilentlyContinue
New-NetFirewallRule -DisplayName $ruleTcp -Direction Inbound -Protocol TCP -LocalPort $Port -Profile Private,Public -Action Allow | Out-Null

Remove-NetFirewallRule -DisplayName $ruleMdns -ErrorAction SilentlyContinue
New-NetFirewallRule -DisplayName $ruleMdns -Direction Inbound -Protocol UDP -LocalPort 5353 -Profile Private,Public -Action Allow | Out-Null

Write-Host "Added firewall rules: '$ruleTcp' and '$ruleMdns'." -ForegroundColor Green
