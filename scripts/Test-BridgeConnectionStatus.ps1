[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'BridgeConnectionStatus.ps1')
$folder = Join-Path ([IO.Path]::GetTempPath()) ('codex-status-test-' + [guid]::NewGuid().ToString('N'))
[void][IO.Directory]::CreateDirectory($folder)
$files = @(Join-Path $folder 'main.json'; Join-Path $folder 'packaged.json')
$clock = [DateTimeOffset]::Parse('2026-12-01T12:00:00Z')

function Assert-Status($Expected, $Actual) {
    if ($Expected -cne $Actual) { throw "Expected '$Expected', received '$Actual'." }
}

function Write-StatusFixture([string]$File, [string]$Relay, [bool]$Running, [int]$Phones, [int]$Age) {
    $body = @{
        version = 1; updatedAt = $clock.AddSeconds(-$Age).UtcDateTime.ToString('o'); running = $Running
        relay = $Relay; phoneCount = $Phones; relayUrl = 'unsafe-field-for-test'; executable = 'sensitive-path-for-test'
        routes = @(
            @{ kind = 'fallback'; phase = 'offline'; phoneCount = 0; code = 1006; lastHeartbeat = $clock.AddSeconds(-16).UtcDateTime.ToString('o') }
            @{ kind = 'primary'; phase = 'ready'; phoneCount = $Phones; code = 1000; lastHeartbeat = $clock.AddSeconds(-4).UtcDateTime.ToString('o') }
            @{ kind = 'unrecognized'; phase = 'ready'; phoneCount = 1 }
        )
    }
    [IO.File]::WriteAllText($File, ($body | ConvertTo-Json -Depth 4))
}

try {
    Assert-Status 'missing' (Read-BridgeConnectionStatus $files $clock).state
    [IO.File]::WriteAllText($files[0], 'invalid')
    Assert-Status 'invalid' (Read-BridgeConnectionStatus $files $clock).state

    Write-StatusFixture $files[0] 'online' $true 2 14
    $stale = Read-BridgeConnectionStatus $files $clock
    Assert-Status 'stale' $stale.state
    if ((Format-BridgeStatusReport $stale) -match '手机连接  2|主链路  已连通') { throw 'Stale counts or routes were presented as live.' }
    Write-StatusFixture $files[0] 'offline' $false 0 0
    Assert-Status 'stopped' (Read-BridgeConnectionStatus $files $clock).state

    Write-StatusFixture $files[1] 'online' $true 0 2
    Assert-Status 'waiting' (Read-BridgeConnectionStatus $files $clock).state
    Write-StatusFixture $files[1] 'connecting' $true 0 2
    Assert-Status 'reconnecting' (Read-BridgeConnectionStatus $files $clock).state
    Write-StatusFixture $files[1] 'offline' $true 0 2
    Assert-Status 'offline' (Read-BridgeConnectionStatus $files $clock).state
    Write-StatusFixture $files[1] 'online' $true 1 2
    $healthy = Read-BridgeConnectionStatus $files $clock
    Assert-Status 'connected' $healthy.state
    Assert-Status 'primary,fallback' ($healthy.routes.kind -join ',')
    $report = (Format-BridgeStatusReport $healthy) -join "`n"
    if ($report -notmatch '备用链路  离线.+断开代码 1006' -or
        $report -match 'unsafe-field-for-test|sensitive-path-for-test|unrecognized|断开代码 1000') {
        throw 'The diagnostic report did not preserve the expected safe route state.'
    }
    Write-StatusFixture $files[1] 'online' $true 1 -10
    Assert-Status 'stopped' (Read-BridgeConnectionStatus $files $clock).state
    '桥接状态检查通过'
} finally {
    foreach ($file in $files) { if ([IO.File]::Exists($file)) { [IO.File]::Delete($file) } }
    [IO.Directory]::Delete($folder)
}
