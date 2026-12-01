[CmdletBinding()]
param(
    [string]$StatusDirectory = $env:CODEX_REMOTE_LOG_DIR,
    [switch]$Once,
    [string]$SnapshotPath
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'BridgeConnectionStatus.ps1')
$statusPaths = @(Get-BridgeStatusPaths $StatusDirectory)
if ($Once) { Format-BridgeStatusReport (Read-BridgeConnectionStatus $statusPaths); return }

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
[Windows.Forms.Application]::EnableVisualStyles()

$window = [Windows.Forms.Form]::new()
$window.Text = '远程工作台 · 连接状态'
$window.StartPosition = [Windows.Forms.FormStartPosition]::CenterScreen
$window.AutoScaleMode = [Windows.Forms.AutoScaleMode]::Dpi
$window.ClientSize = [Drawing.Size]::new(602, 354)
$window.MinimumSize = [Drawing.Size]::new(475, 352)
$window.BackColor = [Drawing.Color]::FromArgb(248, 250, 252)
$window.Font = [Drawing.Font]::new('Microsoft YaHei UI', 10)

$layout = [Windows.Forms.TableLayoutPanel]::new()
$layout.Dock = [Windows.Forms.DockStyle]::Fill
$layout.Padding = [Windows.Forms.Padding]::new(22)
$layout.ColumnCount = 1
$layout.RowCount = 5
foreach ($index in 0..4) {
    if ($index -eq 3) {
        [void]$layout.RowStyles.Add([Windows.Forms.RowStyle]::new([Windows.Forms.SizeType]::Percent, 100))
    } else {
        [void]$layout.RowStyles.Add([Windows.Forms.RowStyle]::new([Windows.Forms.SizeType]::AutoSize))
    }
}
$window.Controls.Add($layout)

$heading = [Windows.Forms.Label]::new()
$heading.AutoSize = $true
$heading.Font = [Drawing.Font]::new($window.Font.FontFamily, 16, [Drawing.FontStyle]::Bold)
$heading.Margin = [Windows.Forms.Padding]::new(0, 0, 0, 8)
$layout.Controls.Add($heading, 0, 0)
$guidance = [Windows.Forms.Label]::new()
$guidance.AutoSize = $true
$guidance.ForeColor = [Drawing.Color]::FromArgb(71, 85, 105)
$guidance.Margin = [Windows.Forms.Padding]::new(0, 0, 0, 16)
$layout.Controls.Add($guidance, 0, 1)

$section = [Windows.Forms.Label]::new()
$section.AutoSize = $true
$section.Text = '连接详情'
$section.Font = [Drawing.Font]::new($window.Font.FontFamily, 10, [Drawing.FontStyle]::Bold)
$section.Margin = [Windows.Forms.Padding]::new(0, 0, 0, 6)
$layout.Controls.Add($section, 0, 2)

$detailPanel = [Windows.Forms.Panel]::new()
$detailPanel.Dock = [Windows.Forms.DockStyle]::Fill
$detailPanel.BackColor = [Drawing.Color]::White
$detailPanel.Padding = [Windows.Forms.Padding]::new(13, 10, 8, 9)
$detailPanel.Margin = [Windows.Forms.Padding]::new(0)
$layout.Controls.Add($detailPanel, 0, 3)

$detail = [Windows.Forms.TextBox]::new()
$detail.ReadOnly = $true
$detail.Multiline = $true
$detail.ScrollBars = [Windows.Forms.ScrollBars]::Vertical
$detail.WordWrap = $true
$detail.BorderStyle = [Windows.Forms.BorderStyle]::None
$detail.BackColor = $detailPanel.BackColor
$detail.ForeColor = [Drawing.Color]::FromArgb(30, 41, 59)
$detail.Dock = [Windows.Forms.DockStyle]::Fill
$detail.Margin = [Windows.Forms.Padding]::new(0)
$detail.AccessibleName = '连接详情'
$detail.TabStop = $true
$detailPanel.Controls.Add($detail)

$actions = [Windows.Forms.FlowLayoutPanel]::new()
$actions.AutoSize = $true
$actions.Dock = [Windows.Forms.DockStyle]::Fill
$actions.Margin = [Windows.Forms.Padding]::new(0, 12, 0, 0)
$layout.Controls.Add($actions, 0, 4)
function New-StatusButton([string]$Name, [switch]$Primary) {
    $button = [Windows.Forms.Button]::new()
    $button.Text = $Name
    $button.AutoSize = $true
    $button.MinimumSize = [Drawing.Size]::new(82, 34)
    $button.Padding = [Windows.Forms.Padding]::new(7, 3, 7, 3)
    $button.FlatStyle = [Windows.Forms.FlatStyle]::Flat
    $button.UseVisualStyleBackColor = $false
    $button.BackColor = if ($Primary) { [Drawing.Color]::FromArgb(29, 78, 216) } else { [Drawing.Color]::White }
    $button.ForeColor = if ($Primary) { [Drawing.Color]::White } else { $detail.ForeColor }
    $button.FlatAppearance.BorderColor = if ($Primary) { $button.BackColor } else { [Drawing.Color]::FromArgb(203, 213, 225) }
    $actions.Controls.Add($button)
    return $button
}
$copy = New-StatusButton '复制诊断' -Primary
$openLog = New-StatusButton '打开日志'
$close = New-StatusButton '关闭'
$window.CancelButton = $close
$timer = [Windows.Forms.Timer]::new()
$timer.Interval = 2000
$script:latestStatus = $null
$script:report = ''
$colors = @{
    online = [Drawing.Color]::FromArgb(6, 110, 77)
    waiting = [Drawing.Color]::FromArgb(30, 73, 147)
    offline = [Drawing.Color]::FromArgb(151, 58, 32)
}

function Update-ConnectionWindow {
    $script:latestStatus = Read-BridgeConnectionStatus $statusPaths
    $message = @(Get-BridgeStatusMessage $script:latestStatus)
    $heading.Text = $message[0]
    $heading.ForeColor = $colors[$message[2]]
    $guidance.Text = $message[1]
    $lines = @(Format-BridgeStatusReport $script:latestStatus)
    $script:report = $lines -join [Environment]::NewLine
    $content = ($lines | Select-Object -Skip 1) -join [Environment]::NewLine
    if ($detail.Text -ne $content -and (!$detail.Focused -or $detail.SelectionLength -eq 0)) {
        $detail.Text = $content
    }
    $openLog.Enabled = [IO.File]::Exists((Join-Path $script:latestStatus.logDirectory 'bridge.log'))
}

$copy.add_Click({
    try {
        [Windows.Forms.Clipboard]::SetText($script:report)
        $copy.Text = '已复制'
    } catch {
        [void][Windows.Forms.MessageBox]::Show($window, '剪贴板暂时不可用，可以选择并复制连接详情。', '远程工作台')
    }
})
$openLog.add_Click({
    $path = Join-Path $script:latestStatus.logDirectory 'bridge.log'
    if ([IO.File]::Exists($path)) {
        Start-Process -FilePath (Join-Path $env:SystemRoot 'System32\notepad.exe') -ArgumentList ('"{0}"' -f $path)
    }
})
$close.add_Click({ $window.Close() })
$window.add_SizeChanged({ $guidance.MaximumSize = [Drawing.Size]::new([Math]::Max(200, $layout.ClientSize.Width - $layout.Padding.Horizontal), 0) })
$window.add_Shown({ [void]$copy.Focus() })
$timer.add_Tick({
    Update-ConnectionWindow
    if ($copy.Text -ne '复制诊断') { $copy.Text = '复制诊断' }
})
if ($SnapshotPath) {
    $window.add_Shown({
        $bitmap = [Drawing.Bitmap]::new($window.Width, $window.Height)
        try {
            $bounds = [Drawing.Rectangle]::new(0, 0, $bitmap.Width, $bitmap.Height)
            $window.DrawToBitmap($bitmap, $bounds)
            $bitmap.Save([IO.Path]::GetFullPath($SnapshotPath), [Drawing.Imaging.ImageFormat]::Png)
        } finally {
            $bitmap.Dispose()
            $window.Close()
        }
    })
}

try {
    Update-ConnectionWindow
    $timer.Start()
    [void]$window.ShowDialog()
} finally {
    $timer.Dispose()
    $window.Dispose()
}
