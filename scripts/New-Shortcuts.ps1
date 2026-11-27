#Requires -Version 7.0
[CmdletBinding()]
param(
    [string]$Destination = (Split-Path -Parent $PSScriptRoot),
    [string]$PythonwPath
)

$ErrorActionPreference = 'Stop'
if (!$IsWindows) { throw 'Windows is required to create the phone pairing shortcut.' }

$project = Split-Path -Parent $PSScriptRoot
$qrScript = Join-Path $PSScriptRoot 'Show-PairingQr.pyw'
if (!(Test-Path -LiteralPath $qrScript -PathType Leaf)) { throw 'Show-PairingQr.pyw is missing from this clone.' }

if (!$PythonwPath) {
    $interpreters = Get-Command python.exe, pythonw.exe -CommandType Application -All -ErrorAction SilentlyContinue |
        Where-Object { $_.Path -notlike '*\Microsoft\WindowsApps\*' }
    foreach ($interpreter in $interpreters) {
        $candidate = Join-Path (Split-Path -Parent $interpreter.Path) 'pythonw.exe'
        if (Test-Path -LiteralPath $candidate -PathType Leaf) {
            $PythonwPath = $candidate
            break
        }
    }
}
if (!$PythonwPath -or !(Test-Path -LiteralPath $PythonwPath -PathType Leaf)) {
    throw 'Install Python with tkinter and add it to PATH, or provide the path to pythonw.exe with -PythonwPath.'
}
$interpreter = (Resolve-Path -LiteralPath $PythonwPath).ProviderPath

$directory = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Destination)
[void][IO.Directory]::CreateDirectory($directory)
$shortcutPath = Join-Path $directory '手机扫码配对.lnk'
$shell = New-Object -ComObject WScript.Shell
$shortcut = $shell.CreateShortcut($shortcutPath)
$shortcut.TargetPath = $interpreter
$shortcut.Arguments = '"{0}"' -f $qrScript
$shortcut.WorkingDirectory = $project
$shortcut.Description = '在电脑上显示远程工作台的手机配对码'
$shortcut.Save()
Get-Item -LiteralPath $shortcutPath
