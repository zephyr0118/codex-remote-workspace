function Sync-CockpitDesktopLauncher([switch]$Remove) {
    $base = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
    $key = 'COCKPIT_CODEX_DESKTOP_CLI_PATH'
    if ($Remove) {
        if ([Environment]::GetEnvironmentVariable($key, 'User') -eq (Join-Path $base 'codex-remote-launcher.exe')) {
            [Environment]::SetEnvironmentVariable($key, $null, 'User')
        }
        return
    }
    if (!(Test-Path -LiteralPath (Join-Path $base 'account-switch.enabled') -PathType Leaf)) { return }
    try {
        $node = (Get-Content -LiteralPath (Join-Path $base 'runtime.json') -Raw -Encoding UTF8 | ConvertFrom-Json).nodePath
        if (![IO.Path]::IsPathRooted($node) -or [IO.Path]::GetFileName($node) -ne 'node.exe' -or
            !(Test-Path -LiteralPath $node -PathType Leaf)) { $node = (Get-Command node.exe -CommandType Application).Source }
        $result = & $node (Join-Path $base 'cockpit-launcher.mjs')
        if ($LASTEXITCODE) { throw 'Unable to check launcher' }
        if ($result -eq 'installed') { Write-Warning 'Restart Cockpit Tools once to use the registered bridge on account changes.' }
        if ($result -eq 'custom') { Write-Warning 'Existing custom Cockpit desktop launcher left unchanged.' }
    } catch { Write-Warning 'Could not verify the Cockpit desktop launcher. Check the Windows bridge installation.' }
}

function Set-BridgeEnvironment([AllowNull()][string]$Value) {
    [Environment]::SetEnvironmentVariable('CODEX_CLI_PATH', $Value, 'User')
    if (-not ('CodexRemote.WindowsEnvironment' -as [type])) {
        Add-Type @'
using System;
using System.Runtime.InteropServices;
namespace CodexRemote {
    public static class WindowsEnvironment {
        [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        public static extern IntPtr SendMessageTimeout(IntPtr hwnd, uint message, UIntPtr wp, string lp, uint flags, uint timeout, out UIntPtr result);
    }
}
'@
    }
    $ignored = [UIntPtr]::Zero
    [void][CodexRemote.WindowsEnvironment]::SendMessageTimeout([IntPtr]0xffff, 0x001a, [UIntPtr]::Zero, 'Environment', 2, 1000, [ref]$ignored)
}
