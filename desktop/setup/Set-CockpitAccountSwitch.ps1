[CmdletBinding()]
param(
    [ValidateSet('Status', 'Enable', 'Disable')]
    [string]$Action = 'Status',
    [string]$CockpitCliPath
)

$ErrorActionPreference = 'Stop'
$bridgeHome = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
$packageHome = Join-Path $env:LOCALAPPDATA 'Packages'
$targets = @($bridgeHome)
if (Test-Path -LiteralPath $packageHome -PathType Container) {
    $targets += @(Get-ChildItem -LiteralPath $packageHome -Directory -Filter 'OpenAI.Codex*' |
        ForEach-Object { Join-Path $_.FullName 'LocalCache\Local\CodexRemoteBridge' })
}
$targets = @($targets | Where-Object {
    (Test-Path -LiteralPath (Join-Path $_ 'desktop-pairing.json') -PathType Leaf) -and
    (Test-Path -LiteralPath (Join-Path $_ 'account-switch.mjs') -PathType Leaf)
})
if (!$targets) { throw 'Update the existing Windows bridge before enabling account switching.' }

$marker = 'account-switch.enabled'
$startup = [Environment]::GetFolderPath('Startup')
$workerLink = Join-Path $startup 'Codex Remote Cockpit Worker.lnk'
$heartbeat = Join-Path $env:USERPROFILE '.codex-remote-workspace\cockpit-switch\worker.json'

if ($Action -eq 'Disable') {
    foreach ($target in $targets) {
        $file = Join-Path $target $marker
        if (Test-Path -LiteralPath $file -PathType Leaf) { Remove-Item -LiteralPath $file -Force }
    }
    if (Test-Path -LiteralPath $workerLink -PathType Leaf) { Remove-Item -LiteralPath $workerLink -Force }
} elseif ($Action -eq 'Enable') {
    if ($CockpitCliPath) {
        if (![IO.Path]::IsPathRooted($CockpitCliPath) -or
            [IO.Path]::GetFileName($CockpitCliPath) -ine 'cockpit-cli.exe' -or
            !(Test-Path -LiteralPath $CockpitCliPath -PathType Leaf)) {
            throw 'Specify the absolute path to the official cockpit-cli.exe.'
        }
        $worker = Join-Path $bridgeHome 'cockpit-switch-worker.mjs'
        if (!(Test-Path -LiteralPath $worker -PathType Leaf)) { throw 'The Windows switch worker is missing.' }
        if (!(Test-Path -LiteralPath $startup -PathType Container)) { throw 'The Windows user Startup folder is missing.' }
        $bootstrap = Join-Path $bridgeHome 'Start-CockpitSwitchWorker.ps1'
        Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'Start-CockpitSwitchWorker.ps1') -Destination $bootstrap -Force
        $sourceHash = (Get-FileHash -LiteralPath $CockpitCliPath).Hash
        foreach ($directory in (@($bridgeHome) + $targets | Select-Object -Unique)) {
            $cli = Join-Path $directory 'cockpit-cli.exe'
            if (!(Test-Path -LiteralPath $cli -PathType Leaf) -or (Get-FileHash -LiteralPath $cli).Hash -ne $sourceHash) {
                Copy-Item -LiteralPath $CockpitCliPath -Destination $cli -Force
            }
        }
        $shell = New-Object -ComObject WScript.Shell
        $shortcut = $shell.CreateShortcut($workerLink)
        $shortcut.TargetPath = Join-Path $env:WINDIR 'System32\WindowsPowerShell\v1.0\powershell.exe'
        $shortcut.Arguments = '-NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy Bypass -File "{0}"' -f $bootstrap
        $shortcut.WorkingDirectory = $bridgeHome
        $shortcut.Description = 'Starts the independent Codex Remote Cockpit switch worker.'
        $shortcut.Save()
        # Startup remains available if Explorer cannot launch the shortcut in this session.
        $explorer = Join-Path $env:WINDIR 'explorer.exe'
        Start-Process -FilePath $explorer -ArgumentList ('"{0}"' -f $workerLink) -WindowStyle Hidden
    }
    foreach ($target in $targets) {
        [IO.File]::WriteAllText((Join-Path $target $marker), "enabled`n")
    }
}

$ready = $false
try {
    if (Test-Path -LiteralPath $heartbeat -PathType Leaf) {
        $state = Get-Content -LiteralPath $heartbeat -Raw | ConvertFrom-Json
        $age = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - [long]$state.updatedAt
        $ready = $state.ready -eq $true -and $age -ge 0 -and $age -lt 8000
    }
} catch {}

[pscustomobject]@{
    AccountSwitchEnabled = @($targets | Where-Object { Test-Path -LiteralPath (Join-Path $_ $marker) -PathType Leaf }).Count -gt 0
    CockpitWorkerRegistered = Test-Path -LiteralPath $workerLink -PathType Leaf
    CockpitWorkerReady = $ready
}
