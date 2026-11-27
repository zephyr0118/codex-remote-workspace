import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { mkdir, mkdtemp, readdir, realpath, rename, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { createController } from "./controller.mjs";
import { createWorkspaceBrowser, validateWorkspaceRoots, workspaceList, workspaceProject } from "./workspace.mjs";

async function fixture(t) {
  const directory = await mkdtemp(join(await realpath(tmpdir()), "codex-workspace-"));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const root = await realpath(await mkdir(join(directory, "允许目录"), { recursive: true }));
  const outside = await realpath(await mkdir(join(directory, "其他目录"), { recursive: true }));
  return { root, outside };
}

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
