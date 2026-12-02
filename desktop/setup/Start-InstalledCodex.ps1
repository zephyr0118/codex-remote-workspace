[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$package = Get-AppxPackage -Name OpenAI.Codex | Where-Object PackageFamilyName -eq 'OpenAI.Codex_2p2nqsd0c76g0' | Select-Object -First 1
if (!$package) { throw 'Codex is not installed for this Windows user.' }
$app = (Get-AppxPackageManifest -Package $package.PackageFullName).Package.Applications.Application | Where-Object Id -eq 'App' | Select-Object -First 1
if (!$app.Id) { throw 'Could not resolve the registered Codex desktop application.' }

# Preserve package identity and its LocalAppData view without resolving any shortcuts.
Add-Type @'
using System;
using System.Runtime.InteropServices;

namespace CodexRemote {
    public static class PackageActivation {
        [ComImport, Guid("2e941141-7f97-4756-ba1d-9decde894a3d"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IApplicationActivationManager {
            [PreserveSig]
            int ActivateApplication(
                [MarshalAs(UnmanagedType.LPWStr)] string appId,
                [MarshalAs(UnmanagedType.LPWStr)] string arguments,
                uint options, out uint processId);
        }

        [DllImport("ole32.dll", ExactSpelling = true, PreserveSig = false)]
        private static extern void CoCreateInstance(ref Guid clsid, IntPtr outer, uint context,
            ref Guid iid, [MarshalAs(UnmanagedType.Interface)] out IApplicationActivationManager manager);

        public static uint Launch(string appId) {
            var clsid = new Guid("45ba127d-10a8-46ea-8ab7-56ea9078943c");
            var iid = typeof(IApplicationActivationManager).GUID;
            const uint localServer = 4;
            const uint noErrorUi = 2;
            IApplicationActivationManager manager;
            CoCreateInstance(ref clsid, IntPtr.Zero, localServer, ref iid, out manager);
            try {
                uint processId;
                Marshal.ThrowExceptionForHR(manager.ActivateApplication(appId, null, noErrorUi, out processId));
                return processId;
            } finally {
                Marshal.ReleaseComObject(manager);
            }
        }
    }
}
'@
$activated = [CodexRemote.PackageActivation]::Launch($package.PackageFamilyName + '!' + $app.Id)
if (!$activated) { throw 'Windows did not return a process for the Codex activation.' }
Write-Verbose "Activated installed Codex as process $activated."
