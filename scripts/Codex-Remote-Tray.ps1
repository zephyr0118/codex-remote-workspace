#Requires -Version 7.0
[CmdletBinding()]
param(
    [string]$StatusDirectory = $env:CODEX_REMOTE_LOG_DIR,
    [string]$PythonwPath,
    [switch]$Once
)

$ErrorActionPreference = 'Stop'
if (!$IsWindows) { throw 'The Codex Remote tray is available on Windows.' }
$defaultDirectory = Join-Path $env:LOCALAPPDATA 'CodexRemotePairing'
$packagedDirectory = Join-Path $env:LOCALAPPDATA 'Packages\OpenAI.Codex_2p2nqsd0c76g0\LocalCache\Local\CodexRemotePairing'
if (!$StatusDirectory) { $StatusDirectory = $defaultDirectory }
$StatusDirectory = [IO.Path]::GetFullPath($StatusDirectory)
$statusPath = Join-Path $StatusDirectory 'bridge-status.json'
$packagedStatusPath = Join-Path $packagedDirectory 'bridge-status.json'

function Read-TrayStatus {
    $latest = $null
    $latestUpdate = [DateTimeOffset]::MinValue
    foreach ($path in @(if ($StatusDirectory -eq $defaultDirectory) { $statusPath; $packagedStatusPath } else { $statusPath })) {
        try {
            if ((Get-Item -LiteralPath $path -ErrorAction Stop).Length -gt 16384) { continue }
            $result = [IO.File]::ReadAllText($path) | ConvertFrom-Json
            if ($result.version -eq 1 -and $result.relay -cin 'online','connecting','offline' -and
                ($result.phoneCount -is [int] -or $result.phoneCount -is [long]) -and $result.phoneCount -in (0..8) -and $result.updatedAt) {
                $updatedAt = [DateTimeOffset]$result.updatedAt
                $age = ([DateTimeOffset]::UtcNow - $updatedAt).TotalSeconds
                if ($updatedAt -le $latestUpdate -or $age -lt -4) { continue }
                $latestUpdate = $updatedAt
                $latest = [pscustomobject]@{
                    relay = $result.relay
                    phoneCount = $result.phoneCount
                    running = $result.running -eq $true
                    alive = $age -lt 12
                    logDirectory = [IO.Path]::GetDirectoryName($path)
                }
            }
        } catch {}
    }
    if ($latest) { return $latest }
    return [pscustomobject]@{ relay = 'offline'; phoneCount = 0; running = $false; alive = $false; logDirectory = $StatusDirectory }
}

if ($Once) { Read-TrayStatus | ConvertTo-Json -Compress; return }

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type -Namespace CodexRemoteTray -Name NativeIcons -MemberDefinition @'
    [System.Runtime.InteropServices.DllImport("user32.dll")]
    public static extern bool DestroyIcon(System.IntPtr icon);
    [System.Runtime.InteropServices.DllImport("kernel32.dll")]
    public static extern uint SetThreadExecutionState(uint esFlags);
'@
$script:keepAwake = $false
function Set-KeepAwake([bool]$Enabled) {
    $script:keepAwake = $Enabled
    $ES_CONTINUOUS = [uint32]2147483648
    $ES_SYSTEM_REQUIRED = [uint32]1
    if ($Enabled) { [void][CodexRemoteTray.NativeIcons]::SetThreadExecutionState($ES_CONTINUOUS -bor $ES_SYSTEM_REQUIRED) }
    else { [void][CodexRemoteTray.NativeIcons]::SetThreadExecutionState($ES_CONTINUOUS) }
}

function New-TrayIcon([string]$Color) {
    $bitmap = [Drawing.Bitmap]::new(24, 24)
    $graphics = [Drawing.Graphics]::FromImage($bitmap)
    $brush = [Drawing.SolidBrush]::new([Drawing.ColorTranslator]::FromHtml($Color))
    try {
        $graphics.SmoothingMode = [Drawing.Drawing2D.SmoothingMode]::AntiAlias
        $graphics.FillEllipse($brush, 3, 3, 18, 18)
        $handle = $bitmap.GetHicon()
        try { return [Drawing.Icon]::FromHandle($handle).Clone() }
        finally { [void][CodexRemoteTray.NativeIcons]::DestroyIcon($handle) }
    } finally {
        $brush.Dispose()
        $graphics.Dispose()
        $bitmap.Dispose()
    }
}

function Resolve-PairingInterpreter {
    if ($PythonwPath -and (Test-Path -LiteralPath $PythonwPath -PathType Leaf)) {
        return (Resolve-Path -LiteralPath $PythonwPath).ProviderPath
    }
    $windowsPython = Get-Command pythonw.exe, python.exe -CommandType Application -All -ErrorAction SilentlyContinue |
        Where-Object { $_.Path -notlike '*\Microsoft\WindowsApps\*' }
    foreach ($candidate in $windowsPython) {
        $gui = Join-Path (Split-Path -Parent $candidate.Path) 'pythonw.exe'
        if (Test-Path -LiteralPath $gui -PathType Leaf) { return $gui }
    }
    throw '找不到用于显示二维码的 pythonw.exe。'
}

$icons = @{ online = (New-TrayIcon '#16A874'); waiting = (New-TrayIcon '#D9A015'); offline = (New-TrayIcon '#D74C59') }
$tray = [Windows.Forms.NotifyIcon]::new()
$menu = [Windows.Forms.ContextMenuStrip]::new()
$timer = [Windows.Forms.Timer]::new()
$tray.ContextMenuStrip = $menu
$statusItem = $menu.Items.Add('连接状态')
$statusItem.Enabled = $false

function Update-Tray {
    $current = Read-TrayStatus
    if (!$current.running -or !$current.alive) {
        $tray.Icon = $icons.offline
        $tray.Text = 'Codex 远程工作台 · 桥接未运行'
    } elseif ($current.relay -eq 'online' -and $current.phoneCount -gt 0) {
        $tray.Icon = $icons.online
        $tray.Text = "Codex 远程工作台 · $($current.phoneCount) 台手机在线"
    } elseif ($current.relay -eq 'offline') {
        $tray.Icon = $icons.offline
        $tray.Text = 'Codex 远程工作台 · 中转离线'
    } else {
        $tray.Icon = $icons.waiting
        $tray.Text = 'Codex 远程工作台 · 等待手机或中转'
    }
    $statusItem.Text = $tray.Text
}

$menu.Items.Add('查看连接状态').add_Click({
    Update-Tray
    $tray.ShowBalloonTip(3500, '连接状态', $tray.Text, [Windows.Forms.ToolTipIcon]::Info)
})
$menu.Items.Add('显示手机配对码').add_Click({
    try {
        $interpreter = Resolve-PairingInterpreter
        $script = Join-Path $PSScriptRoot 'Show-PairingQr.pyw'
        $parameters = @('"{0}"' -f $script)
        $pairing = Join-Path $StatusDirectory 'pairing-phone.json'
        if (Test-Path -LiteralPath $pairing -PathType Leaf) { $parameters += @('--pairing-file', ('"{0}"' -f $pairing)) }
        Start-Process -FilePath $interpreter -ArgumentList $parameters -WindowStyle Hidden
    } catch {
        [void][Windows.Forms.MessageBox]::Show($_.Exception.Message, '手机配对')
    }
})
$menu.Items.Add('打开 bridge.log').add_Click({
    $path = Join-Path (Read-TrayStatus).logDirectory 'bridge.log'
    if (Test-Path -LiteralPath $path -PathType Leaf) {
        Start-Process -FilePath (Join-Path $env:SystemRoot 'System32\notepad.exe') -ArgumentList ('"{0}"' -f $path)
    } else {
        [void][Windows.Forms.MessageBox]::Show('暂未生成桥接日志。', '桥接日志')
    }
})
$menu.Items.Add('运行连接自检').add_Click({
    try {
        $diagnostic = & (Join-Path $PSScriptRoot 'Check-Status.ps1') -LogDirectory (Read-TrayStatus).logDirectory | Out-String
        [void][Windows.Forms.MessageBox]::Show($diagnostic.Trim(), 'Codex 连接自检')
    } catch { [void][Windows.Forms.MessageBox]::Show('无法读取连接状态。', 'Codex 连接自检') }
})
$awakeItem = $menu.Items.Add('远程期间防止电脑休眠')
$awakeItem.CheckOnClick = $true
$awakeItem.add_Click({ Set-KeepAwake $awakeItem.Checked })
$menu.Items.Add('运行 Codex 升级兼容性自检').add_Click({
    try {
        $compat = & (Join-Path $PSScriptRoot 'Test-CodexUpgradeCompat.ps1') | Out-String
        [void][Windows.Forms.MessageBox]::Show($compat.Trim(), 'Codex 升级兼容性自检')
    } catch { [void][Windows.Forms.MessageBox]::Show($_.Exception.Message, 'Codex 升级兼容性自检') }
})
$menu.Items.Add('退出托盘').add_Click({ Set-KeepAwake $false; [Windows.Forms.Application]::ExitThread() })
$tray.add_DoubleClick({ Update-Tray; $tray.ShowBalloonTip(2500, '连接状态', $tray.Text, [Windows.Forms.ToolTipIcon]::Info) })
$timer.Interval = 2000
$timer.add_Tick({ Update-Tray })

try {
    Update-Tray
    $tray.Visible = $true
    $timer.Start()
    [Windows.Forms.Application]::Run()
} finally {
    $timer.Dispose()
    $tray.Visible = $false
    $tray.Dispose()
    $menu.Dispose()
    foreach ($icon in $icons.Values) { $icon.Dispose() }
}
