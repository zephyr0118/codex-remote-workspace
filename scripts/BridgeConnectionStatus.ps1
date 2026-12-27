function Get-BridgeStatusPaths([string]$StatusDirectory) {
    if ($StatusDirectory) { return Join-Path ([IO.Path]::GetFullPath($StatusDirectory)) 'bridge-status.json' }
    $roots = @(Join-Path $env:LOCALAPPDATA 'CodexRemotePairing')
    $packages = Join-Path $env:LOCALAPPDATA 'Packages'
    if (Test-Path -LiteralPath $packages -PathType Container) {
        $roots += @(Get-ChildItem -LiteralPath $packages -Directory -Filter 'OpenAI.*' -ErrorAction SilentlyContinue |
            ForEach-Object { Join-Path $_.FullName 'LocalCache\Local\CodexRemotePairing' })
    }
    $roots | ForEach-Object { Join-Path $_ 'bridge-status.json' }
}

function ConvertTo-BridgeTime($Value) {
    if ($Value -is [DateTimeOffset]) { return $Value.ToUniversalTime() }
    if ($Value -is [DateTime]) { return ([DateTimeOffset]$Value).ToUniversalTime() }
    if ($Value -isnot [string] -or $Value -cnotmatch '^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?Z$') { return }
    $result = [DateTimeOffset]::MinValue
    if ([DateTimeOffset]::TryParse($Value, [Globalization.CultureInfo]::InvariantCulture,
            [Globalization.DateTimeStyles]::AdjustToUniversal, [ref]$result)) { return $result }
}

function Test-BridgeInteger($Value, [int]$Min, [int]$Max) {
    return ($Value -is [int] -or $Value -is [long]) -and $Value -ge $Min -and $Value -le $Max
}

function Read-BridgeConnectionStatus([string[]]$Path, [DateTimeOffset]$Now = [DateTimeOffset]::UtcNow) {
    $latest = $null
    $fresh = $null
    $exists = $false
    foreach ($file in $Path) {
        if (![IO.File]::Exists($file)) { continue }
        $exists = $true
        try {
            $share = [IO.FileShare]::ReadWrite -bor [IO.FileShare]::Delete
            $stream = [IO.File]::Open($file, [IO.FileMode]::Open, [IO.FileAccess]::Read, $share)
            try {
                if ($stream.Length -gt 16384) { continue }
                $reader = [IO.StreamReader]::new($stream)
                try { $record = $reader.ReadToEnd() | ConvertFrom-Json -ErrorAction Stop }
                finally { $reader.Dispose() }
            } finally { $stream.Dispose() }
            if ($record.version -ne 1 -or $record.running -isnot [bool] -or
                $record.relay -cnotin 'online','connecting','offline' -or
                !(Test-BridgeInteger $record.phoneCount 0 8)) { continue }
            $updated = ConvertTo-BridgeTime $record.updatedAt
            if (!$updated -or $updated -gt $Now.AddSeconds(4)) { continue }
            $alive = ($Now - $updated).TotalSeconds -lt 12
            $routes = @(
                foreach ($kind in 'primary','fallback') {
                    $route = @($record.routes | Where-Object { $_.kind -ceq $kind }) | Select-Object -First 1
                    if ($route.phase -cnotin 'connecting','ready','offline' -or
                        !(Test-BridgeInteger $route.phoneCount 0 4)) { continue }
                    $heartbeat = ConvertTo-BridgeTime $route.lastHeartbeat
                    $retry = ConvertTo-BridgeTime $route.retryAt
                    [pscustomobject]@{
                        kind = $kind
                        phase = $route.phase
                        phoneCount = $route.phoneCount
                        heartbeat = $(if ($heartbeat -and $heartbeat -le $updated) { $heartbeat })
                        retryAt = $(if ($alive -and $record.running -and $route.phase -ceq 'offline' -and
                            $retry -and $retry -le $updated.AddSeconds(9)) { $retry })
                        code = $(if (Test-BridgeInteger $route.code 1000 4999) { $route.code })
                    }
                }
            )
            $entry = [pscustomobject]@{
                alive = $alive
                running = $record.running
                relay = $record.relay
                phoneCount = $record.phoneCount
                bridgeMode = $(if ($record.bridgeMode -is [string] -and $record.bridgeMode -cin 'stdio','sidecar') { $record.bridgeMode })
                bridgeVersion = $(if ($record.bridgeVersion -is [string] -and $record.bridgeVersion -cmatch '^\d{1,4}\.\d{1,4}\.\d{1,4}$') {
                    $record.bridgeVersion
                })
                updated = $updated
                routes = $routes
                logDirectory = [IO.Path]::GetDirectoryName($file)
            }
            if (!$latest -or $updated -gt $latest.updated) { $latest = $entry }
            if ($alive -and $entry.running -and (!$fresh -or $updated -gt $fresh.updated)) { $fresh = $entry }
        } catch { continue }
    }
    if ($fresh) { $latest = $fresh }
    if (!$latest) {
        return [pscustomobject]@{
            state = $(if ($exists) { 'invalid' } else { 'missing' })
            alive = $false; running = $false; relay = 'offline'; phoneCount = 0; updated = $null; routes = @(); bridgeVersion = $null
            logDirectory = [IO.Path]::GetDirectoryName($Path[0])
        }
    }
    $state = if (!$latest.running) { 'stopped' }
        elseif (!$latest.alive) { 'stale' }
        elseif ($latest.relay -eq 'connecting') { 'reconnecting' }
        elseif ($latest.relay -eq 'offline') { 'offline' }
        elseif ($latest.phoneCount -eq 0) { 'waiting' }
        else { 'connected' }
    $latest | Add-Member -NotePropertyName state -NotePropertyValue $state
    return $latest
}

function Get-BridgeStatusMessage($Status) {
    $primary = $Status.routes | Where-Object kind -CEQ 'primary' | Select-Object -First 1
    $fallback = $Status.routes | Where-Object kind -CEQ 'fallback' | Select-Object -First 1
    if ($Status.state -eq 'connected' -and $fallback.phase -eq 'ready' -and $fallback.phoneCount -gt 0 -and
        ($primary.phase -ne 'ready' -or !$primary.phoneCount)) {
        return @('手机通过备用链路连接', '可以继续会话，主链路的状态见下方。', 'online')
    }
    if ($Status.state -eq 'waiting' -and $fallback.phase -eq 'ready' -and $primary.phase -ne 'ready') {
        return @('备用链路可用，等待手机', '在手机上打开远程工作台，选中这台电脑。', 'waiting')
    }
    switch ($Status.state) {
        'connected'    { @('手机已连接', '可以在手机上继续电脑中的会话。', 'online') }
        'waiting'      { @('中转已连通，等待手机', '在手机上打开远程工作台，选中这台电脑。', 'waiting') }
        'reconnecting' { @('桥接正在连接中转', '电脑与中转正在建立连接，窗口会自动刷新。', 'waiting') }
        'offline'      { @('中转暂不可用', '桥接仍在运行。请检查电脑网络，窗口会显示重连进度。', 'offline') }
        'stale'        { @('桥接状态已有一段时间未更新', '请确认电脑已唤醒、Codex 正在运行，再观察更新时间。', 'offline') }
        'stopped'      { @('桥接已停止', '打开 Codex 后，窗口会显示新的连接状态。', 'offline') }
        'invalid'      { @('暂时无法读取桥接状态', '状态文件可能正在更新，窗口稍后会再次读取。', 'offline') }
        default        { @('尚未收到桥接状态', '首次查看时，请先确认此电脑已接入，并已打开 Codex。', 'offline') }
    }
}

function Format-BridgeStatusReport($Status, [DateTimeOffset]$Now = [DateTimeOffset]::UtcNow) {
    $title = (Get-BridgeStatusMessage $Status)[0]
    $updated = if ($Status.updated) { $Status.updated.ToLocalTime().ToString('yyyy-MM-dd HH:mm:ss zzz') } else { '暂无' }
    $count = if ($Status.alive -and $Status.running) { "$($Status.phoneCount) 条" } else { '未知' }
    $version = if ($Status.bridgeVersion -and $Status.alive -and $Status.running) { "v$($Status.bridgeVersion)" }
        elseif ($Status.running -and $Status.alive) { '未报告' } else { '暂无' }
    "状态  $title"
    "手机连接  $count"
    "运行的桥接版本  $version"
    if ($Status.running -and $Status.alive) {
        if ($Status.bridgeMode -eq 'sidecar') { '会话接入  备用连接，桌面任务进度可能延迟' }
        if ($Status.bridgeMode -eq 'stdio') { '会话接入  桌面主桥接' }
    }
    "最近状态更新  $updated"
    if ($Status.routes.Count -eq 0) { '链路详情  暂无' }
    else {
        foreach ($route in $Status.routes) {
            $label = if ($route.kind -eq 'primary') { '主链路' } else { '备用链路' }
            $phase = if (!$Status.alive -or !$Status.running) { '状态已失效' } else {
                switch ($route.phase) { 'ready' { '已连通' } 'connecting' { '连接中' } default { '离线' } }
            }
            $heartbeat = if ($route.heartbeat) { $route.heartbeat.ToLocalTime().ToString('HH:mm:ss') } else { '暂无' }
            $code = if ($route.code -and $route.code -ne 1000) { "   断开代码 $($route.code)" } else { '' }
            $routeCount = if ($phase -eq '已连通') { "   手机 $($route.phoneCount) 条连接" } else { '' }
            "$label  $phase$routeCount"
            $retry = if ($route.retryAt -gt $Now) { "   计划重连 $($route.retryAt.ToLocalTime().ToString('HH:mm:ss'))" }
                elseif ($route.retryAt) { '   正在等待下一次状态刷新' } else { '' }
            "    最近心跳 $heartbeat$retry$code"
        }
    }
}
