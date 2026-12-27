[CmdletBinding()]
param([ValidateSet('Status','Enable','Disable','Choose')][string]$Action = 'Status')

$ErrorActionPreference = 'Stop'
$base = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
$controller = Join-Path $base 'controller.mjs'
$marker = Join-Path $base 'local-history.enabled'
$grant = 'paired-local-control-v2'
$previous = 'paired-local-history-v1'
foreach ($path in @($base,$controller,$marker)) {
    $item = Get-Item -Force -LiteralPath $path -ErrorAction SilentlyContinue
    if ($item -and ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw '检测到重定向路径，未更改设置。' }
}
if (!(Test-Path -LiteralPath $controller -PathType Leaf) -or
    ![IO.File]::ReadAllText($controller).Contains($grant)) {
    throw '请先更新电脑桥接至 3.7.5 或更高版本。'
}
$enabled = Test-Path -LiteralPath $marker -PathType Leaf
if ($enabled -and (Get-Item -LiteralPath $marker).Length -gt 64) { throw '设置文件过大，未修改。' }
$value = if ($enabled) { [Text.Encoding]::UTF8.GetString([IO.File]::ReadAllBytes($marker)).Trim() }
if ($enabled -and $value -cnotin @($grant,$previous)) {
    throw '已有设置文件格式异常，未覆盖该文件。'
}
if ($Action -eq 'Choose') {
    Add-Type -AssemblyName System.Windows.Forms
    $current = if ($value -ceq $grant) { '已开启完整操作' } elseif ($enabled) { '仅共享历史' } else { '已关闭' }
    $choice = [Windows.Forms.MessageBox]::Show(
        "本机跨账号会话共享$current。是否允许已配对手机操作这台电脑的全部可用 Codex 会话？切换后仍可插入、停止、管理队列、修改权限和处理审批，手机会共用草稿。仅在个人电脑上开启。更改后请在任务结束时完全退出再打开 Codex。选择「否」关闭共享，取消则保持原设置。",
        '远程工作台 · 本机会话范围', 'YesNoCancel', 'Question')
    if ($choice -eq 'Cancel') { return }
    $Action = if ($choice -eq 'Yes') { 'Enable' } else { 'Disable' }
}
if ($Action -eq 'Enable' -and !(Test-Path -LiteralPath (Join-Path $base 'account-switch.enabled') -PathType Leaf)) {
    throw '本机未启用账号切换，未更改范围。'
}
if ($Action -eq 'Enable' -and $value -cne $grant) {
    $stage = Join-Path $base ('.history-' + [guid]::NewGuid().ToString('N') + '.tmp')
    try {
        [IO.File]::WriteAllText($stage, $grant, [Text.Encoding]::ASCII)
        if ($enabled) { [IO.File]::Replace($stage,$marker,($stage + '.old')) }
        else { [IO.File]::Move($stage,$marker) }
    } finally {
        foreach ($path in @($stage,($stage + '.old'))) {
            if (Test-Path -LiteralPath $path -PathType Leaf) { Remove-Item -LiteralPath $path }
        }
    }
} elseif ($Action -eq 'Disable' -and $enabled) {
    Remove-Item -LiteralPath $marker
}
$enabled = Test-Path -LiteralPath $marker -PathType Leaf
[pscustomobject]@{ LocalHistoryEnabled = $enabled
    LocalControlEnabled = ($enabled -and [IO.File]::ReadAllText($marker).Trim() -ceq $grant) }
