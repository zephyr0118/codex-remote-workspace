import { appendFile, mkdir, rename, rm, stat } from "node:fs/promises";
import { dirname, join } from "node:path";
import { methods } from "./operations.mjs";
import { projectFileMethods, workspaceList, workspaceProject } from "./workspace.mjs";

const fileLimit = 2 * 1024 * 1024;
const methodsAllowed = new Set([
  ...methods, ...projectFileMethods, workspaceList, workspaceProject, "thread/resume", "remote/operation/status",
]);
const phaseNames = { connecting: "relay_connecting", ready: "relay_online", closed: "relay_offline" };
const bridgeEvents = new Set(["bridge_enabled", "bridge_enable_failed", "bridge_closed", "peer_online", "peer_offline"]);
const serviceTiers = new Set(["default", "priority", "fast"]);
const errorCodes = new Set(["TIMEOUT", "RPC_ERROR", "RELAY_SEND_FAILED", "BRIDGE_CLOSED", "REQUEST_FAILED", "UNAVAILABLE"]);
const integerIn = (value, min, max) => Number.isInteger(value) && value >= min && value <= max;

export const diagnosticMethod = (method) => methodsAllowed.has(method) ? method : "unknown";

function diagnosticCode(value) {
  if (integerIn(value, -99_999, 99_999) || errorCodes.has(value)) return value;
  return "RPC_ERROR";
}

export function createBridgeLogger({ file, maxBytes = fileLimit } = {}) {
  const path = file ?? (process.env.LOCALAPPDATA && join(process.env.LOCALAPPDATA, "CodexRemotePairing", "bridge.log"));
  const bufferLimit = Math.min(maxBytes, 64 * 1024);
  let pending = [];
  let pendingBytes = 0;
  let timer;
  let writing;

  function schedule() {
    if (!pending.length || writing || timer) return;
    timer = setTimeout(flush, 100);
    timer.unref();
  }

  function record(event, metadata) {
    if (!path) return;
    const line = JSON.stringify({ time: new Date().toISOString(), event, ...metadata }) + "\n";
    const bytes = Buffer.byteLength(line);
    if (bytes > bufferLimit - pendingBytes) return;
    pending.push(line);
    pendingBytes += bytes;
    schedule();
  }

  async function append(batch) {
    await mkdir(dirname(path), { recursive: true, mode: 0o700 });
    let length = 0;
    try { length = (await stat(path)).size; }
    catch (error) { if (error.code !== "ENOENT") throw error; }
    if (length + Buffer.byteLength(batch) > maxBytes) {
      await rm(`${path}.1`, { force: true });
      await rename(path, `${path}.1`);
    }
    await appendFile(path, batch, { mode: 0o600 });
  }

  function flush() {
    clearTimeout(timer);
    timer = undefined;
    if (writing) return writing.then(flush);
    if (!pending.length) return Promise.resolve();
    const batch = pending.join("");
    pending = [];
    pendingBytes = 0;
    writing = append(batch).catch(() => {}).finally(() => {
      writing = undefined;
      schedule();
    });
    return writing;
  }

  return {
    recordBridge(event) {
      if (bridgeEvents.has(event)) record(event);
    },
    recordRelay({ phase, reconnects, code } = {}) {
      if (!Object.hasOwn(phaseNames, phase)) return;
      record(phaseNames[phase], {
        ...(integerIn(reconnects, 0, Number.MAX_SAFE_INTEGER) ? { reconnects } : {}),
        ...(integerIn(code, 1000, 4999) ? { code } : {}),
      });
    },
    recordRpc({ method, durationMs, ok, code } = {}) {
      if (!Number.isFinite(durationMs) || durationMs < 0 || typeof ok !== "boolean") return;
      record("rpc", {
        method: diagnosticMethod(method),
        durationMs: Math.min(Math.round(durationMs), 86_400_000),
        ok,
        ...(ok ? {} : { code: diagnosticCode(code) }),
      });
    },
    recordNativeTurn({ serviceTier, accepted } = {}) {
      if (serviceTiers.has(serviceTier) && typeof accepted === "boolean") record("native_turn", { serviceTier, accepted });
    },
    flush,
  };
}
