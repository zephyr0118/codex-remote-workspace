import assert from "node:assert/strict";
import { mkdtemp, readFile, readdir, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { createBridgeStatusWriter, statusSnapshot } from "./bridge-status.mjs";

test("bridge status records liveness and counts without copying relay or session values", () => {
  assert.equal(statusSnapshot({ bridgeMode: "sidecar" }).bridgeMode, "sidecar");
  assert.equal(statusSnapshot({ bridgeMode: "stdio" }).bridgeMode, "stdio");
  assert.equal(statusSnapshot({ bridgeMode: "unknown" }).bridgeMode, null);
  const now = Date.parse("2026-11-28T01:02:03Z");
  const snapshot = statusSnapshot({
    routes: [
      { kind: "primary", phase: "ready", phoneCount: 2, lastHeartbeat: now - 1_000, token: "fixture-secret" },
      { kind: "fallback", phase: "offline", phoneCount: 2, code: 4000, retryAt: now + 4_000, relayUrl: "wss://private.example" },
    ],
    pid: 42, childPid: 43, now, bridgeVersion: "3.1.7", conversation: "fixture-private-chat",
  });
  assert.equal(snapshot.relay, "online");
  assert.equal(snapshot.phoneOnline, true);
  assert.equal(snapshot.phoneCount, 2);
  assert.equal(snapshot.bridgeVersion, "3.1.7");
  assert.equal(snapshot.routes[1].retryAt, "2026-11-28T01:02:07.000Z");
  assert.equal(snapshot.routes[1].phoneCount, 0);
  assert.equal(snapshot.lastHeartbeat, "2026-11-28T01:02:02.000Z");
  assert.equal(snapshot.lastError, "WebSocket 4000");
  assert.doesNotMatch(JSON.stringify(snapshot), /fixture-secret|private\.example|fixture-private-chat/u);
});

test("bridge state replacement leaves only the complete latest JSON file", async (t) => {
  const folder = await mkdtemp(join(tmpdir(), "codex-bridge-status-"));
  t.after(() => rm(folder, { recursive: true, force: true }));
  const path = join(folder, "bridge-status.json");
  const writeStatus = createBridgeStatusWriter(path, { pid: 42, childPid: 43 });
  await writeStatus([{ kind: "primary", phase: "ready", phoneCount: 3 }]);
  assert.equal(JSON.parse(await readFile(path, "utf8")).phoneCount, 3);
  const routes = [
    { kind: "primary", phase: "ready", phoneCount: 1, retryAt: Date.now() + 5_000 },
    { kind: "fallback", phase: "offline", retryAt: Date.now() + 5_000 },
  ];
  await Promise.all([writeStatus(routes), writeStatus(routes, false)]);
  const final = JSON.parse(await readFile(path, "utf8"));
  assert.equal(final.running, false);
  assert.equal(final.phoneCount, 0);
  assert.equal(final.relay, "offline");
  assert.ok(final.routes.every((route) => route.retryAt === null));
  assert.deepEqual(await readdir(folder), ["bridge-status.json"]);
});
