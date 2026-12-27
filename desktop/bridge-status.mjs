import { randomUUID } from "node:crypto";
import { mkdir, rename, rm, writeFile } from "node:fs/promises";
import { freemem, totalmem } from "node:os";
import { dirname, isAbsolute } from "node:path";

const connectionPhases = new Set(["connecting", "ready", "offline"]);
const safeCode = (code) => Number.isInteger(code) && code >= 1000 && code <= 4999;

export function hostHealthSnapshot() {
  const total = totalmem();
  const free = freemem();
  const memUsedPct = total > 0 ? Math.round(((total - free) / total) * 100) : 0;
  const freeMemMb = Math.round(free / (1024 * 1024));
  return { memUsedPct, freeMemMb, overloaded: memUsedPct >= 90 || freeMemMb < 512 };
}

export function statusSnapshot({ routes = [], executable, pid, childPid, bridgeMode, bridgeVersion, now = Date.now(), running = true, failure }) {
  const connections = routes.map(({ kind, phase, phoneCount, lastHeartbeat, retryAt, code }) => ({
    kind: kind === "fallback" ? "fallback" : "primary",
    phase: running && connectionPhases.has(phase) ? phase : "offline",
    phoneCount: running && phase === "ready" && Number.isInteger(phoneCount) && phoneCount >= 0 && phoneCount <= 4 ? phoneCount : 0,
    lastHeartbeat: Number.isSafeInteger(lastHeartbeat) && lastHeartbeat > 0 && lastHeartbeat <= now
      ? new Date(lastHeartbeat).toISOString() : null,
    retryAt: running && phase === "offline" && Number.isSafeInteger(retryAt) && retryAt > 0 && retryAt <= now + 9_000
      ? new Date(retryAt).toISOString() : null,
    code: safeCode(code) ? code : null,
  }));
  const ready = connections.some(({ phase }) => phase === "ready");
  const count = connections.reduce((total, route) => total + route.phoneCount, 0);
  const latest = connections.map((route) => route.lastHeartbeat).filter(Boolean).sort().at(-1) ?? null;
  const error = connections.find(({ phase, code }) => phase === "offline" && code && code !== 1000);
  return {
    version: 1, updatedAt: new Date(now).toISOString(), running,
    bridgeMode: bridgeMode === "sidecar" || bridgeMode === "stdio" ? bridgeMode : null,
    bridgeVersion: typeof bridgeVersion === "string" && /^\d{1,4}\.\d{1,4}\.\d{1,4}$/u.test(bridgeVersion) ? bridgeVersion : null,
    relay: ready ? "online" : connections.some(({ phase }) => phase === "connecting") ? "connecting" : "offline",
    phoneOnline: count > 0,
    phoneCount: count,
    executable: typeof executable === "string" && isAbsolute(executable) && /\.exe$/iu.test(executable) &&
      !/[\u0000-\u001f]/u.test(executable) ? executable : null,
    pid: Number.isInteger(pid) && pid > 0 ? pid : null,
    childPid: Number.isInteger(childPid) && childPid > 0 ? childPid : null,
    lastHeartbeat: latest,
    lastError: failure === "CONFIGURATION" ? "Configuration rejected" : error ? "WebSocket " + error.code : null,
    hostHealth: hostHealthSnapshot(),
    routes: connections,
  };
}

export function createBridgeStatusWriter(path, identity) {
  if (!isAbsolute(path)) throw new Error("Bridge status path must be absolute");
  let writing = Promise.resolve();
  return (routes, running = true, failure) => {
    const payload = statusSnapshot({ ...identity, routes, running, failure });
    writing = writing.then(async () => {
      await mkdir(dirname(path), { recursive: true, mode: 0o700 });
      const staged = path + "." + randomUUID() + ".tmp";
      try {
        await writeFile(staged, JSON.stringify(payload) + "\n", { flag: "wx", mode: 0o600 });
        await rename(staged, path);
      } finally {
        await rm(staged, { force: true });
      }
    }).catch(() => {
      // Sharing violations and a missing status directory must not block RPC.
    });
    return writing;
  };
}
