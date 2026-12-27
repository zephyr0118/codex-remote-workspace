$ErrorActionPreference = 'Stop'
$destination = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
. (Join-Path $destination 'environment.ps1')
Sync-CockpitDesktopLauncher -Remove
$registered = [Environment]::GetEnvironmentVariable('CODEX_CLI_PATH', 'User')
if ($registered -ne (Join-Path $destination 'codex-remote-launcher.exe')) {
    Write-Output 'The current Codex launcher is managed outside this bridge.'
    return
}
$restore = Join-Path $destination 'rollback.json'
if (!(Test-Path -LiteralPath $restore)) { throw 'The previous Windows Codex launcher setting is missing.' }
$previous = (Get-Content -LiteralPath $restore -Raw | ConvertFrom-Json).previous
if ($previous -and !(Test-Path -LiteralPath $previous -PathType Leaf)) { throw 'The previous Windows Codex launcher no longer exists.' }
Set-BridgeEnvironment $previous
Write-Output 'The previous Windows Codex launcher setting was restored. The change takes effect after the next complete Codex restart.'
