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
