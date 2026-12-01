import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createHash, createHmac, randomBytes, randomUUID } from "node:crypto";
import { mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { createServer as reserve } from "node:net";
import { tmpdir } from "node:os";
import { delimiter, dirname, join, resolve } from "node:path";
import { createInterface } from "node:readline";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { decodeKey, seal, serviceUrl, unseal } from "./protocol.mjs";

const challenge = process.argv.includes("--lan");

async function pairFixture(directory, relayFile) {
  if (directory) {
    if (challenge) throw new Error("--lan requires a local relay executable and no external pairing directory");
    try {
      const desktop = JSON.parse(readFileSync(join(directory, "pairing-desktop.json"), "utf8"));
      const phone = JSON.parse(readFileSync(join(directory, "pairing-phone.json"), "utf8"));
      const url = serviceUrl(desktop.relayUrl);
      const key = decodeKey(desktop.key);
      if (url.protocol !== "wss:" || url.origin !== serviceUrl(phone.url).origin || !key.equals(decodeKey(phone.key)) ||
        typeof desktop.token !== "string" || typeof phone.token !== "string" || desktop.token === phone.token) {
        throw new Error("These profiles do not share one WSS test relay");
      }
      return { desktop, phone, key };
    } catch { throw new Error("Could not read the two isolated WSS test pairing profiles"); }
  }
  if (!relayFile) throw new Error("Use node official-smoke.mjs <Windows relay executable> or set CODEX_REMOTE_SMOKE_PAIRING_DIR");
  const lock = reserve();
  await new Promise((done) => lock.listen(0, "127.0.0.1", done));
  const port = lock.address().port;
  await new Promise((done) => lock.close(done));
  const addr = `127.0.0.1:${port}`;
  const key = randomBytes(32);
  const desktop = { relayUrl: `ws://${addr}`, token: randomBytes(32).toString("base64url"), key: key.toString("base64"),
    ...(challenge ? { lanMode: true } : {}) };
  const phone = { url: desktop.relayUrl, token: randomBytes(32).toString("base64url") };
  const relay = spawn(resolve(relayFile), [], {
    env: { ...process.env, RELAY_LISTEN: addr, RELAY_DESKTOP_TOKEN: desktop.token, RELAY_PHONE_TOKEN: phone.token,
      RELAY_REQUIRE_CHALLENGE: challenge ? "true" : "false" },
    windowsHide: true, stdio: ["ignore", "ignore", "pipe"],
  });
  relay.stderr.resume();
  return { desktop, phone, key, relay };
}

const { desktop, phone: mobileProfile, key, relay } = await pairFixture(process.env.CODEX_REMOTE_SMOKE_PAIRING_DIR, process.argv[2]);
const folder = mkdtempSync(join(tmpdir(), "codex-remote-official-"));
const phoneEndpoint = serviceUrl(mobileProfile.url);
phoneEndpoint.pathname = "/v1/phone";
const health = new URL(phoneEndpoint);
health.protocol = health.protocol === "wss:" ? "https:" : "http:";
health.pathname = "/healthz";
const sockets = new Set();
const events = [];
const nativeDeltas = [];
let emitFixtureDelta;
const model = createServer((req, res) => {
  req.resume();
  if (!req.url.endsWith("/responses")) { res.writeHead(404).end(); return; }
  const message = { id: "msg_fixture", type: "message", role: "assistant", status: "in_progress", content: [] };
  const send = (payload) => res.write(`event: ${payload.type}\ndata: ${JSON.stringify(payload)}\n\n`);
  res.writeHead(200, { "content-type": "text/event-stream", connection: "keep-alive", "cache-control": "no-cache" });
  send({ type: "response.created", response: { id: "resp_fixture", object: "response", status: "in_progress", model: "fixture", output: [] } });
  send({ type: "response.output_item.added", output_index: 0, item: message });
  send({ type: "response.content_part.added", output_index: 0, content_index: 0, item_id: message.id, part: { type: "output_text", text: "", annotations: [] } });
  res.on("close", () => clearTimeout(delta));
  emitFixtureDelta = (delta) => send({ type: "response.output_text.delta", output_index: 0, content_index: 0, item_id: message.id, delta });
  const delta = setTimeout(() => emitFixtureDelta("实时测试"), 120);
});
model.on("connection", (socket) => { sockets.add(socket); socket.on("close", () => sockets.delete(socket)); });
await new Promise((done) => model.listen(0, "127.0.0.1", done));

const config = join(folder, "desktop-pairing.json");
writeFileSync(config, JSON.stringify({ relayUrl: desktop.relayUrl, token: desktop.token, key: desktop.key,
  ...(challenge ? { lanMode: true } : {}) }));
writeFileSync(join(folder, "config.toml"), `model_provider = "local_fixture"\nmodel = "fixture"\n[model_providers.local_fixture]\nname = "Local test server"\nbase_url = "http://127.0.0.1:${model.address().port}/v1"\nwire_api = "responses"\nrequires_openai_auth = false\nrequest_max_retries = 0\nstream_max_retries = 0\n`);

let child;
let phone;
let lines;
let ordinal = 0;
let bridgeEpoch;
let stderr = "";
const nativeRequests = new Map();
const mobileRequests = new Map();

async function until(predicate, label, timeout = 12_000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    const value = predicate();
    if (value) return value;
    await delay(25);
  }
  throw new Error(`Timed out waiting for ${label}`);
}

function call(map, key, send, method) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => { map.delete(key); reject(new Error(`Integration request timed out: ${method}`)); }, 15_000);
    map.set(key, (error, result) => {
      clearTimeout(timer);
      map.delete(key);
      if (error) reject(new Error(error));
      else resolve(result);
    });
    send();
  });
}

function native(method, params) {
  const id = ++ordinal;
  return call(nativeRequests, id, () => child.stdin.write(JSON.stringify({ id, method, params }) + "\n"), method);
}

function mobile(method, params = {}, id = randomUUID()) {
  return call(mobileRequests, id, () => phone.send(seal(key, { id, method, params, epoch: bridgeEpoch })), method);
}

async function connectPhone() {
  let ready = false;
  let online = false;
  phone = new WebSocket(phoneEndpoint);
  phone.addEventListener("open", () => phone.send(JSON.stringify(challenge ? { type: "hello" } : { token: mobileProfile.token })));
  phone.addEventListener("message", ({ data }) => {
    const message = JSON.parse(data);
    if (challenge && message.type === "challenge") {
      const verifier = createHash("sha256").update(mobileProfile.token).digest();
      const proof = createHmac("sha256", verifier).update(`codex-remote-lan-v1:phone:${message.nonce}`).digest("hex");
      phone.send(JSON.stringify({ type: "authenticate", proof }));
    }
    if (message.type === "ready") ready = true;
    if (message.type === "peer") online = message.online;
    if (message.sealed) {
      const response = unseal(key, message.sealed);
      if (response.type === "event") events.push(response);
      else if (response.type === "result") mobileRequests.get(response.id)?.(response.ok ? undefined : response.error, response.result);
    }
  });
  await until(() => ready && online, "desktop relay presence");
}

try {
  const deadline = Date.now() + 7000;
  let healthy = false;
  while (!healthy && Date.now() < deadline) {
    try { healthy = (await fetch(health, { signal: AbortSignal.timeout(1600) })).ok; } catch {}
    if (!healthy) await delay(75);
  }
  assert(healthy, "configured test relay should report healthy");
  const env = { ...process.env, PATH: dirname(process.execPath) + delimiter + process.env.PATH,
    CODEX_HOME: folder, CODEX_REMOTE_DESKTOP_CONFIG: config, CODEX_REMOTE_LOG_DIR: folder,
    CODEX_APP_SERVER_EXIT_ON_STDIN_CLOSE: "true", CODEX_INTERNAL_ORIGINATOR_OVERRIDE: "codex_work_desktop" };
  delete env.OPENAI_API_KEY;
  const bundle = dirname(fileURLToPath(import.meta.url));
  child = spawn(join(bundle, "codex-remote-launcher.exe"), ["app-server"], { env, windowsHide: true, stdio: ["pipe", "pipe", "pipe"] });
  child.stderr.on("data", (chunk) => { stderr = (stderr + chunk).slice(-4200); });
  lines = createInterface({ input: child.stdout });
  lines.on("line", (text) => {
    const frame = JSON.parse(text);
    nativeRequests.get(frame.id)?.(frame.error?.message, frame.result);
    if (frame.method === "item/agentMessage/delta") nativeDeltas.push(frame.params?.delta);
  });
  await native("initialize", { clientInfo: { name: "codex_work_desktop", version: "1" }, capabilities: { experimentalApi: true } });
  if (process.env.CODEX_REMOTE_SMOKE_SEND_INITIALIZED === "1") {
    child.stdin.write('{"method":"initialized"}\n');
  }
  await connectPhone();
  const status = await mobile("remote/status");
  bridgeEpoch = status.epoch;
  assert.equal(status.protocol, 1);
  assert(status.methods.includes("turn/steer"));
  assert.equal(status.features.documentAttachments.maxBytes, 389_120);
  const { uploadMaxBytes, uploadChunkBytes } = status.features.documentAttachments;
  assert.equal(uploadMaxBytes, 32 * 1024 * 1024);
  assert(status.methods.includes("remote/sidebar/get"));
  assert(status.methods.includes("remote/project/create"));
  const project = (await native("project/create", { name: "隔离测试项目", roots: [{ path: folder }], idempotencyKey: randomUUID() })).project;
  assert((await mobile("project/list")).data.some((item) => item.id === project.id));
  const thread = (await mobile("thread/start", { projectId: project.id })).thread;
  assert.equal(thread.projectId, project.id);
  assert.equal((await mobile("thread/read", { threadId: thread.id })).thread.id, thread.id);
  const documentInput = { type: "file", name: "项目 文件.txt", base64: Buffer.from("isolated file").toString("base64") };
  const largeDocument = randomBytes(780_123);
  const largeName = "项目样例.zip";
  const { uploadId } = await mobile("remote/attachment/start", { threadId: thread.id, name: largeName, bytes: largeDocument.length });
  for (let offset = 0; offset < largeDocument.length; offset += uploadChunkBytes) {
    const part = largeDocument.subarray(offset, offset + uploadChunkBytes);
    const receipt = await mobile("remote/attachment/chunk", { uploadId, offset, data: part.toString("base64") });
    assert.equal(receipt.received, offset + part.length);
  }
  const input = [{ type: "text", text: "Local fixture only" }, documentInput, { type: "file", name: largeName, uploadId }];
  const startId = randomUUID();
  const opened = (await mobile("turn/start", { threadId: thread.id, input }, startId)).turn;
  assert.equal((await mobile("turn/start", { threadId: thread.id, input }, startId)).turn.id, opened.id);
  const uploads = join(folder, ".codex-remote-attachments");
  assert.deepEqual(readdirSync(uploads), [`${startId}-1-项目_文件.txt`, `${startId}-2-${largeName}`]);
  assert.equal(readFileSync(join(uploads, `${startId}-1-项目_文件.txt`), "utf8"), "isolated file");
  assert.deepEqual(readFileSync(join(uploads, `${startId}-2-${largeName}`)), largeDocument);
  await until(() => events.find((entry) => entry.method === "turn/started" && entry.params.threadId === thread.id), "original turn started");
  const delta = await until(() => events.find((entry) => entry.method === "item/agentMessage/delta" && entry.params.threadId === thread.id), "real streaming delta");
  assert.equal(delta.params.delta, "实时测试");
  const liveSidebar = await mobile("remote/sidebar/get");
  const findThread = (nodes) => nodes.flatMap((node) => node.children ? findThread(node.children) : [node])
    .find((node) => node.threadId === thread.id);
  assert.equal(findThread(liveSidebar.roots)?.status?.type, "active");
  const checkpoint = events.at(-1).seq;
  const disconnected = new Promise((done) => phone.addEventListener("close", done, { once: true }));
  phone.close();
  await disconnected;
  emitFixtureDelta("断线补看");
  await until(() => nativeDeltas.includes("断线补看"), "native delta while the phone is disconnected");
  assert(!events.some((entry) => entry.params?.delta === "断线补看"));
  await connectPhone();
  const offlineReplay = await mobile("remote/sync", { epoch: bridgeEpoch, after: checkpoint });
  assert(offlineReplay.complete);
  assert(offlineReplay.events.some((entry) => entry.params.delta === "断线补看"));
  const queued = await mobile("remote/queue", { threadId: thread.id, text: "next" });
  const queuedId = queued.queuedSubmission?.id;
  if (queuedId) await mobile("thread/queue/delete", { threadId: thread.id, queuedSubmissionId: queuedId });
  const steerId = randomUUID();
  const steerName = "转向.md";
  const steerBytes = Buffer.from("isolated file");
  const steeredUpload = (await mobile("remote/attachment/start", { threadId: thread.id, name: steerName, bytes: steerBytes.length })).uploadId;
  await mobile("remote/attachment/chunk", { uploadId: steeredUpload, offset: 0, data: steerBytes.toString("base64") });
  await mobile("turn/steer", { threadId: thread.id, expectedTurnId: opened.id, input: [
    { type: "text", text: "local steering" },
    { type: "file", name: steerName, uploadId: steeredUpload },
  ] }, steerId);
  assert.equal(readFileSync(join(uploads, `${steerId}-转向.md`), "utf8"), "isolated file");
  await mobile("turn/interrupt", { threadId: thread.id, turnId: opened.id });
  await until(() => events.find((entry) => entry.method === "turn/completed" && entry.params.turn.id === opened.id), "original turn completed");
  const sidebar = await mobile("remote/sidebar/get");
  const projectNode = sidebar.roots.find((entry) => entry.key === "threads")?.children.find((entry) => entry.key === "project:" + project.id);
  assert(projectNode?.children.some((entry) => entry.threadId === thread.id));
  assert(sidebar.source === "native-fallback" && sidebar.warning);
  assert.deepEqual(await mobile("remote/sidebar/get", { revision: sidebar.revision }), { version: 1, revision: sidebar.revision, unchanged: true });
  await mobile("project/update", { projectId: project.id, name: "隔离项目已重命名" });
  const eventCheckpoint = events.at(-1)?.seq ?? 0;
  await mobile("remote/thread/pin", { threadId: thread.id, pinned: true });
  await until(() => events.find((entry) => entry.seq > eventCheckpoint && entry.method === "remote/sidebar/changed"), "sidebar change notice");
  const refreshed = await mobile("remote/sidebar/get");
  assert.notEqual(sidebar.revision, refreshed.revision);
  assert.equal(refreshed.roots.find((entry) => entry.key === "threads")?.children.find((entry) => entry.key === "project:" + project.id)?.label, "隔离项目已重命名");
  assert(refreshed.roots.find((entry) => entry.key === "pinned")?.children.some((entry) => entry.threadId === thread.id));
  await mobile("remote/thread/pin", { threadId: thread.id, pinned: false });
  const pageArgs = { threadId: thread.id, limit: 12, sortDirection: "asc", deferOutput: { commandExecution: true, mcpToolCall: true } };
  const [items, duplicatePage, statusDuringRead] = await Promise.all([
    mobile("thread/items/list", pageArgs),
    mobile("thread/items/list", pageArgs),
    mobile("remote/status"),
  ]);
  assert.deepEqual(duplicatePage, items);
  assert.equal(statusDuringRead.epoch, bridgeEpoch);
  assert(items.data.length > 0);
  const anchor = items.data[0];
  const afterAnchor = await mobile("thread/items/list", { threadId: thread.id, turnId: anchor.turnId, cursor: { type: "item", itemId: anchor.item.id }, sortDirection: "asc", limit: 12 });
  assert(afterAnchor.data.every(({ item }) => item.id !== anchor.item.id));
  const grouping = randomUUID();
  const empty = randomUUID();
  const beforeOverlay = events.at(-1)?.seq ?? 0;
  writeFileSync(join(folder, "renderer-sidebar.json"), JSON.stringify({
    version: 1, pinnedProjectIds: [], sections: [
      { id: grouping, label: "桌面分组", expanded: true, projectIds: [project.id] },
      { id: empty, label: "空分组", expanded: false, projectIds: [] },
    ],
  }));
  await until(() => events.find((entry) => entry.seq > beforeOverlay && entry.method === "remote/sidebar/changed"), "captured renderer layout update");
  const grouped = await mobile("remote/sidebar/get");
  assert.equal(grouped.layoutMode, "renderer-snapshot");
  assert(!grouped.roots.some((entry) => entry.key === "threads"));
  assert(grouped.roots.find((entry) => entry.key === `section:${grouping}`)?.children[0].children.some((entry) => entry.threadId === thread.id));
  assert.deepEqual(grouped.roots.find((entry) => entry.key === `section:${empty}`)?.children, []);
  phone.close();
  await connectPhone();
  const replay = await mobile("remote/sync", { epoch: bridgeEpoch, after: 0 });
  assert(replay.complete);
  assert(replay.events.some((entry) => entry.method === "item/agentMessage/delta"));
  const search = await mobile("thread/search", { searchTerm: "Local fixture only", limit: 10, sortKey: "updated_at", sortDirection: "desc" });
  assert(search.data.some((match) => match.thread.id === thread.id && typeof match.snippet === "string"));
  const beforeRevert = events.at(-1)?.seq ?? 0;
  await mobile("thread/revert", { threadId: thread.id, beforeTurnId: opened.id });
  await until(() => events.find((entry) => entry.seq > beforeRevert && entry.method === "thread/reverted" && entry.params.threadId === thread.id), "native reverted notification");
  const afterRevert = await mobile("thread/items/list", { threadId: thread.id, limit: 12 });
  assert(afterRevert.data.every((item) => item.turnId !== opened.id));
  assert.deepEqual(readdirSync(uploads).sort(), [
    `${startId}-1-项目_文件.txt`, `${startId}-2-${largeName}`, `${steerId}-${steerName}`,
  ].sort());
  console.log("Verified encrypted phone -> WebSocket relay -> Windows launcher -> official desktop App Server: sidebar revision, native project create/rename, pin/unpin, full-thread history and item anchors, live delta, exact offline replay, native search and history revert, idempotent send, inline and chunked documents, queue, same-turn steering and stop.");
} catch (error) {
  console.error(error.message);
  if (stderr) console.error(stderr.replaceAll(folder, "<isolated fixture>"));
  process.exitCode = 1;
} finally {
  phone?.close();
  lines?.close();
  for (const socket of sockets) socket.destroy();
  model.close();
  child?.stdin.end();
  if (child && child.exitCode === null) await Promise.race([delay(3200), new Promise((done) => child.once("exit", done))]);
  if (child && child.exitCode === null) child.kill();
  if (relay && relay.exitCode === null) relay.kill();
  try { rmSync(folder, { recursive: true, force: true }); } catch {}
}
