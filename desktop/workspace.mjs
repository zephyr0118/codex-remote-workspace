import { createHash, randomUUID } from "node:crypto";
import { execFile } from "node:child_process";
import { lstatSync, mkdirSync, realpathSync } from "node:fs";
import { open, readdir } from "node:fs/promises";
import { basename, isAbsolute, join, relative, resolve, parse, sep } from "node:path";
import { promisify } from "node:util";

export const workspaceList = "remote/fs/list";
export const workspaceProject = "remote/project/createFromPath";
const pageSize = 100;
const pageBudget = 220_000;
const reservedName = /^(?:CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|(?:COM|LPT)[1-9¹²³])$/iu;

export function validateWorkspaceRoots(value) {
  if (value === undefined) return [];
  if (!Array.isArray(value)) throw new Error("workspaceRoots 必须是本机绝对目录的数组");
  const roots = [];
  for (const path of value) {
    if (typeof path !== "string" || !isAbsolute(path) || /[\u0000-\u001f]/u.test(path) ||
        (process.platform === "win32" && !/^[a-z]:[\\/]/iu.test(path))) {
      throw new Error("workspaceRoots 只接受本机卷上的绝对目录");
    }
    const normalized = resolve(path);
    if (!roots.some((root) => relative(root, normalized) === "")) roots.push(normalized);
  }
  return roots;
}

function validName(value) {
  return typeof value === "string" && value.length > 0 && value.length <= 255 &&
    !/[<>:"/\\|?*\u0000-\u001f]/u.test(value) && !/[. ]$/u.test(value) &&
    !reservedName.test(value.split(".", 1)[0].trimEnd());
}

function components(relativePath = "") {
  if (relativePath === "") return [];
  if (typeof relativePath !== "string" || relativePath.length > 32_767) throw new Error("项目相对目录无效");
  const parts = relativePath.split("/");
  if (!parts.every(validName)) throw new Error("项目相对目录无效");
  return parts;
}

function inspectDirectory(path) {
  const info = lstatSync(path, { bigint: true });
  // realpath also detects junctions, alternate names and a linked ancestor.
  if (!info.isDirectory() || info.isSymbolicLink() || info.ino === 0n || relative(path, realpathSync.native(path))) {
    throw new Error("目录链接或重定向不在远程项目范围内");
  }
  return info;
}

function walk(root, parts) {
  let path = root;
  const directories = [inspectDirectory(path)];
  for (const part of parts) {
    path = join(path, part);
    directories.push(inspectDirectory(path));
  }
  return { path, directories };
}

function capture(root, parts) {
  const { path, directories } = walk(root, parts);
  return {
    path,
    verify() {
      try {
        const current = walk(root, parts).directories;
        return current.every((entry, index) => entry.dev === directories[index].dev && entry.ino === directories[index].ino);
      } catch { return false; }
    },
  };
}

function checkedSelection(root, parts) {
  try { return capture(root, parts); }
  catch { throw new Error("无法访问该项目目录。请确认它仍在桌面允许的目录范围内"); }
}

export function createWorkspaceBrowser(configuredRoots) {
  const roots = new Map(validateWorkspaceRoots(configuredRoots).map((path) => [randomUUID(), path]));

  function rootPath(rootId) {
    const root = roots.get(rootId);
    if (!root) throw new Error("桌面未允许这个工作目录，请重新选择");
    return root;
  }

  async function list({ rootId, relativePath, cursor }) {
    if (rootId === undefined && relativePath === undefined && cursor === undefined) {
      const entries = [];
      for (const [id, path] of roots) {
        try { inspectDirectory(path); }
        catch { continue; }
        entries.push({ id, name: basename(path) || path });
      }
      return { roots: entries };
    }
    if (cursor !== undefined && !validName(cursor)) throw new Error("目录分页位置无效");
    const parts = components(relativePath);
    const root = rootPath(rootId);
    const selection = checkedSelection(root, parts);
    const children = await readdir(selection.path, { withFileTypes: true }).catch(() => {
      throw new Error("桌面无法读取该项目目录");
    });
    if (!selection.verify()) throw new Error("桌面目录已经变更，请重新打开");
    const names = children.filter((entry) => entry.isDirectory() && !entry.isSymbolicLink() && validName(entry.name) &&
      (cursor === undefined || entry.name > cursor)).map((entry) => entry.name).sort();
    const entries = [];
    let bytes = 0;
    let nextCursor;
    for (const name of names) {
      try { inspectDirectory(join(selection.path, name)); }
      catch { continue; }
      const entry = { name, relativePath: [...parts, name].join("/") };
      bytes += Buffer.byteLength(JSON.stringify(entry)) + 1;
      if (entries.length === pageSize || (entries.length && bytes > pageBudget)) {
        nextCursor = entries.at(-1).name;
        break;
      }
      entries.push(entry);
    }
    if (!selection.verify()) throw new Error("桌面目录已经变更，请重新打开");
    return nextCursor ? { entries, nextCursor } : { entries };
  }

  function select({ rootId, relativePath, folderName }) {
    const root = rootPath(rootId);
    const parts = components(relativePath);
    const parent = checkedSelection(root, parts);
    if (folderName === undefined) return parent;
    if (!validName(folderName)) throw new Error("请输入有效的单级文件夹名称");
    // Capture the chosen parent before and immediately after creating one new folder.
    // mkdir never follows a preexisting child or creates intermediate directories.
    if (!parent.verify()) throw new Error("桌面目录已经变更，请重新打开");
    try { mkdirSync(join(parent.path, folderName), { mode: 0o700 }); }
    catch (error) {
      if (error.code === "EEXIST") throw new Error("同名目录已存在，请选择已有目录或更换名称");
      throw new Error("桌面无法在所选位置新建文件夹");
    }
    if (!parent.verify()) throw new Error("桌面目录已经变更，请重新打开");
    return checkedSelection(root, [...parts, folderName]);
  }

  return { enabled: roots.size > 0, list, select };
}

export const projectFileMethods = Object.freeze([
  "remote/project/files", "remote/project/file/read", "remote/project/git/status", "remote/project/git/diff",
]);
const projectFileLimit = 256 * 1024;
const projectPageLimit = 120;
const projectReplyLimit = 190_000;
const hiddenSegments = new Set([".git", ".hg", ".svn", ".gradle", ".idea", ".vs", ".ssh", ".aws", ".azure", ".codex",
  ".venv", ".next", ".cache", "node_modules", "build", "dist", "target", "out", "__pycache__", "coverage", "vendor"]);
const hiddenFiles = new Set([".env", ".netrc", ".npmrc", ".pypirc", ".git-credentials", "credentials.json", "desktop-pairing.json", "phone-pairing.json"]);
const hiddenSuffix = /(?:\.(?:pem|pfx|key|p12|jks|kdbx)$|^(?:id_rsa|id_ed25519|id_ecdsa|secrets?)[._-]?)/iu;
const envSamples = new Set([".env.example", ".env.template", ".env.sample"]);
const shellGit = promisify(execFile);
const noHooks = process.platform === "win32" ? "NUL" : "/dev/null";
const decoder = new TextDecoder("utf-8", { fatal: true });

function visibleProjectPart(name) {
  const key = name.toLowerCase();
  return validName(name) && !hiddenSegments.has(key) && !hiddenFiles.has(key) && !hiddenSuffix.test(key) &&
    (!/^\.env(?:[._-]|$)/u.test(key) || envSamples.has(key));
}

function projectParts(relativePath) {
  const parts = components(relativePath);
  if (!parts.every(visibleProjectPart)) throw new Error("这个路径未开放远程浏览");
  return parts;
}

function fileSignature(path) {
  const info = lstatSync(path, { bigint: true });
  if (!info.isFile() || info.nlink !== 1n || !info.ino || relative(path, realpathSync.native(path))) {
    throw new Error("远程文件必须位于项目内，且是普通文件");
  }
  return info;
}

function sameFile(left, right) {
  return left.dev === right.dev && left.ino === right.ino && left.size === right.size && left.mtimeNs === right.mtimeNs;
}

async function readProjectText(root, parts, requestedRevision) {
  if (!parts.length) throw new Error("请选择项目文件");
  const parent = checkedSelection(root, parts.slice(0, -1));
  const filename = join(parent.path, parts.at(-1));
  const expected = fileSignature(filename);
  const revision = createHash("sha256").update([expected.dev, expected.ino, expected.size, expected.mtimeNs].join(":")).digest("hex");
  if (requestedRevision !== undefined && requestedRevision !== revision) throw new Error("文件内容已变化，请刷新后再翻页");
  if (expected.size > BigInt(projectFileLimit)) throw new Error("此文件超过 256 KiB，只读浏览暂不支持");
  if (!parent.verify()) throw new Error("项目目录已经变更，请重新打开");
  const handle = await open(filename, "r");
  try {
    if (!sameFile(expected, await handle.stat({ bigint: true }))) throw new Error("文件已经变更，请重新打开");
    const bytes = Buffer.alloc(Number(expected.size));
    let offset = 0;
    while (offset < bytes.length) {
      const { bytesRead } = await handle.read(bytes, offset, bytes.length - offset, offset);
      if (!bytesRead) break;
      offset += bytesRead;
    }
    if (offset !== bytes.length || !parent.verify() || !sameFile(expected, fileSignature(filename))) {
      throw new Error("文件已经变更，请重新打开");
    }
    let content;
    try { content = decoder.decode(bytes); }
    catch { throw new Error("此文件不是 UTF-8 文本"); }
    if (/[\u0000-\u0008\u000b\u000c\u000e-\u001f]/u.test(content)) throw new Error("此文件包含二进制数据");
    return { content: content.replace(/\r\n/g, "\n"), revision };
  } finally { await handle.close(); }
}

async function listProjectFiles(root, parts, { cursor, query }) {
  if (cursor !== undefined && !visibleProjectPart(cursor)) throw new Error("目录分页位置无效");
  if (query !== undefined && (typeof query !== "string" || query.length > 120)) throw new Error("文件筛选无效");
  const selection = checkedSelection(root, parts);
  const children = await readdir(selection.path, { withFileTypes: true });
  if (!selection.verify()) throw new Error("项目目录已经变更，请重新打开");
  const needle = query?.trim().toLowerCase() ?? "";
  const sorted = children.filter(({ name }) => visibleProjectPart(name) && name.toLowerCase().includes(needle) &&
      (cursor === undefined || name > cursor)).sort((a, b) => a.name < b.name ? -1 : a.name > b.name ? 1 : 0);
  const entries = [];
  let nextCursor;
  for (const child of sorted) {
    const absolute = join(selection.path, child.name);
    let info;
    try {
      if (child.isDirectory()) info = inspectDirectory(absolute);
      else if (child.isFile()) info = fileSignature(absolute);
      else continue;
    } catch { continue; }
    if (entries.length === projectPageLimit) {
      nextCursor = entries.at(-1).name;
      break;
    }
    entries.push({
      name: child.name, relativePath: [...parts, child.name].join("/"), type: child.isDirectory() ? "directory" : "file",
      size: child.isDirectory() ? 0 : Number(info.size), modifiedAt: Number(info.mtimeMs),
    });
  }
  if (!selection.verify()) throw new Error("项目目录已经变更，请重新打开");
  return { entries, nextCursor };
}

async function gitRead(root, args, overrides = []) {
  const env = Object.fromEntries(Object.entries(process.env).filter(([name]) => !name.toUpperCase().startsWith("GIT_")));
  Object.assign(env, { GIT_CONFIG_NOSYSTEM: "1", GIT_CONFIG_GLOBAL: noHooks, GIT_OPTIONAL_LOCKS: "0",
    GIT_TERMINAL_PROMPT: "0", GIT_LITERAL_PATHSPECS: "1", LC_ALL: "C" });
  return (await shellGit("git", ["--no-pager", "-C", root, "-c", "core.fsmonitor=false",
    "-c", "core.hooksPath=" + noHooks, "-c", "core.untrackedCache=false",
    "-c", "color.ui=false", ...overrides, ...args], { timeout: 5_000, maxBuffer: 512 * 1024, windowsHide: true, env })).stdout;
}

async function gitWithoutFilters(root) {
  let fields;
  try { fields = await gitRead(root, ["config", "--name-only", "-z", "--get-regexp", "^filter\\."]); }
  catch (error) {
    if (error.code === 1) return [];
    throw new Error("无法读取项目的 Git 筛选器设置");
  }
  const filters = new Set();
  for (const key of fields.split("\0").filter(Boolean)) {
    const match = /^filter\.(.{1,100})\.(?:clean|smudge|process|required)$/iu.exec(key);
    if (match) filters.add(match[1]);
  }
  if (filters.size > 64 || [...filters].some((name) => /[\x00-\x1f=]/u.test(name))) {
    throw new Error("此项目的 Git 筛选器设置超出安全读取范围");
  }
  return [...filters].flatMap((name) => ["clean=", "smudge=", "process=", "required=false"]
    .flatMap((value) => ["-c", "filter." + name + "." + value]));
}

async function gitRoot(root) {
  try {
    const top = (await gitRead(root, ["rev-parse", "--show-toplevel"])).trim();
    return isAbsolute(top) && relative(root, resolve(top)) === "";
  } catch (error) {
    if (error.code === "ENOENT" || (error.code === 128 && /not a git repository/iu.test(error.stderr ?? ""))) return false;
    throw new Error("无法确认项目的 Git 状态");
  }
}

export function parseProjectGitStatus(raw) {
  const result = { branch: "", upstream: "", ahead: 0, behind: 0, changed: [] };
  const records = raw.split("\0");
  for (let index = 0; index < records.length; index++) {
    const row = records[index];
    if (row.startsWith("# branch.head ")) result.branch = row.slice(14).slice(0, 160);
    else if (row.startsWith("# branch.upstream ")) result.upstream = row.slice(18).slice(0, 160);
    else if (row.startsWith("# branch.ab ")) {
      const counts = /^\+(\d+) -(\d+)$/u.exec(row.slice(12));
      if (counts) [result.ahead, result.behind] = counts.slice(1).map(Number);
    } else {
      const fields = row.split(" ");
      const kind = fields[0];
      const skip = { "1": 8, "2": 9, "u": 10, "?": 1 }[kind];
      if (!skip) continue;
      const relativePath = fields.slice(skip).join(" ");
      const sourcePath = kind === "2" ? records[++index] : undefined;
      try {
        if (!projectParts(relativePath).length || (sourcePath !== undefined && !projectParts(sourcePath).length)) continue;
      } catch { continue; }
      const status = kind === "?" ? "??" : fields[1];
      if (result.changed.length < 250) result.changed.push({ relativePath, sourcePath,
        indexStatus: status?.[0] ?? ".", worktreeStatus: status?.[1] ?? "." });
      else result.truncated = true;
    }
  }
  return result;
}

async function projectGitStatus(root) {
  const selection = checkedSelection(root, []);
  if (!(await gitRoot(root))) return { isGitRepo: false };
  const overrides = await gitWithoutFilters(root);
  const [raw, log] = await Promise.all([
    gitRead(root, ["status", "--porcelain=v2", "--branch", "--untracked-files=normal", "--ignore-submodules=all", "-z"], overrides),
    gitRead(root, ["log", "-10", "--no-show-signature", "--format=%h%x1f%s", "-z"])
      .catch((error) => {
        if (error.code === 128 && /does not have any commits yet|bad revision|unknown revision/iu.test(error.stderr ?? "")) return "";
        throw error;
      }),
  ]);
  if (!selection.verify()) throw new Error("项目目录已经变更，请重新打开");
  const commits = log.split("\0").flatMap((line) => {
    const [sha, subject] = line.split("\x1f");
    return /^[a-f\d]{4,64}$/iu.test(sha) ? [{ sha, subject: (subject ?? "").replace(/[\x00-\x1f]/gu, " ").slice(0, 320) }] : [];
  });
  const result = parseProjectGitStatus(raw);
  while (Buffer.byteLength(JSON.stringify(result)) > projectReplyLimit && result.changed.length) {
    result.changed.pop();
    result.truncated = true;
  }
  return { isGitRepo: true, ...result, commits };
}

async function projectGitDiff(root, parts) {
  if (!parts.length) throw new Error("请选择变更文件");
  const selection = checkedSelection(root, []);
  if (!(await gitRoot(root))) return { patch: "" };
  let parent;
  for (let depth = parts.length - 1; depth >= 0; depth--) {
    try { parent = capture(root, parts.slice(0, depth)); break; }
    catch (error) { if (error.code !== "ENOENT") throw new Error("补丁路径不在项目范围内"); }
  }
  if (!parent) throw new Error("项目目录不可用");
  try { fileSignature(join(root, ...parts)); }
  catch (error) { if (error.code !== "ENOENT") throw new Error("补丁路径不在项目范围内"); }
  const file = parts.join("/");
  const options = ["diff", "--no-ext-diff", "--no-textconv", "--ignore-submodules=all"];
  const overrides = await gitWithoutFilters(root);
  let patch;
  try { patch = await gitRead(root, [...options, "HEAD", "--", file], overrides); }
  catch (error) {
    if (error.code !== 128 || !/bad revision|unknown revision|ambiguous argument/iu.test(error.stderr ?? "")) throw error;
    patch = (await gitRead(root, [...options, "--cached", "--", file], overrides)) ||
      (await gitRead(root, [...options, "--", file], overrides));
  }
  if (!patch.trim()) {
    const status = parseProjectGitStatus(await gitRead(root,
      ["status", "--porcelain=v2", "--untracked-files=all", "-z", "--", file], overrides));
    const untracked = status.changed.some((change) => change.relativePath === file && change.indexStatus === "?");
    if (untracked) {
      const { content } = await readProjectText(root, parts);
      const lines = content.replace(/\n$/u, "").split("\n");
      patch = ["--- /dev/null", "+++ b/" + file, "@@ -0,0 +1," + lines.length + " @@", ...lines.map((line) => "+" + line)].join("\n");
    }
  }
  if (!selection.verify() || !parent.verify()) throw new Error("项目目录已经变更，请重新打开");
  if (Buffer.byteLength(JSON.stringify(patch)) > projectReplyLimit) throw new Error("此文件的补丁过大");
  return { patch };
}

export async function inspectProject(method, params, rpc) {
  const { projectId, rootIndex = 0, relativePath } = params;
  if (typeof projectId !== "string" || projectId.length < 1 || projectId.length > 128 ||
      !/^[a-zA-Z0-9._:-]+$/u.test(projectId) || !Number.isInteger(rootIndex) || rootIndex < 0) {
    throw new Error("请选择有效的桌面项目");
  }
  const data = await rpc("project/read", { projectId });
  const roots = validateWorkspaceRoots((data?.project?.roots ?? []).map((entry) => entry.path));
  const root = roots[rootIndex];
  if (!root) throw new Error("该项目没有可读取的目录");
  const parts = projectParts(relativePath);
  const path = parts.join("/");
  switch (method) {
    case "remote/project/files":
      return { roots: roots.map((directory, index) => ({ index, name: basename(directory) || "根目录" })),
        relativePath: path, ...(await listProjectFiles(root, parts, params)) };
    case "remote/project/file/read": {
      const { startLine = 1, lineCount = 200 } = params;
      if (!Number.isSafeInteger(startLine) || startLine < 1 || !Number.isInteger(lineCount) || lineCount < 1 || lineCount > 500) {
        throw new Error("文件行号范围无效");
      }
      const { content, revision } = await readProjectText(root, parts, params.revision);
      const lines = content.split("\n");
      const first = Math.min(startLine, lines.length);
      const page = [];
      let size = 0;
      for (const line of lines.slice(first - 1, first - 1 + lineCount)) {
        size += Buffer.byteLength(JSON.stringify(line)) + 2;
        if (size > projectReplyLimit) {
          if (!page.length) throw new Error("单行文本过长，无法在手机完整显示");
          break;
        }
        page.push(line);
      }
      const endLine = first + page.length - 1;
      return { relativePath: path, startLine: first, endLine, totalLines: lines.length, text: page.join("\n"),
        ...(params.includeRevision === true ? { revision } : {}) };
    }
    case "remote/project/git/status": return projectGitStatus(root);
    case "remote/project/git/diff": return projectGitDiff(root, parts);
    default: throw new Error("未知的项目浏览操作");
  }
}

export const downloadMethods = ["remote/file/open", "remote/file/chunk"];
const downloadableBuildDirs = new Set(["dist", "build", "out", "target"]);
const chunkBytes = 288 * 1024;

function safePart(part) {
  const lower = part.toLowerCase();
  return (visibleProjectPart(part) || downloadableBuildDirs.has(lower)) &&
    !/^(?:\.gnupg|\.kube|\.docker|\.config|\.npm|\.local|AppData|ProgramData|Windows|Library|\.android|auth\.json|cookies?|login data|local state|.*\.keystore|.*\.ovpn|.*\.ppk|\.bash_history|\.zsh_history)$/iu.test(part);
}

async function sourceFile(params, rpc, nativeAttachment = false) {
  const { threadId, path, turnId, itemId } = params;
  if (typeof threadId !== "string" || !threadId || typeof path !== "string" || !path || path.length > 4096 ||
      /[\u0000-\u001f]/u.test(path) || /^[\\/]{2}/u.test(path)) throw new Error("文件路径无效");
  const { thread } = await rpc("thread/read", { threadId, includeTurns: false });
  if (!thread?.cwd || !isAbsolute(thread.cwd)) throw new Error("无法定位会话目录");
  const normalized = path.replaceAll("\\", "/").replace(/^\.\//u, "");
  const full = resolve(thread.cwd, normalized);
  const rel = relative(thread.cwd, full);
  const outside = isAbsolute(rel) || /^\.\.(?:[\\/]|$)/u.test(rel);
  if (process.platform === "win32" && (!/^[a-z]:[\\/]/iu.test(full) || /^\/|^[a-z]:(?!\/)/iu.test(normalized))) {
    throw new Error("仅支持电脑本机文件");
  }
  if (normalized.split("/").includes("..")) throw new Error("不允许跨目录回退");
  const scope = outside ? full.slice(parse(full).root.length) : rel;
  const parts = scope.split(sep);
  if (!parts.length || !parts.every(safePart)) throw new Error("该文件受保护，无法下载");
  if (outside && !nativeAttachment) {
    // A path supplied by the phone alone never grants access outside the workspace.
    if (!isAbsolute(normalized) || !turnId || !itemId || typeof turnId !== "string" || typeof itemId !== "string") {
      throw new Error("无法核对工作区外的文件来源，请从原回复下载");
    }
    const result = await rpc("thread/items/read", { threadId, turnId, itemIds: [itemId] });
    const item = result?.data?.find(e => e.turnId === turnId && e.item?.id === itemId)?.item;
    const text = item?.type === "agentMessage" && typeof item.text === "string" ? item.text.replaceAll("\\", "/") : "";
    const exact = [normalized, encodeURI(normalized)].some(key => {
      let start = text?.indexOf(key) ?? -1;
      while (start >= 0) {
        const left = text.slice(Math.max(0, start - 8), start);
        const right = text.slice(start + key.length, start + key.length + 4);
        if ((!left || /[\s(\x60"'<>（【：]|file:\/\/\/?$/u.test(left.slice(-1)) || /(?:file:\/\/|[<(])\/$/u.test(left)) &&
            (!right || /^[\s)\x60"'<>）】。，,;]|^#L\d|^:\d/u.test(right))) return true;
        start = text.indexOf(key, start + key.length);
      }
      return false;
    });
    if (!exact) throw new Error("原回复中没有这个文件");
  }
  return full;
}

async function attachmentSource(params, rpc) {
  const { threadId, turnId, itemId, attachmentIndex } = params;
  if (![threadId, turnId, itemId].every(v => typeof v === "string" && v.length > 0 && v.length <= 256) ||
      !Number.isSafeInteger(attachmentIndex) || attachmentIndex < 0) throw new Error("附件编号无效");
  const result = await rpc("thread/items/read", { threadId, turnId, itemIds: [itemId] });
  const item = result?.data?.find(e => e.turnId === turnId && e.item?.id === itemId)?.item;
  const part = item?.type === "userMessage" && item.content?.[attachmentIndex];
  if (["localImage", "localAudio"].includes(part?.type)) {
    return { path: await sourceFile({ threadId, path: part.path }, rpc, true) };
  }
  const match = ["image", "audio"].includes(part?.type) && typeof part.url === "string" &&
    /^data:(image|audio)\/(png|jpeg|webp|gif|wav|mpeg|mp4|ogg);base64,([a-z0-9+/]+=*)$/iu.exec(part.url);
  if (!match || match[3].length > 16 * 1024 * 1024) throw new Error("电脑未提供可下载的附件原件");
  const ext = ({ mpeg: "mp3", mp4: "m4a" })[match[2]] ?? match[2];
  return { bytes: Buffer.from(match[3], "base64"), name: (match[1] === "image" ? "图片." : "音频.") + ext };
}

function packet(id, offset, block) {
  return { id, offset, data: block.toString("base64"), sha256: createHash("sha256").update(block).digest("hex") };
}

export function createFileDownloads() {
  const transfers = new Map();
  return {
    clear: () => transfers.clear(),
    async request(method, params, rpc) {
      for (const [id, entry] of transfers) if (entry.expires < Date.now()) transfers.delete(id);
      if (method === "remote/file/open") {
        const { path, bytes, name } = params.attachmentIndex === undefined
          ? { path: await sourceFile(params, rpc) } : await attachmentSource(params, rpc);
        if (bytes) {
          const id = randomUUID();
          if (transfers.size >= 16) transfers.delete(transfers.keys().next().value);
          transfers.set(id, { threadId: params.threadId, bytes, expires: Date.now() + 120000 });
          return { id, size: bytes.length, name, chunkBytes };
        }
        let info;
        try { info = fileSignature(path); }
        catch { throw new Error("找不到文件或它不是普通文件。请确认文件仍在电脑上。"); }
        if (info.size > BigInt(Number.MAX_SAFE_INTEGER)) throw new Error("文件过大");
        const id = randomUUID();
        if (transfers.size >= 16) transfers.delete(transfers.keys().next().value);
        transfers.set(id, { threadId: params.threadId, path, info, expires: Date.now() + 120000 });
        return { id, size: Number(info.size), name: basename(path), chunkBytes };
      }
      const { id, offset, threadId } = params;
      const entry = transfers.get(id);
      if (!entry || entry.threadId !== threadId) throw new Error("下载已失效，请重新下载");
      const size = entry.bytes?.length ?? Number(entry.info.size);
      if (!Number.isSafeInteger(offset) || offset < 0 || offset >= size) throw new Error("文件分块无效");
      if (entry.bytes) return packet(id, offset, entry.bytes.subarray(offset, offset + chunkBytes));
      const verify = info => {
        if (!sameFile(entry.info, info) || entry.info.ctimeNs !== info.ctimeNs) throw new Error("电脑上的文件已更改，请重新下载");
      };
      verify(fileSignature(entry.path));
      const handle = await open(entry.path, "r");
      try {
        verify(await handle.stat({ bigint: true }));
        const block = Buffer.alloc(Math.min(size - offset, chunkBytes));
        const { bytesRead } = await handle.read(block, 0, block.length, offset);
        verify(fileSignature(entry.path));
        if (bytesRead !== block.length) throw new Error("文件读取不完整");
        entry.expires = Date.now() + 120000;
        return packet(id, offset, block);
      } finally { await handle.close(); }
    },
  };
}
