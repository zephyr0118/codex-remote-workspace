#Requires -Version 5.1
[CmdletBinding()]
param(
    [string]$BridgeDirectory = (Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge')
)
$ErrorActionPreference = 'Stop'

Write-Host '=== Codex Remote 升级兼容性自检 ==='
$cliPath = [Environment]::GetEnvironmentVariable('CODEX_CLI_PATH', 'User')
$launcher = Join-Path $BridgeDirectory 'codex-remote-launcher.exe'
$bridgeMjs = Join-Path $BridgeDirectory 'bridge.mjs'
if (!(Test-Path -LiteralPath $bridgeMjs -PathType Leaf)) {
    $bridgeMjs = Join-Path (Split-Path -Parent $PSScriptRoot) 'desktop\bridge.mjs'
}

Write-Host "CODEX_CLI_PATH : $(if ($cliPath) { $cliPath } else { '<未设置>' })"
if ($cliPath -and ($cliPath -ieq $launcher)) {
    Write-Host '[PASS] 环境变量已指向 Codex Remote 启动器'
} else {
    Write-Host '[WARN] CODEX_CLI_PATH 未指向当前桥接启动器（若官方改用 Sidecar 模式可忽略）'
}

$node = Get-Command node.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
if (!$node) { throw '未找到 node.exe，请安装 Node.js 22+。' }

$probeScript = @'
import { execFileSync, spawn } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const bridgePath = process.argv[2];
async function run() {
  const { officialCodex } = await import(pathToFileURL(bridgePath).href);
  const exe = officialCodex();
  let version = "unknown";
  try { version = execFileSync(exe, ["--version"], { encoding: "utf8", timeout: 4000, windowsHide: true }).trim(); } catch {}
  const tempHome = mkdtempSync(join(tmpdir(), "codex-compat-"));
  try {
    const result = await new Promise((resolve, reject) => {
      const child = spawn(exe, ["app-server"], {
        env: { ...process.env, CODEX_HOME: tempHome },
        windowsHide: true,
        stdio: ["pipe", "pipe", "pipe"],
      });
      const timer = setTimeout(() => { child.kill(); reject(new Error("app-server initialize timed out")); }, 8000);
      let buf = "";
      child.stdout.on("data", (chunk) => {
        buf += chunk.toString("utf8");
        for (const line of buf.split(/\r?\n/u)) {
          if (!line.trim()) continue;
          try {
            const msg = JSON.parse(line);
            if (msg.id === 1 && msg.result) {
              clearTimeout(timer);
              child.kill();
              resolve(msg.result);
              return;
            }
          } catch {}
        }
      });
      child.once("error", (err) => { clearTimeout(timer); reject(err); });
      child.stdin.write(JSON.stringify({
        id: 1,
        method: "initialize",
        params: { clientInfo: { name: "codex_remote_compat_check", title: "Compat Check", version: "1.4.0" }, capabilities: { experimentalApi: true } },
      }) + "\n");
    });
    console.log(JSON.stringify({ ok: true, executable: exe, version, serverInfo: result.serverInfo ?? null, codexHomeSupported: typeof result.codexHome === "string" }, null, 2));
  } finally {
    try { rmSync(tempHome, { recursive: true, force: true }); } catch {}
  }
}
run().catch((err) => { console.error(err?.message || String(err)); process.exit(1); });
'@

$tmpProbe = Join-Path ([IO.Path]::GetTempPath()) ('codex-compat-probe-' + [guid]::NewGuid().ToString('N') + '.mjs')
try {
    [IO.File]::WriteAllText($tmpProbe, $probeScript, [Text.UTF8Encoding]::new($false))
    $out = & $node.Source $tmpProbe $bridgeMjs
    if ($LASTEXITCODE -ne 0) { throw 'Codex App Server 协议握手探测失败。' }
    Write-Host '[PASS] Codex App Server 协议握手成功：'
    Write-Host $out
} finally {
    if (Test-Path -LiteralPath $tmpProbe -PathType Leaf) { Remove-Item -LiteralPath $tmpProbe -Force }
}
