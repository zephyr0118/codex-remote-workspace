import { execFile } from "node:child_process";
import { createHash } from "node:crypto";
import {
  copyFileSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  renameSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { isAbsolute, join } from "node:path";
import { resolveCockpitSwitchDirectory } from "./cockpit-switch-worker.mjs";

export const BRIDGE_VERSION = "3.7.6";

const sha256HexPattern = /^[0-9a-f]{64}$/iu;
const powershell = join(process.env.SystemRoot ?? "C:\\Windows", "System32", "WindowsPowerShell", "v1.0", "powershell.exe");

export function isNewerVersion(remote, current) {
  const parts = (raw) =>
    String(raw ?? "")
      .trim()
      .replace(/^v/iu, "")
      .split("-")[0]
      .split(".")
      .map((n) => Number.parseInt(n, 10) || 0);
  const r = parts(remote);
  const c = parts(current);
  const len = Math.max(r.length, c.length);
  for (let i = 0; i < len; i += 1) {
    const rv = r[i] ?? 0;
    const cv = c[i] ?? 0;
    if (rv !== cv) return rv > cv;
  }
  return false;
}

export function relayBaseHttpUrl(relayUrl) {
  if (typeof relayUrl !== "string" || !relayUrl.trim()) return null;
  try {
    const u = new URL(relayUrl.trim());
    const protocol = u.protocol === "wss:" || u.protocol === "https:" ? "https:" : u.protocol === "ws:" || u.protocol === "http:" ? "http:" : null;
    if (!protocol || !u.hostname) return null;
    const port = u.port ? `:${u.port}` : "";
    return `${protocol}//${u.hostname}${port}`;
  } catch {
    return null;
  }
}

function sha256Buffer(buffer) {
  return createHash("sha256").update(buffer).digest("hex");
}

function expandZipWindows(zipPath, destDir) {
  return new Promise((resolve, reject) => {
    const cmd = `$ErrorActionPreference = 'Stop'; Expand-Archive -LiteralPath '${zipPath.replace(/'/g, "''")}' -DestinationPath '${destDir.replace(/'/g, "''")}' -Force`;
    // Windows PowerShell 5 cannot load the Archive module bundled with pwsh 7.
    const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => key.toLowerCase() !== "psmodulepath"));
    execFile(powershell, ["-NoProfile", "-NonInteractive", "-Command", cmd], { env, windowsHide: true, timeout: 30_000 }, (err) => {
      if (err) reject(err);
      else resolve();
    });
  });
}

function atomicCopyFile(sourcePath, targetPath) {
  const staged = `${targetPath}.update-${process.pid}-${Date.now()}.tmp`;
  try {
    copyFileSync(sourcePath, staged);
    renameSync(staged, targetPath);
  } finally {
    if (existsSync(staged)) {
      try { rmSync(staged, { force: true }); } catch {}
    }
  }
}

export function stageMjsModulesFromDir(extractedDir, targetDir) {
  const entries = readdirSync(extractedDir, { withFileTypes: true })
    .filter((ent) => ent.isFile() && ent.name.endsWith(".mjs") && !ent.name.endsWith(".test.mjs"))
    .map((ent) => ent.name);
  if (!entries.includes("bridge.mjs") || !entries.includes("protocol.mjs")) {
    throw new Error("Update archive missing required bridge.mjs or protocol.mjs");
  }
  mkdirSync(targetDir, { recursive: true });
  for (const name of entries) {
    atomicCopyFile(join(extractedDir, name), join(targetDir, name));
  }
  return entries;
}

// Refresh only an existing, opted-in worker. Do not restart a running process.
export function stageWorkerFiles(extractedDir, bridgeDir, directory) {
  if (!directory || !isAbsolute(directory) || !existsSync(join(bridgeDir, "account-switch.enabled"))) return;
  const home = directory + "-worker";
  if (!existsSync(join(home, "Start-CockpitSwitchWorker.ps1"))) return;
  const names = ["cockpit-adapter.mjs", "cockpit-switch-worker.mjs", "Start-CockpitSwitchWorker.ps1"];
  if (names.some(name => !existsSync(join(extractedDir, name)))) throw new Error("Incomplete switch worker update");
  if (existsSync(join(extractedDir, "Start-InstalledCodex.ps1"))) names.push("Start-InstalledCodex.ps1");
  for (const name of names) atomicCopyFile(join(extractedDir, name), join(home, name));
}

export async function checkAndStageBridgeUpdate({
  relayUrl,
  bridgeDir,
  currentVersion = BRIDGE_VERSION,
  fetchImpl = globalThis.fetch,
  extractZip = expandZipWindows,
  logger,
} = {}) {
  const base = relayBaseHttpUrl(relayUrl);
  if (!base?.startsWith("https://") || !bridgeDir || typeof fetchImpl !== "function") return { status: "skipped" };

  const markerPath = join(bridgeDir, ".bridge-update-applied.json");
  let effectiveCurrent = currentVersion;
  try {
    const marker = JSON.parse(readFileSync(markerPath, "utf8"));
    if (typeof marker?.version === "string" && isNewerVersion(marker.version, effectiveCurrent)) {
      effectiveCurrent = marker.version;
    }
  } catch {}

  let meta;
  try {
    const res = await fetchImpl(`${base}/downloads/latest.json`, {
      headers: { Accept: "application/json", "User-Agent": `codex-remote-bridge/${currentVersion}` },
      redirect: "error", signal: AbortSignal.timeout(10_000),
    });
    if (!res.ok) return { status: "http_error", code: res.status };
    meta = await res.json();
  } catch {
    return { status: "network_error" };
  }

  const win = meta?.windows;
  const remoteVersion = typeof win?.version === "string" ? win.version : "";
  const expectedSha = typeof win?.sha256 === "string" ? win.sha256.trim().toLowerCase() : "";
  const downloadUrl = typeof win?.url === "string" && win.url.trim()
    ? win.url.trim()
    : `${base}/downloads/codex-remote-windows.zip`;

  if (!remoteVersion || !isNewerVersion(remoteVersion, effectiveCurrent)) {
    return { status: "up_to_date", version: effectiveCurrent };
  }
  if (!sha256HexPattern.test(expectedSha)) {
    return { status: "missing_sha256" };
  }

  const workDir = mkdtempSync(join(tmpdir(), "codex-bridge-upd-"));
  try {
    const url = new URL(downloadUrl, base);
    if (url.protocol !== "https:" || url.username || url.password) return { status: "unsafe_url" };
    const zipRes = await fetchImpl(url.href, {
      headers: { "User-Agent": `codex-remote-bridge/${currentVersion}` },
      signal: AbortSignal.timeout(30_000),
    });
    if (!zipRes.ok) return { status: "download_failed", code: zipRes.status };
    const buf = Buffer.from(await zipRes.arrayBuffer());
    const actualSha = sha256Buffer(buf);
    if (actualSha !== expectedSha) {
      logger?.recordBridge?.("bridge_update_sha_mismatch");
      return { status: "sha_mismatch", expectedSha, actualSha };
    }
    const zipPath = join(workDir, "update.zip");
    const extractDir = join(workDir, "extracted");
    writeFileSync(zipPath, buf);
    mkdirSync(extractDir, { recursive: true });
    await extractZip(zipPath, extractDir);
    // Preflight all files before replacing the first module. The bootstrap
    // process can continue using its already loaded version until restart.
    const modules = readdirSync(bridgeDir).filter(name => name.endsWith(".mjs") && !name.endsWith(".test.mjs"));
    const directory = process.platform === "win32" ? resolveCockpitSwitchDirectory() : undefined;
    const worker = directory && existsSync(join(bridgeDir, "account-switch.enabled")) &&
      existsSync(join(directory + "-worker", "Start-CockpitSwitchWorker.ps1"));
    const required = [...modules, ...(worker ? ["cockpit-adapter.mjs", "cockpit-switch-worker.mjs", "Start-CockpitSwitchWorker.ps1", "Start-InstalledCodex.ps1"] : [])];
    const files = new Set(readdirSync(extractDir, { withFileTypes: true }).filter(entry => entry.isFile()).map(entry => entry.name));
    if (required.some(name => !files.has(name))) return { status: "incomplete_package" };
    const updatedFiles = stageMjsModulesFromDir(extractDir, bridgeDir);
    // Keep launcher removal consistent with its registration on JS-only upgrades.
    for (const file of ["environment.ps1", "uninstall.ps1"]) {
      if (files.has(file) && existsSync(join(bridgeDir, file))) atomicCopyFile(join(extractDir, file), join(bridgeDir, file));
    }
    if (worker) stageWorkerFiles(extractDir, bridgeDir, directory);
    writeFileSync(
      markerPath,
      JSON.stringify({ version: remoteVersion, appliedAt: new Date().toISOString(), files: updatedFiles.length }) + "\n",
      "utf8",
    );
    logger?.recordBridge?.("bridge_update_staged");
    return { status: "staged", version: remoteVersion, files: updatedFiles };
  } catch (error) {
    return { status: "error", message: error?.message ?? "update failed" };
  } finally {
    try { rmSync(workDir, { recursive: true, force: true }); } catch {}
  }
}

export function scheduleBridgeAutoUpdate({ relayUrl, bridgeDir, logger, initialDelayMs = 45_000, intervalMs = 24 * 60 * 60_000 } = {}) {
  if (!relayBaseHttpUrl(relayUrl) || !bridgeDir) return () => {};
  let stopped = false;
  const run = () => {
    if (stopped) return;
    void checkAndStageBridgeUpdate({ relayUrl, bridgeDir, logger }).catch(() => {});
  };
  const firstTimer = setTimeout(run, initialDelayMs);
  firstTimer.unref?.();
  const periodicTimer = setInterval(run, intervalMs);
  periodicTimer.unref?.();
  return () => {
    stopped = true;
    clearTimeout(firstTimer);
    clearInterval(periodicTimer);
  };
}
