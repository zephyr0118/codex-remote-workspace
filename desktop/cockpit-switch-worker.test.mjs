import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, readdir, rmdir, unlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import test from "node:test";
import { createCockpitSwitchQueue, processCockpitSwitch, resolveCockpitSwitchDirectory } from "./cockpit-switch-worker.mjs";

const sourceId = "codex_test";
const request = { requestId: "switch-1", sourceId };

async function setup(t) {
  const directory = await mkdtemp(path.join(tmpdir(), "codex-switch-worker-test-"));
  t.after(async () => {
    for (const filename of await readdir(directory)) await unlink(path.join(directory, filename));
    await rmdir(directory);
  });
  return { directory, queue: createCockpitSwitchQueue({ directory }) };
}

async function heartbeat(directory, data = {}) {
  await writeFile(path.join(directory, "worker.json"), JSON.stringify({
    version: 1, pid: process.pid, ready: true, updatedAt: Date.now(), ...data,
  }));
}

test("requires a recent compatible local supervisor before scheduling a switch", async (t) => {
  const { directory, queue } = await setup(t);
  const userHome = path.join(directory, "profile");
  assert.equal(resolveCockpitSwitchDirectory({ USERPROFILE: userHome }),
    path.join(userHome, ".codex-remote-workspace", "cockpit-switch"));
  assert.equal(await queue.ready(), false);
  await assert.rejects(queue.enqueue(request), { code: "COCKPIT_WORKER_UNAVAILABLE" });
  await heartbeat(directory, { ready: "false" });
  assert.equal(await queue.ready(), false);
  await heartbeat(directory, { updatedAt: Date.now() - 15_000 });
  assert.equal(await queue.ready(), false);
  await heartbeat(directory);
  assert.equal(await queue.ready(), true);
  await assert.rejects(queue.enqueue({ requestId: "../bad", sourceId }), { code: "COCKPIT_REQUEST_INVALID" });
});

test("retains a switch across bridge instances and waits for a verified native account", async (t) => {
  const { directory, queue } = await setup(t);
  await heartbeat(directory);
  const queued = await queue.enqueue(request);
  assert.equal(queued.state, "queued");
  assert.deepEqual(await queue.enqueue(request), queued);
  await assert.rejects(queue.enqueue({ ...request, sourceId: "other" }), { code: "COCKPIT_REQUEST_CONFLICT" });
  await assert.rejects(queue.enqueue({ ...request, requestId: "switch-2" }), { code: "COCKPIT_BUSY" });
  await assert.rejects(queue.complete(request.requestId), { code: "COCKPIT_SWITCH_UNCERTAIN" });

  const stages = [];
  const worker = {
    directory,
    adapter: { switchAccount: async (id) => {
      assert.equal(id, sourceId);
      stages.push((await queue.read(request.requestId)).state);
      return { applied: true, requiresRestart: true };
    } },
    activate: async () => {
      stages.push((await queue.read(request.requestId)).state);
    },
  };
  assert.equal((await processCockpitSwitch(worker)).state, "activation_requested");
  assert.equal((await processCockpitSwitch(worker)).state, "activation_requested");
  assert.deepEqual(stages, ["applying", "credentials_applied"]);
  const replacementBridge = createCockpitSwitchQueue({ directory });
  assert.equal((await replacementBridge.read(request.requestId)).state, "activation_requested");
  assert.equal((await replacementBridge.complete(request.requestId)).state, "succeeded");
  assert.equal((await queue.read(request.requestId)).state, "succeeded");
  assert.equal((await queue.enqueue({ ...request, requestId: "switch-2" })).state, "queued");
});

test("keeps request journals isolated and refuses to replay a previously interrupted write", async (t) => {
  const left = await setup(t);
  const right = await setup(t);
  await heartbeat(left.directory);
  await heartbeat(right.directory);
  const queued = await left.queue.enqueue(request);
  assert.equal(await right.queue.read(request.requestId), null);
  await right.queue.enqueue({ ...request, sourceId: "codex_other" });
  await writeFile(path.join(left.directory, "request-switch-1.json"), JSON.stringify({ ...queued, state: "applying" }));
  const forbidden = async () => assert.fail("Interrupted mutations may not run twice");
  const result = await processCockpitSwitch({ directory: left.directory, adapter: { switchAccount: forbidden }, activate: forbidden });
  assert.equal(result.state, "uncertain");
  assert.equal(result.code, "COCKPIT_INTERRUPTED");
  assert.equal((await right.queue.read(request.requestId)).sourceId, "codex_other");
  await assert.rejects(left.queue.rejectVerification(request.requestId), { code: "COCKPIT_SWITCH_UNCERTAIN" });
  await assert.rejects(left.queue.enqueue({ ...request, requestId: "switch-2" }), { code: "COCKPIT_BUSY" });
});

test("a completed activation with a verified identity mismatch releases the next manual request", async (t) => {
  const { directory, queue } = await setup(t);
  await heartbeat(directory);
  await queue.enqueue(request);
  await assert.rejects(queue.rejectVerification(request.requestId), { code: "COCKPIT_SWITCH_UNCERTAIN" });
  const activation = await processCockpitSwitch({ directory,
    adapter: { switchAccount: async () => ({ applied: true }) }, activate: async () => {} });
  assert.equal(activation.state, "activation_requested");
  const result = await queue.rejectVerification(request.requestId);
  assert.equal(result.state, "failed");
  assert.equal(result.code, "COCKPIT_IDENTITY_MISMATCH");
  assert.deepEqual(await queue.rejectVerification(request.requestId), result);
  assert.equal((await queue.enqueue({ ...request, requestId: "switch-2" })).state, "queued");
});

test("returns a defined failure for a missing target and permits another manual request", async (t) => {
  const { directory, queue } = await setup(t);
  await heartbeat(directory);
  await queue.enqueue(request);
  const result = await processCockpitSwitch({ directory,
    adapter: { switchAccount: async () => {
      throw Object.assign(new Error("never expose provider detail"), { code: "COCKPIT_ACCOUNT_MISSING" });
    } },
    activate: async () => assert.fail("A rejected switch may not open Codex"),
  });
  assert.equal(result.state, "failed");
  assert.equal(result.code, "COCKPIT_ACCOUNT_MISSING");
  assert.equal((await queue.enqueue({ ...request, requestId: "switch-2" })).state, "queued");
});

test("separate Windows supervisors share a kernel-owned lease", { skip: process.platform !== "win32" }, async (t) => {
  const { directory, queue } = await setup(t);
  const moduleUrl = new URL("./cockpit-switch-worker.mjs", import.meta.url).href;
  const code = `const {serveCockpitSwitchWorker} = await import(${JSON.stringify(moduleUrl)});
const controller = new AbortController();
process.stdin.once('end', () => controller.abort());
process.stdin.resume();
try { await serveCockpitSwitchWorker({directory: process.env.TEST_COCKPIT_WORKER_DIR,
  adapter:{list:async () => ({accounts:[]})},signal:controller.signal}); }
catch(error) { process.exitCode = error.code === 'EADDRINUSE' ? 17 : 19; process.stdin.unref?.(); }`;
  function start() {
    return spawn(process.execPath, ["--input-type=module", "-e", code], {
      env: { ...process.env, TEST_COCKPIT_WORKER_DIR: directory }, windowsHide: true, stdio: ["pipe", "ignore", "ignore"],
    });
  }
  const first = start();
  const firstClosed = once(first, "close");
  try {
    for (let i = 0; i < 60 && !await queue.ready(); i++) await sleep(50);
    assert.equal(await queue.ready(), true);
    const second = start();
    const secondClosed = once(second, "close");
    try { assert.deepEqual(await secondClosed, [17, null]); }
    finally { if (second.exitCode === null) second.kill(); }
  } finally {
    first.stdin.end();
    await firstClosed;
  }
  assert.equal(await queue.ready(), false);
});

test("health distinguishes provider, protocol, busy and expired heartbeat", async (t) => {
  const { queue, directory } = await setup(t);
  for (const [state, code] of [
    [{ ready: false, reason: "CLI_MISSING" }, "CLI_MISSING"],
    [{ ready: false, reason: "internal detail" }, "COCKPIT_UNAVAILABLE"],
    [{ version: 2 }, "WORKER_VERSION"],
    [{ updatedAt: Date.now() - 10_000 }, "WORKER_OFFLINE"],
    [{}, "READY"],
  ]) {
    await heartbeat(directory, state);
    assert.equal(await queue.health(), code);
  }
  await queue.enqueue(request);
  assert.equal(await queue.health(), "QUEUE_BUSY");
});

test("recovery never applies stale jobs or relaunches Codex after an interrupted activation", async (t) => {
  for (const phase of ["queued", "expired", "applying", "credentials_applied"]) {
    const { queue, directory } = await setup(t);
    await heartbeat(directory);
    const job = await queue.enqueue(request);
    if (phase === "expired") await writeFile(path.join(directory, "active.json"),
      JSON.stringify({ ...job, updatedAt: Date.now() - 60_000 }));
    else if (phase !== "queued") await writeFile(path.join(directory, "request-switch-1.json"),
      JSON.stringify({ ...job, state: phase }));
    let calls = 0;
    const forbidden = async () => { calls++; };
    const result = await processCockpitSwitch({ directory, startedAt: phase === "expired" ? 0 : Date.now(),
      adapter: { switchAccount: forbidden }, activate: forbidden });
    assert.equal(calls, 0);
    assert.equal(result.state, ["queued", "expired"].includes(phase) ? "failed" : "uncertain");
    assert.equal(await queue.health(), result.state === "failed" ? "READY" : "QUEUE_UNCERTAIN");
  }
});

test("watchdog is opt-in, bounded and never wakes a legacy worker with queued work", async (t) => {
  const { monitorRecoveryCheck } = await import("./bridge.mjs");
  const { queue, directory } = await setup(t);
  let enabled = false;
  let launches = 0;
  let now = 0;
  const check = monitorRecoveryCheck({ queue, directory, enabled: () => enabled, now: () => now, launch: () => launches++ });
  await check();
  assert.equal(launches, 0);
  enabled = true;
  await Promise.all([check(), check(), check()]);
  assert.equal(launches, 1);
  now += 31_000;
  await check();
  assert.equal(launches, 2);
  await heartbeat(directory);
  await check();
  await queue.enqueue(request);
  await heartbeat(directory, { updatedAt: 1 });
  await check();
  assert.equal(launches, 2);
});
