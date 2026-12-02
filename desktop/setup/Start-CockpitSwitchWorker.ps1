$ErrorActionPreference = 'Stop'
$bridgeHome = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
$worker = Join-Path $bridgeHome 'cockpit-switch-worker.mjs'
if (!(Test-Path -LiteralPath $worker -PathType Leaf)) { throw 'The Windows switch worker is missing.' }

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

$runtime = Join-Path $bridgeHome 'runtime.json'
$node = if (Test-Path -LiteralPath $runtime -PathType Leaf) {
    (Get-Content -LiteralPath $runtime -Raw | ConvertFrom-Json).nodePath
}
if (!$node -or !(Test-Path -LiteralPath $node -PathType Leaf)) {
    $node = (Get-Command node.exe -CommandType Application).Source
}
$child = Start-Process -FilePath $node -ArgumentList ('"{0}" --supervise' -f $worker) `
    -WorkingDirectory $bridgeHome -WindowStyle Hidden -PassThru -Wait
exit $child.ExitCode
