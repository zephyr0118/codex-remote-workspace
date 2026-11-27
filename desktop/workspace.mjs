import { randomUUID } from "node:crypto";
import { lstatSync, mkdirSync, realpathSync } from "node:fs";
import { readdir } from "node:fs/promises";
import { basename, isAbsolute, join, relative, resolve } from "node:path";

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
