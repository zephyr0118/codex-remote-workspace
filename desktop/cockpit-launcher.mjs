import { execFile } from "node:child_process";
import { join, resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { promisify } from "node:util";

// Cockpit 1.7 removes CODEX_CLI_PATH on Windows desktop launches. It accepts
// a separate, local executable override. Keep this module independently
// runnable so existing JS-only installations can migrate without re-pairing.
export const registrationScript = String.raw`
$ErrorActionPreference = 'Stop'
$homeDir = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
$launcher = Join-Path $homeDir 'codex-remote-launcher.exe'
$key = 'COCKPIT_CODEX_DESKTOP_CLI_PATH'
$current = [Environment]::GetEnvironmentVariable($key, 'User')
if ([Environment]::GetEnvironmentVariable('CODEX_CLI_PATH', 'User') -ne $launcher -or
    !(Test-Path -LiteralPath (Join-Path $homeDir 'account-switch.enabled') -PathType Leaf) -or
    !(Test-Path -LiteralPath $launcher -PathType Leaf)) { return 'inactive' }
if ($current -eq $launcher) { return 'registered' }
if ($current -or [Environment]::GetEnvironmentVariable($key, 'Machine') -or
    ($env:COCKPIT_CODEX_DESKTOP_CLI_PATH -and $env:COCKPIT_CODEX_DESKTOP_CLI_PATH -ne $launcher)) { return 'custom' }
foreach ($item in @($homeDir, $launcher)) {
    if ((Get-Item -LiteralPath $item -Force).Attributes -band [IO.FileAttributes]::ReparsePoint) { return 'inactive' }
}
[Environment]::SetEnvironmentVariable($key, $launcher, 'User')
if ([Environment]::GetEnvironmentVariable($key, 'User') -ne $launcher) { throw 'Launcher registration failed' }
return 'installed'
`;

export async function ensureCockpitLauncher() {
  if (process.platform !== "win32") return "inactive";
  const shell = join(process.env.SystemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
  const { stdout } = await promisify(execFile)(shell,
    ["-NoProfile", "-NonInteractive", "-Command", registrationScript], { windowsHide: true, timeout: 15000 });
  return stdout.trim();
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  try { console.log(await ensureCockpitLauncher()); }
  catch { console.error("Cockpit launcher registration failed."); process.exitCode = 1; }
}
