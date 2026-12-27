[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$QueueDirectory,
    [Parameter(Mandatory)][string]$NodePath
)

$ErrorActionPreference = 'Stop'
$bridgeHome = $PSScriptRoot
$worker = Join-Path $bridgeHome 'cockpit-switch-worker.mjs'
if (!(Test-Path -LiteralPath $worker -PathType Leaf)) { throw 'The Windows switch worker is missing.' }
if (![IO.Path]::IsPathRooted($QueueDirectory)) { throw 'Specify the absolute Cockpit switch queue directory.' }

# The supervisor must survive a Cockpit operation that closes the official Codex desktop.
$ancestor = $PID
for ($depth=0; $depth -lt 32 -and $ancestor; $depth++) {
    $process = Get-CimInstance Win32_Process -Filter "ProcessId=$ancestor" -OperationTimeoutSec 3 -ErrorAction SilentlyContinue
    if (!$process) { break }
    if ($process.ExecutablePath -match '\\WindowsApps\\OpenAI\.Codex_[^\\]+_2p2nqsd0c76g0\\app\\[^\\]+\.exe$') {
        throw 'Start the Cockpit switch worker from Windows Explorer.'
    }
    if (!$process.ParentProcessId -or $process.ParentProcessId -eq $ancestor) { break }
    $ancestor = $process.ParentProcessId
}

if (!(Test-Path -LiteralPath $NodePath -PathType Leaf)) {
    $NodePath = (Get-Command node.exe -CommandType Application).Source
}
$env:CODEX_REMOTE_COCKPIT_QUEUE = $QueueDirectory
$installed = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
$marker = Join-Path $installed 'account-switch.enabled'
$registered = Join-Path $installed 'codex-remote-launcher.exe'
$bridge = Join-Path $installed 'bridge.mjs'
$session = (Get-Process -Id $PID).SessionId
# Older auto-updaters only refresh the JS modules and worker bootstrap.
$helper = Join-Path $installed 'cockpit-launcher.mjs'
if ((Test-Path -LiteralPath $marker -PathType Leaf) -and (Test-Path -LiteralPath $helper -PathType Leaf)) {
    try {
        $null = & $NodePath $helper
        if ([Environment]::GetEnvironmentVariable('COCKPIT_CODEX_DESKTOP_CLI_PATH','User') -eq $registered) {
            $env:COCKPIT_CODEX_DESKTOP_CLI_PATH = $registered
        }
    } catch { Write-Verbose 'Cockpit launcher registration unavailable.' }
}
# The worker's named pipe protects the queue. This per-user mutex separately
# prevents two login/repair scripts from repeatedly racing to start children.
function Start-CockpitMonitor {
    $pathBytes = [Text.Encoding]::UTF8.GetBytes([IO.Path]::GetFullPath($QueueDirectory).ToLowerInvariant())
    $sha = [Security.Cryptography.SHA256]::Create()
    try { $name = [BitConverter]::ToString($sha.ComputeHash($pathBytes)) } finally { $sha.Dispose() }
    $mutex = [Threading.Mutex]::new($false, "Local\CodexRemoteMonitor-$name")
    $owned = $false
    try {
        try { $owned = $mutex.WaitOne(0) } catch [Threading.AbandonedMutexException] { $owned = $true }
        if (!$owned) { return }
        $heartbeat = Join-Path $QueueDirectory 'worker.json'
        $backoff = 2
        $sidecar = $null
        $retry = [DateTime]::MinValue
        while (Test-Path -LiteralPath $marker -PathType Leaf) {
            $child = $null
            $borrowed = $false
            try {
                # A live worker may have outlived its old monitor during an update.
                if (Test-Path -LiteralPath $heartbeat -PathType Leaf) {
                    $state = Get-Content -LiteralPath $heartbeat -Raw | ConvertFrom-Json
                    $workerId = [int]$state.pid
                    if ($workerId -gt 1) {
                        $existing = Get-CimInstance Win32_Process -Filter "ProcessId=$workerId" -OperationTimeoutSec 3
                        if ($existing -and $existing.SessionId -eq $session -and
                            $existing.CommandLine -match ([regex]::Escape('"' + $worker + '" --supervise') + '\s*$')) {
                            $child = Get-Process -Id $workerId -ErrorAction SilentlyContinue
                            $borrowed = $null -ne $child
                        }
                    }
                }
            } catch {}
            $started = [DateTime]::UtcNow
            try {
                if (!$child) {
                    $env:CODEX_REMOTE_WORKER_MARKER = $marker
                    $child = Start-Process -FilePath $NodePath -ArgumentList ('"{0}" --supervise' -f $worker) `
                        -WorkingDirectory $bridgeHome -WindowStyle Hidden -PassThru
                }
                while (!$child.WaitForExit(3000)) {
                    if (!(Test-Path -LiteralPath $marker -PathType Leaf)) { return }
                    if ($borrowed) { continue }
                    try {
                        if ($sidecar -and !$sidecar.HasExited) { continue }
                        if ([DateTime]::UtcNow -lt $retry -or !(Test-Path -LiteralPath $marker) -or
                            [Environment]::GetEnvironmentVariable('CODEX_CLI_PATH','User') -ne $registered) { continue }
                        # Prefer the native stdio bridge. Fall back only if the official desktop
                        # directly owns an app-server, as can happen on a Cockpit relaunch.
                        $lock = Join-Path $installed 'desktop-owner.lock'
                        if (Test-Path -LiteralPath $lock) {
                            $owner = [int](Get-Content -LiteralPath $lock -Raw)
                            if ($owner -gt 0 -and (Get-Process -Id $owner -ErrorAction SilentlyContinue)) { continue }
                        }
                        $apps = @(Get-Process -Name ChatGPT,Codex -ErrorAction SilentlyContinue | Where-Object {
                            $_.SessionId -eq $session -and $_.Path -match '\\WindowsApps\\OpenAI\.Codex_[^\\]+_2p2nqsd0c76g0\\app\\(ChatGPT|Codex)\.exe$'
                        })
                        if (!$apps.Count) { continue }
                        $direct = Get-CimInstance Win32_Process -Filter "Name='codex.exe' AND SessionId=$session" -OperationTimeoutSec 4 |
                            Where-Object { $_.ParentProcessId -in $apps.Id -and $_.CommandLine -match '(^|\s)app-server(\s|$)' -and
                                $_.ExecutablePath -match '\\WindowsApps\\OpenAI\.Codex_[^\\]+_2p2nqsd0c76g0\\app\\resources\\codex.exe$' -and
                                $_.CreationDate -lt (Get-Date).AddSeconds(-10) } | Select-Object -First 1
                        if (!$direct) { continue }
                        $env:CODEX_REMOTE_DESKTOP_PID = [string]$direct.ProcessId
                        $retry = [DateTime]::UtcNow.AddSeconds(20)
                        $sidecar = Start-Process -FilePath $NodePath -ArgumentList ('"{0}" --sidecar' -f $bridge) `
                            -WorkingDirectory $installed -WindowStyle Hidden -PassThru
                    } catch { $retry = [DateTime]::UtcNow.AddSeconds(15) }
                }
            } catch {
                # No child may be killed here: an activation may still be in flight.
            } finally {
                if ($child) { $child.Dispose() }
            }
            if (([DateTime]::UtcNow - $started).TotalSeconds -ge 60) { $backoff = 2 }
            Start-Sleep -Seconds $backoff
            $backoff = [Math]::Min(60, 2 * $backoff)
        }
    } finally {
        if ($owned) { $mutex.ReleaseMutex() }
        $mutex.Dispose()
    }
}

Start-CockpitMonitor
