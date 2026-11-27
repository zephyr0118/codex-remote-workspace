import { lstat, mkdir, open, realpath, stat, unlink } from "node:fs/promises";
import { basename, isAbsolute, join, relative, resolve, sep, win32 } from "node:path";
import { uuid } from "./protocol.mjs";
import { listNativePages, pinnedSectionId } from "./sidebar.mjs";

const invalid = (field) => new Error(`参数无效：${field}`);
export const object = (value) => value !== null && typeof value === "object" && !Array.isArray(value);
const bounded = (max) => (value) => typeof value === "string" && value.length > 0 && value.length <= max && !value.includes("\0");
const either = (...values) => (value) => values.includes(value);
const nullable = (guard) => (value) => value === null || guard(value);
const bool = (value) => typeof value === "boolean";
const id = (value) => typeof value === "string" && uuid.test(value);
const itemId = bounded(256);
const name = bounded(300);
const effort = either("none", "minimal", "low", "medium", "high", "xhigh", "max");
const items = (guard, max) => (value) => Array.isArray(value) && value.length <= max && value.every(guard);
const list = { cursor: bounded(4096), limit: (value) => Number.isInteger(value) && value > 0 && value <= 160 };
const attachmentFolder = ".codex-remote-attachments";
export const documentAttachments = Object.freeze({
  maxBytes: 380 * 1024,
  multiple: true,
  maxCount: 6,
  maxCombinedBytes: 400 * 1024,
  extensions: Object.freeze(["pdf", "txt", "md", "csv", "json", "docx", "xlsx", "log", "zip"]),
});

function select(raw, allowed, required = []) {
  const result = {};
  for (const [key, guard] of Object.entries(allowed)) {
    if (raw[key] === undefined && !required.includes(key)) continue;
    if (raw[key] !== undefined && guard(raw[key])) result[key] = raw[key];
    else throw invalid(key);
  }
  return result;
}

function parseDocument(item) {
  if (!bounded(255)(item.name)) throw invalid("附件名称");
  const basename = win32.basename(item.name).normalize("NFC");
  const extension = win32.extname(basename).slice(1).toLowerCase();
  if (!documentAttachments.extensions.includes(extension)) throw new Error("手机暂不支持此附件类型");
  const stem = basename.slice(0, -extension.length - 1).replace(/[^\p{L}\p{N}_-]+/gu, "_");
  const name = `${Array.from(stem).slice(0, 72).join("") || "attachment"}.${extension}`;
  if (typeof item.base64 !== "string" || item.base64.length > Math.ceil(documentAttachments.maxBytes / 3) * 4 || /[^A-Za-z0-9+/=]/u.test(item.base64)) throw invalid("附件数据");
  const bytes = Buffer.from(item.base64, "base64");
  if (!bytes.length || bytes.length > documentAttachments.maxBytes || bytes.toString("base64") !== item.base64) throw invalid("附件数据");
  return { type: "file", name, bytes };
}

function input(items, allowDocument = false) {
  if (!Array.isArray(items) || !items.length || items.length > 8) throw invalid("input");
  let count = 0;
  let bytes = 0;
  const result = [];
  for (const item of items) {
    if (!object(item)) throw invalid("input");
    if (item.type === "text" && bounded(40_000)(item.text)) {
      result.push({ type: "text", text: item.text, text_elements: [] });
      continue;
    }
    if (item.type === "image" && typeof item.url === "string" && item.url.length <= 560_000) {
      const image = /^data:image\/(?:png|jpeg|webp);base64,([A-Za-z0-9+/]+={0,2})$/u.exec(item.url);
      if (!image || image[1].length % 4 !== 0) throw invalid("图片附件");
      const data = Buffer.from(image[1], "base64");
      if (!data.length || data.toString("base64") !== image[1]) throw invalid("图片附件");
      result.push({ type: "image", url: item.url });
      bytes += data.length;
    } else if (item.type === "file" && allowDocument) {
      const document = parseDocument(item);
      result.push(document);
      bytes += document.bytes.length;
    } else {
      throw invalid("input");
    }
    count++;
    if (count > documentAttachments.maxCount) throw new Error(`每条消息最多可添加 ${documentAttachments.maxCount} 个附件`);
    if (bytes > documentAttachments.maxCombinedBytes) throw new Error(`单条消息的附件合计最大 ${documentAttachments.maxCombinedBytes / 1024} KiB`);
  }
  return result;
}

function sameEntry(left, right) {
  return left && right && left.ino !== 0n && left.dev === right.dev && left.ino === right.ino;
}

async function cleanupPrepared(folder, folderInfo, created) {
  if (!sameEntry(folderInfo, await lstat(folder, { bigint: true }).catch(() => null))) return;
  await Promise.all(created.map(async ({ path, info }) => {
    const current = await lstat(path, { bigint: true }).catch(() => null);
    if (current?.isFile() && sameEntry(info, current)) await unlink(path).catch(() => {});
  }));
}

async function prepareDocuments(items, cwd, commandId) {
  const documents = items.filter((item) => item.type === "file");
  if (!documents.length) return items;
  if (typeof commandId !== "string" || !uuid.test(commandId)) throw invalid("附件操作编号");
  if (typeof cwd !== "string" || !isAbsolute(cwd)) throw new Error("此会话没有可放置附件的本地工作区");
  const root = await realpath(cwd).catch(() => { throw new Error("无法访问此会话的本地工作区"); });
  const destination = join(root, attachmentFolder);
  try { await mkdir(destination, { mode: 0o700 }); }
  catch (error) { if (error.code !== "EEXIST") throw error; }
  const properties = await lstat(destination, { bigint: true });
  const folder = await realpath(destination);
  if (!properties.isDirectory() || properties.isSymbolicLink() || relative(root, folder).toLowerCase() !== attachmentFolder) {
    throw new Error("附件目录必须直接位于原工作区，目录链接暂不支持");
  }
  const created = [];
  const prepared = new Map();
  try {
    for (const [index, document] of documents.entries()) {
      const part = documents.length === 1 ? "" : `${index + 1}-`;
      const name = `${commandId}-${part}${document.name}`;
      const path = join(folder, name);
      const file = await open(path, "wx", 0o600).catch((error) => {
        if (error.code === "EEXIST") throw new Error("本次操作的附件已存在，请核对原会话");
        throw new Error("无法在本地工作区保存附件");
      });
      try {
        created.push({ path, info: await file.stat({ bigint: true }) });
        const actual = await realpath(path);
        if (relative(folder, actual).toLowerCase() !== name.toLowerCase()) throw new Error("附件文件超出此会话的本地工作区");
        await file.writeFile(document.bytes);
      } finally { await file.close(); }
      prepared.set(document, { type: "text", text: `手机发送的附件（本地路径）：${JSON.stringify(path)}`, text_elements: [] });
    }
  } catch (error) {
    await cleanupPrepared(folder, properties, created);
    throw error;
  }
  return items.map((item) => prepared.get(item) ?? item);
}

const thread = { threadId: id };
const turn = { ...thread, turnId: id };
const direction = either("asc", "desc");
const queueItem = { ...thread, queuedSubmissionId: itemId };
const deferOutput = (value) => object(value) && Object.keys(value).every((key) =>
  ["commandExecution", "mcpToolCall"].includes(key) && bool(value[key]));
const itemCursor = (value) => value === null || list.cursor(value) || (object(value) && value.type === "item" &&
  itemId(value.itemId) && Object.keys(value).every((key) => key === "type" || key === "itemId"));
const standard = new Map(Object.entries({
  "project/list": [{ ...list, sortDirection: direction, sortKey: either("position", "recencyAt") }],
  "project/read": [{ projectId: itemId }, ["projectId"]],
  "project/update": [{ projectId: itemId, name }, ["projectId", "name"]],
  "project/move": [{ projectId: itemId, beforeProjectId: nullable(itemId) }, ["projectId"]],
  "model/list": [{ ...list, includeHidden: bool }],
  "threadSection/list": [list],
  "thread/list": [{ ...list, archived: bool, projectId: nullable(itemId), sectionId: nullable(itemId), searchTerm: bounded(500), sortDirection: direction, sortKey: either("created_at", "updated_at", "recency_at", "section_position"), ancestorThreadId: id, parentThreadId: id, includedThreadIds: items(id, 100) }],
  "thread/search": [{ ...list, archived: bool, searchTerm: bounded(500), sortDirection: direction, sortKey: either("created_at", "updated_at", "recency_at") }, ["searchTerm"]],
  "thread/read": [thread, ["threadId"]],
  "thread/turns/list": [{ ...thread, ...list, sortDirection: direction, itemsView: either("full", "summary", "notLoaded") }, ["threadId"]],
  "thread/items/list": [{ ...turn, ...list, cursor: itemCursor, sortDirection: direction, deferOutput }, ["threadId"]],
  "thread/items/read": [{ ...turn, itemIds: items(itemId, 30) }, ["threadId", "turnId", "itemIds"]],
  "thread/timeline/list": [{ ...thread, ...list }, ["threadId"]],
  "thread/resume": [thread, ["threadId"]],
  "thread/fork": [{ ...thread, beforeTurnId: id, lastTurnId: id }, ["threadId"]],
  "thread/revert": [{ ...thread, beforeTurnId: id }, ["threadId", "beforeTurnId"]],
  "thread/name/set": [{ ...thread, name }, ["threadId", "name"]],
  "thread/archive": [thread, ["threadId"]],
  "thread/unarchive": [thread, ["threadId"]],
  "thread/section/move": [{ ...thread, sectionId: nullable(itemId), beforeThreadId: nullable(id) }, ["threadId", "sectionId"]],
  "threadSection/create": [{ name }, ["name"]],
  "threadSection/update": [{ sectionId: itemId, name }, ["sectionId", "name"]],
  "thread/metadata/update": [{ ...thread, projectId: nullable(itemId) }, ["threadId", "projectId"]],
  "thread/compact/start": [thread, ["threadId"]],
  "thread/goal/get": [thread, ["threadId"]],
  "thread/goal/set": [{ ...thread, objective: bounded(20_000), tokenBudget: (value) => Number.isSafeInteger(value) && value > 0 }, ["threadId", "objective"]],
  "thread/goal/clear": [thread, ["threadId"]],
  "thread/queue/list": [{ ...thread, ...list }, ["threadId"]],
  "thread/queue/delete": [queueItem, ["threadId", "queuedSubmissionId"]],
  "thread/queue/reorder": [{ ...thread, queuedSubmissionIds: items(itemId, 100) }, ["threadId", "queuedSubmissionIds"]],
  "thread/queue/start": [queueItem, ["threadId", "queuedSubmissionId"]],
  "turn/interrupt": [turn, ["threadId", "turnId"]],
}));

const special = ["project/create", "thread/start", "turn/start", "turn/steer", "thread/queue/add", "thread/queue/update", "review/start", "remote/queue", "remote/image/read", "remote/thread/pin"];
export const methods = [...standard.keys(), ...special, "thread/section/list", "remote/pending/list", "remote/pending/respond", "remote/sidebar/get", "remote/status", "remote/sync"];

async function workspaceImage(raw, rpc) {
  const params = select(raw, { ...turn, itemId }, ["threadId", "turnId", "itemId"]);
  const [route, detail] = await Promise.all([
    rpc("thread/read", { threadId: params.threadId, includeTurns: false }),
    rpc("thread/items/read", { threadId: params.threadId, turnId: params.turnId, itemIds: [params.itemId] }),
  ]);
  const cwd = route?.thread?.cwd;
  const item = detail?.data?.find(({ turnId, item }) => turnId === params.turnId && item?.id === params.itemId)?.item;
  if (!item || item.type !== "imageView" || typeof item.path !== "string" || typeof cwd !== "string" || !isAbsolute(cwd)) {
    throw new Error("这轮会话没有可用的截图");
  }
  let root;
  let path;
  try { [root, path] = await Promise.all([realpath(cwd), realpath(resolve(cwd, item.path))]); }
  catch { throw new Error("工作区中的截图文件已移动或不可读取"); }
  const workspacePath = relative(root, path);
  if (!workspacePath || workspacePath === ".." || workspacePath.startsWith(".." + sep) || isAbsolute(workspacePath)) throw new Error("此截图位于当前会话工作区之外");
  const file = await open(path, "r");
  try {
    const info = await file.stat();
    if (!info.isFile() || info.size < 12 || info.size > 420_000) throw new Error("预览支持 420 KB 以内的图片");
    const data = Buffer.alloc(info.size);
    const { bytesRead } = await file.read(data, 0, data.length, 0);
    if (bytesRead !== info.size) throw new Error("截图正在更新，请稍后再试");
    let mime;
    if (data.subarray(0, 8).toString("hex") === "89504e470d0a1a0a") mime = "image/png";
    else if (data.subarray(0, 3).toString("hex") === "ffd8ff") mime = "image/jpeg";
    else if (data.toString("ascii", 0, 4) === "RIFF" && data.toString("ascii", 8, 12) === "WEBP") mime = "image/webp";
    else throw new Error("这张截图使用了手机端暂不支持的格式");
    return { name: basename(path), image: `data:${mime};base64,${data.toString("base64")}` };
  } finally { await file.close(); }
}

export async function execute(method, raw, commandId, rpc) {
  const mapped = method === "thread/section/list" ? "threadSection/list" : method;
  if (standard.has(mapped)) {
    const [allowed, required] = standard.get(mapped);
    const params = select(raw, allowed, required);
    if (mapped === "thread/items/list" && object(params.cursor) && !params.turnId) throw invalid("turnId");
    if (mapped === "thread/read") params.includeTurns = false;
    if (mapped === "thread/resume" || mapped === "thread/fork") params.excludeTurns = true;
    if (mapped === "thread/list" || mapped === "thread/search") params.currentAccountOnly = true;
    return rpc(mapped, params, method);
  }

  if (method === "project/create") {
    const params = select(raw, { name }, ["name"]);
    if (!Array.isArray(raw.roots) || !raw.roots.length || raw.roots.length > 12) throw invalid("roots");
    const roots = await Promise.all(raw.roots.map(async (entry) => {
      if (!object(entry) || !bounded(1024)(entry.path) || !isAbsolute(entry.path)) throw invalid("roots");
      const path = await realpath(entry.path).catch(() => null);
      const directory = path && await stat(path).catch(() => null);
      if (!directory?.isDirectory()) throw new Error("电脑上找不到这个项目目录");
      return { path };
    }));
    return rpc(method, { ...params, roots, idempotencyKey: commandId });
  }

  if (method === "remote/thread/pin") {
    const params = select(raw, { ...thread, pinned: bool, beforeThreadId: nullable(id) }, ["threadId", "pinned"]);
    const [sections, current] = await Promise.all([
      listNativePages(rpc, "threadSection/list"),
      rpc("thread/read", { threadId: params.threadId, includeTurns: false }),
    ]);
    if (!sections.some(({ id }) => id === pinnedSectionId)) throw new Error("当前 Codex 版本暂未开放桌面置顶分组");
    if (!params.pinned && current?.thread?.section?.id !== pinnedSectionId) throw new Error("此会话未在桌面原生置顶分组中");
    return rpc("thread/section/move", {
      threadId: params.threadId, sectionId: params.pinned ? pinnedSectionId : null,
      ...(params.pinned && params.beforeThreadId !== undefined ? { beforeThreadId: params.beforeThreadId } : {}),
    }, method);
  }

  if (method === "thread/start") {
    const params = select(raw, { projectId: itemId, model: name }, ["projectId"]);
    const result = await rpc("project/read", { projectId: params.projectId });
    const cwd = result?.project?.roots?.find((root) => typeof root.path === "string" && isAbsolute(root.path))?.path;
    if (!cwd) throw new Error("所选项目没有可用的电脑工作目录");
    return rpc(method, { ...params, cwd });
  }
  if (method === "turn/start") {
    const params = select(raw, { ...thread, model: name, effort }, ["threadId"]);
    const items = input(raw.input, true);
    params.clientUserMessageId = commandId;
    const result = await rpc("thread/read", { threadId: params.threadId, includeTurns: false });
    if (result?.thread?.status?.type === "active") throw new Error("当前轮仍在运行，请选择改方向或排队");
    if (result?.thread?.status?.type === "notLoaded") await rpc("thread/resume", { threadId: params.threadId, excludeTurns: true });
    params.input = await prepareDocuments(items, result?.thread?.cwd, commandId);
    return rpc(method, params);
  }
  if (method === "turn/steer") {
    const params = select(raw, { ...thread, expectedTurnId: id }, ["threadId", "expectedTurnId"]);
    let items = input(raw.input, true);
    if (items.some((item) => item.type === "file")) {
      const [result, history] = await Promise.all([
        rpc("thread/read", { threadId: params.threadId, includeTurns: false }),
        rpc("thread/turns/list", { threadId: params.threadId, limit: 1, itemsView: "notLoaded", sortDirection: "desc" }),
      ]);
      if (result?.thread?.status?.type !== "active" || !history?.data?.some((entry) => entry.id === params.expectedTurnId && entry.status === "inProgress")) {
        throw new Error("当前轮已结束或切换，附件尚未发送");
      }
      items = await prepareDocuments(items, result.thread.cwd, commandId);
    }
    return rpc(method, { ...params, input: items, clientUserMessageId: commandId });
  }
  if (method === "thread/queue/add" || method === "remote/queue") {
    const params = select(raw, thread, ["threadId"]);
    const body = method === "remote/queue" ? [{ type: "text", text: raw.text }] : raw.input;
    return rpc("thread/queue/add", { ...params, input: input(body), clientUserMessageId: commandId }, method);
  }
  if (method === "thread/queue/update") {
    return rpc(method, { ...select(raw, queueItem, ["threadId", "queuedSubmissionId"]), input: input(raw.input) });
  }
  if (method === "remote/image/read") return workspaceImage(raw, rpc);
  if (method === "review/start") {
    const args = select(raw, { ...thread, delivery: either("inline", "detached") }, ["threadId"]);
    if (!object(raw.target)) throw invalid("target");
    switch (raw.target.type) {
      case "uncommittedChanges": args.target = { type: "uncommittedChanges" }; break;
      case "baseBranch": args.target = select(raw.target, { type: either("baseBranch"), branch: bounded(256) }, ["type", "branch"]); break;
      case "commit": args.target = select(raw.target, { type: either("commit"), sha: (value) => typeof value === "string" && /^[\da-f]{7,64}$/iu.test(value) }, ["type", "sha"]); break;
      default: throw invalid("target");
    }
    return rpc(method, args);
  }
  throw new Error("此操作未向手机开放");
}
