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
$child = Start-Process -FilePath $NodePath -ArgumentList ('"{0}" --supervise' -f $worker) `
    -WorkingDirectory $bridgeHome -WindowStyle Hidden -PassThru -Wait
exit $child.ExitCode
