[CmdletBinding()]
param(
    [string]$ConfigPath = $env:CODEX_REMOTE_DESKTOP_CONFIG,
    [string]$LogDirectory = $env:CODEX_REMOTE_LOG_DIR
)

$ErrorActionPreference = 'Stop'
if (!$ConfigPath) {
    $launcher = [Environment]::GetEnvironmentVariable('CODEX_CLI_PATH', 'User')
    $ConfigPath = if ($launcher -and [IO.Path]::IsPathRooted($launcher) -and
        [IO.Path]::GetFileName($launcher) -eq 'codex-remote-launcher.exe') {
        Join-Path ([IO.Path]::GetDirectoryName($launcher)) 'desktop-pairing.json'
    } else { Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge\desktop-pairing.json' }
}
if (!$LogDirectory) { $LogDirectory = Join-Path $env:LOCALAPPDATA 'CodexRemotePairing' }

# Only these operation names may be printed, including when examining an old or edited log.
$rpcMethods = @{
    project = 'list,read,update,move,create'
    model = 'list'
    threadSection = 'list,create,update'
    thread = 'list,search,read,turns/list,items/list,items/read,timeline/list,resume,fork,revert,name/set,archive,unarchive,section/move,metadata/update,compact/start,goal/get,goal/set,goal/clear,queue/list,queue/delete,queue/reorder,queue/start,start,queue/add,queue/update,section/list'
    turn = 'interrupt,start,steer'
    remote = 'project/create,queue,thread/pin,attachment/start,attachment/chunk,attachment/cancel,image/read,image/info,image/chunk,pending/list,pending/respond,sidebar/get,status,sync,fs/list,project/createFromPath,project/files,project/file/read,project/git/status,project/git/diff'
    review = 'start'
}
$knownMethods = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
foreach ($group in $rpcMethods.GetEnumerator()) {
    foreach ($method in $group.Value.Split(',')) { [void]$knownMethods.Add($group.Key + '/' + $method) }
}

function Test-PrivateIPv4([string]$Value) {
    $address = $null
    if (![Net.IPAddress]::TryParse($Value, [ref]$address) -or $address.ToString() -cne $Value -or
        $address.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork) { return $false }
    $bytes = $address.GetAddressBytes()
    $a = $bytes[0]
    $b = $bytes[1]
    return $a -eq 10 -or ($a -eq 172 -and $b -ge 16 -and $b -le 31) -or
        ($a -eq 192 -and $b -eq 168) -or ($a -eq 100 -and $b -ge 64 -and $b -le 127)
}

function Read-RelayUri([object]$Value) {
    $url = $null
    if ($Value -isnot [string] -or ![uri]::TryCreate($Value, [UriKind]::Absolute, [ref]$url) -or
        !$url.Host -or $url.UserInfo -or $url.Query -or $url.Fragment -or $url.AbsolutePath -notin '/', '/v1/desktop') {
        return $null
    }
    if ($url.Scheme -eq 'wss') { return $url }
    if ($url.Scheme -ne 'ws' -or $Value -notmatch '^ws://(\[[0-9a-f:]+\]|[a-z0-9.-]+)(?::[0-9]+)?(?:/|$)' -or
        $Matches[1] -ine $url.Host) { return $null }
    $relayHost = $url.Host
    if ($relayHost -in 'localhost','127.0.0.1','[::1]' -or (Test-PrivateIPv4 $relayHost) -or
        ($relayHost.Length -le 253 -and $relayHost -match '^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+local$')) {
        return $url
    }
    return $null
}

function Get-RelayHealth([uri]$Url) {
    try {
        $target = [UriBuilder]::new($Url)
        $target.Scheme = if ($Url.Scheme -eq 'wss') { 'https' } else { 'http' }
        $target.Path = '/healthz'
        if ($Url.IsDefaultPort) { $target.Port = -1 }
        if ($Url.Scheme -eq 'ws' -and $Url.Host.EndsWith('.local')) {
            $lookup = [Net.Dns]::GetHostAddressesAsync($Url.DnsSafeHost)
            if (!$lookup.Wait(2000)) { return 'LAN hostname lookup timed out' }
            $address = $lookup.Result | Where-Object { Test-PrivateIPv4 $_.ToString() } | Select-Object -First 1
            if (!$address) { return 'LAN hostname has no private IPv4 address' }
            $target.Host = $address.ToString()
        }
        $reply = Invoke-WebRequest -Uri $target.Uri -UseBasicParsing -TimeoutSec 3 -MaximumRedirection 0
        if ($reply.StatusCode -eq 200 -and ([string]$reply.Content).Trim() -ceq 'ok') { return 'healthy' }
        return 'unexpected response'
    } catch { return 'unreachable' }
}

function Get-BridgeLockStatus([string]$Path) {
    try {
        if (!(Test-Path -LiteralPath $Path -PathType Leaf)) { return 'no active owner lock' }
        $file = Get-Item -LiteralPath $Path
        $owner = 0
        if ($file.Length -gt 16 -or ![int]::TryParse([IO.File]::ReadAllText($file.FullName), [ref]$owner) -or $owner -le 0) {
            return 'invalid owner lock'
        }
        $ownerProcess = Get-Process -Id $owner -ErrorAction SilentlyContinue
        if (!$ownerProcess) { return "stale owner lock (PID $owner)" }
        if ($ownerProcess.ProcessName -ne 'node') { return "lock owner is not Node (PID $owner)" }
        return "running (Node PID $owner)"
    } catch { return 'owner lock could not be read' }
}

function ConvertTo-DiagnosticLine([string]$Line) {
    if ($Line.Length -gt 512) { return }
    try { $entry = ConvertFrom-Json $Line -ErrorAction Stop } catch { return }
    $stamp = $entry.time
    if ($stamp -is [DateTime] -or $stamp -is [DateTimeOffset]) {
        $stamp = $stamp.ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'", [Globalization.CultureInfo]::InvariantCulture)
    }
    if ($stamp -isnot [string] -or $stamp -cnotmatch '^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$' -or
        $entry.event -cnotin 'bridge_enabled','bridge_enable_failed','bridge_closed','peer_online','peer_offline',
            'relay_connecting','relay_online','relay_offline','rpc') { return }
    $safe = [ordered]@{time=$stamp; event=$entry.event}
    if ($entry.event -eq 'rpc') {
        $safe.method = if ($entry.method -is [string] -and $knownMethods.Contains($entry.method)) { $entry.method } else { 'unknown' }
        if ($entry.ok -is [bool]) { $safe.ok = $entry.ok }
        if ($entry.durationMs -is [int] -or $entry.durationMs -is [long]) { $safe.durationMs = $entry.durationMs }
    }
    if ($entry.event.StartsWith('relay_') -and ($entry.reconnects -is [int] -or $entry.reconnects -is [long])) { $safe.reconnects = $entry.reconnects }
    if ($entry.code -is [int] -or $entry.code -is [long] -or $entry.code -cin
        'TIMEOUT','RPC_ERROR','RELAY_SEND_FAILED','BRIDGE_CLOSED','REQUEST_FAILED','UNAVAILABLE') { $safe.code = $entry.code }
    return ($safe | ConvertTo-Json -Compress)
}

$pairingStatus = 'missing'
$relayUri = $null
$configFullPath = [IO.Path]::GetFullPath($ConfigPath)
if (Test-Path -LiteralPath $configFullPath -PathType Leaf) {
    $pairingStatus = 'invalid'
    try {
        if ((Get-Item -LiteralPath $configFullPath).Length -le 65536) {
            $config = [IO.File]::ReadAllText($configFullPath) | ConvertFrom-Json
            if ($config.token -is [string] -and $config.token.Length -ge 24 -and $config.token.Length -le 256 -and
                $config.token -notmatch '\s' -and $config.key -is [string] -and $config.key -cmatch '^[A-Za-z0-9+/]{43}=$') {
                $keyBytes = [Convert]::FromBase64String($config.key)
                if ($keyBytes.Length -eq 32) { $relayUri = Read-RelayUri $config.relayUrl }
                if ($relayUri) { $pairingStatus = 'valid' }
            }
        }
    } catch {} finally {
        if ($keyBytes) { [Array]::Clear($keyBytes, 0, $keyBytes.Length) }
    }
}

function Test-CodexExecutable($Path) {
    return $Path -is [string] -and [IO.Path]::IsPathRooted($Path) -and
        [IO.Path]::GetExtension($Path) -eq '.exe' -and
        [IO.Path]::GetFileName($Path) -ne 'codex-remote-launcher.exe' -and
        (Test-Path -LiteralPath $Path -PathType Leaf)
}

$registeredCodex = 'executable missing'
$codexVersion = 'unavailable'
$explicitCodex = if ($null -ne $config.codexPath -and $config.codexPath -cne '') { $config.codexPath } else { $env:CODEX_REMOTE_OFFICIAL_PATH }
try {
    $executable = $null
    if ($null -ne $explicitCodex -and $explicitCodex -cne '') {
        if (Test-CodexExecutable $explicitCodex) { $executable = $explicitCodex }
        else { $registeredCodex = 'configured executable invalid' }
    } else {
        try {
            $executable = Get-AppxPackage -Name 'OpenAI.Codex*' | Sort-Object Version -Descending |
                ForEach-Object {
                    if ($_.InstallLocation) { Join-Path $_.InstallLocation 'app\resources\codex.exe' }
                } | Where-Object { Test-CodexExecutable $_ } | Select-Object -First 1
        } catch {}
        if (!$executable) {
            $executable = & (Join-Path $env:SystemRoot 'System32\where.exe') 'codex.exe' 2>$null |
                Where-Object { Test-CodexExecutable $_ } | Select-Object -First 1
        }
    }
    if ($executable) {
        $registeredCodex = [IO.Path]::GetFullPath($executable)
        $processInfo = [Diagnostics.ProcessStartInfo]::new()
        $processInfo.FileName = $registeredCodex
        $processInfo.Arguments = '--version'
        $processInfo.UseShellExecute = $false
        $processInfo.CreateNoWindow = $true
        $processInfo.RedirectStandardOutput = $true
        $process = [Diagnostics.Process]::Start($processInfo)
        try {
            $reading = $process.StandardOutput.ReadLineAsync()
            if ($process.WaitForExit(4000) -and $reading.IsCompleted -and $process.ExitCode -eq 0 -and
                $reading.Result -match '^codex(?:-cli)?\s+[a-zA-Z0-9.+-]{1,64}$') { $codexVersion = $reading.Result }
            elseif (!$process.HasExited) { $process.Kill() }
        } finally { $process.Dispose() }
    }
} catch {}

$relayStatus = if ($relayUri) { Get-RelayHealth $relayUri } else { 'skipped due to pairing file' }
$backup = $null
if ($pairingStatus -eq 'valid' -and $config.fallbackRelayUrl) {
    $backupUri = Read-RelayUri $config.fallbackRelayUrl
    $backup = if ($backupUri -and $backupUri.Scheme -eq 'wss') { Get-RelayHealth $backupUri } else { 'invalid pairing address' }
}
$lockStatus = Get-BridgeLockStatus (Join-Path ([IO.Path]::GetDirectoryName($configFullPath)) 'desktop-owner.lock')
Write-Output ('{0,-20}{1}' -f 'Pairing file', $pairingStatus)
Write-Output ('{0,-20}{1}' -f 'Relay /healthz', $relayStatus)
if ($backup) { Write-Output ('{0,-20}{1}' -f 'Backup /healthz', $backup) }
Write-Output ('{0,-20}{1}' -f 'Bridge owner', $lockStatus)
Write-Output ('{0,-20}{1}' -f 'Codex executable', $registeredCodex)
Write-Output ('{0,-20}{1}' -f 'Codex version', $codexVersion)
Write-Output 'Recent bridge events'
$entries = @(
    foreach ($name in 'bridge.log.1','bridge.log') {
        $path = Join-Path $LogDirectory $name
        if (Test-Path -LiteralPath $path -PathType Leaf) {
            Get-Content -LiteralPath $path -Tail 20 -ErrorAction SilentlyContinue | ForEach-Object { ConvertTo-DiagnosticLine $_ }
        }
    }
)
if ($entries.Count) { $entries | Select-Object -Last 20 }
else { Write-Output '(no diagnostic events)' }
