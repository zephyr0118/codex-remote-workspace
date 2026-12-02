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
$queueDirectory = if ($env:CODEX_REMOTE_COCKPIT_QUEUE) { $env:CODEX_REMOTE_COCKPIT_QUEUE }
    else { Join-Path $env:USERPROFILE '.codex-remote-workspace\cockpit-switch' }
if (![IO.Path]::IsPathRooted($queueDirectory)) { throw 'Specify the absolute Cockpit switch queue directory.' }
$heartbeat = Join-Path $queueDirectory 'worker.json'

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
        if (!(Test-Path -LiteralPath $startup -PathType Container)) { throw 'The Windows user Startup folder is missing.' }
        # MSIX redirects writes under LocalAppData. Explorer needs the same files outside that redirect.
        $workerHome = $queueDirectory + '-worker'
        [void][IO.Directory]::CreateDirectory($workerHome)
        $bootstrap = Join-Path $workerHome 'Start-CockpitSwitchWorker.ps1'
        Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'Start-CockpitSwitchWorker.ps1') -Destination $bootstrap -Force
        $launcher = Join-Path $workerHome 'Start-InstalledCodex.ps1'
        Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'Start-InstalledCodex.ps1') -Destination $launcher -Force
        foreach ($name in 'cockpit-switch-worker.mjs','cockpit-adapter.mjs') {
            Copy-Item -LiteralPath (Join-Path $bridgeHome $name) -Destination $workerHome -Force
        }
        $runtime = Join-Path $bridgeHome 'runtime.json'
        $node = if (Test-Path -LiteralPath $runtime -PathType Leaf) {
            (Get-Content -LiteralPath $runtime -Raw | ConvertFrom-Json).nodePath
        }
        if (!$node -or !(Test-Path -LiteralPath $node -PathType Leaf)) {
            $node = (Get-Command node.exe -CommandType Application).Source
        }
        $sourceHash = (Get-FileHash -LiteralPath $CockpitCliPath).Hash
        foreach ($directory in (@($bridgeHome, $workerHome) + $targets | Select-Object -Unique)) {
            $cli = Join-Path $directory 'cockpit-cli.exe'
            if (!(Test-Path -LiteralPath $cli -PathType Leaf) -or (Get-FileHash -LiteralPath $cli).Hash -ne $sourceHash) {
                Copy-Item -LiteralPath $CockpitCliPath -Destination $cli -Force
            }
        }
        $shell = New-Object -ComObject WScript.Shell
        $shortcut = $shell.CreateShortcut($workerLink)
        $shortcut.TargetPath = Join-Path $env:WINDIR 'System32\WindowsPowerShell\v1.0\powershell.exe'
        $shortcut.Arguments = '-NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy Bypass -File "{0}" -QueueDirectory "{1}" -NodePath "{2}"' -f $bootstrap, $queueDirectory, $node
        $shortcut.WorkingDirectory = $workerHome
        $shortcut.Description = 'Starts the independent Codex Remote Cockpit switch worker.'
        $shortcut.Save()
        # An AppsFolder shortcut with the official AppID can resolve to itself repeatedly.
        $linkFolders = @([Environment]::GetFolderPath('Programs'), [Environment]::GetFolderPath('DesktopDirectory'),
            (Join-Path $env:APPDATA 'Microsoft\Internet Explorer\Quick Launch\User Pinned\TaskBar'))
        foreach ($folder in $linkFolders) {
            $path = Join-Path $folder 'Codex.lnk'
            if (!(Test-Path -LiteralPath $path -PathType Leaf)) { continue }
            $link = $shell.CreateShortcut($path)
            if ([IO.Path]::GetFileName($link.TargetPath) -ine 'explorer.exe' -or
                $link.Arguments.Trim() -ine 'shell:AppsFolder\OpenAI.Codex_2p2nqsd0c76g0!App') { continue }
            $link.TargetPath = $shortcut.TargetPath
            $link.Arguments = '-NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy Bypass -File "{0}"' -f $launcher
            $link.WorkingDirectory = $workerHome
            $link.WindowStyle = 7
            $link.Save()
        }
        try {
            # Launch in the interactive Explorer process so closing Codex cannot stop the worker.
            $explorer = New-Object -ComObject Shell.Application
            $desktop = $explorer.Windows().FindWindowSW(0, 0, 8, 0, 1)
            $desktop.Document.Application.ShellExecute($shortcut.TargetPath, $shortcut.Arguments, $workerHome, 'open', 0)
        } catch {
            Write-Verbose 'The Cockpit worker will start at the next Windows sign-in.'
        }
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
