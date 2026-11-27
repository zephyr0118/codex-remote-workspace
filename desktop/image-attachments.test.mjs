import assert from "node:assert/strict";
import { randomBytes, randomUUID } from "node:crypto";
import { mkdir, mkdtemp, readdir, realpath, rename, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { pathToFileURL } from "node:url";
import { documentAttachments, execute, methods } from "./operations.mjs";
import { seal } from "./protocol.mjs";

const png = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jD1sAAAAASUVORK5CYII=", "base64");

async function fixture(t) {
  const folder = await mkdtemp(join(tmpdir(), "codex-remote-test-image-preview-"));
  t.after(() => rm(folder, { recursive: true, force: true }));
  const cwd = join(folder, "project");
  await mkdir(cwd);
  const query = { threadId: randomUUID(), turnId: randomUUID(), itemId: randomUUID() };
  const request = (method, path, more) => execute(method, { ...query, ...more }, randomUUID(), async (rpc, params) => {
    assert.equal(params.threadId, query.threadId);
    if (rpc === "thread/read") return { thread: { cwd } };
    assert.equal(rpc, "thread/items/read");
    return { data: [{ turnId: query.turnId, item: { id: query.itemId, type: "imageView", path } }] };
  });
  return { folder, cwd, request };
}

test("two MiB screenshots round trip via advertised chunks below the encrypted frame budget", async (t) => {
  const { cwd, request } = await fixture(t);
  assert(methods.includes("remote/image/info") && methods.includes("remote/image/chunk"));
  const name = "界面截图 screenshot.png";
  const path = join(await realpath(cwd), name);
  const bytes = Buffer.alloc(2 * 1024 * 1024, 0xa9);
  png.copy(bytes);
  await writeFile(path, bytes);
  const url = pathToFileURL(path).href;
  const info = await request("remote/image/info", url);
  assert.equal(info.name, name);
  assert.equal(info.bytes, bytes.length);
  assert.equal(info.mime, "image/png");
  assert.equal(info.chunkBytes, 384 * 1024);
  assert.match(info.revision, /^[0-9a-f]{64}$/u);

  const key = randomBytes(32);
  const chunks = [];
  for (let offset = 0; offset < info.bytes; offset += info.chunkBytes) {
    const part = await request("remote/image/chunk", url, { offset, revision: info.revision });
    assert.equal(part.offset, offset);
    const data = Buffer.from(part.data, "base64");
    assert.equal(data.length, Math.min(info.chunkBytes, bytes.length - offset));
    const envelope = { type: "result", id: randomUUID(), ok: true, result: part };
    assert(Buffer.byteLength(JSON.stringify(envelope)) < 600_000);
    assert(Buffer.byteLength(seal(key, envelope)) < 1_000_000);
    chunks.push(data);
  }
  assert.equal(chunks.length, 6);
  assert.deepEqual(Buffer.concat(chunks), bytes);
  await assert.rejects(request("remote/image/read", name), /420 KB/u);
  await assert.rejects(request("remote/image/chunk", name, { offset: -1, revision: info.revision }), /偏移|offset/u);

  await writeFile(path, Buffer.concat([bytes, Buffer.of(0)]));
  await assert.rejects(request("remote/image/info", url), /2 MiB/u);
});

test("screenshot chunks use the native turn item and revalidate paths and revisions", async (t) => {
  const { folder, cwd, request } = await fixture(t);
  const outside = join(folder, "outside");
  const inside = join(cwd, "assets");
  await mkdir(outside);
  await mkdir(inside);
  const name = "image.png";
  const path = join(inside, name);
  await writeFile(path, png);
  await writeFile(join(outside, name), png);
  const source = join("assets", name);
  const info = await request("remote/image/info", source);
  assert.deepEqual(await request("remote/image/read", source), {
    name, image: "data:image/png;base64," + png.toString("base64"),
  });
  await assert.rejects(request("remote/image/info", source, { turnId: randomUUID() }), /没有可用/u);
  await assert.rejects(request("remote/image/info", source, { itemId: randomUUID() }), /没有可用/u);
  await assert.rejects(request("remote/image/info", join("..", "outside", name)), /工作区之外/u);
  await assert.rejects(request("remote/image/info", pathToFileURL(join(outside, name)).href), /工作区之外/u);
  await assert.rejects(request("remote/image/info", "file://unapproved.invalid/image.png"), /截图地址无效/u);
  await assert.rejects(request("remote/image/info", pathToFileURL(path).href + "?unknown=1"), /截图地址无效/u);

  await writeFile(path, Buffer.concat([png, Buffer.of(1)]));
  const chunk = (revision) => request("remote/image/chunk", source, { offset: 0, revision });
  await assert.rejects(chunk(info.revision), /截图已更新/u);
  const changed = await request("remote/image/info", source);
  assert.notEqual(changed.revision, info.revision);

  await rename(inside, join(cwd, "renamed-assets"));
  await symlink(outside, inside, process.platform === "win32" ? "junction" : "dir");
  await assert.rejects(chunk(changed.revision), /工作区之外/u);
});

test("preview metadata sniffs JPEG and WebP and rejects unsupported data", async (t) => {
  const { cwd, request } = await fixture(t);
  await writeFile(join(cwd, "photo.jpg"), Buffer.concat([Buffer.from("ffd8ff", "hex"), Buffer.alloc(12)]));
  await writeFile(join(cwd, "graphic.webp"), Buffer.from("524946460400000057454250", "hex"));
  await writeFile(join(cwd, "not-image.png"), Buffer.alloc(12));
  assert.equal((await request("remote/image/info", "photo.jpg")).mime, "image/jpeg");
  assert.equal((await request("remote/image/info", "graphic.webp")).mime, "image/webp");
  await assert.rejects(request("remote/image/info", "not-image.png"), /不支持的格式/u);
});

test("developer documents and environment examples are allowed while environment secrets are excluded", async (t) => {
  const { cwd } = await fixture(t);
  const expected = "py js mjs ts tsx jsx java kt go rs c cpp h cs swift rb php sql sh ps1 bat yaml yml toml ini xml html css scss diff patch env.example svg png jpg jpeg webp";
  for (const suffix of expected.split(" ")) assert(documentAttachments.extensions.includes(suffix), suffix);
  const threadId = randomUUID();
  const manifest = (names) => ({
    threadId,
    input: names.map((name) => ({ type: "file", name, base64: "YQ==" })),
  });
  const rpc = async (method, params) => method === "thread/read" ? { thread: { cwd } } : params;
  const names = ["index.TSX", "server.kt", "change.patch", ".ENV.EXAMPLE", "env.example"];
  const id = randomUUID();
  const result = await execute("turn/start", manifest(names), id, rpc);
  assert.equal(result.input.length, names.length);
  const suffixes = await readdir(join(cwd, ".codex-remote-attachments"));
  assert(suffixes.includes(id + "-1-index.tsx"));
  assert(suffixes.includes(id + "-4-attachment.env.example"));
  assert(suffixes.includes(id + "-5-attachment.env.example"));
  for (const secret of [".env", "server.env", ".env.production", "env.example.private", "config.env.example.ps1.exe"]) {
    await assert.rejects(execute("turn/start", manifest([secret]), randomUUID(), rpc), /附件类型/u);
  }
});
