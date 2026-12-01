import { execFileSync, spawn } from "node:child_process";
import { randomBytes, randomUUID } from "node:crypto";
import { once } from "node:events";
import { copyFile, mkdir, mkdtemp, readFile, realpath, unlink, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { createServer as reservePort } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { mobileChatFixture } from "../tests/mobile-chat-fixtures.mjs";

if (Number(process.versions.node.split(".")[0]) < 22) {
  throw new Error(`USB 预览需要 Node.js 22 或以上，当前运行的是 ${process.version}。`);
}

const root = fileURLToPath(new URL("../", import.meta.url));
const adb = process.env.CODEX_PREVIEW_ADB || "adb.exe";
const python = process.env.CODEX_PREVIEW_PYTHON || "python.exe";
const emulatorLan = process.argv.includes("--emulator-lan");
const historyShowcase = process.argv.includes("--history-showcase");
const projectShowcase = process.argv.includes("--project-showcase");
const profileShowcase = /^--profile-showcase=([AB])$/u.exec(
  process.argv.find((arg) => arg.startsWith("--profile-showcase=")) ?? "",
)?.[1];
const relayRecoveryShowcase = process.argv.includes("--relay-recovery-showcase");
const chatShowcase = historyShowcase || projectShowcase || Boolean(profileShowcase) || process.argv.includes("--chat-showcase");
if (emulatorLan && !/^emulator-\d+$/u.test(execFileSync(adb, ["get-serialno"], { encoding: "utf8" }).trim())) {
  throw new Error("请通过 ANDROID_SERIAL 选择要用于局域网预览的 Android Emulator。");
}
const directory = await realpath(await mkdtemp(join(tmpdir(), "codex-remote-usb-")));
const workspaces = join(directory, "Workspaces");
const sandboxProject = join(workspaces, "PreviewProject");
const extraProject = join(workspaces, "SecondProject");
const home = join(directory, "codex-home");
const desktopPairing = join(home, "desktop-pairing.json");
const phonePairing = join(directory, "phone-pairing.json");
for (const folder of [workspaces, sandboxProject, extraProject, home]) await mkdir(folder);
if (chatShowcase) {
  const git = (...args) => execFileSync("git", ["-C", sandboxProject, "-c", "core.hooksPath=NUL", ...args], { stdio: "ignore" });
  await mkdir(join(sandboxProject, "src"));
  await writeFile(join(sandboxProject, "src", "Demo.kt"), 'val mode = "legacy"\n');
  git("init", "--quiet");
  git("add", "--", "src/Demo.kt");
  git("-c", "user.name=Fixture", "-c", "user.email=fixture@localhost", "commit", "--quiet", "-m", "Seed emulator fixture");
  if (process.argv.includes("--inspector-showcase")) {
    await writeFile(join(sandboxProject, "src", "Demo.kt"), 'val mode = "modern"\n');
  }
}
const image = process.env.CODEX_REMOTE_PREVIEW_IMAGE ? join(sandboxProject, "large-preview.png") : "";
if (image) await copyFile(process.env.CODEX_REMOTE_PREVIEW_IMAGE, image);

function listen(server) {
  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", () => resolve(server.address().port));
  });
}

async function respond(req, res) {
  if (!image && !chatShowcase) req.resume();
  if (!req.url.endsWith("/responses")) { res.writeHead(404).end(); return; }
  const id = "resp_" + randomUUID();
  const item = { id: "msg_" + randomUUID(), type: "message", role: "assistant", status: "in_progress", content: [] };
  const response = { id, object: "response", status: "in_progress", model: "preview", output: [] };
  const format = (type, fields) => `event: ${type}\ndata: ${JSON.stringify({ type, ...fields })}\n\n`;
  const send = (type, fields) => res.write(format(type, fields));
  let prompt = "";
  let serviceTier;
  let patchApplied = false;
  if (image || chatShowcase) {
    const chunks = [];
    let input;
    try {
      for await (const chunk of req) chunks.push(chunk);
      ({ input, service_tier: serviceTier } = JSON.parse(Buffer.concat(chunks).toString("utf8")));
    } catch { res.writeHead(400).end(); return; }
    const user = Array.isArray(input) ? input.findLastIndex((entry) => entry.role === "user") : -1;
    const userParts = user >= 0 && Array.isArray(input[user].content) ? input[user].content : [];
    prompt = userParts.map((part) => part.text ?? "").join("\n").trim();
    if (chatShowcase && prompt === "preview-diff") {
      patchApplied = input.slice(user + 1).some((entry) => entry.call_id?.startsWith("call_demo_patch_"));
      if (!patchApplied) {
        const change = "*** Begin Patch\n*** Update File: src/Demo.kt\n@@\n-val mode = \"legacy\"\n+val mode = \"modern\"\n*** End Patch";
        const call = { id: "ctc_" + randomUUID(), type: "custom_tool_call", call_id: "call_demo_patch_" + randomUUID(),
          name: "apply_patch", input: change, status: "completed" };
        res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
        send("response.created", { response });
        send("response.output_item.added", { output_index: 0, item: { ...call, input: "", status: "in_progress" } });
        send("response.custom_tool_call_input.delta", { item_id: call.id, output_index: 0, delta: change });
        send("response.output_item.done", { output_index: 0, item: call });
        res.end(format("response.completed", { response: { ...response, status: "completed", output: [call] } }));
        return;
      }
    }
    if (image && userParts.some((part) => part.text?.trim() === "preview-image") &&
        !input.slice(user + 1).some((entry) => entry.name === "view_image" || entry.call_id?.startsWith("call_preview_"))) {
      const args = JSON.stringify({ path: image });
      const call = { id: "fc_" + randomUUID(), type: "function_call", call_id: "call_preview_" + randomUUID(),
        name: "view_image", arguments: args, status: "completed" };
      res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
      send("response.created", { response });
      send("response.output_item.added", { output_index: 0, item: { ...call, status: "in_progress", arguments: "" } });
      send("response.function_call_arguments.delta", { item_id: call.id, output_index: 0, delta: args });
      send("response.output_item.done", { output_index: 0, item: call });
      res.end(format("response.completed", { response: { ...response, status: "completed", output: [call] } }));
      return;
    }
  }
  const content = { type: "output_text", text: "", annotations: [] };
  const longReply = chatShowcase && prompt === "preview-markdown";
  const renderFixture = chatShowcase ? mobileChatFixture(prompt) : undefined;
  const speedProbe = chatShowcase && prompt === "preview-speed";
  const patchSaved = patchApplied && (await readFile(join(sandboxProject, "src", "Demo.kt"), "utf8")).includes('"modern"');
  const historyIndex = historyShowcase ? /^history-qa-(\d{3})$/u.exec(prompt)?.[1] : undefined;
  const profileReply = profileShowcase && prompt === "qa-desktop-profile" ? [`验收电脑 ${profileShowcase} 的历史回复。`] : undefined;
  const chunks = renderFixture?.chunks ?? profileReply ?? (historyIndex ? [`合成历史回复 QA-HISTORY-${historyIndex}。用于验证跨页查找和定位。`] : longReply ? markdownDemoChunks() : patchApplied ? (patchSaved ? [
    "检查 `src/Demo.kt:1` 的文件变更。\n\n",
    "补丁验收完成。",
  ] : ["示例补丁未写入，请检查测试环境的工作区权限。"]) : speedProbe ? [
    `验收：${serviceTier === "priority" ? "Fast" : serviceTier == null ? "标准" : "未知档位"}。`,
  ] : prompt === "preview-drop-ack" ? ["V3 回执恢复样例完成。"] : [
    "USB 预览已连通。\n\n",
    "这条消息经过本机 Codex App Server 和加密中转，正在流式显示。\n\n",
    "你可以返回导航，切换项目并继续会话。",
  ]);
  res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
  send("response.created", { response });
  send("response.output_item.added", { output_index: 0, item });
  send("response.content_part.added", { output_index: 0, content_index: 0, item_id: item.id, part: content });
  const interval = renderFixture?.intervalMs ?? (historyIndex ? 1 : longReply ? 24 : 250);
  const timers = chunks.map((delta, index) => setTimeout(() =>
    send("response.output_text.delta", { output_index: 0, content_index: 0, item_id: item.id, delta }),
    interval * (index + 1)));
  timers.push(setTimeout(() => {
    const text = chunks.join("");
    const part = { ...content, text };
    const completed = { ...item, status: "completed", content: [part] };
    send("response.output_text.done", { output_index: 0, content_index: 0, item_id: item.id, text });
    send("response.content_part.done", { output_index: 0, content_index: 0, item_id: item.id, part });
    send("response.output_item.done", { output_index: 0, item: completed });
    res.end(format("response.completed", {
      response: { ...response, status: "completed", output: [completed],
        usage: { input_tokens: 0, input_tokens_details: { cached_tokens: 0 }, output_tokens: 0,
          output_tokens_details: { reasoning_tokens: 0 }, total_tokens: 0 } },
    }));
  }, interval * (chunks.length + 1) + (historyIndex ? 0 : 100)));
  res.on("close", () => timers.forEach(clearTimeout));
}

function markdownDemoChunks() {
  const fence = String.fromCharCode(96).repeat(3);
  const sample = [
    "# 远程工作台排版验证",
    "> [!TIP]\n> 这段内容由本地验收脚本生成，用于检查流式渲染、滚动和复制。",
    [fence + "kotlin", ...Array.from({ length: 34 }, (_, index) => `val previewLine${index + 1} = "fixture"`), fence].join("\n"),
    "- [x] 查看实时 Markdown",
    "- [ ] 检查横向滚动",
    "## 构建输出",
    ...Array.from({ length: 8 }, (_, index) => [
      `### 步骤 ${index + 1}`,
      "",
      "在手机上阅读这段较长的说明。代码块与表格保持各自的宽度。向上滚动后，新输出仍会继续到达。",
      "",
      `${fence}kotlin`,
      `val stage${index + 1} = listOf("desktop-bridge", "encrypted-relay", "android-renderer")`,
      `println(stage${index + 1}.joinToString(separator = " -> "))`,
      fence,
      "",
      "| 步骤 | 预期结果 |",
      "| --- | --- |",
      "| 同步 | 手机显示实际回复并保留正文和完整换行 |",
      "| 验收 | 检查键盘边界、长代码横向滚动与复制 |",
    ].join("\n")),
    "### 已完成",
    "这行用于在 Android 上确认流式回复结束。",
  ].join("\n\n");
  const characters = Array.from(sample);
  const chunks = [];
  for (let offset = 0; offset < characters.length; offset += 19) {
    chunks.push(characters.slice(offset, offset + 19).join(""));
  }
  return chunks;
}

let relay;
let bridge;
let qr;
let model;
let reversed;
let input;
let nativeLines;
let port;
let stop;
const stopped = new Promise((resolve) => { stop = resolve; });
process.on("SIGINT", stop);
process.on("SIGTERM", stop);

try {
  const listener = reservePort();
  port = await listen(listener);
  await new Promise((resolve) => listener.close(resolve));
  const address = `127.0.0.1:${port}`;
  const desktopToken = randomBytes(32).toString("base64url");
  const phoneToken = randomBytes(32).toString("base64url");
  const key = randomBytes(32).toString("base64");
  const mode = emulatorLan ? { lanMode: true } : {};
  const phoneAddress = emulatorLan ? `10.0.2.2:${port}` : address;
  await writeFile(desktopPairing, JSON.stringify({ relayUrl: `ws://${address}`, token: desktopToken, key,
    workspaceRoots: [workspaces], ...mode }));
  const name = profileShowcase ? `验收电脑 ${profileShowcase}` : undefined;
  await writeFile(phonePairing, JSON.stringify({ url: `ws://${phoneAddress}`, token: phoneToken, key, name, ...mode }));

  model = createServer(respond);
  const modelPort = await listen(model);
  await writeFile(join(home, "config.toml"), `model_provider = "local_preview"
model = "${chatShowcase ? 'gpt-6.2-sol' : 'preview'}"
${chatShowcase ? 'sandbox_mode = "workspace-write"\napproval_policy = "never"\n[windows]\nsandbox = "unelevated"' : ''}
[model_providers.local_preview]
name = "USB preview fixture"
base_url = "http://127.0.0.1:${modelPort}/v1"
wire_api = "responses"
requires_openai_auth = false
request_max_retries = 0
stream_max_retries = 0
`);
  const relayExe = join(directory, "relay.exe");
  console.log("正在构建本机中转并启动独立预览…");
  execFileSync("go.exe", ["build", "-o", relayExe, "./cmd/relay"], { cwd: join(root, "relay"), stdio: "inherit" });
  const createRelay = () => spawn(relayExe, [], { windowsHide: true, stdio: ["ignore", "ignore", "inherit"],
    env: { ...process.env, RELAY_LISTEN: address, RELAY_DESKTOP_TOKEN: desktopToken, RELAY_PHONE_TOKEN: phoneToken,
      RELAY_REQUIRE_CHALLENGE: emulatorLan ? "true" : "false" } });
  relay = createRelay();
  let healthy = false;
  for (let i = 0; i < 50 && !healthy; i++) {
    try { healthy = (await fetch(`http://${address}/healthz`, { signal: AbortSignal.timeout(500) })).ok; } catch {}
    if (!healthy) await delay(100);
  }
  if (!healthy) throw new Error("本机中转没有启动");

  const env = { ...process.env, CODEX_HOME: home, CODEX_REMOTE_DESKTOP_CONFIG: desktopPairing, CODEX_REMOTE_LOG_DIR: home,
    CODEX_APP_SERVER_EXIT_ON_STDIN_CLOSE: "true", CODEX_INTERNAL_ORIGINATOR_OVERRIDE: "codex_work_desktop",
    CODEX_REMOTE_PROJECT_FOLDER_HINT: extraProject };
  delete env.OPENAI_API_KEY;
  if (process.argv.includes("--trace")) env.CODEX_REMOTE_PREVIEW_TRACE = "1";
  const dropUploadReceipt = process.argv.includes("--drop-upload-ack");
  const dropQueueReceipt = process.argv.includes("--drop-queue-ack");
  const delayStartReceipt = process.argv.includes("--delay-start-ack");
  if (dropUploadReceipt) env.CODEX_REMOTE_PREVIEW_DROP_UPLOAD_ACK = "1";
  if (dropQueueReceipt) env.CODEX_REMOTE_PREVIEW_DROP_QUEUE_ACK = "1";
  if (delayStartReceipt) env.CODEX_REMOTE_PREVIEW_DELAY_START_ACK = "1";
  const faultArguments = process.argv.includes("--v3-drop-first-ack") || dropUploadReceipt || dropQueueReceipt || delayStartReceipt
    ? ["--import", new URL("../tests/drop-preview-receipt.mjs", import.meta.url).href] : [];
  bridge = spawn(process.execPath, [...faultArguments, join(root, "desktop", "bridge.mjs"), "app-server"], {
    env, windowsHide: true, stdio: ["pipe", "pipe", "inherit"],
  });
  nativeLines = createInterface({ input: bridge.stdout });
  let ordinal = 0;
  const pending = new Map();
  let onTurnCompleted = () => {};
  nativeLines.on("line", (line) => {
    try {
      const frame = JSON.parse(line);
      pending.get(frame.id)?.(frame);
      if (frame.method === "turn/completed") onTurnCompleted(frame.params);
    } catch {}
  });
  const native = (method, params) => new Promise((resolve, reject) => {
    const id = ++ordinal;
    const timer = setTimeout(() => { pending.delete(id); reject(new Error(`等待 Codex 请求超时：${method}`)); }, 12_000);
    pending.set(id, (frame) => {
      pending.delete(id);
      clearTimeout(timer);
      if (frame.error) reject(new Error(frame.error.message));
      else resolve(frame.result);
    });
    bridge.stdin.write(JSON.stringify({ id, method, params }) + "\n");
  });
  await native("initialize", { clientInfo: { name: "codex_work_desktop", version: "1" }, capabilities: { experimentalApi: true } });
  const { project } = await native("project/create", {
    name: "USB 示例项目", roots: [{ path: sandboxProject }], idempotencyKey: randomUUID(),
  });
  if (projectShowcase) {
    const entries = Array.from({ length: 24 }, (_, index) => {
      const name = "QA 项目 " + String(index + 1).padStart(2, "0");
      return [name, name];
    });
    for (const [name, folder] of [
      ...entries.reverse(),
      ["同名工作区", "Picker-Archive"],
      ["同名工作区", "Picker-Current"],
    ]) {
      const path = join(workspaces, folder);
      await mkdir(path);
      await native("project/create", { name, roots: [{ path }], idempotencyKey: randomUUID() });
    }
  }
  const { thread } = await native("thread/start", { projectId: project.id, cwd: sandboxProject,
    ...(chatShowcase ? { sandbox: "workspace-write", approvalPolicy: "never" } : {}) });
  async function completePreviewTurn(text) {
    const completed = new Promise((resolve) => {
      onTurnCompleted = ({ threadId, turn }) => { if (threadId === thread.id) resolve(turn); };
    });
    await native("turn/start", { threadId: thread.id, input: [{ type: "text", text }] });
    const turn = await Promise.race([completed, delay(12_000, undefined, { ref: false })]);
    if (turn?.status !== "completed") throw new Error(`合成会话消息未完成：${text}`);
  }
  if (historyShowcase) {
    for (let index = 1; index <= 220; index++) {
      const text = `history-qa-${String(index).padStart(3, "0")}`;
      await completePreviewTurn(text);
      if (index % 50 === 0) console.log(`已生成 ${index} 轮本地测试消息`);
    }
    await native("thread/name/set", { threadId: thread.id, name: "历史查找 · 220 轮" });
  } else if (profileShowcase) {
    await completePreviewTurn("qa-desktop-profile");
    await native("thread/name/set", { threadId: thread.id, name: `隔离测试 ${profileShowcase} · 会话` });
  } else {
    await native("turn/start", { threadId: thread.id, input: [{ type: "text", text: "检查 USB 预览连接" }] });
  }
  if (!emulatorLan) {
    execFileSync(adb, ["reverse", "--no-rebind", `tcp:${port}`, `tcp:${port}`], { stdio: "inherit" });
    reversed = true;
  }

  if (!process.argv.includes("--no-qr")) {
    qr = spawn(python, [join(root, "scripts", "Show-PairingQr.pyw"), "--preview-file", phonePairing],
      { windowsHide: true, stdio: "inherit" });
    qr.on("error", () => console.error("无法启动配对码窗口，请检查 Python 或使用预览配对文件。"));
  }
  console.log(`${emulatorLan ? "模拟器局域网" : "USB"}预览已就绪 · ${phoneAddress}`);
  console.log(`测试配对文件  ${phonePairing}`);
  console.log(`手机端可浏览 Workspaces，并选取 SecondProject 或新建子文件夹。`);
  if (chatShowcase) console.log("在样例会话发送 preview-markdown，检查长回复中的代码块、表格和流式滚动。发送 preview-diff 检查示例 Git 补丁。");
  console.log(`桌面选择器测试目录  ${extraProject}`);
  console.log(process.argv.includes("--no-qr")
    ? "在 Android 远程工作台粘贴或导入测试配对信息。结束时输入 q 或按 Ctrl+C。"
    : "打开 Android 远程工作台，扫描配对码或导入测试配对文件。结束时输入 q 或按 Ctrl+C。");
  if (relayRecoveryShowcase) console.log("输入 relay-off / relay-on 模拟中转中断和恢复，保持独立桥接及 Codex 继续运行。");
  input = createInterface({ input: process.stdin });
  let changingRelay = false;
  input.on("line", async (line) => {
    const action = line.trim().toLowerCase();
    if (action === "q") stop();
    if (!relayRecoveryShowcase || changingRelay) return;
    if (action === "relay-off" && relay?.exitCode === null && relay.signalCode === null) {
      changingRelay = true;
      try {
        const ended = once(relay, "exit");
        relay.kill();
        await ended;
        relay = undefined;
        console.log("独立测试中转已停止。");
      } finally { changingRelay = false; }
    } else if (action === "relay-on" && (!relay || relay.exitCode !== null || relay.signalCode !== null)) {
      relay = createRelay();
      console.log("独立测试中转正在恢复。");
    }
  });
  bridge.once("exit", stop);
  await stopped;
} finally {
  input?.close();
  nativeLines?.close();
  if (reversed) {
    try { execFileSync(adb, ["reverse", "--remove", `tcp:${port}`], { stdio: "ignore" }); } catch {}
  }
  qr?.kill();
  bridge?.stdin.end();
  relay?.kill();
  model?.closeAllConnections();
  model?.close();
  await Promise.allSettled([unlink(desktopPairing), unlink(phonePairing)]);
}
