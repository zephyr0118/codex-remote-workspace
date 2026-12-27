import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { registrationScript } from "./cockpit-launcher.mjs";

// Stub only the registry. Use real Windows paths and the production PowerShell control flow.
test("Cockpit 1.7 default desktop registration, ownership, repair and uninstall", { skip: process.platform !== "win32" }, t => {
  const root = mkdtempSync(join(tmpdir(), "Cockpit launch "));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const dir = join(root, "CodexRemoteBridge");
  mkdirSync(dir);
  writeFileSync(join(dir, "codex-remote-launcher.exe"), "");
  const helper = readFileSync(new URL("./environment.ps1", import.meta.url), "utf8").split("function Set-BridgeEnvironment")[0];
  const mock = s => s.replaceAll("[Environment]::", "[Fixture]::");
  const command = `
$ErrorActionPreference='Stop'
$env:LOCALAPPDATA = $env:TEST_LAUNCHER_HOME
class Fixture {
    static [hashtable]$values = @{}
    static [string] GetEnvironmentVariable([string]$key,[string]$scope) { return [Fixture]::values[$scope+$key] }
    static [void] SetEnvironmentVariable([string]$key,[string]$value,[string]$scope) { [Fixture]::values[$scope+$key]=$value }
}
function Repair {
${mock(registrationScript)}
}
${mock(helper)}
$base = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
$file = Join-Path $base 'codex-remote-launcher.exe'
$key = 'COCKPIT_CODEX_DESKTOP_CLI_PATH'
[Fixture]::values['UserCODEX_CLI_PATH'] = $file
Repair
[IO.File]::WriteAllText((Join-Path $base 'account-switch.enabled'), 'enabled')
[Fixture]::values['UserCODEX_CLI_PATH'] = 'external.exe'
Repair
[Fixture]::values['UserCODEX_CLI_PATH'] = $file
[Fixture]::values['Machine'+$key] = 'custom.exe'
Repair
[Fixture]::values.Clear()
[Fixture]::values['UserCODEX_CLI_PATH'] = $file
[Fixture]::values['User'+$key] = 'custom.exe'
Repair
Sync-CockpitDesktopLauncher -Remove
[Fixture]::values['User'+$key]
[Fixture]::values.Remove('User'+$key)
Repair
Repair
[Fixture]::values['User'+$key] -eq $file
Sync-CockpitDesktopLauncher -Remove
[bool][Fixture]::values['User'+$key]
Repair
`;
  assert.ok(!command.includes("[Environment]::"));
  const output = execFileSync("powershell.exe", ["-NoProfile", "-NonInteractive", "-Command", command], {
    encoding: "utf8", windowsHide: true, env: { ...process.env, TEST_LAUNCHER_HOME: root, COCKPIT_CODEX_DESKTOP_CLI_PATH: "" },
  });
  assert.deepEqual(output.trim().split(/\s+/), ["inactive", "inactive", "custom", "custom", "custom.exe", "installed", "registered", "True", "False", "installed"]);
});
