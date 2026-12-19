import assert from "node:assert/strict";
import { createDecipheriv, createHash, createHmac, randomBytes, randomUUID } from "node:crypto";
import { EventEmitter } from "node:events";
import { mkdir, mkdtemp, readFile, readdir, realpath, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { PassThrough } from "node:stream";
import test from "node:test";
import { setTimeout as delay } from "node:timers/promises";
import { gzipSync } from "node:zlib";
import "./bridge-logger.test.mjs";
import "./workspace.test.mjs";
import { officialCodex, pipeFrames, wireDesktop } from "./bridge.mjs";
import { createController } from "./controller.mjs";
import { attachmentUploadLimits, conversationHistory, documentAttachments, execute } from "./operations.mjs";
import { connectRelay, decodeKey, seal, serviceUrl, unseal } from "./protocol.mjs";
import { getSidebar, pinnedSectionId, projectSidebar, sidebarResponse } from "./sidebar.mjs";
import "./image-attachments.test.mjs";

test("conversation history keeps native cursors and text without command output, diffs or image bytes", async () => {
  const threadId = randomUUID();
  const content = [{ type: "text", text: "原始问题" }, { type: "image", url: "data:image/png;base64,AAAA" }];
  const commentary = { item: { type: "agentMessage", phase: "commentary", text: "过程文字" } };
  const final = { item: { type: "agentMessage", phase: "final_answer", text: "完整结论" } };
  const result = await execute(conversationHistory, { threadId, cursor: "older-page", limit: 80 }, randomUUID(),
    async (method, params) => {
      assert.equal(method, "thread/items/list");
      assert.deepEqual(params, { threadId, cursor: "older-page", limit: 80 });
      return {
        data: [final, { item: { type: "fileChange", changes: ["diff"] } }, commentary,
          { item: { type: "commandExecution", aggregatedOutput: "command-output" } },
          { item: { type: "userMessage", content } }],
        nextCursor: "next", backwardsCursor: "tail",
      };
    });
  assert.deepEqual(result, { data: [final, commentary,
    { item: { type: "userMessage", content: [content[0], { type: "image" }] } }],
  nextCursor: "next", backwardsCursor: "tail" });
});

test("connects after the desktop's successful initialize response without a notification", (t) => {
  let connections = 0;
  class TestSocket extends EventTarget {
    constructor() { super(); connections++; }
    close() {}
  }
  const original = globalThis.WebSocket;
  globalThis.WebSocket = TestSocket;
  t.after(() => { globalThis.WebSocket = original; });
  const stdin = new PassThrough();
  const stdout = new PassThrough();
  const desktop = { stdin: new PassThrough(), stdout: new PassThrough() };
  const close = wireDesktop(desktop, {
    streams: { stdin, stdout, stderr: new PassThrough() },
    config: {
      relayUrl: "wss://example.invalid",
      token: "synthetic-role-token-for-testing",
      key: randomBytes(32).toString("base64"),
    },
  });
  try {
    stdin.write('{"id":7,"method":"initialize","params":{"capabilities":{"experimentalApi":true}}}\n');
    desktop.stdout.write('{"id":8,"result":{}}\n');
    desktop.stdout.write('{"id":"7","result":{}}\n');
    desktop.stdout.write('{"id":7,"error":{"code":-32603,"message":"fixture failure"}}\n');
    assert.equal(connections, 0);
    stdin.write('{"id":9,"method":"initialize"}\n');
    desktop.stdout.write('{"id":9,"result":{"userAgent":"fixture"}}\n');
    assert.equal(connections, 1);
    stdin.write('{"method":"initialized"}\n');
    assert.equal(connections, 1);
  } finally {
    close();
  }
});

test("fallback enables once on its own successful initialization and acknowledges it", (t) => {
  let connections = 0;
  const original = globalThis.WebSocket;
  globalThis.WebSocket = class extends EventTarget {
    constructor() { super(); connections++; }
    close() {}
  };
  t.after(() => { globalThis.WebSocket = original; });
  const child = { stdin: new PassThrough(), stdout: new PassThrough() };
  const close = wireDesktop(child, {
    streams: { stdin: new PassThrough(), stdout: new PassThrough(), stderr: new PassThrough() },
    bridgeMode: "sidecar",
    config: { relayUrl: "wss://example.invalid", token: "synthetic-role-token-for-testing",
      key: randomBytes(32).toString("base64") },
  });
  try {
    const reply = { id: "codex-remote-sidecar-init", result: {} };
    child.stdout.write(JSON.stringify({ ...reply, id: "other" }) + "\n");
    assert.equal(connections, 0);
    child.stdout.write(JSON.stringify(reply) + "\n");
    child.stdout.write(JSON.stringify(reply) + "\n");
    assert.equal(connections, 1);
    assert.deepEqual(JSON.parse(child.stdin.read().toString()), { method: "initialized" });
  } finally { close(); }
});

test("a reopened desktop takes ownership once the previous bridge releases it", async (t) => {
  const folder = await mkdtemp(join(tmpdir(), "codex-bridge-owner-test-"));
  t.after(() => rm(folder, { recursive: true, force: true }));
  const lock = join(folder, "desktop-owner.lock");
  await writeFile(lock, String(process.pid));
  const original = globalThis.WebSocket;
  let resolveConnection;
  const connected = new Promise((resolve) => { resolveConnection = resolve; });
  class TestSocket extends EventTarget {
    constructor() { super(); resolveConnection(true); }
    close() {}
  }
  globalThis.WebSocket = TestSocket;
  t.after(() => { globalThis.WebSocket = original; });
  const stdin = new PassThrough();
  const desktop = { stdin: new PassThrough(), stdout: new PassThrough() };
  const close = wireDesktop(desktop, {
    streams: { stdin, stdout: new PassThrough(), stderr: new PassThrough() },
    lockFolder: folder,
    config: { relayUrl: "wss://example.invalid", token: "synthetic-role-token-for-testing", key: randomBytes(32).toString("base64") },
  });
  const timeout = new AbortController();
  try {
    stdin.write('{"method":"initialized"}\n');
    assert.equal(await Promise.race([connected, delay(20, false)]), false);
    await rm(lock);
    assert.equal(await Promise.race([connected, delay(4_000, false, { signal: timeout.signal })]), true);
    assert.equal(await readFile(lock, "utf8"), String(process.pid));
    await new Promise((resolve) => { stdin.once("end", resolve); stdin.end(); });
    await assert.rejects(readFile(lock), { code: "ENOENT" });
  } finally {
    timeout.abort();
    close();
  }
});

test("app server exit releases ownership with open pipes and a pending log flush", async (t) => {
  const folder = await mkdtemp(join(tmpdir(), "codex-bridge-exit-test-"));
  t.after(() => rm(folder, { recursive: true, force: true }));
  const original = globalThis.WebSocket;
  let socketClosed = false;
  class TestSocket extends EventTarget {
    close() { socketClosed = true; }
  }
  globalThis.WebSocket = TestSocket;
  t.after(() => { globalThis.WebSocket = original; });

  const stdin = new PassThrough();
  const desktop = Object.assign(new EventEmitter(), { stdin: new PassThrough(), stdout: new PassThrough() });
  let finishLogging;
  const logging = new Promise((resolve) => { finishLogging = resolve; });
  const close = wireDesktop(desktop, {
    streams: { stdin, stdout: new PassThrough(), stderr: new PassThrough() },
    lockFolder: folder,
    config: { relayUrl: "wss://example.invalid", token: "synthetic-role-token-for-testing", key: randomBytes(32).toString("base64") },
    logger: { recordBridge() {}, flush: () => logging },
  });
  try {
    const lock = join(folder, "desktop-owner.lock");
    stdin.write('{"method":"initialized"}\n');
    assert.equal(await readFile(lock, "utf8"), String(process.pid));
    desktop.emit("exit", 0);
    assert.equal(desktop.stdout.readableEnded, false);
    assert.equal(socketClosed, true);
    await assert.rejects(readFile(lock), { code: "ENOENT" });
  } finally {
    finishLogging();
    close();
  }
});

test("subscribes to native diffs for mobile while preserving the desktop's other opt-outs", (t) => {
  let socket;
  const packets = [];
  class TestSocket extends EventTarget {
    static OPEN = 1;
    readyState = 1;
    bufferedAmount = 0;
    constructor() { super(); socket = this; }
    send(value) { packets.push(value); }
    close() {}
  }
  const original = globalThis.WebSocket;
  globalThis.WebSocket = TestSocket;
  t.after(() => { globalThis.WebSocket = original; });
  const desktopInput = new PassThrough();
  const desktopOutput = new PassThrough();
  const appInput = new PassThrough();
  const appOutput = new PassThrough();
  const toServer = [];
  const toDesktop = [];
  appInput.on("data", (chunk) => toServer.push(JSON.parse(chunk)));
  desktopOutput.on("data", (chunk) => toDesktop.push(JSON.parse(chunk)));
  const key = randomBytes(32);
  const close = wireDesktop({ stdin: appInput, stdout: appOutput }, {
    streams: { stdin: desktopInput, stdout: desktopOutput, stderr: new PassThrough() },
    config: { relayUrl: "wss://example.invalid", token: "synthetic-role-token-for-testing", key: key.toString("base64") },
  });
  try {
    desktopInput.write('{"id":7,"method":"initialize","params":{"capabilities":{"optOutNotificationMethods":["turn/diff/updated","error"]}}}\n');
    assert.deepEqual(toServer[0].params.capabilities.optOutNotificationMethods, ["error"]);
    appOutput.write('{"id":7,"result":{"userAgent":"test"}}\n');
    socket.dispatchEvent(new MessageEvent("message", { data: '{"type":"ready"}' }));
    socket.dispatchEvent(new MessageEvent("message", { data: '{"type":"peer","online":true}' }));
    appOutput.write('{"method":"turn/diff/updated","params":{"diff":"fixture diff"}}\n');
    assert.equal(toDesktop.length, 1);
    assert.equal(unseal(key, JSON.parse(packets[0]).sealed).method, "turn/diff/updated");
  } finally { close(); }
});

test("replies to an authenticated request before the phone presence update", (t) => {
  const sent = [];
  let socket;
  class TestSocket extends EventTarget {
    static OPEN = 1;
    readyState = 1;
    bufferedAmount = 0;
    constructor() { super(); socket = this; }
    send(value) { sent.push(value); }
    close() {}
  }
  const original = globalThis.WebSocket;
  globalThis.WebSocket = TestSocket;
  t.after(() => { globalThis.WebSocket = original; });
  const key = randomBytes(32);
  const link = connectRelay({
    relayUrl: "wss://example.invalid",
    token: "synthetic-role-token-for-testing",
    key: key.toString("base64"),
  }, () => {});
  try {
    socket.dispatchEvent(new MessageEvent("message", { data: '{"type":"ready"}' }));
    assert.equal(link.deliver({ type: "event", method: "turn/started" }), false);
    const reply = { type: "result", id: randomUUID(), ok: true };
    assert.equal(link.deliver(reply), true);
    assert.deepEqual(unseal(key, JSON.parse(sent[0]).sealed), reply);
  } finally {
    link.close();
  }
});

test("primary and backup relays share one bridge epoch and keep streaming if one goes offline", async (t) => {
  const sockets = [];
  class TestSocket extends EventTarget {
    static OPEN = 1;
    readyState = 1;
    bufferedAmount = 0;
    packets = [];
    constructor(url) { super(); this.url = url; sockets.push(this); }
    send(message) { this.packets.push(message); }
    close() { this.readyState = 3; }
    publish(frame) { this.dispatchEvent(new MessageEvent("message", { data: JSON.stringify(frame) })); }
  }
  const original = globalThis.WebSocket;
  globalThis.WebSocket = TestSocket;
  t.after(() => { globalThis.WebSocket = original; });
  const key = randomBytes(32);
  const streams = { stdin: new PassThrough(), stdout: new PassThrough(), stderr: new PassThrough() };
  const app = { stdin: new PassThrough(), stdout: new PassThrough() };
  const close = wireDesktop(app, { streams, config: {
    relayUrl: "ws://127.0.0.1:18765",
    fallbackRelayUrl: "wss://fallback.example.invalid",
    token: "synthetic-desktop-token-for-dual-route-test",
    key: key.toString("base64"),
  } });
  try {
    streams.stdin.write('{"id":8,"method":"initialize"}\n');
    app.stdout.write('{"id":8,"result":{"userAgent":"fixture"}}\n');
    assert.equal(sockets.length, 2);
    const [primary, backup] = sockets;
    for (const socket of sockets) {
      socket.publish({ type: "ready" });
      socket.publish({ type: "peer", online: true });
    }
    primary.publish({ type: "peer", online: false });
    app.stdout.write('{"method":"turn/diff/updated","params":{"diff":"fixture"}}\n');
    assert.equal(primary.packets.length, 0);
    const live = unseal(key, JSON.parse(backup.packets.at(-1)).sealed);
    assert.equal(live.method, "turn/diff/updated");
    const status = sockets.map((socket) => {
      const id = randomUUID();
      socket.publish(JSON.parse(seal(key, { id, method: "remote/status" })));
      return id;
    });
    await new Promise((resolve) => setImmediate(resolve));
    for (const socket of sockets) {
      const replies = socket.packets.map((packet) => unseal(key, JSON.parse(packet).sealed)).filter((p) => status.includes(p.id));
      assert.equal(replies.length, 2);
      assert.ok(replies.every((reply) => reply.result.epoch === live.epoch));
    }
  } finally { close(); }
});

function fixture({ selectProjectFolder, deliverEvent, threadRoute, onNativeTurn, beforeNativeReply, holdNativeReply } = {}) {
  const calls = [];
  const deliveries = [];
  const replies = new Map();
  const controller = createController({
    experimental: true,
    selectProjectFolder,
    onNativeTurn,
    send(frame, guard) {
      if (guard) assert.equal(guard(), true);
      calls.push(frame);
      if (frame.method && !holdNativeReply?.(frame)) {
        const result = ({
          "thread/read": { thread: threadRoute?.(frame.params.threadId) ?? { status: { type: "notLoaded" } } },
          "project/read": { project: { roots: [{ path: "C:\\fixture" }] } },
          "project/create": { project: { id: "mobile-created-project", name: "新项目" } },
        })[frame.method] ?? { received: true };
        queueMicrotask(() => {
          beforeNativeReply?.(frame);
          controller.desktopOutput({ id: frame.id, result });
        });
      }
    },
    deliver(frame) {
      deliveries.push(frame);
      if (frame.type === "result") replies.get(frame.id)?.(frame);
      else deliverEvent?.(frame);
    },
  });
  function request(method, params = {}, epoch, id = randomUUID()) {
    return new Promise((resolve) => {
      replies.set(id, (response) => { replies.delete(id); resolve(response); });
      controller.receive({ id, method, params, epoch });
    });
  }
  return { controller, calls, deliveries, request };
}

test("slow history reads leave connection status, replay, and current controls available", async () => {
  const bridge = fixture({ holdNativeReply: ({ method }) => method === "thread/items/list" });
  try {
    const status = await bridge.request("remote/status");
    const { epoch } = status.result;
    const threadId = randomUUID();
    const turnId = randomUUID();
    bridge.controller.desktopOutput({ method: "turn/started", params: { threadId, turn: { id: turnId } } });
    const reads = Array.from({ length: 20 }, (_, index) =>
      bridge.request("thread/items/list", { threadId, cursor: `page-${index}` }, epoch));
    await new Promise(setImmediate);
    assert.equal(bridge.calls.filter(({ method }) => method === "thread/items/list").length, 20);
    const [probe, replay, pending, receipt, stop] = await Promise.all([
      bridge.request("remote/status"),
      bridge.request("remote/sync", { epoch, after: 0 }, epoch),
      bridge.request("remote/pending/list", {}, epoch),
      bridge.request("remote/operation/status", { operationEpoch: epoch, operationId: randomUUID() }, epoch),
      bridge.request("turn/interrupt", { threadId, turnId }, epoch),
    ]);
    assert.equal(probe.result?.epoch, epoch, JSON.stringify(probe));
    assert.equal(replay.result?.events[0]?.method, "turn/started", JSON.stringify(replay));
    assert.deepEqual(pending.result?.data, [], JSON.stringify(pending));
    assert.equal(receipt.result?.state, "missing", JSON.stringify(receipt));
    assert.equal(stop.ok, true, JSON.stringify(stop));
    for (const call of bridge.calls.filter(({ method }) => method === "thread/items/list")) {
      bridge.controller.desktopOutput({ id: call.id, result: { data: [], nextCursor: null } });
    }
    assert((await Promise.all(reads)).every(({ ok }) => ok));
  } finally { bridge.controller.close(); }
});

test("overlapping requests for the same history page share one native read", async () => {
  const bridge = fixture({ holdNativeReply: ({ method }) => method === "thread/items/list" });
  try {
    const { result: { epoch } } = await bridge.request("remote/status");
    const ids = Array.from({ length: 8 }, () => randomUUID());
    const args = { threadId: randomUUID(), limit: 16, sortDirection: "desc" };
    const reads = ids.map((id) => bridge.request("thread/items/list", args, epoch, id));
    await new Promise(setImmediate);
    assert.equal(bridge.calls.length, 1);
    const page = { data: [{ item: { type: "agentMessage", text: "原会话回复" } }], nextCursor: "next" };
    bridge.controller.desktopOutput({ id: bridge.calls[0].id, result: page });
    const replies = await Promise.all(reads);
    assert.deepEqual(replies.map(({ id }) => id), ids);
    assert(replies.every(({ ok }) => ok));
    assert.deepEqual(replies.map(({ result }) => result), ids.map(() => page));
  } finally { bridge.controller.close(); }
});

test("desktop events and mutations stop reusing in-flight history snapshots", async () => {
  const bridge = fixture({ holdNativeReply: ({ method }) => method === "thread/items/list" });
  try {
    const { result: { epoch } } = await bridge.request("remote/status");
    const threadId = randomUUID();
    const turnId = randomUUID();
    const args = { threadId, limit: 16 };
    const readPage = () => bridge.request("thread/items/list", args, epoch);
    const first = readPage();
    await new Promise(setImmediate);
    bridge.controller.desktopOutput({ method: "item/completed", params: { threadId, turnId, item: { id: "reply" } } });
    const second = readPage();
    await new Promise(setImmediate);
    const stop = bridge.request("turn/interrupt", { threadId, turnId }, epoch);
    const third = readPage();
    assert.equal((await stop).ok, true);
    const calls = bridge.calls.filter(({ method }) => method === "thread/items/list");
    assert.equal(calls.length, 3);
    for (const [index, call] of calls.entries()) {
      bridge.controller.desktopOutput({ id: call.id, result: { data: [], nextCursor: `snapshot-${index}` } });
    }
    assert.deepEqual((await Promise.all([first, second, third])).map(({ result }) => result.nextCursor),
      ["snapshot-0", "snapshot-1", "snapshot-2"]);
  } finally { bridge.controller.close(); }
});

test("a desktop account change isolates outstanding history reads and a failed page can be retried", async () => {
  const bridge = fixture({ holdNativeReply: ({ method }) => method === "thread/items/list" });
  try {
    const { result: { epoch } } = await bridge.request("remote/status");
    const args = { threadId: randomUUID(), limit: 16 };
    const old = bridge.request("thread/items/list", args, epoch);
    await new Promise(setImmediate);
    bridge.controller.desktopOutput({ method: "account/updated" });
    const { result: { epoch: currentEpoch } } = await bridge.request("remote/status");
    assert.notEqual(currentEpoch, epoch);
    const current = bridge.request("thread/items/list", args, currentEpoch);
    await new Promise(setImmediate);
    assert.equal(bridge.calls.length, 2);
    bridge.controller.desktopOutput({ id: bridge.calls[0].id, result: { data: [{ oldAccount: true }] } });
    bridge.controller.desktopOutput({ id: bridge.calls[1].id, error: { code: -32603, message: "Local read failed" } });
    assert.equal((await old).code, "OPERATION_SCOPE_CHANGED");
    assert.equal((await current).code, -32603);
    const retry = bridge.request("thread/items/list", args, currentEpoch);
    await new Promise(setImmediate);
    assert.equal(bridge.calls.length, 3);
    bridge.controller.desktopOutput({ id: bridge.calls[2].id, result: { data: [], nextCursor: null } });
    assert.equal((await retry).ok, true);
  } finally { bridge.controller.close(); }
});

test("pairing key interoperates over Base64/AES-GCM and tampering is rejected", () => {
  const key = randomBytes(32);
  assert.deepEqual(decodeKey(key.toString("base64")), key);
  const sample = { id: randomUUID(), method: "project/list", params: { test: "会话" } };
  const first = JSON.parse(seal(key, sample)).sealed;
  const second = JSON.parse(seal(key, sample)).sealed;
  assert.notEqual(first, second);
  assert.deepEqual(unseal(key, first), sample);
  const altered = Buffer.from(first, "base64");
  altered[altered.length - 1] ^= 4;
  assert.throws(() => unseal(key, altered.toString("base64")));
});

test("relay URLs allow LAN or loopback WS and require TLS for public hosts", () => {
  assert.equal(serviceUrl("wss://relay.example").href, "wss://relay.example/v1/desktop");
  for (const host of ["127.0.0.1", "localhost", "[::1]", "10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.1.10", "100.64.0.1", "100.127.255.254", "desk.lab.local"]) {
    assert.equal(serviceUrl(`ws://${host}:18765`).href, `ws://${host}:18765/v1/desktop`);
  }
  for (const host of ["relay.example", "localhost.example", "desk.local.example", "-private.local", "desk.local.", "172.15.255.254", "172.32.0.1", "100.63.255.254", "100.128.0.1", "169.254.1.1", "8.8.8.8", "192.168.01.10", "192.168.1", "0xc0a8010a", "192.168.1.%31", "[::ffff:c0a8:10a]"]) {
    assert.throws(() => serviceUrl(`ws://${host}:18765`));
  }
  assert.throws(() => serviceUrl("ws://@192.168.1.10"));
  assert.throws(() => serviceUrl("ws://192.168.1.10/other"));
  assert.throws(() => serviceUrl("wss://fake:credential@relay.example"));
});

function relaySocketFixture(t) {
  const connections = [];
  class TestSocket extends EventTarget {
    static OPEN = 1;
    readyState = TestSocket.OPEN;
    bufferedAmount = 0;
    sent = [];
    closeCode = 0;
    constructor(endpoint) { super(); this.endpoint = endpoint; connections.push(this); }
    send(value) { this.sent.push(JSON.parse(value)); }
    close(code) { this.closeCode = code; this.readyState = 3; this.dispatchEvent(new Event("close")); }
    receive(frame) { this.dispatchEvent(new MessageEvent("message", { data: JSON.stringify(frame) })); }
  }
  const original = globalThis.WebSocket;
  globalThis.WebSocket = TestSocket;
  t.after(() => { globalThis.WebSocket = original; });
  return connections;
}

test("private relay authentication uses a role-bound proof and sends no static token", (t) => {
  const connections = relaySocketFixture(t);
  const token = "synthetic-role-token-for-testing";
  const key = randomBytes(32).toString("base64");
  for (const config of [{ relayUrl: "ws://192.168.1.10:18765" }, { relayUrl: "ws://127.0.0.1:18765", lanMode: true }]) {
    const link = connectRelay({ ...config, token, key }, () => {});
    try {
      const socket = connections.at(-1);
      socket.dispatchEvent(new Event("open"));
      assert.deepEqual(socket.sent, [{ type: "hello" }]);
      socket.receive({ type: "ready" });
      assert.equal(link.deliver({ type: "result" }), false);
      socket.receive({ type: "challenge", nonce: "invalid nonce" });
      assert.equal(socket.sent.length, 1);
      const nonce = randomBytes(32).toString("base64url");
      socket.receive({ type: "challenge", nonce });
      socket.receive({ type: "challenge", nonce });
      const proof = createHmac("sha256", createHash("sha256").update(token).digest()).update(`codex-remote-lan-v1:desktop:${nonce}`).digest("hex");
      assert.deepEqual(socket.sent, [{ type: "hello" }, { type: "authenticate", proof }]);
      socket.receive({ type: "ready", heartbeat: true });
      assert.equal(link.deliver({ type: "result" }), true);
    } finally { link.close(); }
  }
});

test("heartbeat watchdog abandons a silent relay and leaves legacy WSS idle connections healthy", (t) => {
  const connections = relaySocketFixture(t);
  t.mock.timers.enable({ apis: ["setTimeout", "setInterval", "Date"] });
  const token = "synthetic-role-token-for-testing";
  const key = randomBytes(32).toString("base64");
  const peerStates = [];
  const link = connectRelay({ relayUrl: "wss://relay.example", token, key }, () => {}, (online) => peerStates.push(online));
  try {
    const socket = connections.at(-1);
    socket.dispatchEvent(new Event("open"));
    assert.deepEqual(socket.sent, [{ token }]);
    socket.receive({ type: "ready", heartbeat: true });
    socket.receive({ type: "peer", online: true });
    const tick = (steps) => { for (let step = 0; step < steps; step++) t.mock.timers.tick(2_000); };
    tick(8);
    assert.deepEqual(socket.sent[1], { type: "ping" });
    socket.receive({ type: "pong" });
    tick(22);
    assert.equal(socket.closeCode, 0);
    tick(1);
    assert.equal(socket.closeCode, 4000);
    assert.deepEqual(peerStates, [true, false]);
    assert.equal(link.status().phase, "offline");
    assert.ok(link.status().retryAt - Date.now() >= 250 && link.status().retryAt - Date.now() < 430);
    t.mock.timers.tick(450);
    const replacement = connections.at(-1);
    assert.notEqual(replacement, socket);
    assert.equal(link.status().phase, "connecting");
    assert.equal(link.status().retryAt, null);
    replacement.dispatchEvent(new Event("open"));
    replacement.receive({ type: "ready" });
    tick(30);
    assert.equal(replacement.closeCode, 0);
    assert.deepEqual(replacement.sent, [{ token }]);
  } finally { link.close(); }
});

test("desktop resume probes immediately and schedules a new socket if the old one stays silent", (t) => {
  const connections = relaySocketFixture(t);
  t.mock.timers.enable({ apis: ["setTimeout", "setInterval"] });
  let now = 0;
  t.mock.method(Date, "now", () => now);
  const link = connectRelay({
    relayUrl: "wss://relay.example",
    token: "synthetic-role-token-for-testing",
    key: randomBytes(32).toString("base64"),
  }, () => {});
  try {
    const socket = connections[0];
    socket.receive({ type: "ready", heartbeat: true });
    now = 10_000;
    t.mock.timers.tick(2_000);
    assert.deepEqual(socket.sent, [{ type: "ping" }]);
    now += 2_000;
    t.mock.timers.tick(2_000);
    assert.equal(socket.closeCode, 0);
    now += 2_000;
    t.mock.timers.tick(2_000);
    assert.equal(socket.closeCode, 4000);
    t.mock.timers.tick(450);
    assert.equal(connections.length, 2);
  } finally { link.close(); }
});

test("short relay backpressure drains queued events and results in order without reconnecting", (t) => {
  const key = randomBytes(32);
  const token = randomBytes(32).toString("base64url");
  const connections = relaySocketFixture(t);
  t.mock.timers.enable({ apis: ["setTimeout", "setInterval", "Date"] });
  const link = connectRelay({ relayUrl: "wss://relay.example", key: key.toString("base64"), token }, () => {});
  try {
    const socket = connections[0];
    socket.receive({ type: "ready", heartbeat: true });
    socket.receive({ type: "peer", online: true });
    socket.bufferedAmount = 1_200_000;
    const frames = [{ type: "event", seq: 1 }, { type: "result", id: "reply" }, { type: "event", seq: 2 }];
    for (const frame of frames) assert.equal(link.deliver(frame), false);
    t.mock.timers.tick(150);
    assert.equal(socket.closeCode, 0);
    assert.deepEqual(socket.sent, []);
    socket.bufferedAmount = 0;
    t.mock.timers.tick(50);
    assert.deepEqual(socket.sent.map(({ sealed }) => unseal(key, sealed)), frames);
    assert.equal(connections.length, 1);
  } finally { link.close(); }
});

test("a stalled relay reconnects and continues draining earlier frames before new ones", (t) => {
  const key = randomBytes(32);
  const connections = relaySocketFixture(t);
  t.mock.timers.enable({ apis: ["setTimeout", "setInterval", "Date"] });
  const link = connectRelay({
    relayUrl: "wss://relay.example", key: key.toString("base64"), token: randomBytes(32).toString("base64url"),
  }, () => {});
  try {
    const socket = connections[0];
    socket.receive({ type: "ready", heartbeat: true });
    socket.receive({ type: "peer", online: true });
    socket.bufferedAmount = 1_200_000;
    const first = { type: "event", seq: 1 };
    const next = { type: "event", seq: 2 };
    link.deliver(first);
    for (let i = 0; i < 160; i++) t.mock.timers.tick(50);
    assert.equal(socket.closeCode, 4008);
    link.deliver(next);
    t.mock.timers.tick(450);
    const recovered = connections[1];
    assert.ok(recovered);
    recovered.receive({ type: "ready", heartbeat: true });
    recovered.receive({ type: "peer", online: true });
    assert.deepEqual(recovered.sent.map(({ sealed }) => unseal(key, sealed)), [first, next]);
  } finally { link.close(); }
});

test("JSONL preserves desktop data and consumes only bridge messages", async () => {
  const source = new PassThrough();
  const target = new PassThrough();
  const collected = [];
  target.on("data", (data) => collected.push(data));
  const boundary = pipeFrames(source, target, (data) => data.id === "internal");
  source.write(Buffer.from('{"unicode":"你'));
  assert.equal(boundary(), false);
  source.write(Buffer.from('好"}\r\n{"id":"internal"}\nnot JSON\n'));
  assert.equal(boundary(), true);
  source.end();
  await new Promise((resolve) => source.on("end", resolve));
  assert.equal(Buffer.concat(collected).toString(), '{"unicode":"你好"}\r\nnot JSON\n');
});

test("session permissions use fixed profiles, explicit full access confirmation and native readback", async () => {
  const threadId = randomUUID();
  let effective = { approvalPolicy: "on-request", sandbox: { type: "readOnly", networkAccess: false } };
  const writes = [];
  const rpc = async (method, args) => {
    if (method === "thread/resume") {
      assert.deepEqual(args, { threadId, excludeTurns: true });
      return effective;
    }
    assert.equal(method, "thread/settings/update");
    writes.push(args);
    const type = { ":workspace": "workspaceWrite", ":danger-full-access": "dangerFullAccess", ":read-only": "readOnly" }[args.permissions];
    effective = { ...args, activePermissionProfile: { id: args.permissions }, sandbox: { type, networkAccess: false } };
    return {};
  };
  const set = (mode, confirmFullAccess) => execute("remote/permissions/set", {
    threadId, mode, confirmFullAccess, cwd: "ignored", sandboxPolicy: { type: "dangerFullAccess" },
  }, randomUUID(), rpc);
  assert.deepEqual(await execute("remote/permissions/get", { threadId }, randomUUID(), rpc), { mode: "custom" });
  await assert.rejects(set("full"));
  await assert.rejects(set("full", "true"));
  await assert.rejects(set("unknown", true));
  assert.equal(writes.length, 0);
  for (const [mode, permissions, approvalPolicy] of [["ask", ":workspace", "on-request"],
    ["full", ":danger-full-access", "never"], ["read", ":read-only", "never"]]) {
    assert.deepEqual(await set(mode, mode === "full"), { mode });
    assert.deepEqual(writes.at(-1), { threadId, permissions, approvalPolicy, approvalsReviewer: "user" });
  }
  assert.equal(writes.length, 3);
  effective.sandbox.networkAccess = true;
  assert.deepEqual(await execute("remote/permissions/get", { threadId }, randomUUID(), rpc), { mode: "custom" });
});

test("an empty conversation reads its initial and updated permissions without a rollout", async () => {
  const threadId = randomUUID();
  const recent = new Map([[threadId, { mode: "ask" }]]);
  const rpc = async (method, args) => {
    if (method === "thread/resume") throw new Error("no rollout found for thread id");
    assert.equal(method, "thread/settings/update");
    assert.equal(args.permissions, ":read-only");
    setTimeout(() => recent.set(threadId, { mode: "read" }), 10);
  };
  const run = (name) => execute(name, { threadId, mode: "read" }, randomUUID(), rpc, undefined, recent);
  assert.deepEqual(await run("remote/permissions/get"), { mode: "ask" });
  assert.deepEqual(await run("remote/permissions/set"), { mode: "read" });
  recent.clear();
  assert.deepEqual(await run("remote/permissions/get"), { mode: "unknown" });
});

test("a mobile message resumes the same original chat and strips policy overrides", async () => {
  const bridge = fixture();
  const status = (await bridge.request("remote/status")).result;
  const threadId = randomUUID();
  const id = randomUUID();
  const params = { threadId, input: [{ type: "text", text: "hello" }], sandboxPolicy: { type: "dangerFullAccess" } };
  assert.equal((await bridge.request("turn/start", params, status.epoch, id)).ok, true);
  assert.equal((await bridge.request("turn/start", params, status.epoch, id)).ok, true);
  assert.deepEqual(bridge.calls.map((call) => call.method), ["thread/read", "thread/resume", "turn/start"]);
  assert.equal(bridge.calls.at(-1).params.threadId, threadId);
  assert.equal(bridge.calls.at(-1).params.clientUserMessageId, id);
  assert.equal(bridge.calls.at(-1).params.sandboxPolicy, undefined);
  assert.equal((await bridge.request("turn/start", params, randomUUID())).ok, false);
  assert.equal(bridge.calls.length, 3);
  bridge.controller.close();
});

test("async question and reply preserve the desktop identifiers in the original chat", async (t) => {
  const threadId = randomUUID();
  const turnId = randomUUID();
  const itemId = "call_fixture";
  const title = "用哪个项目？";
  const questions = [{ title, options: ["当前项目", "另一个项目"] }];
  const bridge = fixture({ threadRoute: () => ({ status: { type: "idle" } }) });
  t.after(() => bridge.controller.close());
  const { epoch } = (await bridge.request("remote/status")).result;
  const item = { type: "agentMessage", id: itemId, delivery: "async", questions };
  bridge.controller.desktopOutput({ method: "item/completed", params: { threadId, turnId, item } });
  assert.deepEqual(bridge.deliveries.at(-1).params, { threadId, turnId, item });

  const answers = [{ questionItemId: JSON.stringify(["request_user_input_async", itemId, 0]), question: title, answer: "用临时项目\n多行补充" }];
  const reply = `<send_user_message_question_reply>\n${JSON.stringify(answers)}\n</send_user_message_question_reply>`;
  for (const [method, context] of [["turn/start", {}], ["turn/steer", { expectedTurnId: turnId }]]) {
    const id = randomUUID();
    assert.equal((await bridge.request(method, { threadId, ...context, input: [{ type: "text", text: reply }] }, epoch, id)).ok, true);
    const call = bridge.calls.at(-1);
    assert.equal(call.method, method);
    assert.deepEqual(call.params, { threadId, ...context, clientUserMessageId: id, input: [{ type: "text", text: reply, text_elements: [] }] });
  }
});

test("new chats stay in the selected project and queue uses its official operation", async () => {
  const bridge = fixture();
  const { epoch } = (await bridge.request("remote/status")).result;
  const projectId = randomUUID();
  assert.equal((await bridge.request("thread/start", { projectId, cwd: "C:\\ignored" }, epoch)).ok, true);
  assert.equal(bridge.calls[0].params.projectId, projectId);
  assert.equal(bridge.calls[1].params.cwd, "C:\\fixture");
  assert.equal((await bridge.request("remote/queue", { threadId: randomUUID(), text: "next" }, epoch)).ok, true);
  assert.equal(bridge.calls.at(-1).method, "thread/queue/add");
  bridge.controller.close();
});

test("adding a project waits for the desktop user's folder and replays a single result", { timeout: 5000 }, async (t) => {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-test-project-"));
  const names = [];
  let picked;
  let notify;
  const finished = new Promise((resolve) => { notify = resolve; });
  const bridge = fixture({
    selectProjectFolder: (name) => {
      names.push(name);
      return new Promise((resolve) => { picked = resolve; });
    },
    deliverEvent: (event) => {
      if (event.method === "remote/project/create/result") notify(event);
    },
  });
  t.after(async () => {
    bridge.controller.close();
    await rm(folder, { recursive: true });
  });
  const status = (await bridge.request("remote/status")).result;
  assert(status.methods.includes("remote/project/create"));
  assert(!status.methods.includes("project/create"));
  const id = randomUUID();
  const params = { name: " 新项目 ", roots: [{ path: tmpdir() }], cwd: tmpdir() };
  assert.equal((await bridge.request("project/create", params, status.epoch)).ok, false);
  assert.deepEqual((await bridge.request("remote/project/create", params, status.epoch, id)).result, { pending: true, requestId: id });
  assert.equal((await bridge.request("remote/project/create", { name: "Other" }, status.epoch)).ok, false);
  await new Promise(setImmediate);
  assert.deepEqual(bridge.calls, []);
  assert.deepEqual(names, ["新项目"]);
  picked(folder);
  const event = await finished;
  const native = bridge.calls.find((call) => call.method === "project/create");
  assert.deepEqual(native.params, { name: "新项目", roots: [{ path: await realpath(folder) }], idempotencyKey: id });
  assert.deepEqual(event.params, { requestId: id, ok: true, project: { id: "mobile-created-project", name: "新项目" } });
  assert((await bridge.request("remote/sync", { epoch: status.epoch })).result.events.some((entry) => entry.seq === event.seq));
  assert.equal((await bridge.request("remote/project/create", params, status.epoch, id)).ok, true);
  assert.equal(bridge.calls.length, 1);
});

test("cancelling the desktop folder picker creates no native project", { timeout: 5000 }, async (t) => {
  let notify;
  const finished = new Promise((resolve) => { notify = resolve; });
  const bridge = fixture({
    selectProjectFolder: async () => null,
    deliverEvent: (event) => {
      if (event.method === "remote/project/create/result") notify(event);
    },
  });
  t.after(() => bridge.controller.close());
  const { epoch } = (await bridge.request("remote/status")).result;
  const id = randomUUID();
  assert.equal((await bridge.request("remote/project/create", { name: "Project" }, epoch, id)).ok, true);
  assert.deepEqual((await finished).params, { requestId: id, ok: false, cancelled: true });
  assert.deepEqual(bridge.calls, []);
});

test("approval is one-shot and follows Codex decisions and turn scope", async () => {
  const bridge = fixture();
  const { epoch } = (await bridge.request("remote/status")).result;
  const threadId = randomUUID();
  const turnId = randomUUID();
  const permissions = { network: { enabled: true } };
  const output = (id) => bridge.controller.desktopOutput({ id, method: "item/permissions/requestApproval", params: { threadId, turnId, permissions } });
  assert.equal(output(10), false);
  const { requestId } = (await bridge.request("remote/pending/list")).result.data[0];
  assert.equal((await bridge.request("remote/pending/respond", { requestId, decision: "acceptForSession" }, epoch)).ok, false);
  assert.equal((await bridge.request("remote/pending/respond", { requestId, decision: "accept", permissions: {} }, epoch)).ok, true);
  assert.deepEqual(bridge.calls[0], { id: 10, result: { permissions, scope: "turn" } });
  assert.equal((await bridge.request("remote/pending/respond", { requestId, decision: "accept" }, epoch)).ok, false);
  assert((await bridge.request("remote/pending/list")).result.data.length === 0);
  output(11);
  bridge.controller.desktopInput({ id: 11, result: { permissions: {}, scope: "turn" } });
  assert((await bridge.request("remote/pending/list")).result.data.length === 0);
  bridge.controller.close();
});

test("stream sequencing and replay make reconnect deterministic", async () => {
  const bridge = fixture();
  const id = randomUUID();
  const frame = (delta) => ({ method: "item/agentMessage/delta", params: { threadId: id, delta } });
  bridge.controller.desktopOutput(frame("逐"));
  bridge.controller.desktopOutput(frame("字"));
  const { epoch } = (await bridge.request("remote/status")).result;
  const message = (await bridge.request("remote/sync", { epoch, after: 1 })).result;
  assert.equal(message.latest, 2);
  assert.equal(message.nextAfter, 2);
  assert.equal(message.complete, true);
  assert.equal(message.events[0].params.delta, "字");
  assert.equal((await bridge.request("remote/sync", { epoch: randomUUID(), after: 1 })).result.complete, false);
  bridge.controller.close();
});

test("speed selection reaches native new turns without accepting arbitrary tiers", async () => {
  const accepted = [];
  const bridge = fixture({ onNativeTurn: (entry) => accepted.push(entry) });
  const threadId = randomUUID();
  const input = [{ type: "text", text: "speed fixture" }];
  try {
    const { epoch, features } = (await bridge.request("remote/status")).result;
    assert.equal(features.serviceTiers, true);
    for (const serviceTier of ["default", "priority", "fast"]) {
      assert.equal((await bridge.request("turn/start", { threadId, input, serviceTier }, epoch)).ok, true);
      assert.equal(bridge.calls.findLast((call) => call.method === "turn/start").params.serviceTier, serviceTier);
    }
    assert.equal((await bridge.request("turn/start", { threadId, input }, epoch)).ok, true);
    assert.equal("serviceTier" in bridge.calls.findLast((call) => call.method === "turn/start").params, false);
    assert.equal((await bridge.request("turn/start", { threadId, input, serviceTier: "unavailable" }, epoch)).ok, false);
    assert.deepEqual(accepted, ["default", "priority", "fast"].map((serviceTier) => ({ serviceTier, accepted: true })));
  } finally { bridge.controller.close(); }
});

test("lost mutation replies can be checked and replayed only with the original payload", async () => {
  const bridge = fixture();
  const operationId = randomUUID();
  const threadId = randomUUID();
  const method = "turn/start";
  const args = { threadId, input: [{ type: "text", text: "synthetic receipt" }] };
  try {
    const { epoch, methods } = (await bridge.request("remote/status")).result;
    assert.ok(methods.includes("remote/operation/status"));
    assert.equal((await bridge.request(method, args, epoch, operationId)).ok, true);
    const lookup = { operationId, operationEpoch: epoch };
    assert.equal((await bridge.request("remote/operation/status", lookup)).result.state, "accepted");
    assert.equal((await bridge.request(method, { input: args.input, threadId }, epoch, operationId)).ok, true);
    assert.equal((await bridge.request(method, { ...args, input: [{ type: "text", text: "changed" }] }, epoch, operationId)).code,
      "OPERATION_ID_CONFLICT");
    assert.equal((await bridge.request("remote/operation/status", { ...lookup, operationEpoch: randomUUID() })).result.state,
      "differentEpoch");
    assert.equal(bridge.calls.filter((frame) => frame.method === method).length, 1);
  } finally { bridge.controller.close(); }
});

test("explicit replay watermarks distinguish paginated, unavailable and finished ranges", async () => {
  const bridge = fixture();
  try {
    const { epoch } = (await bridge.request("remote/status")).result;
    for (let index = 0; index < 501; index++) {
      bridge.controller.desktopOutput({ method: "turn/completed", params: { threadId: "fixture", turn: { id: String(index) } } });
    }
    const bounded = (await bridge.request("remote/sync", { epoch, after: 0, through: 2 })).result;
    assert.equal(bounded.windowAvailable, true);
    assert.equal(bounded.nextAfter, 2);
    assert.equal(bounded.latest, 501);
    assert.equal(bounded.target, 2);
    assert.equal(bounded.hasMore, false);
    assert.equal(bounded.fullResyncRequired, false);
    const missing = (await bridge.request("remote/sync", { epoch: randomUUID(), after: 0 })).result;
    assert.equal(missing.fullResyncRequired, true);
    assert.deepEqual(missing.events, []);
  } finally { bridge.controller.close(); }
});

test("desktop replay response matches the versioned Android contract fixture", async () => {
  const { request, page } = JSON.parse(await readFile(new URL("../tests/contracts/sync-window-v1.json", import.meta.url), "utf8"));
  const bridge = fixture();
  try {
    const { epoch } = (await bridge.request("remote/status")).result;
    for (const row of page.events) bridge.controller.desktopOutput({ method: row.method, params: row.params });
    const actual = (await bridge.request("remote/sync", { ...request, epoch })).result;
    assert.deepEqual({ ...actual, epoch: page.epoch, events: actual.events.map((row) => ({ ...row, epoch: page.epoch })) }, page);
  } finally { bridge.controller.close(); }
});

test("an in-flight read cannot return data after a desktop account switch", async () => {
  let switched = false;
  const bridge = fixture({ beforeNativeReply(frame) {
    if (switched || frame.method !== "thread/read") return;
    switched = true;
    bridge.controller.desktopOutput({ method: "account/updated", params: {} });
  } });
  try {
    const threadId = randomUUID();
    const { epoch } = (await bridge.request("remote/status")).result;
    assert.equal((await bridge.request("thread/read", { threadId })).code, "OPERATION_SCOPE_CHANGED");
    assert.equal(switched, true);
    assert.equal((await bridge.request("thread/read", { threadId }, epoch)).code, "OPERATION_SCOPE_CHANGED");
    assert.equal((await bridge.request("thread/read", { threadId })).ok, true);
  } finally { bridge.controller.close(); }
});

test("concurrent starts from separate phones cannot both reach native execution", async () => {
  const bridge = fixture();
  const args = { threadId: randomUUID(), input: [{ type: "text", text: "synthetic concurrent start" }] };
  try {
    const { epoch } = (await bridge.request("remote/status")).result;
    const first = bridge.request("turn/start", args, epoch);
    const second = await bridge.request("turn/start", args, epoch);
    assert.equal(second.code, "BRIDGE_BUSY");
    assert.equal((await first).ok, true);
    assert.equal(bridge.calls.filter((frame) => frame.method === "turn/start").length, 1);
  } finally { bridge.controller.close(); }
});

test("adjacent deltas are grouped without crossing item, part, turn, or completion boundaries", async () => {
  const bridge = fixture();
  const threadId = randomUUID();
  const turnId = "one";
  const delta = (text, overrides = {}) => bridge.controller.desktopOutput({
    method: "item/reasoning/summaryTextDelta",
    params: { threadId, turnId, itemId: "reason", summaryIndex: 0, delta: text, ...overrides },
  });
  try {
    delta("first");
    delta(" next");
    delta("part", { summaryIndex: 1 });
    delta("item", { itemId: "other" });
    delta("turn", { turnId: "second" });
    bridge.controller.desktopOutput({ method: "turn/completed", params: { threadId, turn: { id: turnId } } });
    delta("tail");
    const events = bridge.deliveries.filter((f) => f.type === "event");
    assert.deepEqual(events.map((f) => f.params.delta ?? f.method), ["first next", "part", "item", "turn", "turn/completed"]);
    assert.deepEqual(events.map((f) => f.seq), [1, 2, 3, 4, 5]);
    const { epoch } = (await bridge.request("remote/status")).result;
    const result = (await bridge.request("remote/sync", { epoch, after: 5 })).result;
    assert.equal(result.events[0].params.delta, "tail");
    assert.equal(result.latest, 6);
  } finally { bridge.controller.close(); }
});

test("compressed frames retain the reply header for older peers and bound decompression", () => {
  const key = randomBytes(32);
  const reply = { type: "result", id: randomUUID(), ok: true, result: "文".repeat(6_000) };
  const packed = JSON.parse(seal(key, reply, true)).sealed;
  const raw = Buffer.from(packed, "base64");
  const decipher = createDecipheriv("aes-256-gcm", key, raw.subarray(0, 12));
  decipher.setAuthTag(raw.subarray(-16));
  const legacy = JSON.parse(Buffer.concat([decipher.update(raw.subarray(12, -16)), decipher.final()]));
  assert.deepEqual({ type: legacy.type, id: legacy.id, ok: legacy.ok, packed: typeof legacy.gzip }, {
    type: "result", id: reply.id, ok: true, packed: "string",
  });
  assert.equal(legacy.result, undefined);
  const plain = JSON.parse(seal(key, reply)).sealed;
  assert.ok(packed.length < plain.length / 2);
  assert.deepEqual(unseal(key, plain), reply);
  assert.deepEqual(unseal(key, packed), reply);
  const oversized = gzipSync(Buffer.from(JSON.stringify({ text: "x".repeat(680_000) }))).toString("base64");
  assert.throws(() => unseal(key, JSON.parse(seal(key, { gzip: oversized })).sealed), { code: "ERR_BUFFER_TOO_LARGE" });
});

test("native executable discovery honors explicit configuration, environment, Store and PATH in order", async () => {
  const folder = await mkdtemp(join(tmpdir(), "codex-discovery-"));
  try {
    const configured = join(folder, "custom.exe");
    const stored = join(folder, "store.exe");
    const fallback = join(folder, "codex.exe");
    for (const path of [configured, stored, fallback]) await writeFile(path, "");
    const calls = [];
    const run = (program, args) => {
      calls.push(args);
      return calls.length === 1 ? stored : fallback;
    };
    assert.equal(officialCodex(configured, { environment: { CODEX_REMOTE_OFFICIAL_PATH: fallback }, run }), configured);
    assert.equal(officialCodex(undefined, { environment: { CODEX_REMOTE_OFFICIAL_PATH: fallback }, run }), fallback);
    assert.equal(calls.length, 0);
    assert.equal(officialCodex(undefined, { environment: {}, run }), stored);
    assert.match(calls[0].at(-1), /OpenAI\.Codex\*/u);
    assert.equal(officialCodex(undefined, { environment: {}, run: (program, args) => args.length > 1 ? "unavailable" : fallback }), fallback);
    assert.throws(() => officialCodex(join(folder, "missing.exe"), { environment: {}, run }), { code: "codexPath" });
  } finally { await rm(folder, { force: true, recursive: true }); }
});

test("arbitrary commands and local file selectors are outside the mobile interface", async () => {
  const rejected = () => { throw new Error("Unexpected native send"); };
  await assert.rejects(execute("thread/shellCommand", {}, randomUUID(), rejected), /未向手机开放/u);
  await assert.rejects(execute("turn/start", { threadId: randomUUID(), input: [{ type: "localImage", path: "C:\\example" }] }, randomUUID(), rejected), /参数无效/u);
});

test("screenshot needs an imageView item from the same turn and its real workspace", async () => {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-test-image-"));
  try {
    const cwd = join(folder, "project");
    await mkdir(cwd);
    const image = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jD1sAAAAASUVORK5CYII=", "base64");
    await writeFile(join(cwd, "image.png"), image);
    await writeFile(join(folder, "private.png"), image);
    const threadId = randomUUID();
    const turnId = randomUUID();
    const itemId = randomUUID();
    const params = { threadId, turnId, itemId };
    const rpc = (path) => async (method) => method === "thread/read"
      ? { thread: { cwd } }
      : { data: [{ turnId, item: { type: "imageView", id: itemId, path } }] };
    const result = await execute("remote/image/read", params, randomUUID(), rpc("image.png"));
    assert.equal(result.image, `data:image/png;base64,${image.toString("base64")}`);
    await assert.rejects(execute("remote/image/read", params, randomUUID(), rpc(join("..", "private.png"))), /工作区之外/u);
    await assert.rejects(execute("remote/image/read", { ...params, turnId: randomUUID() }, randomUUID(), rpc("image.png")), /没有可用/u);
  } finally { await rm(folder, { force: true, recursive: true }); }
});

test("document attachments are canonical, exclusive and placed only in the original workspace", async () => {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-test-doc-"));
  try {
    const threadId = randomUUID();
    const command = randomUUID();
    const file = { type: "file", name: "../../月度 报表.PDF", base64: Buffer.from("example note!").toString("base64") };
    const events = [];
    const rpc = async (method, params) => {
      events.push({ method, params });
      return { thread: { status: { type: "idle" }, cwd: folder } };
    };
    const attach = (input, id = command) => execute("turn/start", { threadId, input }, id, rpc);
    await attach([file]);
    const destination = join(folder, ".codex-remote-attachments");
    const relative = `${command}-月度_报表.pdf`;
    assert.deepEqual(await readdir(destination), [relative]);
    assert.equal(await readFile(join(destination, relative), "utf8"), "example note!");
    const forwarded = events.at(-1).params.input[0];
    assert.equal(forwarded.type, "text");
    assert(forwarded.text.includes(JSON.stringify(await realpath(join(destination, relative)))));
    assert(!("base64" in forwarded));
    await assert.rejects(attach([file]), /已存在/u);
    await assert.rejects(attach([{ ...file, base64: file.base64.replace(/=/gu, "") }], randomUUID()), /附件数据/u);
    await assert.rejects(attach([{ ...file, base64: Buffer.alloc(389_121).toString("base64") }], randomUUID()), /附件数据/u);
    await assert.rejects(attach([{ ...file, name: "program.exe" }], randomUUID()), /附件类型/u);
    assert.deepEqual(await readdir(destination), [relative]);
  } finally { await rm(folder, { force: true, recursive: true }); }
});

test("a mixed attachment batch keeps message order and reserves distinct paths for duplicate names", async () => {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-test-attachment-batch-"));
  try {
    const threadId = randomUUID();
    const commandId = randomUUID();
    const image = { type: "image", url: "data:image/png;base64,iVBORw0KGgo=" };
    const text = { type: "text", text: "Review these together" };
    const documents = ["First document", "Second document"].map((value) => ({
      type: "file", name: "同一 文件.TXT", base64: Buffer.from(value).toString("base64"),
    }));
    const rpc = async (method, params) => method === "thread/read"
      ? { thread: { status: { type: "idle" }, cwd: folder } }
      : params;
    const sent = await execute("turn/start", { threadId, input: [text, documents[0], image, documents[1]] }, commandId, rpc);
    assert.equal(sent.threadId, threadId);
    assert.equal(sent.clientUserMessageId, commandId);
    assert.deepEqual(sent.input[0], { ...text, text_elements: [] });
    assert.deepEqual(sent.input[2], image);
    const destination = join(folder, ".codex-remote-attachments");
    const paths = [1, 2].map((index) => join(destination, `${commandId}-${index}-同一_文件.txt`));
    for (const [index, path] of paths.entries()) {
      assert.equal(await readFile(path, "utf8"), index === 0 ? "First document" : "Second document");
      const forwarded = sent.input[index * 2 + 1];
      assert.equal(forwarded.type, "text");
      assert(forwarded.text.includes(JSON.stringify(await realpath(path))));
      assert(!("base64" in forwarded));
    }
  } finally { await rm(folder, { force: true, recursive: true }); }
});

test("a partial attachment collision leaves preexisting files untouched and removes the new file", async () => {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-test-attachment-cleanup-"));
  try {
    const destination = join(folder, ".codex-remote-attachments");
    const commandId = randomUUID();
    const occupied = `${commandId}-2-notes.txt`;
    await mkdir(destination);
    await writeFile(join(destination, occupied), "existing content");
    await writeFile(join(destination, "unrelated.txt"), "unrelated content");
    const file = { type: "file", name: "notes.txt", base64: "QQ==" };
    const calls = [];
    const rpc = async (method) => {
      calls.push(method);
      return { thread: { status: { type: "idle" }, cwd: folder } };
    };
    await assert.rejects(execute("turn/start", { threadId: randomUUID(), input: [file, file] }, commandId, rpc), /已存在/u);
    assert.deepEqual(calls, ["thread/read"]);
    assert.deepEqual((await readdir(destination)).sort(), [occupied, "unrelated.txt"].sort());
    assert.equal(await readFile(join(destination, occupied), "utf8"), "existing content");
  } finally { await rm(folder, { force: true, recursive: true }); }
});

test("attachment limits are advertised and validated before forwarding or reserving workspace files", async () => {
  const bridge = fixture();
  try {
    const status = (await bridge.request("remote/status")).result;
    assert.deepEqual(status.features.documentAttachments, { ...documentAttachments, ...attachmentUploadLimits });
    const { maxCount, maxCombinedBytes } = documentAttachments;
    const threadId = randomUUID();
    const image = (bytes) => ({ type: "image", url: `data:image/png;base64,${Buffer.alloc(bytes).toString("base64")}` });
    const file = { type: "file", name: "small.txt", base64: "QQ==" };
    const tooMany = await bridge.request("turn/start", { threadId, input: Array(maxCount + 1).fill(image(1)) }, status.epoch);
    assert.match(tooMany.error, /最多可添加 6/u);
    const tooBig = await bridge.request("turn/steer", {
      threadId, expectedTurnId: randomUUID(), input: [image(maxCombinedBytes / 2), image(maxCombinedBytes / 2 + 1)],
    }, status.epoch);
    assert.match(tooBig.error, /附件合计最大 400 KiB/u);
    const queuedFile = await bridge.request("thread/queue/add", { threadId, input: [image(1), file] }, status.epoch);
    assert.equal(queuedFile.ok, false);
    assert.deepEqual(bridge.calls, []);
    const queuedImages = await bridge.request("thread/queue/add", {
      threadId, input: [image(maxCombinedBytes / 2), image(maxCombinedBytes / 2)],
    }, status.epoch);
    assert.equal(queuedImages.ok, true);
    assert.equal(bridge.calls.at(-1).method, "thread/queue/add");
  } finally { bridge.controller.close(); }
});

test("chunked documents are scoped, resumed safely, consumed once and saved byte-for-byte", async (t) => {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-test-chunked-"));
  const threadId = randomUUID();
  const bridge = fixture({ threadRoute: () => ({ status: { type: "idle" }, cwd: folder }) });
  t.after(async () => {
    bridge.controller.close();
    await rm(folder, { recursive: true, force: true });
  });
  const { epoch } = (await bridge.request("remote/status")).result;
  const request = (method, params, id) => bridge.request(method, params, epoch, id);
  const bytes = randomBytes(780_123);
  const name = "月度 报表.TXT";
  const uploadKey = randomUUID();
  const spec = { threadId, name, bytes: bytes.length, uploadId: uploadKey };
  const start = await request("remote/attachment/start", spec);
  assert(start.ok, start.error);
  const { uploadId } = start.result;
  assert.equal(uploadId, uploadKey);
  assert.deepEqual((await request("remote/attachment/start", spec)).result, { uploadId });
  assert.equal((await request("remote/attachment/start", { ...spec, name: "其他.txt" })).ok, false);
  const received = () => request("remote/attachment/status", { uploadId });
  assert.deepEqual((await received()).result, { received: 0 });
  const chunk = (offset, bytes) => request("remote/attachment/chunk", { uploadId, offset, data: bytes.toString("base64") });
  const reference = { type: "file", name, uploadId };
  const send = (target, input, id) => request("turn/start", { threadId: target, input }, id);
  assert.equal((await send(threadId, [reference])).ok, false);
  assert.equal((await chunk(1, bytes.subarray(1, 2))).ok, false);
  const { uploadChunkBytes } = attachmentUploadLimits;
  for (let offset = 0; offset < bytes.length; offset += uploadChunkBytes) {
    const part = bytes.subarray(offset, offset + uploadChunkBytes);
    assert.deepEqual((await chunk(offset, part)).result, { received: offset + part.length });
    if (offset === 0) {
      assert.deepEqual((await received()).result, { received: part.length });
      assert.deepEqual((await chunk(offset, part)).result, { received: part.length });
      assert.equal((await chunk(offset, Buffer.from("different"))).ok, false);
    }
  }
  assert.equal((await send(randomUUID(), [reference])).ok, false);
  assert.equal((await send(threadId, [{ ...reference, name: "其他.txt" }])).ok, false);
  assert.equal((await send(threadId, [reference, reference])).ok, false);
  assert.equal(bridge.calls.filter((call) => call.method === "turn/start").length, 0);
  const commandId = randomUUID();
  const result = await send(threadId, [reference], commandId);
  assert(result.ok, result.error);
  assert.deepEqual((await send(threadId, [reference], commandId)), result);
  assert.equal((await received()).ok, false);
  assert.equal((await send(threadId, [reference])).ok, false);
  const path = join(folder, ".codex-remote-attachments", `${commandId}-月度_报表.txt`);
  assert.deepEqual(await readFile(path), bytes);
  const sends = bridge.calls.filter((call) => call.method === "turn/start");
  assert.equal(sends.length, 1);
  assert(sends[0].params.input[0].text.includes(JSON.stringify(await realpath(path))));
  assert.deepEqual((await request("remote/attachment/cancel", { uploadId })).result, { cancelled: true });
});

test("chunked upload reservations are bounded and cancelling or switching account releases them", async (t) => {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-test-attachment-reservation-"));
  const bridge = fixture({ threadRoute: () => ({ status: { type: "idle" }, cwd: folder }) });
  t.after(async () => {
    bridge.controller.close();
    await rm(folder, { recursive: true, force: true });
  });
  const { epoch } = (await bridge.request("remote/status")).result;
  const threadId = randomUUID();
  const begin = (bytes) => bridge.request("remote/attachment/start", { threadId, bytes, name: "sample.zip" }, epoch);
  const { uploadMaxBytes } = attachmentUploadLimits;
  assert.equal((await begin(uploadMaxBytes + 1)).ok, false);
  const first = (await begin(uploadMaxBytes)).result.uploadId;
  const second = (await begin(uploadMaxBytes)).result.uploadId;
  assert.equal((await begin(1)).ok, false);
  assert.equal((await bridge.request("remote/attachment/cancel", { uploadId: first }, epoch)).ok, true);
  assert.equal((await begin(1)).ok, true);
  bridge.controller.desktopOutput({ method: "account/updated", params: {} });
  assert.equal((await bridge.request("remote/attachment/chunk", {
    uploadId: second, offset: 0, data: "QQ==",
  }, epoch)).ok, false);
});

test("document writes stop on a stale turn or an attachment directory link", async () => {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-test-doc-path-"));
  try {
    const cwd = join(folder, "project");
    const other = join(folder, "outside");
    await mkdir(cwd);
    await mkdir(other);
    const link = join(cwd, ".codex-remote-attachments");
    await symlink(other, link, process.platform === "win32" ? "junction" : "dir");
    const threadId = randomUUID();
    const expectedTurnId = randomUUID();
    const input = [{ type: "file", name: "sample.txt", base64: "QQ==" }];
    const rpc = async (method) => method === "thread/turns/list"
      ? { data: [{ id: randomUUID(), status: "inProgress" }] }
      : { thread: { status: { type: "active" }, cwd } };
    await assert.rejects(execute("turn/steer", { threadId, expectedTurnId, input }, randomUUID(), rpc), /尚未发送/u);
    await assert.rejects(execute("turn/start", { threadId, input }, randomUUID(), rpc), /仍在运行/u);
    await assert.rejects(execute("turn/start", { threadId, input }, randomUUID(), async () => ({ thread: { status: { type: "idle" }, cwd } })), /直接位于原工作区/u);
    assert.deepEqual(await readdir(other), []);
  } finally { await rm(folder, { force: true, recursive: true }); }
});

test("sidebar projects retain actual identities, pins, sections, multiple workspace roots, and manual ordering", () => {
  const ids = Object.fromEntries(["pinned", "sectioned", "otherRoot", "ordinary", "loose", "attached", "invisible"].map((key) => [key, randomUUID()]));
  const section = randomUUID();
  const empty = randomUUID();
  const rootA = join(tmpdir(), "rootA");
  const rootB = join(tmpdir(), "rootB");
  const projects = [{ id: "p2", name: "Second", roots: [] }, { id: "p1", name: "First", roots: [{ path: rootA }, { path: rootB }] }];
  const threads = [
    { id: ids.pinned, name: "Native pin", section: { id: pinnedSectionId }, projectId: "p1" },
    { id: ids.sectioned, name: "Custom placed", projectId: "p1" },
    { id: ids.ordinary, name: "In original project", projectId: "p1", updatedAt: 111 },
    { id: ids.otherRoot, name: "In project's second root", cwd: join(rootB, "child"), updatedAt: 2 },
    { id: ids.loose, name: "Projectless", projectId: "p1", cwd: rootA },
    { id: ids.attached, name: "Child attachment", attachedToThreadId: ids.otherRoot },
  ];
  const metadata = {
    preferences: {
      complete: true,
      global: {
        "project-order": ["p1", "p2"], "projectless-thread-ids": [ids.loose], "pinned-project-ids": ["p2"],
        "sidebar-project-thread-orders": { p1: { threadIds: [ids.otherRoot, ids.ordinary] } },
      },
      owner: {
        "flat-project-sidebar-preferences-v1": { mode: "project", projectSortMode: "manual", manualSortVersion: 1 },
        "sidebar-custom-sections-v3": { fixture: { sections: [{ id: section, itemKeys: ["codex:thread:local:" + ids.sectioned] }], sectionOrder: [empty, section], collapsedSectionIds: [section] } },
      },
      expanded: { "sidebar-project-expanded-v1-codex:p1": true },
    },
    placement: { complete: true, threads: [{ id: ids.invisible, name: "Unavailable in current account" }] },
  };
  const catalog = { complete: true, projects, threads, sections: [{ id: pinnedSectionId, name: "Pinned" }, { id: section, name: "Custom" }, { id: empty, name: "Empty" }] };
  const layout = projectSidebar(catalog, metadata);
  assert.equal(layout.source, "desktop");
  assert.equal(layout.revision, projectSidebar(catalog, metadata).revision);
  assert.deepEqual(layout.roots.map(({ key }) => key), ["pinned", `section:${empty}`, `section:${section}`, "threads"]);
  assert.deepEqual(layout.roots[0].children.map((item) => item.threadId ?? item.key), [ids.pinned, "pinned-project:p2"]);
  assert.deepEqual(layout.roots[1].children, []);
  assert.equal(layout.roots[2].expanded, false);
  assert.equal(layout.roots[2].children[0].threadId, ids.sectioned);
  const project = layout.roots[3].children[0];
  assert.equal(project.key, "project:p1");
  assert.equal(project.expanded, true);
  assert.deepEqual(project.children.map(({ threadId }) => threadId), [ids.otherRoot, ids.ordinary]);
  assert.deepEqual(layout.roots[3].children.map((item) => item.key ?? item.threadId), ["project:p1", ids.loose]);
  assert(!JSON.stringify(layout).includes(ids.invisible));
  assert(!JSON.stringify(layout).includes(ids.attached));
});

test("sidebar pages the paired desktop's native chats and reports fallback metadata", async () => {
  const ids = [randomUUID(), randomUUID()];
  const calls = [];
  const readMetadata = async () => ({ preferences: { complete: false, global: {}, owner: {}, expanded: {} }, placement: { complete: false, threads: [], projects: [], sections: [] } });
  const result = await getSidebar(tmpdir(), async (method, params) => {
    if (method === "thread/list") {
      calls.push(params);
      return params.cursor ? { data: [{ id: ids[1] }] } : { data: [{ id: ids[0] }], nextCursor: "next" };
    }
    return { data: [] };
  }, readMetadata);
  assert.equal(result.source, "native-fallback");
  assert(result.warning);
  assert.equal(calls.length, 2);
  assert(calls.every((call) => call.currentAccountOnly === false && call.archived === false));
  assert.deepEqual(result.roots[0].children.map((node) => node.threadId), ids);
});

test("renderer placement snapshot groups live native projects without flattening them or injecting foreign paths", async () => {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-test-layout-"));
  try {
    const file = join(folder, "renderer-sidebar.json");
    const native = randomUUID();
    const upper = randomUUID();
    const lower = randomUUID();
    const threadId = randomUUID();
    const root = join(folder, "shared-project");
    const capturedAt = "2026-11-27T08:00:00.000Z";
    await writeFile(file, JSON.stringify({
      version: 1, capturedAt, grouping: "project", sorting: { projects: "manual" }, pinnedProjectIds: [],
      projectPaths: { "old-ui-id": [root], "wrong-id": [join(folder, "unknown")] },
      sections: [
        { id: upper, label: "Group", expanded: false, projectIds: ["old-ui-id", native, "wrong-id"] },
        { id: lower, label: "Retained empty", projectIds: [] },
      ],
    }));
    const mock = {
      "thread/list": { data: [{ id: threadId, name: "New original chat", projectId: native }] },
      "project/list": { data: [{ id: native, name: "Live project label", roots: [{ path: root }] }] },
      "threadSection/list": { data: [] },
    };
    const readMetadata = async () => ({ preferences: { complete: false, global: {}, owner: {}, expanded: {} }, placement: { complete: false, threads: [], projects: [], sections: [] } });
    const result = await getSidebar(folder, async (method) => mock[method], readMetadata, file);
    assert.equal(result.layoutMode, "renderer-snapshot");
    assert.equal(result.capturedAt, capturedAt);
    assert(result.warning.includes("最近一次"));
    assert.deepEqual(result.roots.map(({ key }) => key), [`section:${upper}`, `section:${lower}`]);
    assert.equal(result.roots[0].expanded, false);
    const [project] = result.roots[0].children;
    assert.equal(result.roots[0].children.length, 1);
    assert.equal(project.key, `project:${native}`);
    assert.equal(project.label, "Live project label");
    assert.equal(project.children[0].threadId, threadId);
    assert.deepEqual(result.roots[1].children, []);
  } finally { await rm(folder, { force: true, recursive: true }); }
});

test("a newer saved renderer group takes precedence over a captured placement snapshot", () => {
  const group = randomUUID();
  const native = randomUUID();
  const thread = randomUUID();
  const layout = projectSidebar({
    projects: [{ id: native, name: "Live name", roots: [] }], sections: [], complete: true,
    threads: [{ id: thread, name: "Original chat", projectId: native }],
  }, {
    preferences: {
      global: {}, expanded: {}, complete: true,
      owner: { "sidebar-custom-sections-v3": { fixture: { sections: [{ id: group, name: "Current group", itemKeys: [`codex:project:${native}`] }] } } },
    },
    placement: { threads: [], complete: true },
    renderer: { sections: [{ id: "older", label: "Older snapshot", projectIds: [native], threadIds: [] }] },
  });
  assert.deepEqual(layout.roots.map((node) => node.key), [`section:${group}`]);
  assert.equal(layout.roots[0].children[0].key, `project:${native}`);
  assert.equal(layout.roots[0].children[0].children[0].threadId, thread);
  assert.equal(layout.layoutMode, undefined);
});

test("full-thread item pagination preserves validated output deferral", async () => {
  const threadId = randomUUID();
  const received = [];
  const native = async (...request) => received.push(request);
  await execute("thread/items/list", { threadId, sortDirection: "asc", deferOutput: { commandExecution: true, mcpToolCall: true } }, randomUUID(), native);
  assert.deepEqual(received[0][1], { threadId, sortDirection: "asc", deferOutput: { commandExecution: true, mcpToolCall: true } });
  await assert.rejects(execute("thread/items/list", { threadId, turnId: "wrong", deferOutput: true }, randomUUID(), native), /参数无效/u);
  const turnId = randomUUID();
  const cursor = { type: "item", itemId: "native-item" };
  await execute("thread/items/list", { threadId, turnId, cursor }, randomUUID(), native);
  assert.deepEqual(received[1][1], { threadId, turnId, cursor });
  await assert.rejects(execute("thread/items/list", { threadId, cursor }, randomUUID(), native), /turnId/u);
});

test("original project aliases preserve filtered desktop pin and ordinary built-in rank without duplicates", () => {
  const layout = projectSidebar({
    complete: true, sections: [], threads: [], projects: [
      { id: "A", name: "One" }, { id: "B", name: "Two" }, { id: "C", name: "Three" }, { id: "D", name: "Four" },
    ],
  }, {
    preferences: {
      complete: true, expanded: {}, owner: { "flat-project-sidebar-preferences-v1": { mode: "project", projectSortMode: "updated_at" } },
      global: {
        "app-server-project-id-by-legacy-project-id-by-host": { local: { oldA: "A", oldB: "B", oldC: "C", oldD: "D" } },
        "pinned-project-ids": ["oldA", "oldD"], "project-order": ["oldD", "oldC", "oldA", "oldB"],
      },
    },
    placement: { complete: true, threads: [] },
  });
  assert.deepEqual(layout.roots.map(({ key }) => key), ["pinned", "threads"]);
  assert.deepEqual(layout.roots[0].children.map(({ key }) => key), ["pinned-project:D", "pinned-project:A"]);
  assert.deepEqual(layout.roots[1].children.map(({ key }) => key), ["project:C", "project:B"]);
});

test("sidebar structural delta updates a leaf while retaining unchanged cached siblings", () => {
  const ids = Array.from({ length: 60 }, () => randomUUID());
  const previous = { version: 1, revision: "before", source: "desktop", roots: [{ kind: "folder", key: "threads", label: "Threads", expanded: true, children: [
    { kind: "folder", key: "project:fixture", label: "Project", expanded: true, children: ids.map((threadId) => ({ kind: "thread", threadId, label: "Title", status: { type: "idle" } })) },
  ] }] };
  const current = structuredClone(previous);
  current.revision = "after";
  const changed = current.roots[0].children[0].children[3];
  changed.label = "Updated";
  changed.status.type = "active";
  const response = sidebarResponse(current, previous.revision, previous);
  assert.equal(response.baseRevision, previous.revision);
  assert.deepEqual(response.patches, [{ path: ["threads", "project:fixture"], order: ids.map((id) => `thread:${id}`), nodes: [changed] }]);
  assert(Buffer.byteLength(JSON.stringify(response)) < Buffer.byteLength(JSON.stringify(current)));
  assert.deepEqual(sidebarResponse(current, current.revision, current), { version: 1, revision: current.revision, unchanged: true });
  assert.equal(sidebarResponse(current, "unknown"), current);
});

test("sidebar refreshes threads while reusing the project catalog until it changes", async () => {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-test-sidebar-cache-"));
  let queries = 0;
  const threadId = randomUUID();
  const threads = Array.from({ length: 50 }, () => ({ id: randomUUID(), name: "Local sibling" }));
  threads.push({ id: threadId, name: "Initial title", updatedAt: 1_735_689_600 });
  const callbacks = new Map();
  const events = [];
  const controller = createController({
    sidebarHome: folder,
    readMetadata: async () => ({ preferences: { complete: true, global: {}, owner: {}, expanded: {} }, placement: { complete: true, threads: [] } }),
    send({ id, method }) {
      ++queries;
      queueMicrotask(() => controller.desktopOutput({ id, result: { data: method === "thread/list" ? threads : [] } }));
    },
    deliver(message) {
      if (message.type === "event") events.push(message);
      else callbacks.get(message.id)?.(message.result);
    },
  });
  const sidebar = (revision) => new Promise((response) => {
    const id = randomUUID();
    callbacks.set(id, response);
    controller.receive({ id, method: "remote/sidebar/get", params: { revision } });
  });
  try {
    const initial = await sidebar();
    assert.equal(queries, 3);
    assert.equal(initial.roots[0].children.find((node) => node.threadId === threadId)?.updatedAt, 1_735_689_600_000);
    assert((await sidebar(initial.revision)).unchanged);
    assert.equal(queries, 3);
    threads.at(-1).name = "New title";
    controller.desktopOutput({ method: "thread/name/updated", params: { threadId, threadName: "New title" } });
    const delta = await sidebar(initial.revision);
    assert.equal(queries, 4);
    assert.equal(delta.baseRevision, initial.revision);
    assert(delta.patches.some((patch) => patch.nodes.some((node) => node.threadId === threadId && node.label === "New title")));
    controller.desktopOutput({ method: "project/changed", params: {} });
    await sidebar(delta.revision);
    assert.equal(queries, 7);
    controller.desktopOutput({ method: "thread/reverted", params: { thread: { id: threadId } } });
    assert(events.some((event) => event.method === "thread/reverted" && event.params.thread.id === threadId));
  } finally {
    controller.close();
    await rm(folder, { force: true, recursive: true });
  }
});

test("an event just below the wire budget never stalls a replay cursor", async () => {
  const bridge = fixture();
  try {
    const { epoch } = (await bridge.request("remote/status")).result;
    const threadId = randomUUID();
    bridge.controller.desktopOutput({ method: "turn/diff/updated", params: { threadId, diff: "x".repeat(595000) } });
    const { result } = await bridge.request("remote/sync", { epoch, after: 0 });
    assert.equal(result.nextAfter, 1);
    assert.equal(result.events[0].method, "remote/reload");
    assert.equal(result.events[0].params.threadId, threadId);
    assert.equal(result.hasMore, false);
  } finally { bridge.controller.close(); }
});

test("large mobile catalog pins a bounded full snapshot across page requests", async () => {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-pages-"));
  const threads = Array.from({ length: 5000 }, (_, i) => ({ id: randomUUID(), name: "项目测试".repeat(9) + i }));
  const pending = new Map();
  const controller = createController({
    sidebarHome: folder,
    readMetadata: async () => ({ preferences: { complete: true, global: {}, owner: {}, expanded: {} },
      placement: { complete: true, threads: [] } }),
    send({ id, method, params }) {
      const start = Number(params.cursor ?? 0);
      const data = method === "thread/list" ? threads.slice(start, start + 150) : [];
      const nextCursor = data.length === 150 ? String(start + 150) : null;
      queueMicrotask(() => controller.desktopOutput({ id, result: { data, nextCursor } }));
    },
    deliver(message) { pending.get(message.id)?.(message); },
  });
  const request = params => new Promise(resolve => {
    const id = randomUUID();
    pending.set(id, resolve);
    controller.receive({ id, method: "remote/sidebar/get", params });
  });
  try {
    const { result: first } = await request({ paged: true });
    assert.equal(first.sidebarPage, 1);
    assert.equal(first.offset, 0);
    const page = { paged: true, pageRevision: first.revision };
    assert.equal((await request({ ...page, offset: 42 })).ok, false);
    assert.equal((await request({ ...page, pageRevision: "missing", offset: 0 })).ok, false);
    const bytes = [Buffer.from(first.data, "base64")];
    controller.desktopOutput({ method: "project/changed", params: {} });
    const same = await request({ paged: true, revision: first.revision });
    assert.equal(same.result.unchanged, true);
    assert.equal((await request({ ...page, offset: bytes[0].length })).result.revision, first.revision);
    threads[0].name = "new";
    controller.desktopOutput({ method: "project/changed", params: {} });
    assert.notEqual((await request({ paged: true })).result.revision, first.revision);
    for (let offset = bytes[0].length; offset < first.bytes;) {
      const response = await request({ ...page, offset });
      assert(Buffer.byteLength(JSON.stringify(response)) < 600000);
      assert.equal(response.result.revision, first.revision);
      assert.equal(response.result.offset, offset);
      const data = Buffer.from(response.result.data, "base64");
      assert(data.length);
      bytes.push(data);
      offset += data.length;
    }
    const all = JSON.parse(Buffer.concat(bytes));
    assert.equal(all.roots[0].children.length, threads.length);
    assert.notEqual(all.roots[0].children[0].label, "new");
    assert.equal(all.revision, first.revision);
  } finally {
    controller.close();
    await rm(folder, { recursive: true, force: true });
  }
});
