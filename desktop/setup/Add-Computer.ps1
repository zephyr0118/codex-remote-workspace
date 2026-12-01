[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

function Get-WindowsCpu {
    $cpu = if ($env:PROCESSOR_ARCHITEW6432) { $env:PROCESSOR_ARCHITEW6432 } else { $env:PROCESSOR_ARCHITECTURE }
    switch ($cpu) {
        'AMD64' { 'x64' }
        'ARM64' { 'arm64' }
        default { throw '此安装包适用于 Windows x64 或 ARM64。' }
    }
}

function Get-BridgeNode([string]$Cpu) {
    $installed = Get-Command node.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($installed -and $installed.Source -notlike '*\Microsoft\WindowsApps\*') {
        $version = & $installed.Source '--version'
        if (!$LASTEXITCODE -and $version -match '^v([0-9]+)\.' -and [int]$Matches[1] -ge 22) {
            return $installed.Source
        }
    }
    $version = '24.22.3'
    $pin = @{
        x64 = '86fc4785327db5f5c7558dc6156c543b433c313e813a222e088086222ab4afa6'
        arm64 = '172e320db179ce416fc012b96b9917dacfb442beb081de57c4deaed7b5a24644'
    }[$Cpu]
    $folder = Join-Path $env:LOCALAPPDATA "CodexRemoteRuntime\node-$version-$Cpu"
    $nodeFile = Join-Path $folder 'node.exe'
    if ((Test-Path -LiteralPath $nodeFile -PathType Leaf) -and (Get-FileHash -LiteralPath $nodeFile -Algorithm SHA256).Hash -eq $pin) {
        return $nodeFile
    }
    [void][IO.Directory]::CreateDirectory($folder)
    $stage = Join-Path $folder 'node.download'
    Write-Host '首次安装正在下载约 90 MB 的官方 Node.js，中断后可重新运行接着下载。'
    if (!(Test-Path -LiteralPath $stage -PathType Leaf) -or (Get-FileHash -LiteralPath $stage -Algorithm SHA256).Hash -ne $pin) {
        $curl = Join-Path $env:SystemRoot 'System32\curl.exe'
        & $curl --fail --proto '=https' --connect-timeout 20 --max-time 900 --continue-at '-' --output $stage "https://nodejs.org/dist/v$version/win-$Cpu/node.exe"
        if ($LASTEXITCODE) { throw '下载运行时中断。请检查网络后重新双击安装，会继续下载。' }
    }
    if ((Get-FileHash -LiteralPath $stage -Algorithm SHA256).Hash -ne $pin) {
        Remove-Item -LiteralPath $stage -Force
        throw 'Node.js 运行时的校验值不匹配。请重新双击安装以获取一份新文件。'
    }
    Move-Item -LiteralPath $stage -Destination $nodeFile -Force
    return $nodeFile
}

function Install-StatusShortcut {
    $installed = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
    foreach ($name in 'BridgeConnectionStatus.ps1','Show-ConnectionStatus.ps1') {
        Copy-Item -LiteralPath (Join-Path $PSScriptRoot $name) -Destination $installed -Force
    }
    $programs = [Environment]::GetFolderPath('Programs')
    if (!$programs -or !(Test-Path -LiteralPath $programs -PathType Container)) { return }
    $display = Join-Path $installed 'Show-ConnectionStatus.ps1'
    $shell = New-Object -ComObject WScript.Shell
    $shortcut = $shell.CreateShortcut((Join-Path $programs 'Codex 远程工作台 - 查看连接状态.lnk'))
    $shortcut.TargetPath = Join-Path $PSHOME 'powershell.exe'
    $shortcut.Arguments = '-NoProfile -STA -ExecutionPolicy Bypass -WindowStyle Hidden -File "{0}"' -f $display
    $shortcut.WorkingDirectory = $installed
    $shortcut.Save()
}

function Install-QrShortcut([string]$Cpu, [string]$Profile) {
    $installed = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
    [void][IO.Directory]::CreateDirectory($installed)
    Install-StatusShortcut
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot "$Cpu\codex-remote-qr.exe") -Destination $installed -Force
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'Show-PhoneQr.ps1') -Destination $installed -Force
    if (Test-Path -LiteralPath (Join-Path $PSScriptRoot 'Check-BridgeUpdate.ps1') -PathType Leaf) {
        Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'Check-BridgeUpdate.ps1') -Destination $installed -Force
    }
    $display = Join-Path $installed 'Show-PhoneQr.ps1'
    $updater = Join-Path $installed 'Check-BridgeUpdate.ps1'
    $programs = [Environment]::GetFolderPath('Programs')
    $desktop = [Environment]::GetFolderPath('Desktop')
    $shell = New-Object -ComObject WScript.Shell
    foreach ($folder in @($programs, $desktop)) {
        if (!$folder -or !(Test-Path -LiteralPath $folder -PathType Container)) { continue }
        $shortcut = $shell.CreateShortcut((Join-Path $folder 'Codex 远程工作台 - 手机扫码配对.lnk'))
        $shortcut.TargetPath = Join-Path $PSHOME 'powershell.exe'
        $shortcut.Arguments = '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "{0}" -PairingFile "{1}"' -f $display, $Profile
        $shortcut.WorkingDirectory = $installed
        $shortcut.Save()
        if (Test-Path -LiteralPath $updater -PathType Leaf) {
            $updShortcut = $shell.CreateShortcut((Join-Path $folder 'Codex 远程工作台 - 检查桥接更新.lnk'))
            $updShortcut.TargetPath = Join-Path $PSHOME 'powershell.exe'
            $updShortcut.Arguments = '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "{0}"' -f $updater
            $updShortcut.WorkingDirectory = $installed
            $updShortcut.Save()
        }
    }
    & $display -PairingFile $Profile
}

Write-Host 'Codex 远程工作台 · 添加电脑' -ForegroundColor Cyan
$mutex = [Threading.Mutex]::new($false, 'Local\CodexRemoteAddComputer')
try {
    $ownsMutex = $mutex.WaitOne(0)
} catch [Threading.AbandonedMutexException] {
    $ownsMutex = $true
}
if (!$ownsMutex) {
    $mutex.Dispose()
    throw '另一扇安装窗口正在运行。'
}

try {
    $cpu = Get-WindowsCpu
    $final = Join-Path $env:LOCALAPPDATA 'CodexRemotePairing'
    $installedProfile = Join-Path $final 'pairing-phone.json'
    $currentBridge = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge\desktop-pairing.json'
    if (Test-Path -LiteralPath $currentBridge -PathType Leaf) {
        & (Join-Path $PSScriptRoot 'install.ps1') -UpdateOnly
        Install-StatusShortcut
        Write-Host '桥接已更新，继续用原配对。等当前工作结束后，完整退出 Codex，再从原图标打开。' -ForegroundColor Green
        return
    }
    if (Test-Path -LiteralPath $installedProfile -PathType Leaf) {
        & (Join-Path $PSScriptRoot 'install.ps1') -ConfigFile (Join-Path $final 'pairing-desktop.json') -NodePath (Get-BridgeNode $cpu)
        Write-Host '桥接已使用本机原配对恢复。'
        Install-QrShortcut $cpu $installedProfile
        return
    }
    if (Test-Path -LiteralPath $final) {
        throw '本机有旧配对目录，但缺少手机配对文件。请先备份旧配对目录后重试。'
    }
    $codex = Get-AppxPackage -Name OpenAI.Codex | Sort-Object Version -Descending | Select-Object -First 1
    if (!$codex -or !(Test-Path -LiteralPath (Join-Path $codex.InstallLocation 'app\resources\codex.exe'))) {
        throw '请先从 Microsoft Store 安装官方 Codex，并打开登录一次。'
    }
    $origin = [uri](Get-Content -LiteralPath (Join-Path $PSScriptRoot 'relay-origin.txt') -Raw).Trim()
    if (!$origin.IsAbsoluteUri -or $origin.Scheme -ne 'https' -or $origin.UserInfo -or
        $origin.Query -or $origin.Fragment -or $origin.AbsolutePath -ne '/') {
        throw '安装包中的中转地址无效。'
    }
    $authority = $origin.GetLeftPart([UriPartial]::Authority)
    $node = Get-BridgeNode $cpu
    $pending = Join-Path $env:LOCALAPPDATA 'CodexRemotePairing-Pending'
    $registered = Join-Path $pending 'registered'
    if (!(Test-Path -LiteralPath $pending)) {
        $label = Read-Host "这台电脑的名称（回车使用 $env:COMPUTERNAME）"
        if (!$label.Trim()) { $label = $env:COMPUTERNAME }
        & (Join-Path $PSScriptRoot 'New-Pairing.ps1') -RelayUrl $origin -ComputerName $label.Trim() -Destination $pending -DeviceOnly | Out-Null
    }
    $desktopProfile = Join-Path $pending 'pairing-desktop.json'
    $pendingPhone = Get-Content -LiteralPath (Join-Path $pending 'pairing-phone.json') -Raw | ConvertFrom-Json
    if (([uri]$pendingPhone.url).Authority -ne $origin.Authority) {
        throw '未完成的安装属于另一个中转，请先备份未完成的配对目录。'
    }
    if (!(Test-Path -LiteralPath $registered -PathType Leaf)) {
        $digests = ConvertFrom-StringData (Get-Content -LiteralPath (Join-Path $pending 'relay.env') -Raw)
        $secret = Read-Host '粘贴电脑管理页生成的一次性接入码，然后按回车' -AsSecureString
        $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secret)
        try {
            $code = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr).Trim()
            if ($code -notmatch '^[A-Za-z0-9_-]{43}$') { throw '接入码格式有误。' }
            $json = @{ name = $pendingPhone.name; desktopTokenSha256 = $digests.DESKTOP_TOKEN_SHA256;
                phoneTokenSha256 = $digests.PHONE_TOKEN_SHA256 } | ConvertTo-Json -Compress
            $request = @{
                Method = 'Post'
                Uri = "$authority/v1/setup/register"
                TimeoutSec = 15
                MaximumRedirection = 0
                Headers = @{ Authorization = "Bearer $code" }
                ContentType = 'application/json; charset=utf-8'
                Body = [Text.Encoding]::UTF8.GetBytes($json)
            }
            try {
                $result = Invoke-RestMethod @request
            } catch {
                $http = if ($_.Exception.Response) { [int]$_.Exception.Response.StatusCode } else { 0 }
                switch ($http) {
                    401 { throw '接入码已过期或无效。请重新生成后，再双击安装。' }
                    409 { throw '接入码已使用，或服务器设备已满。可在管理页检查设备及名额。' }
                    default { throw '连接中转注册失败。请检查网络，再双击安装以继续。' }
                }
            }
            if ($result.id -notmatch '^[A-Za-z0-9_-]{43}$') { throw '中转返回了无效的设备标识。' }
            [IO.File]::WriteAllText($registered, $result.id)
        } finally {
            [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
            $secret.Dispose()
        }
    }
    & (Join-Path $PSScriptRoot 'install.ps1') -ConfigFile $desktopProfile -NodePath $node
    Move-Item -LiteralPath $pending -Destination $final
    Write-Host '安装完成。若 Codex 正在运行，请完整退出，再从原图标打开。' -ForegroundColor Green
    Install-QrShortcut $cpu $installedProfile
} finally {
    $mutex.ReleaseMutex()
    $mutex.Dispose()
}
