import { createHash, randomUUID } from "node:crypto";
import { constants as fsConstants } from "node:fs";
import { lstat, mkdir, mkdtemp, open, readdir, realpath, rmdir, stat, unlink } from "node:fs/promises";
import { tmpdir } from "node:os";
import { basename, isAbsolute, join, relative, resolve, sep, win32 } from "node:path";
import { fileURLToPath } from "node:url";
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
// Keep working with older servers without model/list. Newer Codex versions
// advertise additional per-model strings instead of a fixed protocol enum.
const legacyEffort = either("none", "minimal", "low", "medium", "high", "xhigh", "max");
const effort = value => name(value) && value.trim() === value && !/\p{Cc}/u.test(value);

async function verifyExtendedEffort(params, rpc) {
  if (params.effort === undefined || legacyEffort(params.effort)) return;
  if (!params.model) throw new Error("请选择模型后再设置推理档位。");
  const seen = new Set();
  let cursor;
  while (seen.size < 16 && !seen.has(cursor)) {
    seen.add(cursor);
    let page;
    try {
      page = await rpc("model/list", { limit: 60, ...(cursor ? { cursor } : {}) });
    } catch (error) {
      if (error?.code === "OPERATION_SCOPE_CHANGED") throw error;
      throw new Error("无法核对电脑支持的推理档位，消息未发送。请刷新模型列表后重试。", { cause: error });
    }
    if (!Array.isArray(page?.data)) break;
    const row = page.data.find(m => m && !m.hidden && (m.model || m.id) === params.model);
    if (row) {
      if (Array.isArray(row.supportedReasoningEfforts) &&
          row.supportedReasoningEfforts.some(option => option?.reasoningEffort === params.effort)) return;
      break;
    }
    cursor = page.nextCursor;
    if (!bounded(4096)(cursor)) break;
  }
  throw new Error("当前模型未提供所选推理档位，消息未发送。请刷新模型列表并重新选择。");
}
const items = (guard, max) => (value) => Array.isArray(value) && value.length <= max && value.every(guard);
const list = { cursor: bounded(4096), limit: (value) => Number.isInteger(value) && value > 0 && value <= 160 };
const attachmentFolder = ".codex-remote-attachments";
export const documentAttachments = Object.freeze({
  maxBytes: 380 * 1024,
  multiple: true,
  maxCount: 6,
  maxCombinedBytes: 400 * 1024,
  extensions: Object.freeze([
    "pdf", "txt", "md", "csv", "json", "docx", "xlsx", "log", "zip",
    "py", "js", "mjs", "ts", "tsx", "jsx", "java", "kt", "go", "rs", "c", "cpp", "h", "cs", "swift", "rb", "php",
    "sql", "sh", "ps1", "bat", "yaml", "yml", "toml", "ini", "xml", "html", "css", "scss", "diff", "patch", "env.example",
    "svg", "png", "jpg", "jpeg", "webp",
  ]),
});
export const attachmentUploadLimits = Object.freeze({
  uploadMaxBytes: 32 * 1024 * 1024,
  uploadMaxTotalBytes: 64 * 1024 * 1024,
  uploadChunkBytes: 256 * 1024,
  uploadWindow: 8,
});
export const attachmentUploadMethods = [
  "remote/attachment/start", "remote/attachment/chunk", "remote/attachment/status", "remote/attachment/cancel",
];
const uploadIdleMs = 10 * 60 * 1000;
const uploadSlots = 12;
const uploadFolderPrefix = "codex-remote-attachment-staging-v1-";
const legacyImageLimit = 420_000;
const imageLimit = 2 * 1024 * 1024;
const imageChunkBytes = 384 * 1024;
const imageMethods = ["remote/image/read", "remote/image/info", "remote/image/chunk"];
let uploadStagingHome;

function select(raw, allowed, required = []) {
  const result = {};
  for (const [key, guard] of Object.entries(allowed)) {
    if (raw[key] === undefined && !required.includes(key)) continue;
    if (raw[key] !== undefined && guard(raw[key])) result[key] = raw[key];
    else throw invalid(key);
  }
  return result;
}

function documentName(value) {
  if (!bounded(255)(value)) throw invalid("附件名称");
  const originalName = win32.basename(value).normalize("NFC");
  const lower = originalName.toLowerCase();
  const extension = lower === "env.example" || lower.endsWith(".env.example")
    ? "env.example" : win32.extname(lower).slice(1);
  if (!documentAttachments.extensions.includes(extension)) throw new Error("手机暂不支持此附件类型");
  const stem = originalName.slice(0, -extension.length - 1).replace(/[^\p{L}\p{N}_-]+/gu, "_");
  const name = `${Array.from(stem).slice(0, 72).join("") || "attachment"}.${extension}`;
  return { name, originalName };
}

function decodeDocumentBytes(encoded, maximum) {
  if (typeof encoded !== "string" || encoded.length > Math.ceil(maximum / 3) * 4) throw invalid("附件数据");
  const bytes = Buffer.from(encoded, "base64");
  if (!bytes.length || bytes.length > maximum || bytes.toString("base64") !== encoded) throw invalid("附件数据");
  return bytes;
}

function input(items, allowDocument = false, allowUpload = false) {
  if (!Array.isArray(items) || !items.length || items.length > 8) throw invalid("input");
  let count = 0;
  let bytes = 0;
  let imageBytes = 0;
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
      imageBytes += data.length;
    } else if (item.type === "file" && allowDocument) {
      const names = documentName(item.name);
      if (item.uploadId !== undefined) {
        if (!allowUpload || !id(item.uploadId) || item.base64 !== undefined) throw invalid("附件上传编号");
        result.push({ type: "file", ...names, uploadId: item.uploadId });
      } else {
        const data = decodeDocumentBytes(item.base64, documentAttachments.maxBytes);
        result.push({ type: "file", ...names, bytes: data });
        bytes += data.length;
      }
    } else {
      throw invalid("input");
    }
    count++;
    if (count > documentAttachments.maxCount) throw new Error(`每条消息最多可添加 ${documentAttachments.maxCount} 个附件`);
    if (bytes > documentAttachments.maxCombinedBytes) throw new Error(`单条消息的附件合计最大 ${documentAttachments.maxCombinedBytes / 1024} KiB`);
  }
  return { items: result, imageBytes };
}

function sameEntry(left, right) {
  return left && right && left.ino !== 0n && left.dev === right.dev && left.ino === right.ino;
}

async function workspaceDetails(cwd) {
  if (typeof cwd !== "string" || !isAbsolute(cwd)) throw new Error("此会话没有可放置附件的本地工作区");
  const path = await realpath(cwd).catch(() => null);
  const info = path && await lstat(path, { bigint: true }).catch(() => null);
  if (!info?.isDirectory() || info.isSymbolicLink()) throw new Error("无法访问此会话的本地工作区");
  return { path, info };
}

async function writeBytes(file, data, position) {
  for (let offset = 0; offset < data.length;) {
    const { bytesWritten } = await file.write(data, offset, data.length - offset, position + offset);
    if (!bytesWritten) throw new Error("无法写入附件数据");
    offset += bytesWritten;
  }
}

async function readBytes(file, data, length, position) {
  for (let offset = 0; offset < length;) {
    const { bytesRead } = await file.read(data, offset, length - offset, position + offset);
    if (!bytesRead) throw new Error("上传文件的数据不完整");
    offset += bytesRead;
  }
}

async function stageRoot() {
  const home = await realpath(tmpdir());
  const entries = await readdir(home, { withFileTypes: true });
  for (const entry of entries) {
    if (!entry.isDirectory() || !entry.name.startsWith(uploadFolderPrefix)) continue;
    const owner = /^([1-9]\d{0,9})-[a-zA-Z0-9]{6}$/u.exec(entry.name.slice(uploadFolderPrefix.length));
    if (!owner) continue;
    try { process.kill(Number(owner[1]), 0); continue; }
    catch (error) { if (error.code !== "ESRCH") continue; }
    const folder = join(home, entry.name);
    try {
      const properties = await lstat(folder, { bigint: true });
      if (!properties.isDirectory() || Number(properties.mtimeMs) > Date.now() - uploadIdleMs) continue;
      const path = join(folder, "payload");
      const file = await lstat(path, { bigint: true }).catch(() => null);
      if (file?.isFile() && sameEntry(properties, await lstat(folder, { bigint: true }))) await unlink(path);
      await rmdir(folder);
    } catch {}
  }
  return home;
}

export function createAttachmentUploads() {
  const stages = new Map();
  let reserved = 0;
  let timer;
  let lastTransferProgress = 0;
  let closed = false;

  async function discard(stage) {
    stage.discarded = true;
    for (const release of stage.gaps?.values() ?? []) release();
    if (stage.operation) return;
    stage.operation = "cleanup";
    try {
      await stage.file?.close().catch(() => {});
      const folder = stage.folder && await lstat(stage.folder, { bigint: true }).catch(() => null);
      if (!sameEntry(stage.folderInfo, folder)) return;
      const current = await lstat(stage.path, { bigint: true }).catch(() => null);
      if (current?.isFile() && sameEntry(stage.fileInfo, current)) await unlink(stage.path).catch(() => {});
      await rmdir(stage.folder).catch(() => {});
    } finally {
      stages.delete(stage.uploadId);
      reserved -= stage.size;
      if (!stages.size) { clearInterval(timer); timer = undefined; }
    }
  }

  function finish(stage) {
    stage.operation = undefined;
    stage.touched = Date.now();
    if (stage.discarded) return discard(stage);
  }

  function active(stage) {
    if (stage.discarded || closed) throw new Error("附件上传已结束，请重新选择文件");
  }

  function get(uploadId) {
    if (!id(uploadId)) throw invalid("附件上传编号");
    const stage = stages.get(uploadId);
    if (!stage || stage.discarded) throw new Error("附件上传已结束，请重新选择文件");
    return stage;
  }

  async function start(raw, rpc, duplex = false) {
    const { threadId, bytes: size, uploadId = randomUUID() } = select(raw, {
      threadId: id,
      bytes: (value) => Number.isInteger(value) && value > 0 && value <= attachmentUploadLimits.uploadMaxBytes,
      uploadId: id,
    }, ["threadId", "bytes"]);
    const { originalName } = documentName(raw.name);
    const lanes = duplex && size >= 512 * 1024 ? (size >= 6 * 1024 * 1024 ? 8 : 4) : 0;
    const receipt = stage => stage.lanes ? { uploadId, uploadLanes: stage.lanes } : { uploadId };
    const previous = stages.get(uploadId);
    if (previous) {
      active(previous);
      if (previous.threadId !== threadId || previous.originalName !== originalName || previous.size !== size) {
        throw new Error("上传编号与原附件不匹配");
      }
      if (previous.operation === "start") throw new Error("电脑正在准备附件上传，请稍后重试");
      previous.touched = Date.now();
      return receipt(previous);
    }
    if (closed || stages.size >= uploadSlots || reserved + size > attachmentUploadLimits.uploadMaxTotalBytes) {
      throw new Error("待发送的附件过多，请先发送或移除已选附件");
    }
    const stage = { uploadId, threadId, originalName, size, lanes, gaps: new Map(), received: 0, operation: "start" };
    stages.set(uploadId, stage);
    reserved += size;
    timer ??= setInterval(() => {
      for (const upload of stages.values()) {
        if (!upload.operation && Date.now() - Math.max(upload.touched, lastTransferProgress) >= uploadIdleMs) void discard(upload);
      }
    }, 60_000).unref();
    try {
      const route = await rpc("thread/read", { threadId, includeTurns: false });
      stage.root = await workspaceDetails(route?.thread?.cwd);
      active(stage);
      uploadStagingHome ??= stageRoot().catch((error) => { uploadStagingHome = undefined; throw error; });
      const home = await uploadStagingHome;
      active(stage);
      stage.folder = await mkdtemp(join(home, `${uploadFolderPrefix}${process.pid}-`));
      stage.folderInfo = await lstat(stage.folder, { bigint: true });
      stage.path = join(stage.folder, "payload");
      stage.file = await open(stage.path, "wx+", 0o600);
      stage.fileInfo = await stage.file.stat({ bigint: true });
      active(stage);
      lastTransferProgress = Date.now();
      return receipt(stage);
    } catch (error) {
      stage.discarded = true;
      throw error;
    } finally { await finish(stage); }
  }

  // Hold a bounded number of out-of-order blocks off the disk queue. Never
  // advance the acknowledged prefix across a gap, even on a duplicate retry.
  async function waitForPrefix(stage, offset) {
    if (!Number.isSafeInteger(offset) || offset >= stage.size ||
        offset - stage.received >= attachmentUploadLimits.uploadWindow * attachmentUploadLimits.uploadChunkBytes ||
        stage.gaps.size >= attachmentUploadLimits.uploadWindow - 1 || stage.gaps.has(offset)) {
      throw new Error("附件分块的位置无效");
    }
    await new Promise((resolve, reject) => {
      const timeout = setTimeout(() => {
        stage.gaps.delete(offset);
        reject(new Error("上一分块仍在处理，请稍后重试"));
      }, 24000).unref();
      stage.gaps.set(offset, () => {
        stage.gaps.delete(offset);
        clearTimeout(timeout);
        resolve();
      });
    });
    active(stage);
  }

  async function chunk(raw) {
    const stage = get(raw.uploadId);
    if (stage.lanes && raw.offset > stage.received) await waitForPrefix(stage, raw.offset);
    if ((stage.queued ?? 0) >= attachmentUploadLimits.uploadWindow) throw new Error("上一分块仍在处理，请稍后重试");
    stage.queued = (stage.queued ?? 0) + 1;
    const write = (stage.tail ?? Promise.resolve()).then(() => {
      active(stage);
      return commitChunk(stage, raw);
    });
    stage.tail = write.catch(() => {});
    try { return await write; }
    finally { stage.queued--; }
  }

  async function commitChunk(stage, raw) {
    const offset = raw.offset;
    const data = Buffer.isBuffer(raw.data) ? raw.data : decodeDocumentBytes(raw.data, attachmentUploadLimits.uploadChunkBytes);
    if (!data.length || data.length > attachmentUploadLimits.uploadChunkBytes) throw invalid("附件数据");
    if (!Number.isInteger(offset) || offset < 0 || offset > stage.received || offset + data.length > stage.size) {
      throw new Error("附件分块的位置无效");
    }
    if (stage.operation) throw new Error("上一分块仍在处理，请稍后重试");
    stage.operation = "chunk";
    try {
      if (offset < stage.received) {
        if (offset + data.length > stage.received) throw new Error("附件分块不能与已有数据部分重叠");
        const previous = Buffer.alloc(data.length);
        await readBytes(stage.file, previous, previous.length, offset);
        if (!previous.equals(data)) throw new Error("重试的附件分块与原数据不同");
      } else {
        await writeBytes(stage.file, data, offset);
        stage.received += data.length;
        for (const [position, release] of stage.gaps) if (position <= stage.received) release();
      }
      active(stage);
      lastTransferProgress = Date.now();
      return { received: stage.lanes ? offset + data.length : stage.received };
    } finally { await finish(stage); }
  }

  async function cancel(raw) {
    if (!id(raw.uploadId)) throw invalid("附件上传编号");
    const stage = stages.get(raw.uploadId);
    if (stage?.operation === "send" && !stage.discarded) throw new Error("正在发送此附件");
    if (stage) await discard(stage);
    return { cancelled: true };
  }

  function status(raw) {
    const stage = get(raw.uploadId);
    if (stage.operation === "start") throw new Error("电脑正在准备附件上传，请稍后重试");
    stage.touched = Date.now();
    return { received: stage.received };
  }

  function lease(documents, threadId, workspace, imageBytes) {
    const claimed = new Map();
    const ids = new Set();
    let total = imageBytes;
    for (const document of documents) {
      if (!document.uploadId) {
        total += document.bytes.length;
        continue;
      }
      const stage = get(document.uploadId);
      if (stage.operation || stage.queued || stage.gaps.size || stage.received !== stage.size) throw new Error("附件尚未上传完成");
      if (stage.threadId !== threadId || stage.originalName !== document.originalName ||
          relative(stage.root.path, workspace.path) || !sameEntry(stage.root.info, workspace.info) ||
          ids.has(stage.uploadId)) throw new Error("上传附件与此会话、目录或文件名不匹配");
      ids.add(stage.uploadId);
      claimed.set(document, stage);
      total += stage.size;
    }
    if (total > attachmentUploadLimits.uploadMaxTotalBytes) throw new Error("文档附件合计超过 64 MiB");
    for (const stage of claimed.values()) stage.operation = "send";
    return {
      async copy(document, destination) {
        const stage = claimed.get(document);
        if (!stage) { await destination.writeFile(document.bytes); return; }
        const current = await stage.file.stat({ bigint: true });
        if (!sameEntry(stage.fileInfo, current) || current.size !== BigInt(stage.size)) throw new Error("上传文件的数据不完整");
        const data = Buffer.alloc(Math.min(stage.size, attachmentUploadLimits.uploadChunkBytes));
        for (let offset = 0; offset < stage.size; offset += data.length) {
          active(stage);
          const length = Math.min(data.length, stage.size - offset);
          await readBytes(stage.file, data, length, offset);
          await writeBytes(destination, data.subarray(0, length), offset);
        }
      },
      assertActive() { for (const stage of claimed.values()) active(stage); },
      async release(consumed) {
        await Promise.all([...claimed.values()].map((stage) => {
          stage.discarded ||= consumed;
          return finish(stage);
        }));
      },
    };
  }

  function reset() { for (const stage of stages.values()) void discard(stage); }
  function dropUnsent() {
    for (const stage of stages.values()) if (stage.operation !== "send") void discard(stage);
  }
  return { start, chunk, status, cancel, lease, reset, dropUnsent, close() { closed = true; reset(); } };
}

async function cleanupPrepared(folder, folderInfo, created) {
  if (!sameEntry(folderInfo, await lstat(folder, { bigint: true }).catch(() => null))) return;
  await Promise.all(created.map(async ({ path, info }) => {
    const current = await lstat(path, { bigint: true }).catch(() => null);
    if (current?.isFile() && sameEntry(info, current)) await unlink(path).catch(() => {});
  }));
}

async function withDocuments({ items, imageBytes }, cwd, threadId, commandId, uploads, send) {
  const documents = items.filter((item) => item.type === "file");
  if (!documents.length) return send(items);
  if (typeof commandId !== "string" || !uuid.test(commandId)) throw invalid("附件操作编号");
  const workspace = await workspaceDetails(cwd);
  const lease = uploads?.lease(documents, threadId, workspace, imageBytes);
  let consumed = false;
  let folder;
  let properties;
  const created = [];
  const prepared = new Map();
  try {
    const destination = join(workspace.path, attachmentFolder);
    try { await mkdir(destination, { mode: 0o700 }); }
    catch (error) { if (error.code !== "EEXIST") throw error; }
    properties = await lstat(destination, { bigint: true });
    folder = await realpath(destination);
    if (!properties.isDirectory() || properties.isSymbolicLink() || relative(workspace.path, folder).toLowerCase() !== attachmentFolder) {
      throw new Error("附件目录必须直接位于原工作区，目录链接暂不支持");
    }
    for (const [index, document] of documents.entries()) {
      lease?.assertActive();
      if (!sameEntry(workspace.info, await lstat(workspace.path, { bigint: true }).catch(() => null)) ||
          !sameEntry(properties, await lstat(folder, { bigint: true }).catch(() => null))) {
        throw new Error("会话的附件目录已发生变化");
      }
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
        if (relative(folder, actual).toLowerCase() !== name.toLowerCase() ||
            !sameEntry(properties, await lstat(folder, { bigint: true }).catch(() => null))) {
          throw new Error("附件文件超出此会话的本地工作区");
        }
        if (lease) await lease.copy(document, file);
        else await file.writeFile(document.bytes);
      } finally { await file.close(); }
      prepared.set(document, { type: "text", text: `手机发送的附件（本地路径）：${JSON.stringify(path)}`, text_elements: [] });
    }
    if (!sameEntry(properties, await lstat(folder, { bigint: true }).catch(() => null)) ||
        !sameEntry(workspace.info, await lstat(workspace.path, { bigint: true }).catch(() => null))) {
      throw new Error("会话的附件目录已发生变化");
    }
    for (const { path, info } of created) {
      if (!sameEntry(info, await lstat(path, { bigint: true }).catch(() => null))) throw new Error("本次操作的附件已变更");
    }
    lease?.assertActive();
    consumed = true;
    return await send(items.map((item) => prepared.get(item) ?? item));
  } catch (error) {
    if (!consumed && created.length) await cleanupPrepared(folder, properties, created);
    throw error;
  } finally { await lease?.release(consumed); }
}

const thread = { threadId: id };
const turn = { ...thread, turnId: id };
const direction = either("asc", "desc");
const queueItem = { ...thread, queuedSubmissionId: itemId };
const deferOutput = (value) => object(value) && Object.keys(value).every((key) =>
  ["commandExecution", "mcpToolCall"].includes(key) && bool(value[key]));
const itemCursor = (value) => value === null || list.cursor(value) || (object(value) && value.type === "item" &&
  itemId(value.itemId) && Object.keys(value).every((key) => key === "type" || key === "itemId"));
const itemList = [{ ...turn, ...list, cursor: itemCursor, sortDirection: direction, deferOutput }, ["threadId"]];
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
  "thread/items/list": itemList,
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

export const conversationHistory = "remote/history/conversation";
const special = ["remote/permissions/get", "remote/permissions/set", "project/create", "remote/project/create", "thread/start", "turn/start", "turn/steer", "thread/queue/add", "thread/queue/update", "review/start", "remote/queue", "remote/thread/pin", conversationHistory];
export const methods = [...standard.keys(), ...special, ...attachmentUploadMethods, ...imageMethods, "thread/section/list", "remote/pending/list", "remote/pending/respond", "remote/sidebar/get", "remote/status", "remote/sync"];

export function projectName(raw) {
  if (!name(raw.name) || !raw.name.trim() || /\p{Cc}/u.test(raw.name)) throw invalid("项目名称");
  return raw.name.trim();
}

export async function createSelectedProject(rpc, name, selectedPath, commandId, signal) {
  if (typeof selectedPath !== "string" || !isAbsolute(selectedPath)) throw new Error("电脑未返回可用的项目目录");
  const path = await realpath(selectedPath).catch(() => null);
  const directory = path && await stat(path).catch(() => null);
  if (!directory?.isDirectory()) throw new Error("电脑上找不到所选项目目录");
  signal.throwIfAborted();
  const result = await rpc("project/create", { name, roots: [{ path }], idempotencyKey: commandId }, "remote/project/create");
  const project = result?.project;
  if (!itemId(project?.id)) throw new Error("Codex 已接收操作，请刷新项目目录查看结果");
  return { id: project.id, name: typeof project.name === "string" && project.name.trim() ? project.name.slice(0, 300) : name };
}

function imageRevision(info) {
  return createHash("sha256").update([info.dev, info.ino, info.size, info.mtimeNs, info.ctimeNs].join(":")).digest("hex");
}

function imageMime(header) {
  if (header.subarray(0, 8).toString("hex") === "89504e470d0a1a0a") return "image/png";
  if (header.subarray(0, 3).toString("hex") === "ffd8ff") return "image/jpeg";
  if (header.toString("ascii", 0, 4) === "RIFF" && header.toString("ascii", 8, 12) === "WEBP") return "image/webp";
  throw new Error("这张截图使用了手机端暂不支持的格式");
}

async function readImageBytes(file, length, offset) {
  const bytes = Buffer.alloc(length);
  try { await readBytes(file, bytes, length, offset); }
  catch { throw new Error("截图正在更新，请稍后再试"); }
  return bytes;
}

function sourceImagePath(cwd, path) {
  if (!/^file:/iu.test(path)) return resolve(cwd, path);
  const url = new URL(path);
  if (url.hostname || url.search || url.hash) throw new Error("截图地址无效");
  return fileURLToPath(url);
}

async function workspaceImage(method, raw, rpc) {
  const chunk = method === "remote/image/chunk";
  const required = ["threadId", "turnId", "itemId"];
  const fields = { ...turn, itemId };
  if (chunk) {
    fields.revision = (value) => typeof value === "string" && /^[0-9a-f]{64}$/u.test(value);
    fields.offset = (value) => Number.isSafeInteger(value) && value >= 0 && value < imageLimit;
    required.push("revision", "offset");
  }
  const params = select(raw, fields, required);
  const [route, detail] = await Promise.all([
    rpc("thread/read", { threadId: params.threadId, includeTurns: false }),
    rpc("thread/items/read", { threadId: params.threadId, turnId: params.turnId, itemIds: [params.itemId] }),
  ]);
  const cwd = route?.thread?.cwd;
  const item = detail?.data?.find(({ turnId, item }) => turnId === params.turnId && item?.id === params.itemId)?.item;
  if (!item || item.type !== "imageView" || typeof item.path !== "string" || typeof cwd !== "string" || !isAbsolute(cwd)) {
    throw new Error("这轮会话没有可用的截图");
  }
  const root = await workspaceDetails(cwd);
  let source;
  try { source = sourceImagePath(cwd, item.path); }
  catch { throw new Error("工作区中的截图地址无效"); }
  const path = await realpath(source).catch(() => null);
  if (!path) throw new Error("工作区中的截图文件已移动或不可读取");
  const workspacePath = relative(root.path, path);
  if (!workspacePath || workspacePath === ".." || workspacePath.startsWith(".." + sep) || isAbsolute(workspacePath)) throw new Error("此截图位于当前会话工作区之外");
  const initial = await lstat(path, { bigint: true }).catch(() => null);
  if (!initial?.isFile() || initial.isSymbolicLink()) throw new Error("工作区中的截图文件不可读取");
  const { O_RDONLY, O_NOFOLLOW = 0, O_NONBLOCK = 0 } = fsConstants;
  const file = await open(path, O_RDONLY | O_NOFOLLOW | O_NONBLOCK).catch(() => null);
  if (!file) throw new Error("工作区中的截图文件已移动或不可读取");
  try {
    const info = await file.stat({ bigint: true });
    const revision = imageRevision(info);
    const bytes = Number(info.size);
    if (!sameEntry(initial, info) || imageRevision(initial) !== revision) throw new Error("截图正在更新，请稍后再试");
    const legacy = method === "remote/image/read";
    if (bytes < 12) throw new Error("截图文件不完整");
    if (bytes > (legacy ? legacyImageLimit : imageLimit)) {
      throw new Error(legacy ? "当前预览支持 420 KB 以内的图片，更新手机端可查看大图" : "预览支持 2 MiB 以内的图片");
    }
    if (chunk && (params.offset >= bytes || params.revision !== revision)) {
      throw new Error("截图已更新或偏移无效，请重新打开预览");
    }
    const mime = imageMime(await readImageBytes(file, 12, 0));
    const name = basename(path);
    let result = { name, mime, bytes, revision, chunkBytes: imageChunkBytes };
    if (legacy) {
      const data = await readImageBytes(file, bytes, 0);
      result = { name, image: `data:${mime};base64,${data.toString("base64")}` };
    } else if (chunk) {
      const data = await readImageBytes(file, Math.min(imageChunkBytes, bytes - params.offset), params.offset);
      result = { offset: params.offset, data: data.toString("base64") };
    }
    // Use the opened file identity as well as the canonical root and source so a
    // renamed directory, symlink swap, or edited screenshot cannot mix chunks.
    const [after, rootNow, pathNow, entryNow] = await Promise.all([
      file.stat({ bigint: true }),
      lstat(root.path, { bigint: true }).catch(() => null),
      realpath(source).catch(() => null),
      lstat(path, { bigint: true }).catch(() => null),
    ]);
    if (!sameEntry(root.info, rootNow) || !sameEntry(info, entryNow) || pathNow !== path
        || imageRevision(after) !== revision) throw new Error("截图正在更新，请稍后再试");
    return result;
  } finally { await file.close(); }
}

const permissionModes = new Map([
  ["ask", { permissions: ":workspace", approvalPolicy: "on-request", approvalsReviewer: "user" }],
  ["read", { permissions: ":read-only", approvalPolicy: "never", approvalsReviewer: "user" }],
  ["full", { permissions: ":danger-full-access", approvalPolicy: "never", approvalsReviewer: "user" }],
]);

export function permissionSummary(result) {
  const sandbox = result?.sandbox ?? result?.sandboxPolicy;
  const policy = result?.approvalPolicy;
  const profile = result?.activePermissionProfile?.id;
  const matches = (mode) => !profile || profile === permissionModes.get(mode).permissions;
  let mode = "custom";
  if (sandbox?.type === "dangerFullAccess" && policy === "never" && matches("full")) mode = "full";
  if (sandbox?.type === "readOnly" && sandbox.networkAccess === false && policy === "never" && matches("read")) mode = "read";
  if (sandbox?.type === "workspaceWrite" && sandbox.networkAccess === false && !sandbox.writableRoots?.length &&
      policy === "on-request" && result.approvalsReviewer === "user" && matches("ask")) mode = "ask";
  return { mode };
}

export async function execute(method, raw, commandId, rpc, uploads, recentPermissions) {
  if (method === "remote/permissions/get" || method === "remote/permissions/set") {
    const { threadId } = select(raw, thread, ["threadId"]);
    const write = method === "remote/permissions/set";
    if (write && (!permissionModes.has(raw.mode) || (raw.mode === "full" && raw.confirmFullAccess !== true))) {
      throw invalid("mode");
    }
    // Resume loads dormant threads and returns their effective settings without history.
    const read = async () => {
      try { return permissionSummary(await rpc("thread/resume", { threadId, excludeTurns: true }, method)); }
      catch (error) {
        // New threads have no rollout before their first message. Only use
        // native settings seen by this connection, never assume a default.
        if (!/no rollout found|not materialized/iu.test(error.message)) throw error;
        return recentPermissions?.get(threadId) ?? { mode: "unknown" };
      }
    };
    const current = await read();
    if (!write || current.mode === raw.mode) return current;
    recentPermissions?.delete(threadId);
    await rpc("thread/settings/update", { threadId, ...permissionModes.get(raw.mode) }, method);
    // The settings event can follow the successful RPC, especially before
    // the thread has a rollout. Never report success based on the request alone.
    let actual = await read();
    for (const ms of [60, 150, 350]) {
      if (actual.mode === raw.mode) break;
      await new Promise((resolve) => setTimeout(resolve, ms));
      actual = await read();
    }
    return actual;
  }
  if (method === conversationHistory) {
    const result = await execute("thread/items/list", raw, commandId, rpc, uploads);
    const data = Array.isArray(result?.data) ? result.data : [];
    return {
      data: data.flatMap((entry) => {
        const item = entry?.item;
        if (item?.type === "agentMessage") return [entry];
        if (item?.type !== "userMessage") return [];
        const content = Array.isArray(item.content) ? item.content.map((part) => part?.type === "text" ? part
          : { type: part?.type, ...(typeof part?.name === "string" ? { name: part.name } : {}) }) : [];
        return [{ ...entry, item: { ...item, content } }];
      }),
      nextCursor: result?.nextCursor ?? null,
      backwardsCursor: result?.backwardsCursor ?? null,
    };
  }
  const mapped = method === "thread/section/list" ? "threadSection/list" : method;
  if (standard.has(mapped)) {
    const [allowed, required] = standard.get(mapped);
    const params = select(raw, allowed, required);
    if (mapped === "thread/items/list" && object(params.cursor) && !params.turnId) throw invalid("turnId");
    if (mapped === "thread/read") params.includeTurns = false;
    if (mapped === "thread/resume" || mapped === "thread/fork") params.excludeTurns = true;
    if (mapped === "thread/list" || mapped === "thread/search") params.currentAccountOnly = false;
    return rpc(mapped, params, method);
  }

  if (method === "project/create") throw new Error("请使用手机端的新建项目功能，在电脑上选择目录");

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
    const params = select(raw, { ...thread, model: name, effort, serviceTier: either("default", "priority", "fast") }, ["threadId"]);
    const parsed = input(raw.input, true, Boolean(uploads));
    params.clientUserMessageId = commandId;
    const [result] = await Promise.all([
      rpc("thread/read", { threadId: params.threadId, includeTurns: false }),
      verifyExtendedEffort(params, rpc),
    ]);
    if (result?.thread?.status?.type === "active") throw new Error("当前轮仍在运行，请选择改方向或排队");
    if (result?.thread?.status?.type === "notLoaded") await rpc("thread/resume", { threadId: params.threadId, excludeTurns: true });
    return withDocuments(parsed, result?.thread?.cwd, params.threadId, commandId, uploads,
      (input) => rpc(method, { ...params, input }));
  }
  if (method === "turn/steer") {
    const params = select(raw, { ...thread, expectedTurnId: id }, ["threadId", "expectedTurnId"]);
    const parsed = input(raw.input, true, Boolean(uploads));
    const send = (input) => rpc(method, { ...params, input, clientUserMessageId: commandId });
    if (parsed.items.some((item) => item.type === "file")) {
      const [result, history] = await Promise.all([
        rpc("thread/read", { threadId: params.threadId, includeTurns: false }),
        rpc("thread/turns/list", { threadId: params.threadId, limit: 1, itemsView: "notLoaded", sortDirection: "desc" }),
      ]);
      if (result?.thread?.status?.type !== "active" || !history?.data?.some((entry) => entry.id === params.expectedTurnId && entry.status === "inProgress")) {
        throw new Error("当前轮已结束或切换，附件尚未发送");
      }
      return withDocuments(parsed, result.thread.cwd, params.threadId, commandId, uploads, send);
    }
    return send(parsed.items);
  }
  if (method === "thread/queue/add" || method === "remote/queue") {
    const params = select(raw, thread, ["threadId"]);
    const body = method === "remote/queue" ? [{ type: "text", text: raw.text }] : raw.input;
    return rpc("thread/queue/add", { ...params, input: input(body).items, clientUserMessageId: commandId }, method);
  }
  if (method === "thread/queue/update") {
    return rpc(method, { ...select(raw, queueItem, ["threadId", "queuedSubmissionId"]), input: input(raw.input).items });
  }
  if (imageMethods.includes(method)) return workspaceImage(method, raw, rpc);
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
