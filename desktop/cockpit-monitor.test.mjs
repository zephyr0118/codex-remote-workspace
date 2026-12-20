import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, readFile, writeFile, unlink, rmdir } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as wait } from "node:timers/promises";
import test from "node:test";

test("Windows monitor replaces an exited child, suppresses duplicates and honors disable",
  { skip: process.platform !== "win32", timeout: 45000 }, async (t) => {
    const dir = await mkdtemp(join(tmpdir(), "worker test "));
    const marker = join(dir, "enabled");
    const script = join(dir, "monitor.ps1");
    const worker = join(dir, "stub.mjs");
    const log = join(dir, "starts");
    const original = await readFile(new URL("./setup/Start-CockpitSwitchWorker.ps1", import.meta.url), "utf8");
    const monitor = original.slice(original.indexOf("function Start-CockpitMonitor"));
    // Run the exact monitor function against an isolated fake node worker. No
    // installed paths, startup entries, desktop processes or Cockpit calls.
    await writeFile(script, `$ErrorActionPreference = 'Stop'
$QueueDirectory = $PSScriptRoot
$bridgeHome = $PSScriptRoot
$worker = Join-Path $bridgeHome 'stub.mjs'
$marker = Join-Path $bridgeHome 'enabled'
$registered = 'no-sidecar-test'
$session = (Get-Process -Id $PID).SessionId
$NodePath = $env:TEST_NODE
` + monitor);
    await writeFile(marker, "1");
    await writeFile(worker, `import {appendFileSync,writeFileSync,existsSync} from "node:fs";
writeFileSync("worker.json", JSON.stringify({pid:process.pid}));
appendFileSync("starts",process.pid+"\\n");
setTimeout(()=>process.exit(0),25000);
if(process.argv[2] !== "--supervise") process.exit(12);
setInterval(()=>{if(!existsSync("enabled"))process.exit(0)},100);
if((await import("node:fs")).readFileSync("starts","utf8").trim().split("\\n").length===1) process.exit(23);
`);
    function start() {
      const child = spawn("powershell.exe", ["-NoProfile", "-NonInteractive", "-File", script],
        { cwd: dir, windowsHide: true, env: { ...process.env, TEST_NODE: process.execPath } });
      return once(child, "close");
    }
    const starts = async () => (await readFile(log, "utf8").catch(() => "")).trim().split("\n").filter(Boolean);
    const first = start();
    try {
      for (let i = 0; i < 180 && (await starts()).length < 2; i++) await wait(100);
      const ids = await starts();
      assert.equal(ids.length, 2);
      assert.notEqual(ids[0], ids[1]);
      const duplicate = start();
      assert.equal((await duplicate)[0], 0);
      assert.deepEqual(await starts(), ids);
    } finally {
      await unlink(marker);
      await first;
      await wait(450);
      for (const file of ["worker.json", "starts", "monitor.ps1", "stub.mjs"]) {
        await unlink(join(dir, file)).catch(() => {});
      }
      await rmdir(dir);
    }
  });
