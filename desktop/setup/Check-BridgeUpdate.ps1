$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Windows.Forms

function Show-Msg([string]$Text, [string]$Icon = 'Information') {
    [void][Windows.Forms.MessageBox]::Show($Text, 'Codex 远程工作台 · 桥接更新', [Windows.Forms.MessageBoxButtons]::OK, $Icon)
}

try {
    $targets = @()
    $stdDir = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
    if (Test-Path -LiteralPath (Join-Path $stdDir 'desktop-pairing.json') -PathType Leaf) { $targets += $stdDir }
    $packagesRoot = Join-Path $env:LOCALAPPDATA 'Packages'
    if (Test-Path -LiteralPath $packagesRoot -PathType Container) {
        Get-ChildItem -LiteralPath $packagesRoot -Directory -Filter 'OpenAI.Codex*' -ErrorAction SilentlyContinue | ForEach-Object {
            $virt = Join-Path $_.FullName 'LocalCache\Local\CodexRemoteBridge'
            if (Test-Path -LiteralPath (Join-Path $virt 'desktop-pairing.json') -PathType Leaf) { $targets += $virt }
        }
    }
    $targets = @($targets | Select-Object -Unique)
    if ($targets.Count -eq 0) {
        Show-Msg '未找到已安装的电脑端桥接配对文件，请先双击 Add-Computer.cmd 完成首次安装。' 'Warning'
        exit 0
    }

    . (Join-Path $PSScriptRoot 'environment.ps1')
    if (Test-Path -LiteralPath (Join-Path $stdDir 'cockpit-launcher.mjs')) { Sync-CockpitDesktopLauncher }
    $pairing = [IO.File]::ReadAllText((Join-Path $targets[0] 'desktop-pairing.json')) | ConvertFrom-Json
    $relayUri = [uri]$pairing.relayUrl
    $scheme = if ($relayUri.Scheme -in @('wss','https')) { 'https' } else { 'http' }
    $port = if ($relayUri.IsDefaultPort) { '' } else { ':' + $relayUri.Port }
    $baseUrl = "${scheme}://$($relayUri.Host)$port"

    $currentVer = '0.0.0'
    $updaterMjs = Join-Path $targets[0] 'bridge-updater.mjs'
    if (Test-Path -LiteralPath $updaterMjs -PathType Leaf) {
        $raw = [IO.File]::ReadAllText($updaterMjs)
        if ($raw -match 'BRIDGE_VERSION\s*=\s*"([^"]+)"') { $currentVer = $Matches[1] }
    }
    $markerPath = Join-Path $targets[0] '.bridge-update-applied.json'
    if (Test-Path -LiteralPath $markerPath -PathType Leaf) {
        try {
            $m = [IO.File]::ReadAllText($markerPath) | ConvertFrom-Json
            if ($m.version) { $currentVer = ($m.version -replace '^[vV]', '') }
        } catch {}
    }

    $meta = Invoke-RestMethod -Uri "$baseUrl/downloads/latest.json" -TimeoutSec 10 -Headers @{ 'User-Agent' = "codex-remote-bridge/$currentVer" }
    $win = $meta.windows
    if (!$win -or !$win.version -or !$win.sha256) {
        Show-Msg "服务器暂未发布 Windows 桥接更新信息（当前版本 v$currentVer）。" 'Information'
        exit 0
    }
    $remoteVer = ($win.version -replace '^[vV]', '')
    if ([version]$remoteVer -le [version]$currentVer) {
        Show-Msg "电脑端桥接已是最新版本（v$currentVer），无需更新。" 'Information'
        exit 0
    }

    $tempDir = Join-Path ([IO.Path]::GetTempPath()) ('codex-bridge-manual-' + [Guid]::NewGuid().ToString('N'))
    [void][IO.Directory]::CreateDirectory($tempDir)
    try {
        $zipFile = Join-Path $tempDir 'update.zip'
        $extractDir = Join-Path $tempDir 'extracted'
        $dlUrl = "$baseUrl/downloads/codex-remote-windows.zip"
        Invoke-WebRequest -Uri $dlUrl -OutFile $zipFile -TimeoutSec 30 -UseBasicParsing
        $actualSha = (Get-FileHash -LiteralPath $zipFile -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($actualSha -ne $win.sha256.Trim().ToLowerInvariant()) {
            Show-Msg "下载的安装包 SHA-256 校验失败，已中止更新。" 'Error'
            exit 1
        }
        Expand-Archive -LiteralPath $zipFile -DestinationPath $extractDir -Force
        $mjsFiles = Get-ChildItem -LiteralPath $extractDir -Filter '*.mjs' -File | Where-Object { $_.Name -notlike '*.test.mjs' }
        $queue = if ($env:CODEX_REMOTE_COCKPIT_QUEUE) { $env:CODEX_REMOTE_COCKPIT_QUEUE }
            else { Join-Path $env:USERPROFILE '.codex-remote-workspace\cockpit-switch' }
        $workerHome = $queue + '-worker'
        $destinations = @($targets)
        if ([IO.Path]::IsPathRooted($queue) -and
            (Test-Path -LiteralPath (Join-Path $stdDir 'account-switch.enabled')) -and
            (Test-Path -LiteralPath (Join-Path $workerHome 'Start-CockpitSwitchWorker.ps1'))) {
            $destinations = @($workerHome) + $destinations
        }
        foreach ($dir in $destinations) {
            $files = @($mjsFiles) + @(Get-ChildItem -LiteralPath $extractDir -File | Where-Object { $_.Name -in 'environment.ps1','uninstall.ps1' })
            if ($dir -eq $workerHome) {
                $files = foreach ($name in 'cockpit-adapter.mjs','cockpit-switch-worker.mjs','Start-CockpitSwitchWorker.ps1') {
                    Get-Item -LiteralPath (Join-Path $extractDir $name)
                }
            }
            foreach ($f in $files) {
                $dest = Join-Path $dir $f.Name
                $staged = Join-Path $dir ('.upd-' + [Guid]::NewGuid().ToString('N') + '.tmp')
                $backup = $staged + '.previous'
                try {
                    Copy-Item -LiteralPath $f.FullName -Destination $staged -Force
                    if (Test-Path -LiteralPath $dest -PathType Leaf) { [IO.File]::Replace($staged, $dest, $backup) }
                    else { [IO.File]::Move($staged, $dest) }
                } finally {
                    foreach ($path in $staged, $backup) {
                        if (Test-Path -LiteralPath $path -PathType Leaf) { Remove-Item -LiteralPath $path -Force }
                    }
                }
            }
            if ($dir -eq $workerHome) { continue }
            [IO.File]::WriteAllText((Join-Path $dir '.bridge-update-applied.json'), (@{ version = "v$remoteVer"; appliedAt = (Get-Date).ToString('o') } | ConvertTo-Json))
        }
        Sync-CockpitDesktopLauncher
        Show-Msg "已成功更新电脑端桥接到 v$remoteVer（原版本 v$currentVer）！`n`n若使用 Cockpit Tools，请先完整退出并重开一次该工具。等任务结束后再重新打开 Codex。" 'Information'
    } finally {
        if (Test-Path -LiteralPath $tempDir) {
            $resolved = (Resolve-Path -LiteralPath $tempDir).ProviderPath
            $expectedParent = (Resolve-Path -LiteralPath ([IO.Path]::GetTempPath())).ProviderPath.TrimEnd('\')
            if ((Split-Path -Parent $resolved).TrimEnd('\') -ieq $expectedParent -and
                (Split-Path -Leaf $resolved) -match '^codex-bridge-manual-[0-9a-f]{32}$') {
                Remove-Item -LiteralPath $resolved -Recurse -Force -ErrorAction SilentlyContinue
            }
        }
    }
} catch {
    Show-Msg ("检查或更新失败：`n" + $_.Exception.Message) 'Error'
}
