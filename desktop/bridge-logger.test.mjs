import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { mkdir, mkdtemp, readFile, rm, stat, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import test from "node:test";
import { createBridgeLogger } from "./bridge-logger.mjs";
import { connectRelay } from "./protocol.mjs";

const key = Buffer.alloc(32, 52).toString("base64");
const token = "sensitive-fixture-role-token-123456789";
const secret = "A message or arbitrary code which must never enter diagnostic output";

async function fixture(t) {
  const folder = await mkdtemp(join(tmpdir(), "codex-bridge-log-test-"));
  t.after(() => rm(folder, { recursive: true, force: true }));
  return folder;
}

test("bridge diagnostics only persist typed metadata", async (t) => {
  const file = join(await fixture(t), "bridge.log");
  const logger = createBridgeLogger({ file });
  logger.recordBridge("bridge_enabled");
  logger.recordBridge(secret);
  logger.recordRelay({ phase: "connecting", reconnects: 0, token });
  logger.recordRelay({ phase: "closed", reconnects: 1, code: 1006, detail: secret });
  logger.recordRpc({ method: "remote/fs/list", durationMs: 22.9, ok: true, key, params: { text: secret }, sealed: secret });
  logger.recordRpc({ method: secret, durationMs: 5, ok: false, code: token, error: secret });
  logger.recordRpc({ method: "thread/list", durationMs: 25_000, ok: false, code: "TIMEOUT" });
  logger.recordNativeTurn({ serviceTier: "priority", accepted: true, text: secret });
  logger.recordNativeTurn({ serviceTier: secret, accepted: true });
  await logger.flush();
  const text = await readFile(file, "utf8");
  for (const sample of [key, token, secret, "sealed", "params", "detail"]) assert.ok(!text.includes(sample));
  const lines = text.trim().split("\n").map((line) => JSON.parse(line));
  assert.equal(lines.length, 7);
  const [, connecting, offline, listing, refused, timeout, nativeTurn] = lines;
  assert.equal(connecting.event, "relay_connecting");
  assert.equal(offline.reconnects, 1);
  assert.equal(offline.code, 1006);
  assert.equal(listing.method, "remote/fs/list");
  assert.equal(listing.durationMs, 23);
  assert.equal(refused.method, "unknown");
  assert.equal(refused.code, "RPC_ERROR");
  assert.equal(timeout.code, "TIMEOUT");
  assert.deepEqual(nativeTurn, { time: nativeTurn.time, event: "native_turn", serviceTier: "priority", accepted: true });
});

test("bridge diagnostics rotate the complete records that precede the current file", async (t) => {
  const file = join(await fixture(t), "bridge.log");
  const maxBytes = 180;
  const logger = createBridgeLogger({ file, maxBytes });
  for (let i = 0; i <= 4; i += 1) {
    logger.recordRelay({ phase: "connecting", reconnects: i });
    await logger.flush();
  }
  assert.ok((await stat(file)).size <= maxBytes);
  assert.ok((await stat(`${file}.1`)).size <= maxBytes);
  const last = JSON.parse((await readFile(file, "utf8")).trim().split("\n").at(-1));
  const previous = JSON.parse((await readFile(`${file}.1`, "utf8")).trim().split("\n").at(-1));
  assert.equal(last.reconnects, 4);
  assert.equal(previous.reconnects, 3);
});

test("desktop relay observer counts reconnects separately from phone presence", async (t) => {
  const original = globalThis.WebSocket;
  const sockets = [];
  class FixtureSocket extends EventTarget {
    constructor() { super(); sockets.push(this); }
    close() {}
    message(value) { this.dispatchEvent(Object.assign(new Event("message"), { data: JSON.stringify(value) })); }
  }
  globalThis.WebSocket = FixtureSocket;
  t.after(() => { globalThis.WebSocket = original; });

  const observed = [];
  const presence = [];
  let next;
  const secondAttempt = new Promise((resolve) => { next = resolve; });
  const link = connectRelay({ relayUrl: "wss://example.invalid", token, key }, () => {}, (online) => presence.push(online), (state) => {
    observed.push(state);
    if (state.phase === "connecting" && state.reconnects === 1) next();
  });
  t.after(() => link.close());
  sockets[0].message({ type: "ready", heartbeat: true });
  sockets[0].message({ type: "peer", online: true });
  sockets[0].dispatchEvent(Object.assign(new Event("close"), { code: 1006 }));
  const timeout = setTimeout(() => next(), 1_500);
  await secondAttempt;
  clearTimeout(timeout);
  assert.deepEqual(presence, [true, false]);
  assert.deepEqual(observed.map(({ phase, reconnects }) => [phase, reconnects]),
    [["connecting", 0], ["ready", 0], ["closed", 0], ["connecting", 1]]);
  assert.equal(observed[2].code, 1006);
});

test("Windows diagnostics validate an isolated pairing and redact the log tail", { skip: process.platform !== "win32" }, async (t) => {
  const folder = await fixture(t);
  const profile = join(folder, "profile");
  const logs = join(folder, "logs");
  await mkdir(profile);
  await mkdir(logs);
  const asked = [];
  const server = createServer((request, response) => {
    asked.push({ path: request.url, auth: request.headers.authorization });
    response.writeHead(200, { "Content-Type": "text/plain; charset=utf-8" });
    response.end("ok\n");
  });
  await new Promise((resolve, reject) => { server.once("error", reject); server.listen(0, "127.0.0.1", resolve); });
  t.after(() => new Promise((resolve) => server.close(resolve)));

  const config = join(profile, "desktop-pairing.json");
  await writeFile(config, JSON.stringify({ relayUrl: `ws://127.0.0.1:${server.address().port}/v1/desktop`, token, key }));
  await writeFile(join(profile, "desktop-owner.lock"), String(process.pid));
  await writeFile(join(logs, "bridge.log"), [
    JSON.stringify({ time: "2026-11-27T17:01:00.000Z", event: "rpc", method: "thread/list/SensitiveMethod", durationMs: 12, ok: false,
      code: token, say: secret, key }),
    secret,
    JSON.stringify({ time: "2026-11-27T17:01:00.100Z", event: "relay_online", reconnects: 1 }),
  ].join("\n"));

  const script = fileURLToPath(new URL("../scripts/Check-Status.ps1", import.meta.url));
  const powershell = join(process.env.SystemRoot ?? "C:\\Windows", "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
  // Exercise the diagnostic output without waiting for the runner's installed-app inventory.
  const { stdout } = await promisify(execFile)(powershell, ["-NoProfile", "-NonInteractive", "-File", script,
    "-ConfigPath", config, "-LogDirectory", logs], {
    env: { ...process.env, CODEX_REMOTE_OFFICIAL_PATH: join(folder, "missing-codex.exe") },
    windowsHide: true,
    timeout: 30_000,
  });
  assert.match(stdout, /Pairing file\s+valid/u);
  assert.match(stdout, /Relay \/healthz\s+healthy/u);
  assert.match(stdout, /Bridge owner\s+running \(Node PID /u);
  assert.match(stdout, /Codex executable\s+configured executable invalid/u);
  assert.match(stdout, /"method":"unknown"/u);
  assert.match(stdout, /"event":"relay_online","reconnects":1/u);
  for (const sample of [key, token, secret, "SensitiveMethod"]) assert.ok(!stdout.includes(sample));
  assert.deepEqual(asked, [{ path: "/healthz", auth: undefined }]);
});
