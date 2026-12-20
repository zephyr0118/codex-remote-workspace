import { spawn } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { existsSync } from "node:fs";
import { link, mkdir, open, rename, unlink } from "node:fs/promises";
import { createServer } from "node:net";
import path from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { createCockpitAdapter } from "./cockpit-adapter.mjs";

const protocolVersion = 1;
const desktopLauncher = fileURLToPath(new URL("./Start-InstalledCodex.ps1", import.meta.url));
const requestIdPattern = /^[A-Za-z0-9][A-Za-z0-9_-]{0,95}$/u;
const sourceIdPattern = /^[A-Za-z0-9][A-Za-z0-9._@+-]{0,159}$/u;
const knownFailures = new Set(["COCKPIT_ACCOUNT_MISSING", "COCKPIT_AUTH_REQUIRED", "COCKPIT_BUSY",
  "COCKPIT_CLI_UNAVAILABLE", "COCKPIT_VERSION", "COCKPIT_UNAVAILABLE"]);
const switchStates = new Set(["queued", "applying", "credentials_applied", "activation_requested", "failed",
  "uncertain", "succeeded"]);

function fail(code, message) {
  return Object.assign(new Error(message), { code });
}

export function resolveCockpitSwitchDirectory(env = process.env) {
  if (env.CODEX_REMOTE_COCKPIT_QUEUE) {
    return path.isAbsolute(env.CODEX_REMOTE_COCKPIT_QUEUE) ? env.CODEX_REMOTE_COCKPIT_QUEUE : null;
  }
  return env.USERPROFILE && path.isAbsolute(env.USERPROFILE)
    ? path.join(env.USERPROFILE, ".codex-remote-workspace", "cockpit-switch") : null;
}

function validateRequestId(requestId) {
  if (typeof requestId !== "string" || !requestIdPattern.test(requestId)) {
    throw fail("COCKPIT_REQUEST_INVALID", "切换请求标识无效。");
  }
}

function queueFiles(directory) {
  if (typeof directory !== "string" || !path.isAbsolute(directory)) {
    throw fail("COCKPIT_WORKER_UNAVAILABLE", "这台电脑的 Cockpit 本地切换组件尚未配置。");
  }
  directory = path.resolve(directory);
  return { directory, active: path.join(directory, "active.json"), heartbeat: path.join(directory, "worker.json"),
    receipt: (id) => {
      validateRequestId(id);
      return path.join(directory, `request-${id}.json`);
    } };
}

async function readJson(filename) {
  try {
    const file = await open(filename, "r");
    try {
      if ((await file.stat()).size > 4096) throw new Error("Oversized local switch state");
      return JSON.parse(await file.readFile("utf8"));
    } finally {
      await file.close();
    }
  } catch (error) {
    if (error.code === "ENOENT") return null;
    throw fail("COCKPIT_SWITCH_UNCERTAIN", "本机切换记录无法读取，请先核实 Codex 的账号。");
  }
}

async function remove(filename) {
  try { await unlink(filename); }
  catch (error) { if (error.code !== "ENOENT") throw error; }
}

async function saveJson(filename, value, exclusive = false) {
  const temporary = `${filename}.${randomUUID()}.tmp`;
  try {
    const file = await open(temporary, "wx", 0o600);
    try {
      await file.writeFile(JSON.stringify(value), "utf8");
      await file.sync();
    } finally {
      await file.close();
    }
    if (exclusive) await link(temporary, filename);
    else await rename(temporary, filename);
  } finally {
    await remove(temporary);
  }
}

function validReceipt(value, requestId) {
  return value && value.version === protocolVersion && value.requestId === requestId &&
    typeof value.sourceId === "string" && sourceIdPattern.test(value.sourceId) && switchStates.has(value.state);
}

function makeReceipt(request, state, code) {
  return { version: protocolVersion, requestId: request.requestId, sourceId: request.sourceId, state,
    ...(code ? { code } : {}), updatedAt: Date.now() };
}

async function getReceipt(files, requestId) {
  const receipt = await readJson(files.receipt(requestId));
  if (receipt) {
    if (validReceipt(receipt, requestId)) return receipt;
    throw fail("COCKPIT_SWITCH_UNCERTAIN", "本机切换记录格式无法识别。");
  }
  const active = await readJson(files.active);
  return validReceipt(active, requestId) ? active : null;
}

async function releaseActive(files, requestId) {
  const current = await readJson(files.active);
  if (current?.requestId === requestId) await remove(files.active);
}

export function createCockpitSwitchQueue({ directory = resolveCockpitSwitchDirectory() } = {}) {
  async function health() {
    if (!directory) return "WORKER_OFFLINE";
    try {
      const registration = await readJson(queueFiles(directory).heartbeat);
      const age = Date.now() - registration?.updatedAt;
      if (!registration || !Number.isSafeInteger(registration.updatedAt) || !Number.isSafeInteger(registration.pid) ||
          registration.pid <= 1 || age < 0 || age > 8_000) return "WORKER_OFFLINE";
      if (registration.version !== protocolVersion) return "WORKER_VERSION";
      try { process.kill(registration.pid, 0); } catch { return "WORKER_OFFLINE"; }
      if (registration.ready === true) return "READY";
      return ["WORKER_OFFLINE", "WORKER_STARTING", "CLI_MISSING", "COCKPIT_VERSION", "QUEUE_ERROR"].includes(registration.reason)
        ? registration.reason : "COCKPIT_UNAVAILABLE";
    } catch {
      return "QUEUE_ERROR";
    }
  }

  const ready = async () => await health() === "READY";

  return {
    async health() {
      const status = await health();
      if (status !== "READY") return status;
      try {
        const active = await readJson(queueFiles(directory).active);
        if (!active) return status;
        if (!validReceipt(active, active.requestId) || !requestIdPattern.test(active.requestId)) return "QUEUE_ERROR";
        const receipt = await getReceipt(queueFiles(directory), active.requestId);
        return receipt?.state === "uncertain" ? "QUEUE_UNCERTAIN" : "QUEUE_BUSY";
      } catch { return "QUEUE_ERROR"; }
    },
    ready,
    async enqueue({ requestId, sourceId }) {
      validateRequestId(requestId);
      if (typeof sourceId !== "string" || !sourceIdPattern.test(sourceId)) {
        throw fail("COCKPIT_REQUEST_INVALID", "Cockpit 账号标识无效。");
      }
      const files = queueFiles(directory);
      const previous = await getReceipt(files, requestId);
      if (previous) {
        if (previous.sourceId !== sourceId) throw fail("COCKPIT_REQUEST_CONFLICT", "该切换请求已绑定另一账号。");
        return previous;
      }
      if (!await ready()) throw fail("COCKPIT_WORKER_UNAVAILABLE", "这台电脑的 Cockpit 本地切换组件未就绪。");
      const job = makeReceipt({ requestId, sourceId }, "queued");
      try {
        await saveJson(files.active, job, true);
        return job;
      } catch (error) {
        if (error.code !== "EEXIST") throw error;
        const existing = await getReceipt(files, requestId);
        if (existing?.sourceId === sourceId) return existing;
        if (existing) throw fail("COCKPIT_REQUEST_CONFLICT", "该切换请求已绑定另一账号。");
        throw fail("COCKPIT_BUSY", "这台电脑有一条切换请求等待确认。");
      }
    },
    async read(requestId) {
      return getReceipt(queueFiles(directory), requestId);
    },
    async complete(requestId) {
      // This method belongs to the local bridge after it verifies account/read.
      const files = queueFiles(directory);
      const receipt = await getReceipt(files, requestId);
      if (receipt?.state === "succeeded") return receipt;
      if (!["activation_requested", "uncertain"].includes(receipt?.state)) {
        throw fail("COCKPIT_SWITCH_UNCERTAIN", "该凭据切换尚未完成。");
      }
      const completed = makeReceipt(receipt, "succeeded");
      await saveJson(files.receipt(requestId), completed);
      await releaseActive(files, requestId);
      return completed;
    },
    async rejectVerification(requestId) {
      const files = queueFiles(directory);
      const receipt = await getReceipt(files, requestId);
      if (receipt?.state === "failed" && receipt.code === "COCKPIT_IDENTITY_MISMATCH") return receipt;
      // A desktop identity check can release an already finished activation.
      // Applying and uncertain outcomes might still be changing local credentials.
      if (receipt?.state !== "activation_requested") {
        throw fail("COCKPIT_SWITCH_UNCERTAIN", "本机切换仍需核对，未释放切换请求。");
      }
      const failed = makeReceipt(receipt, "failed", "COCKPIT_IDENTITY_MISMATCH");
      await saveJson(files.receipt(requestId), failed);
      await releaseActive(files, requestId);
      return failed;
    },
  };
}

export function activateOfficialCodex({ env = process.env, platform = process.platform } = {}) {
  if (platform !== "win32" || !env.SystemRoot || !path.isAbsolute(env.SystemRoot)) {
    return Promise.reject(fail("COCKPIT_ACTIVATION_UNAVAILABLE", "无法请求 Windows 打开 Codex。"));
  }
  return new Promise((resolve, reject) => {
    const powershell = path.join(env.SystemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
    const child = spawn(powershell, ["-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", desktopLauncher],
      { windowsHide: true, shell: false, stdio: "ignore", timeout: 20_000 });
    child.once("error", () => reject(fail("COCKPIT_ACTIVATION_UNAVAILABLE", "Windows 未能打开 Codex。")));
    child.once("close", (code) => code === 0 ? resolve()
      : reject(fail("COCKPIT_ACTIVATION_UNAVAILABLE", "Windows 未能打开 Codex。")));
  });
}

// The production supervisor holds an exclusive OS pipe while processing this queue.
export async function processCockpitSwitch({ directory, adapter, activate = activateOfficialCodex, startedAt = 0 }) {
  const files = queueFiles(directory);
  const request = await readJson(files.active);
  if (!request) return null;
  if (!validReceipt(request, request.requestId) || request.state !== "queued") {
    throw fail("COCKPIT_SWITCH_UNCERTAIN", "无法识别当前本机切换请求。");
  }
  const filename = files.receipt(request.requestId);
  async function finish(state, code) {
    const receipt = makeReceipt(request, state, code);
    await saveJson(filename, receipt);
    if (state === "failed") await releaseActive(files, request.requestId);
    return receipt;
  }
  const prior = await getReceipt(files, request.requestId);
  if (prior.state === "applying") return finish("uncertain", "COCKPIT_INTERRUPTED");
  if (prior.state === "failed" || prior.state === "succeeded") {
    await releaseActive(files, request.requestId);
    return prior;
  }
  if (prior.state === "queued") {
    // A new worker cannot reuse the old desktop's identity and idle checks.
    const age = Date.now() - request.updatedAt;
    if (prior.sourceId !== request.sourceId || !Number.isSafeInteger(request.updatedAt) ||
        request.updatedAt <= startedAt || age < 0 || age > 8_000) return finish("failed", "COCKPIT_NOT_SENT");
    await saveJson(filename, makeReceipt(request, "applying"), true);
    try {
      const result = await adapter.switchAccount(request.sourceId);
      if (!result?.applied) return finish("uncertain", "COCKPIT_SWITCH_UNCERTAIN");
    } catch (error) {
      return knownFailures.has(error?.code) ? finish("failed", error.code)
        : finish("uncertain", "COCKPIT_SWITCH_UNCERTAIN");
    }
    await saveJson(filename, makeReceipt(request, "credentials_applied"));
  } else if (prior.state === "credentials_applied" && startedAt > 0) {
    return finish("uncertain", "COCKPIT_INTERRUPTED");
  } else if (prior.state !== "credentials_applied") {
    return prior;
  }
  try {
    await activate();
  } catch {
    return finish("uncertain", "COCKPIT_ACTIVATION_UNAVAILABLE");
  }
  return finish("activation_requested");
}

async function ownSupervisor(directory) {
  const name = createHash("sha256").update(directory.toLowerCase()).digest("hex").slice(0, 32);
  const server = createServer((client) => client.destroy());
  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(`\\\\.\\pipe\\CodexRemoteCockpit-${name}`, () => resolve(server));
  });
}

export async function serveCockpitSwitchWorker({ directory = resolveCockpitSwitchDirectory(),
  adapter = createCockpitAdapter(), signal, marker } = {}) {
  if (process.platform !== "win32") throw fail("COCKPIT_WORKER_UNAVAILABLE", "本机切换组件仅支持 Windows。");
  const files = queueFiles(directory);
  const owner = await ownSupervisor(files.directory);
  const startedAt = Date.now();
  let reason = "WORKER_STARTING";
  let lastCheck = 0;
  let writing = Promise.resolve();
  function heartbeat() {
    writing = writing.catch(() => {}).then(() => saveJson(files.heartbeat, {
      version: protocolVersion, pid: process.pid, ready: !reason, reason, updatedAt: Date.now(),
    }));
    return writing;
  }
  let interval;
  try {
    await mkdir(files.directory, { recursive: true, mode: 0o700 });
    await heartbeat();
    interval = setInterval(() => heartbeat().catch(() => {}), 2_000);
    while (!signal?.aborted && (!marker || existsSync(marker))) {
      if (Date.now() < lastCheck || Date.now() - lastCheck > (reason ? 5_000 : 15_000)) {
        try { await adapter.list(); reason = undefined; }
        catch (error) {
          reason = error?.code === "COCKPIT_CLI_UNAVAILABLE" ? "CLI_MISSING"
            : error?.code === "COCKPIT_VERSION" ? "COCKPIT_VERSION" : "COCKPIT_UNAVAILABLE";
        }
        lastCheck = Date.now();
        await heartbeat();
      }
      if (signal?.aborted || marker && !existsSync(marker)) break;
      await processCockpitSwitch({ directory: files.directory, adapter, startedAt }).catch(() => { reason = "QUEUE_ERROR"; });
      try { await sleep(500, undefined, { signal }); }
      catch (error) { if (error.name !== "AbortError") throw error; }
    }
  } finally {
    clearInterval(interval);
    reason = "WORKER_OFFLINE";
    await heartbeat().catch(() => {});
    owner.close();
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  if (process.argv[2] !== "--supervise") {
    process.exitCode = 2;
  } else {
    const controller = new AbortController();
    process.once("SIGINT", () => controller.abort());
    process.once("SIGTERM", () => controller.abort());
    serveCockpitSwitchWorker({ signal: controller.signal, marker: process.env.CODEX_REMOTE_WORKER_MARKER }).catch(() => { process.exitCode = 1; });
  }
}
