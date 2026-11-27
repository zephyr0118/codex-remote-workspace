import assert from "node:assert/strict";
import { randomBytes, randomUUID } from "node:crypto";
import { mkdir, mkdtemp, readFile, readdir, realpath, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { PassThrough } from "node:stream";
import test from "node:test";
import { pipeFrames, wireDesktop } from "./bridge.mjs";
import { createController } from "./controller.mjs";
import { documentAttachments, execute } from "./operations.mjs";
import { connectRelay, decodeKey, seal, serviceUrl, unseal } from "./protocol.mjs";
import { getSidebar, pinnedSectionId, projectSidebar, sidebarResponse } from "./sidebar.mjs";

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

function fixture() {
  const calls = [];
  const deliveries = [];
  const replies = new Map();
  const controller = createController({
    experimental: true,
    send(frame, guard) {
      if (guard) assert.equal(guard(), true);
      calls.push(frame);
      if (frame.method) {
        const result = ({
          "thread/read": { thread: { status: { type: "notLoaded" } } },
          "project/read": { project: { roots: [{ path: "C:\\fixture" }] } },
        })[frame.method] ?? { received: true };
        queueMicrotask(() => controller.desktopOutput({ id: frame.id, result }));
      }
    },
    deliver(frame) {
      deliveries.push(frame);
      if (frame.type === "result") replies.get(frame.id)?.(frame);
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

test("relay URLs require TLS outside localhost and reject credentials", () => {
  assert.equal(serviceUrl("wss://relay.example").href, "wss://relay.example/v1/desktop");
  assert.equal(serviceUrl("ws://127.0.0.1:3131").href, "ws://127.0.0.1:3131/v1/desktop");
  assert.throws(() => serviceUrl("ws://relay.example"));
  assert.throws(() => serviceUrl("wss://fake:credential@relay.example"));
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
    assert.deepEqual(status.features.documentAttachments, documentAttachments);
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

test("sidebar pages only current-account native chats and reports fallback metadata", async () => {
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
  assert(calls.every((call) => call.currentAccountOnly && call.archived === false));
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

test("sidebar cache answers same revision without querying native catalog and invalidates on thread change", async () => {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-test-sidebar-cache-"));
  let queries = 0;
  const threadId = randomUUID();
  const threads = Array.from({ length: 50 }, () => ({ id: randomUUID(), name: "Local sibling" }));
  threads.push({ id: threadId, name: "Initial title" });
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
    assert((await sidebar(initial.revision)).unchanged);
    assert.equal(queries, 3);
    threads.at(-1).name = "New title";
    controller.desktopOutput({ method: "thread/name/updated", params: { threadId, threadName: "New title" } });
    const delta = await sidebar(initial.revision);
    assert.equal(queries, 6);
    assert.equal(delta.baseRevision, initial.revision);
    assert(delta.patches.some((patch) => patch.nodes.some((node) => node.threadId === threadId && node.label === "New title")));
    controller.desktopOutput({ method: "thread/reverted", params: { thread: { id: threadId } } });
    assert(events.some((event) => event.method === "thread/reverted" && event.params.thread.id === threadId));
  } finally {
    controller.close();
    await rm(folder, { force: true, recursive: true });
  }
});
