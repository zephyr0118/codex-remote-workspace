[CmdletBinding()]
param(
    [Parameter(Mandatory)][uri]$RelayOrigin,
    [string]$Destination = (Join-Path $PSScriptRoot 'artifacts\codex-remote-windows.zip')
)
$ErrorActionPreference = 'Stop'
if (!$RelayOrigin.IsAbsoluteUri -or $RelayOrigin.Scheme -ne 'https' -or $RelayOrigin.UserInfo -or
    $RelayOrigin.Query -or $RelayOrigin.Fragment -or $RelayOrigin.AbsolutePath -ne '/') {
    throw 'Provide the HTTPS origin for the relay.'
}
$destinationPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Destination)
$stage = Join-Path ([IO.Path]::GetTempPath()) ('codex-remote-setup-' + [guid]::NewGuid().ToString('N'))
[void][IO.Directory]::CreateDirectory($stage)
$envPrevious = @($env:GOARCH, $env:GOOS, $env:CGO_ENABLED)
try {
    $env:GOOS = 'windows'
    $env:CGO_ENABLED = '0'
    foreach ($cpu in 'x64','arm64') {
        $env:GOARCH = if ($cpu -eq 'x64') { 'amd64' } else { 'arm64' }
        $cpuPath = Join-Path $stage $cpu
        [void][IO.Directory]::CreateDirectory($cpuPath)
        & go.exe -C $PSScriptRoot build -trimpath -ldflags '-s -w' -o (Join-Path $cpuPath 'codex-remote-launcher.exe') launcher.go
        if ($LASTEXITCODE) { throw "Windows launcher build failed for $cpu." }
        & go.exe -C (Join-Path $PSScriptRoot 'qr') build -trimpath -ldflags '-s -w' -o (Join-Path $cpuPath 'codex-remote-qr.exe') .
        if ($LASTEXITCODE) { throw "Windows QR helper build failed for $cpu." }
    }
    $copy = @{
        'Add-Computer.ps1' = 'setup/Add-Computer.ps1'
        'Add-Computer.cmd' = 'setup/Add-Computer.cmd'
        'Show-PhoneQr.ps1' = 'setup/Show-PhoneQr.ps1'
        'Check-BridgeUpdate.ps1' = 'setup/Check-BridgeUpdate.ps1'
        'Set-LocalHistory.ps1' = 'setup/Set-LocalHistory.ps1'
        '设置本机会话范围.cmd' = 'setup/设置本机会话范围.cmd'
        'Set-CockpitAccountSwitch.ps1' = 'setup/Set-CockpitAccountSwitch.ps1'
        'Start-CockpitSwitchWorker.ps1' = 'setup/Start-CockpitSwitchWorker.ps1'
        'Start-InstalledCodex.ps1' = 'setup/Start-InstalledCodex.ps1'
        '查看配对二维码.cmd' = 'setup/查看配对二维码.cmd'
        '检查并更新桥接.cmd' = 'setup/检查并更新桥接.cmd'
        '查看连接状态.cmd' = 'setup/查看连接状态.cmd'
        'BridgeConnectionStatus.ps1' = '../scripts/BridgeConnectionStatus.ps1'
        'Show-ConnectionStatus.ps1' = '../scripts/Show-ConnectionStatus.ps1'
        'New-Pairing.ps1' = '../scripts/New-Pairing.ps1'
    }
    foreach ($name in 'account-switch.mjs','app-server-invocation.mjs','cockpit-adapter.mjs','cockpit-switch-worker.mjs',
        'bridge.mjs','bridge-logger.mjs','bridge-status.mjs','bridge-updater.mjs','cockpit-launcher.mjs','controller.mjs','operations.mjs','protocol.mjs',
        'sidebar.mjs','workspace.mjs','environment.ps1','install.ps1','uninstall.ps1') { $copy[$name] = $name }
    foreach ($item in $copy.GetEnumerator()) {
        $source = Join-Path $PSScriptRoot $item.Value
        $target = Join-Path $stage $item.Key
        if ([IO.Path]::GetExtension($target) -eq '.ps1') {
            [IO.File]::WriteAllText($target, [IO.File]::ReadAllText($source), [Text.UTF8Encoding]::new($true))
        } else {
            Copy-Item -LiteralPath $source -Destination $target
        }
    }
    $qrModule = & go.exe -C (Join-Path $PSScriptRoot 'qr') list -m -f '{{.Dir}}' github.com/skip2/go-qrcode
    if ($LASTEXITCODE -or !$qrModule) { throw 'Could not locate the QR library license.' }
    Copy-Item -LiteralPath (Join-Path $qrModule 'LICENSE') -Destination (Join-Path $stage 'qrcode-LICENSE.txt')
    [IO.File]::WriteAllText((Join-Path $stage 'relay-origin.txt'), $RelayOrigin.GetLeftPart([UriPartial]::Authority))
    [IO.File]::WriteAllText((Join-Path $stage '使用说明.txt'), [IO.File]::ReadAllText((Join-Path $PSScriptRoot 'setup/使用说明.txt')), [Text.UTF8Encoding]::new($true))
    [void][IO.Directory]::CreateDirectory((Split-Path -Parent $destinationPath))
    Compress-Archive -Path (Join-Path $stage '*') -DestinationPath $destinationPath -Force
    Get-Item -LiteralPath $destinationPath
} finally {
    $env:GOARCH, $env:GOOS, $env:CGO_ENABLED = $envPrevious
    Get-ChildItem -LiteralPath $stage -File | Remove-Item -Force
    foreach ($cpu in 'x64','arm64') {
        $cpuPath = Join-Path $stage $cpu
        if (Test-Path -LiteralPath $cpuPath) {
            Get-ChildItem -LiteralPath $cpuPath -File | Remove-Item -Force
            Remove-Item -LiteralPath $cpuPath
        }
    }
    Remove-Item -LiteralPath $stage
}
