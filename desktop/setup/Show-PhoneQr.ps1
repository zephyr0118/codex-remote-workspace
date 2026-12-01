param(
    [string]$PairingFile = (Join-Path $env:LOCALAPPDATA 'CodexRemotePairing\pairing-phone.json')
)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Windows.Forms,System.Drawing
$file = Join-Path (Split-Path -Parent $PairingFile) ('.qr-' + [Guid]::NewGuid().ToString('N') + '.png')
$form = $null
$image = $null
try {
    $qrExe = Join-Path $PSScriptRoot 'codex-remote-qr.exe'
    if (!(Test-Path -LiteralPath $qrExe -PathType Leaf)) {
        $cpu = if ($env:PROCESSOR_ARCHITEW6432) { $env:PROCESSOR_ARCHITEW6432 } else { $env:PROCESSOR_ARCHITECTURE }
        $arch = if ($cpu -eq 'ARM64') { 'arm64' } else { 'x64' }
        $qrExe = Join-Path $PSScriptRoot "$arch\codex-remote-qr.exe"
    }
    if (!(Test-Path -LiteralPath $qrExe -PathType Leaf)) {
        $qrExe = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge\codex-remote-qr.exe'
    }
    & $qrExe $PairingFile $file
    if ($LASTEXITCODE) { throw '无法生成本机配对码，请先运行 Add-Computer.cmd 完成首次配对。' }
    $data = [IO.File]::ReadAllBytes($file)
    $stream = [IO.MemoryStream]::new($data)
    $image = [Drawing.Image]::FromStream($stream)
    $form = New-Object Windows.Forms.Form
    $form.Text = 'Codex 远程工作台 · 手机配对'
    $form.StartPosition = 'CenterScreen'
    $form.FormBorderStyle = 'FixedDialog'
    $form.MaximizeBox = $false
    $form.ClientSize = [Drawing.Size]::new(420, 476)
    $label = New-Object Windows.Forms.Label
    $label.Text = '安卓端打开 连接设置 → 新增电脑 → 扫码连接'
    $label.TextAlign = 'MiddleCenter'
    $label.Location = [Drawing.Point]::new(16, 12)
    $label.Size = [Drawing.Size]::new(388, 28)
    $qr = New-Object Windows.Forms.PictureBox
    $qr.Location = [Drawing.Point]::new(36, 44)
    $qr.Size = [Drawing.Size]::new(348, 348)
    $qr.SizeMode = 'Zoom'
    $qr.Image = $image
    $updateBtn = New-Object Windows.Forms.Button
    $updateBtn.Text = '检查电脑端桥接更新'
    $updateBtn.Location = [Drawing.Point]::new(110, 408)
    $updateBtn.Size = [Drawing.Size]::new(200, 38)
    $updateScript = Join-Path $PSScriptRoot 'Check-BridgeUpdate.ps1'
    if (!(Test-Path -LiteralPath $updateScript -PathType Leaf)) {
        $updateScript = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge\Check-BridgeUpdate.ps1'
    }
    $updateBtn.Add_Click({
        if (Test-Path -LiteralPath $updateScript -PathType Leaf) {
            Start-Process -FilePath (Join-Path $PSHOME 'powershell.exe') -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-WindowStyle', 'Hidden', '-File', $updateScript)
        } else {
            [Windows.Forms.MessageBox]::Show('未找到更新脚本，请重新解压新版安装包。', 'Codex 远程工作台', 'OK', 'Information') | Out-Null
        }
    })
    $form.Controls.AddRange(@($label, $qr, $updateBtn))
    [void]$form.ShowDialog()
} finally {
    if ($form) { $form.Dispose() }
    if ($image) { $image.Dispose() }
    if ($stream) { $stream.Dispose() }
    if (Test-Path -LiteralPath $file) { Remove-Item -LiteralPath $file -Force }
}
