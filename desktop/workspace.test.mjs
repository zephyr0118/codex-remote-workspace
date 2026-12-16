import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { mkdir, mkdtemp, readdir, realpath, rename, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { createController } from "./controller.mjs";
import { createFileDownloads, createWorkspaceBrowser, inspectProject, parseProjectGitStatus, validateWorkspaceRoots, workspaceList, workspaceProject } from "./workspace.mjs";

async function fixture(t) {
  const directory = await mkdtemp(join(await realpath(tmpdir()), "codex-workspace-"));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const root = await realpath(await mkdir(join(directory, "允许目录"), { recursive: true }));
  const outside = await realpath(await mkdir(join(directory, "其他目录"), { recursive: true }));
  return { root, outside };
}

test("selected project roots enforce path boundaries and page UTF-8 text", async (t) => {
  const { root, outside } = await fixture(t);
  await mkdir(join(root, "src"));
  await mkdir(join(root, "node_modules"));
  await writeFile(join(root, "src", "配置.txt"), "第一行\r\n第二行\n第三行");
  await writeFile(join(root, ".env"), "fixture secret");
  await writeFile(join(root, ".env.example"), "fixture sample");
  await writeFile(join(root, "invalid.txt"), Buffer.from([0xff, 0, 0xff]));
  await writeFile(join(root, "oversize.txt"), Buffer.alloc(262_145, 97));
  await writeFile(join(outside, "private.txt"), "outside project");
  await symlink(outside, join(root, "redirect"), process.platform === "win32" ? "junction" : "dir");
  const rpc = async () => ({ project: { roots: [{ path: root }] } });
  const call = (method, params = {}) => inspectProject(method, { projectId: "sample", ...params }, rpc);
  const directory = await call("remote/project/files");
  assert.deepEqual(directory.entries.map((entry) => entry.name), [".env.example", "invalid.txt", "oversize.txt", "src"]);
  assert.equal(directory.entries.find((entry) => entry.name === "src").type, "directory");
  assert.deepEqual(await call("remote/project/file/read", { relativePath: "src/配置.txt", startLine: 2, lineCount: 1 }), {
    relativePath: "src/配置.txt", startLine: 2, endLine: 2, totalLines: 3, text: "第二行",
  });
  const first = await call("remote/project/file/read", { relativePath: "src/配置.txt", includeRevision: true });
  assert.match(first.revision, /^[0-9a-f]{64}$/u);
  assert.equal((await call("remote/project/file/read", { relativePath: "src/配置.txt", revision: first.revision })).text, first.text);
  await writeFile(join(root, "src", "配置.txt"), "新的合成内容");
  await assert.rejects(call("remote/project/file/read", { relativePath: "src/配置.txt", revision: first.revision }), /内容已变化/u);
  for (const relativePath of [".env", "../其他目录/private.txt", "redirect/private.txt", "src\\配置.txt", "invalid.txt", "oversize.txt"]) {
    await assert.rejects(call("remote/project/file/read", { relativePath }));
  }
  await assert.rejects(call("remote/project/files", { rootIndex: 1 }));
});

test("git status separates index and worktree and exposes a bounded local diff", async (t) => {
  const { root, outside } = await fixture(t);
  const git = (...args) => execFileSync("git", ["-C", root, ...args], { stdio: "ignore" });
  git("init", "--quiet", "--initial-branch=main");
  await writeFile(join(root, "example.txt"), "before\n");
  git("add", "--", "example.txt");
  git("-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "commit", "--quiet", "-m", "Seed project");
  await writeFile(join(root, "example.txt"), "staged\n");
  git("add", "--", "example.txt");
  await writeFile(join(root, "example.txt"), "after\n");
  await writeFile(join(root, "new file.txt"), "a new file\n");
  const rpc = async () => ({ project: { roots: [{ path: root }, { path: outside }] } });
  const call = (method, params = {}) => inspectProject(method, { projectId: "sample", ...params }, rpc);
  const status = await call("remote/project/git/status");
  assert.equal(status.isGitRepo, true);
  assert.equal(status.branch, "main");
  assert.deepEqual(status.changed.map(({ relativePath, indexStatus, worktreeStatus }) =>
    [relativePath, indexStatus, worktreeStatus]), [["example.txt", "M", "M"], ["new file.txt", "?", "?"]]);
  assert.equal(status.commits[0].subject, "Seed project");
  assert.deepEqual(await call("remote/project/git/status", { rootIndex: 1 }), { isGitRepo: false });
  assert.match((await call("remote/project/git/diff", { relativePath: "example.txt" })).patch, /-before\r?\n\+after/u);
  assert.match((await call("remote/project/git/diff", { relativePath: "new file.txt" })).patch, /\+a new file/u);
  await assert.rejects(call("remote/project/git/diff", { relativePath: "../other.txt" }));
  assert.deepEqual(parseProjectGitStatus("# branch.head demo\0# branch.upstream origin/demo\0# branch.ab +2 -3\0"), {
    branch: "demo", upstream: "origin/demo", ahead: 2, behind: 3, changed: [],
  });
});

test("workspace browser reports configured roots and lists real child folders", async (t) => {
  const { root, outside } = await fixture(t);
  await mkdir(join(root, "项目 A", "源代码"), { recursive: true });
  await mkdir(join(outside, "私有资料"));
  await writeFile(join(root, "readme.txt"), "fixture");
  await symlink(outside, join(root, "外部链接"), process.platform === "win32" ? "junction" : "dir");

  assert.deepEqual(validateWorkspaceRoots([root, root]), [root]);
  assert.throws(() => validateWorkspaceRoots(root), /workspaceRoots/u);
  assert.throws(() => validateWorkspaceRoots(["../relative"]), /workspaceRoots/u);
  const browser = createWorkspaceBrowser([root]);
  const { roots: [{ id: rootId, name }] } = await browser.list({});
  assert.equal(name, "允许目录");
  assert.deepEqual(await browser.list({ rootId }), { entries: [{ name: "项目 A", relativePath: "项目 A" }] });
  assert.deepEqual(await browser.list({ rootId, relativePath: "项目 A" }), {
    entries: [{ name: "源代码", relativePath: "项目 A/源代码" }],
  });
  assert.deepEqual(await createWorkspaceBrowser().list({}), { roots: [] });
  await assert.rejects(browser.list({ rootId: randomUUID() }), /未允许/u);
  for (const relativePath of [outside, "../其他目录", "项目 A/../其他目录", "项目 A\\源代码", "外部链接", "项目 A//源代码"]) {
    await assert.rejects(browser.list({ rootId, relativePath }));
    assert.throws(() => browser.select({ rootId, relativePath, folderName: "意外创建" }));
  }
  assert.deepEqual(await readdir(outside), ["私有资料"]);
  assert.deepEqual((await createWorkspaceBrowser([join(root, "外部链接")]).list({})).roots, []);
});

test("workspace browser paginates folders and detects a replaced selection", async (t) => {
  const { root } = await fixture(t);
  await Promise.all(Array.from({ length: 103 }, (_, index) => mkdir(join(root, `dir-${String(index).padStart(3, "0")}`))));
  const browser = createWorkspaceBrowser([root]);
  const { roots: [{ id: rootId }] } = await browser.list({});
  const first = await browser.list({ rootId });
  assert.equal(first.entries.length, 100);
  assert.equal(first.nextCursor, "dir-099");
  const second = await browser.list({ rootId, cursor: first.nextCursor });
  assert.deepEqual(second.entries.map(({ name }) => name), ["dir-100", "dir-101", "dir-102"]);
  assert.equal(second.nextCursor, undefined);
  const selection = browser.select({ rootId, relativePath: "dir-000" });
  assert.equal(selection.verify(), true);
  await rename(join(root, "dir-000"), join(root, "moved"));
  await mkdir(join(root, "dir-000"));
  assert.equal(selection.verify(), false);
});

test("workspace project creation is negotiated, scoped, epoch checked and idempotent", async (t) => {
  const { root } = await fixture(t);
  const calls = [];
  const waiting = new Map();
  const observations = [];
  let nativeFailure;
  const controller = createController({
    experimental: true, workspaceRoots: [root],
    send(frame, guard) {
      assert.equal(guard(), true);
      calls.push(frame);
      queueMicrotask(() => controller.desktopOutput(nativeFailure ? { id: frame.id, error: nativeFailure } : {
        id: frame.id, result: { project: { id: "workspace-project", name: frame.params.name } },
      }));
    },
    deliver(response) { waiting.get(response.id)?.(response); },
    onRpc: (entry) => observations.push(entry),
  });
  t.after(controller.close);
  function request(method, params = {}, epoch, id = randomUUID()) {
    return new Promise((resolve) => {
      waiting.set(id, (response) => { waiting.delete(id); resolve(response); });
      controller.receive({ id, method, params, epoch });
    });
  }

  const status = (await request("remote/status")).result;
  assert.ok(status.methods.includes(workspaceList));
  assert.ok(status.methods.includes(workspaceProject));
  const { roots: [{ id: rootId }] } = (await request(workspaceList)).result;
  assert.equal((await request(workspaceProject, { rootId, name: "新项目", folderName: "错误轮次" }, randomUUID())).ok, false);
  assert.equal((await request(workspaceProject, { rootId, name: "新项目", folderName: ".." }, status.epoch)).ok, false);
  assert.equal((await request(workspaceProject, { rootId, name: "新项目", folderName: "COM1.txt" }, status.epoch)).ok, false);

  const commandId = randomUUID();
  const params = { rootId, relativePath: "", name: "新项目", folderName: "新项目目录" };
  const created = await request(workspaceProject, params, status.epoch, commandId);
  assert.deepEqual(created.result, { project: { id: "workspace-project", name: "新项目" } });
  assert.deepEqual(await request(workspaceProject, params, status.epoch, commandId), created);
  assert.deepEqual(await readdir(root), ["新项目目录"]);
  assert.equal(calls.length, 1);
  assert.deepEqual(calls[0].params, {
    name: "新项目", roots: [{ path: join(root, "新项目目录") }], idempotencyKey: commandId,
  });
  assert.equal((await request(workspaceProject, params, status.epoch)).ok, false);
  assert.equal((await request(workspaceProject, { rootId, relativePath: "新项目目录", name: "已有目录" }, status.epoch)).ok, true);
  nativeFailure = { code: -32602, message: "测试拒绝" };
  const refused = await request(workspaceProject, { rootId, name: "新项目", folderName: "暂未注册" }, status.epoch);
  assert.equal(refused.ok, false);
  assert.match(refused.error, /文件夹已建立/u);
  assert.ok((await readdir(root)).includes("暂未注册"));
  assert.ok(observations.some(({ method, ok, code }) => method === workspaceProject && !ok && code === -32602));
  assert.ok(observations.some(({ method, ok, code }) => method === workspaceProject && !ok && code === "REQUEST_FAILED"));
  assert.ok(observations.some(({ method, ok }) => method === workspaceProject && ok));
  assert.ok(observations.every((entry) => !Object.values(entry).includes("新项目")));
});

test("ordinary RPC expires at 10 seconds and heavy thread reads get 25 seconds", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const delivered = [];
  const observations = [];
  const controller = createController({ send() {}, deliver: (entry) => delivered.push(entry), onRpc: (entry) => observations.push(entry) });
  t.after(controller.close);
  const regular = randomUUID();
  const heavy = randomUUID();
  controller.receive({ id: regular, method: "model/list" });
  controller.receive({ id: heavy, method: "thread/list" });
  await new Promise(setImmediate);
  t.mock.timers.tick(10_000);
  await new Promise(setImmediate);
  assert.deepEqual(delivered.map(({ id }) => id), [regular]);
  t.mock.timers.tick(14_999);
  await new Promise(setImmediate);
  assert.equal(delivered.length, 1);
  t.mock.timers.tick(1);
  await new Promise(setImmediate);
  assert.deepEqual(delivered.map(({ id }) => id), [regular, heavy]);
  assert.deepEqual(observations.map(({ code }) => code), ["TIMEOUT", "TIMEOUT"]);
});

test("conversation files transfer binary chunks and reject changed files, cross-thread reuse and protected paths", async t => {
  const { root, outside } = await fixture(t);
  const d = createFileDownloads();
  const threadId = randomUUID(), turnId = randomUUID(), itemId = randomUUID();
  const delivery = await mkdtemp(join(await realpath(process.cwd()), "download-test-"));
  t.after(() => rm(delivery, { recursive: true, force: true }));
  const external = join(delivery, "报告 1.pdf");
  const rpc = async method => method === "thread/read" ? { thread: { cwd: root } }
    : { data: [{ turnId, item: { id: itemId, type: "agentMessage", text: "[报告](" + external + ")" } }] };
  const start = path => d.request("remote/file/open", { threadId, turnId, itemId, path }, rpc);
  const chunk = (id, offset, tid = threadId) => d.request("remote/file/chunk", { id, offset, threadId: tid }, rpc);
  const bytes = Buffer.alloc(700001, 251);
  const file = join(root, "文件.zip");
  await writeFile(file, bytes);
  const { id, size } = await start("文件.zip");
  const data = [];
  for (let offset = 0; offset < size;) {
    const result = await chunk(id, offset);
    assert.equal(result.offset, offset);
    const part = Buffer.from(result.data, "base64");
    data.push(part);
    offset += part.length;
  }
  assert.deepEqual(Buffer.concat(data), bytes);
  await assert.rejects(chunk(id, 0, randomUUID()));
  await writeFile(file, "updated");
  await assert.rejects(chunk(id, 0));
  for (const path of [".env", "desktop-pairing.json", "../other", "a.key", ".ssh/id_rsa", "auth.json"]) {
    await assert.rejects(start(path), /保护|回退/u);
  }
  await writeFile(external, "");
  assert.equal((await start(external)).size, 0);
  await assert.rejects(start(external.slice(0, -2)), /原回复/u);
  await assert.rejects(start(join(delivery, "other.pdf")));
});

test("native attachments require the original turn, message and part", async () => {
  const d = createFileDownloads();
  const threadId = randomUUID(), turnId = randomUUID(), itemId = randomUUID();
  const args = { threadId, turnId, itemId, attachmentIndex: 1 };
  const rpc = async () => ({ data: [{ turnId, item: { id: itemId, type: "userMessage",
    content: [{ type: "text", text: "hello" }, { type: "image", url: "data:image/png;base64,AQID" }] } }] });
  const info = await d.request("remote/file/open", args, rpc);
  assert.equal(info.name, "图片.png");
  assert.equal((await d.request("remote/file/chunk", { threadId, id: info.id, offset: 0 }, rpc)).data, "AQID");
  await assert.rejects(d.request("remote/file/open", { ...args, attachmentIndex: 0 }, rpc));
  await assert.rejects(d.request("remote/file/open", { ...args, turnId: randomUUID() }, rpc));
  d.clear();
  await assert.rejects(d.request("remote/file/chunk", { threadId, id: info.id, offset: 0 }, rpc));
});
