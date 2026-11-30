param(
    [string]$PairingFile = (Join-Path $env:LOCALAPPDATA 'CodexRemotePairing\pairing-phone.json')
)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Windows.Forms,System.Drawing
$file = Join-Path (Split-Path -Parent $PairingFile) ('.qr-' + [Guid]::NewGuid().ToString('N') + '.png')
$form = $null
$image = $null
try {
    & (Join-Path $PSScriptRoot 'codex-remote-qr.exe') $PairingFile $file
    if ($LASTEXITCODE) { throw '无法生成本机配对码。' }
    $data = [IO.File]::ReadAllBytes($file)
    $stream = [IO.MemoryStream]::new($data)
    $image = [Drawing.Image]::FromStream($stream)
    $form = New-Object Windows.Forms.Form
    $form.Text = 'Codex 远程工作台 · 手机配对'
    $form.StartPosition = 'CenterScreen'
    $form.FormBorderStyle = 'FixedDialog'
    $form.MaximizeBox = $false
    $form.ClientSize = [Drawing.Size]::new(420, 430)
    $label = New-Object Windows.Forms.Label
    $label.Text = '安卓端打开 连接设置 → 新增电脑 → 扫码连接'
    $label.TextAlign = 'MiddleCenter'
    $label.Location = [Drawing.Point]::new(16, 12)
    $label.Size = [Drawing.Size]::new(388, 30)
    $qr = New-Object Windows.Forms.PictureBox
    $qr.Location = [Drawing.Point]::new(36, 46)
    $qr.Size = [Drawing.Size]::new(348, 348)
    $qr.SizeMode = 'Zoom'
    $qr.Image = $image
    $form.Controls.AddRange(@($label, $qr))
    [void]$form.ShowDialog()
} finally {
    if ($form) { $form.Dispose() }
    if ($image) { $image.Dispose() }
    if ($stream) { $stream.Dispose() }
    if (Test-Path -LiteralPath $file) { Remove-Item -LiteralPath $file -Force }
}
