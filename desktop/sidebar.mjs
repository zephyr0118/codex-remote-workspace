import { createHash } from "node:crypto";
import { watch } from "node:fs";
import { readFile, readdir, stat } from "node:fs/promises";
import { basename, dirname, isAbsolute, join, resolve } from "node:path";
import { uuid } from "./protocol.mjs";

// Reserved pinned section ID used by the official App Server and Desktop.
export const pinnedSectionId = "01984de2-8f74-7c91-a3b2-5c5e937cf318";
const projectExpansion = "sidebar-project-expanded-v1-codex:";
const builtinSections = new Set(["pinned", "threads", "chats"]);
const globalKeys = [
  "electron-renderer-content-owner", "app-server-project-id-by-legacy-project-id-by-host", "project-order",
  "pinned-project-ids", "pinned-thread-ids", "projectless-thread-ids", "thread-project-assignments",
  "sidebar-project-thread-orders",
];
const ownerKeys = [
  "flat-project-sidebar-preferences-v1", "codex-sidebar-sort-mode-v1", "sidebar-collapsed-sections-v1",
  "sidebar-project-list-expanded-v1", "sidebar-custom-sections-v3", "unified-sidebar-project-order-v1", "unified-sidebar-pinned-order-v1",
];
const record = (value) => value && typeof value === "object" && !Array.isArray(value) ? value : {};
const array = (value) => Array.isArray(value) ? value : [];
const label = (value, fallback) => typeof value === "string" && value.trim() ? value.trim().slice(0, 240) : fallback;
const rankIndex = (values) => new Map(values.map((value, index) => [value, index]));
const relativeRank = (rank, a, b) => (rank.get(a) ?? Infinity) - (rank.get(b) ?? Infinity);
const digest = (json) => createHash("sha256").update(json).digest("base64url").slice(0, 24);
const hash = (value) => digest(JSON.stringify(value));
// The serialized payload is a lower bound on the full snapshot including version and revision.
// Keep only its size, never another copy of the desktop tree.
const payloadBytes = new WeakMap();
const millis = (value) => Number.isFinite(value) ? value * (value < 100_000_000_000 ? 1000 : 1) : 0;
let sqlite;

function sqliteClass() {
  sqlite ??= import("node:sqlite").then((sdk) => sdk.DatabaseSync, () => null);
  return sqlite;
}

function parse(value) { try { return JSON.parse(value); } catch { return undefined; } }

async function readPreferences(home) {
  const cache = record(parse(await readFile(join(home, ".codex-global-state.json"), "utf8").catch(() => "")));
  const DatabaseSync = await sqliteClass();
  let database;
  let complete = false;
  let global;
  let scoped;
  const read = (scope, key) => {
    if (database) return parse(database.prepare("SELECT value FROM settings WHERE scope = ? AND key = ?").get(scope, key)?.value);
  };
  let expanded = {};
  try {
    if (DatabaseSync) database = new DatabaseSync(join(home, ".codex-global-state.sqlite"), { readOnly: true, timeout: 120 });
    global = (key) => read("global", key) ?? cache[key];
    const owner = global("electron-renderer-content-owner");
    const ownerScope = typeof owner === "string" ? `electron-owner-atoms:${owner}` : "";
    const ownerCache = record(cache[ownerScope]);
    scoped = (key) => ownerScope ? read(ownerScope, key) ?? ownerCache[key] : undefined;
    expanded = Object.fromEntries(Object.entries(ownerCache).filter(([key]) => key.startsWith(projectExpansion)));
    if (database && ownerScope) for (const { key, value } of database.prepare("SELECT key,value FROM settings WHERE scope = ? AND key LIKE ?").all(ownerScope, `${projectExpansion}%`)) {
      expanded[key] = parse(value);
    }
    const globalValues = Object.fromEntries(globalKeys.map((key) => [key, global(key)]));
    const ownerValues = Object.fromEntries(ownerKeys.map((key) => [key, scoped(key)]));
    const cloud = Object.values(record(scoped("chatgpt-sidebar-state-v2"))).some((value) =>
      ["projects", "pinnedProjects", "pinnedConversations"].some((key) => Object.keys(record(value)[key] ?? {}).length > 0));
    complete = Boolean(database && ownerScope && ownerValues["flat-project-sidebar-preferences-v1"]);
    return { global: globalValues, owner: ownerValues, expanded, complete, cloud };
  } catch {
    return {
      global: Object.fromEntries(globalKeys.map((key) => [key, cache[key]])), owner: {}, expanded: {}, complete: false,
    };
  } finally { database?.close(); }
}

async function readPlacement(home) {
  const DatabaseSync = await sqliteClass();
  if (!DatabaseSync) return { complete: false, threads: [], projects: [], sections: [] };
  const files = await readdir(home).catch(() => []);
  const latest = files.map((name) => ({ name, version: /^state_(\d+)\.sqlite$/.exec(name)?.[1] }))
    .filter((item) => item.version).sort((a, b) => Number(b.version) - Number(a.version))[0];
  if (!latest) return { complete: false, threads: [], projects: [], sections: [] };
  let db;
  try {
    db = new DatabaseSync(join(home, latest.name), { readOnly: true, timeout: 120 });
    const fields = (table) => new Set(db.prepare("SELECT name FROM pragma_table_info(?)").all(table).map(({ name }) => name));
    const columns = fields("threads");
    if (!columns.has("id") || !columns.has("archived")) throw new Error("record layout changed");
    const allowed = ["project_id", "title", "name", "is_pinned", "thread_section_id", "created_at_ms", "section_position", "recency_at_ms", "cwd", "source", "originator", "attached_thread_parent_id"];
    const threads = db.prepare(`SELECT id, ${allowed.map((column) => columns.has(column) ? column : `NULL AS ${column}`).join(", ")} FROM threads WHERE archived = 0`).all();
    const projectFields = fields("projects");
    let projects = [];
    if (["id", "name", "position"].every((key) => projectFields.has(key))) {
      projects = db.prepare("SELECT id,name FROM projects ORDER BY position,id").all().map((project) => ({ ...project, roots: [] }));
      const roots = fields("project_roots");
      if (["project_id", "path", "position"].every((key) => roots.has(key))) {
        const projectsById = new Map(projects.map((project) => [project.id, project]));
        for (const { project_id, path } of db.prepare("SELECT project_id,path FROM project_roots ORDER BY position").all()) projectsById.get(project_id)?.roots.push({ path });
      }
    }
    const sectionFields = fields("thread_sections");
    const sections = ["id", "name"].every((key) => sectionFields.has(key)) ? db.prepare("SELECT id,name FROM thread_sections ORDER BY rowid").all() : [];
    const complete = ["project_id", "is_pinned", "thread_section_id", "section_position", "recency_at_ms"].every((key) => columns.has(key));
    return { complete, threads, projects, sections };
  } catch { return { complete: false, threads: [], projects: [], sections: [] }; }
  finally { db?.close(); }
}

export async function readDesktopMetadata(home) {
  const [preferences, placement] = await Promise.all([readPreferences(home), readPlacement(home)]);
  return { preferences, placement };
}

async function readRendererSnapshot(file) {
  if (!file) return undefined;
  try {
    const info = await stat(file);
    if (!info.isFile() || info.size > 256_000) return undefined;
    const value = parse(await readFile(file, "utf8"));
    if (value?.version !== 1 || !Array.isArray(value.sections) || value.sections.length > 100) return undefined;
    const validId = (id) => typeof id === "string" && id.length > 0 && id.length <= 160;
    const ids = (value) => [...new Set(array(value).slice(0, 5000).filter(validId))];
    const sections = value.sections.filter((item) => validId(item?.id) && typeof item.label === "string").map((item) => ({
      id: item.id, label: label(item.label, "未命名分组"), expanded: item.expanded !== false,
      projectIds: ids(item.projectIds), threadIds: ids(item.threadIds).filter((id) => uuid.test(id)),
    }));
    return {
      sections, pinnedProjectIds: Array.isArray(value.pinnedProjectIds) ? ids(value.pinnedProjectIds) : undefined,
      projectOrder: ids(value.projectOrder),
      grouping: typeof value.grouping === "string" ? value.grouping.slice(0, 48) : undefined,
      sorting: typeof value.sorting === "string" ? value.sorting : record(value.sorting),
      projectPaths: Object.fromEntries(Object.entries(record(value.projectPaths)).filter(([id]) => validId(id)).map(([id, paths]) => [id,
        (typeof paths === "string" ? [paths] : array(paths)).filter((path) => typeof path === "string" && path.length <= 1024 && isAbsolute(path)).slice(0, 12),
      ])),
      ...(typeof value.capturedAt === "string" && Number.isFinite(Date.parse(value.capturedAt)) ? { capturedAt: value.capturedAt } : {}),
    };
  } catch { return undefined; }
}

function withoutWindowsPrefix(value) {
  if (value.startsWith("\\\\?\\UNC\\")) return "\\\\" + value.slice(8);
  return value.startsWith("\\\\?\\") ? value.slice(4) : value;
}

function matchProjectRoot(cwd, byRoot, cache) {
  if (typeof cwd !== "string" || !isAbsolute(cwd)) return undefined;
  const key = rootIdentity(cwd);
  if (cache.has(key)) return cache.get(key);
  let directory = key;
  let project;
  for (;;) {
    project = byRoot.get(directory)?.values().next().value;
    const parent = dirname(directory);
    if (project !== undefined || parent === directory) break;
    directory = parent;
  }
  cache.set(key, project);
  return project;
}

function rootIdentity(path) {
  const value = resolve(withoutWindowsPrefix(path));
  return process.platform === "win32" ? value.toLowerCase() : value;
}

function legacyOrderKey(value) {
  if (typeof value !== "string") return null;
  if (value.startsWith("codex:thread:local:")) return `thread:${value.slice(19)}`;
  if (value.startsWith("codex:project:")) return `project:${value.slice(14)}`;
  return value;
}

export function projectSidebar(catalog, metadata) {
  const { preferences, placement } = metadata;
  const prefs = preferences.global;
  const owner = preferences.owner;
  const legacy = record(owner["sidebar-custom-sections-v3"]);
  const accountId = prefs["electron-renderer-content-owner"];
  const legacyCandidates = Object.entries(legacy);
  const legacyCurrent = record(legacyCandidates.find(([id]) => typeof accountId === "string" && accountId.includes(id))?.[1] ?? (legacyCandidates.length === 1 ? legacyCandidates[0][1] : undefined));
  const liveGroups = array(legacyCurrent.sections);
  const renderer = liveGroups.length || preferences.rendererAuthoritative ? undefined : metadata.renderer;
  const rendererBuiltin = new Map(array(renderer?.sections).filter((section) => builtinSections.has(section.id)).map((section) => [section.id, section]));
  const originalSort = record(owner["flat-project-sidebar-preferences-v1"]);
  const globalSort = typeof renderer?.sorting === "string" ? { projects: renderer.sorting, chats: renderer.sorting } : record(renderer?.sorting);
  const sort = {
    ...originalSort,
    mode: renderer?.grouping ?? originalSort.mode,
    projectSortMode: globalSort.projects ?? originalSort.projectSortMode,
    chatSortMode: globalSort.chats ?? originalSort.chatSortMode,
  };
  const collapsed = record(owner["sidebar-collapsed-sections-v1"]);
  const remembered = new Map(placement.threads.map((entry) => [entry.id, entry]));
  const migrations = record(prefs["app-server-project-id-by-legacy-project-id-by-host"]);
  const aliases = new Map(Object.entries(migrations).filter(([host]) => host === "local" || host.startsWith("local:")).flatMap(([, alias]) => Object.entries(record(alias))));
  const projects = new Map(catalog.projects.filter((entry) => typeof entry.id === "string").map((entry) => [entry.id, { ...entry, chats: [], rankUpdated: 0 }]));
  const allRoots = [...projects.values()].flatMap((project) => array(project.roots)
    .filter(({ path }) => typeof path === "string" && isAbsolute(path)).map(({ path }) => ({ path, projectId: project.id })))
    .sort((a, b) => b.path.length - a.path.length);
  const byRoot = new Map();
  const matchedRoots = new Map();
  for (const { path, projectId } of allRoots) {
    const key = rootIdentity(path);
    const candidates = byRoot.get(key) ?? new Set();
    candidates.add(projectId);
    byRoot.set(key, candidates);
  }
  const canonical = (id) => {
    if (typeof id !== "string") return id;
    const mapped = aliases.get(id) ?? id;
    if (projects.has(mapped) || projects.has(id)) return projects.has(mapped) ? mapped : id;
    const knownPaths = array(record(renderer?.projectPaths)[id]);
    const candidates = new Set(knownPaths.flatMap((path) => [...(byRoot.get(rootIdentity(path)) ?? [])]));
    return candidates.size === 1 ? candidates.values().next().value : mapped;
  };
  const customSectionOrder = rankIndex(array(legacyCurrent.sectionOrder));
  const sectionCollapsed = new Set(array(legacyCurrent.collapsedSectionIds));
  const sections = new Map(catalog.sections.filter((item) => typeof item.id === "string" && item.id !== pinnedSectionId)
    .map((item) => [item.id, { ...item, chats: [] }]));
  const oldSectionThreads = new Map();
  const groupedProjects = new Set();
  for (const item of liveGroups) {
    if (typeof item?.id !== "string") continue;
    const linked = record(item.hostSectionIds).local;
    const id = typeof linked === "string" && sections.has(linked) ? linked : item.id;
    const section = sections.get(id) ?? { id, name: item.name, chats: [] };
    sections.set(id, { ...section, projectIds: [], rowOrder: [] });
    if (id !== item.id && customSectionOrder.has(item.id)) customSectionOrder.set(id, customSectionOrder.get(item.id));
    if (sectionCollapsed.has(item.id)) sectionCollapsed.add(id);
    for (const [position, key] of array(item.itemKeys).entries()) {
      const active = sections.get(id);
      const project = typeof key === "string" && /^codex:project:(.+)$/u.exec(key);
      const projectId = project && canonical(project[1]);
      if (projects.has(projectId) && !groupedProjects.has(projectId)) {
        groupedProjects.add(projectId);
        active.projectIds.push(projectId);
        active.rowOrder.push(`project:${projectId}`);
      }
      const match = typeof key === "string" && /^codex:thread:local:(.+)$/u.exec(key);
      if (match && uuid.test(match[1])) {
        oldSectionThreads.set(match[1], { id, position });
        active.rowOrder.push(`thread:${match[1]}`);
      }
    }
  }
  for (const [rank, item] of array(renderer?.sections).entries()) {
    if (item.id === pinnedSectionId || builtinSections.has(item.id)) continue;
    const projectIds = [...new Set(item.projectIds.map(canonical))].filter((id) => projects.has(id) && !groupedProjects.has(id));
    for (const id of projectIds) groupedProjects.add(id);
    const section = sections.get(item.id) ?? { id: item.id, chats: [] };
    sections.set(item.id, { ...section, name: item.label, projectIds, expanded: item.expanded });
    customSectionOrder.set(item.id, rank - renderer.sections.length);
    for (const [position, id] of item.threadIds.entries()) oldSectionThreads.set(id, { id: item.id, position });
  }
  const pinnedThreadIds = rankIndex(array(prefs["pinned-thread-ids"]));
  const projectlessIds = new Set(array(prefs["projectless-thread-ids"]));
  const assignments = record(prefs["thread-project-assignments"]);
  const loose = [];
  const pinned = [];
  const seen = new Set();
  for (const thread of catalog.threads) {
    if (!isDesktopConversation(thread) || seen.has(thread.id)) continue;
    seen.add(thread.id);
    const local = remembered.get(thread.id) ?? {};
    const assigned = canonical(thread.projectId ?? local.project_id ?? record(assignments[thread.id]).projectId);
    const projectId = projectlessIds.has(thread.id) ? null : projects.has(assigned) ? assigned : matchProjectRoot(thread.cwd ?? local.cwd, byRoot, matchedRoots);
    const project = projects.get(projectId);
    const oldSection = oldSectionThreads.get(thread.id);
    const sectionId = thread.section?.id ?? local.thread_section_id ?? oldSection?.id;
    const chat = {
      threadId: thread.id, label: label(thread.name ?? local.name, label(local.title ?? thread.preview, "未命名会话")),
      created: millis(local.created_at_ms ?? thread.createdAt), updated: millis(local.recency_at_ms ?? thread.recencyAt ?? thread.updatedAt),
      position: local.section_position ?? oldSection?.position ?? Infinity,
      projectId: typeof projectId === "string" ? projectId : null,
      ...(typeof thread.status?.type === "string" ? { status: {
        type: thread.status.type.slice(0, 48),
        ...(Array.isArray(thread.status.activeFlags) ? { activeFlags: thread.status.activeFlags.filter((flag) => typeof flag === "string" && flag.length <= 48).slice(0, 12) } : {}),
      } } : {}),
    };
    if (project) project.rankUpdated = Math.max(project.rankUpdated, chat.updated);
    if (sectionId === pinnedSectionId || local.is_pinned === 1 || pinnedThreadIds.has(thread.id)) pinned.push(chat);
    else if (sections.has(sectionId)) sections.get(sectionId).chats.push(chat);
    else if (project) project.chats.push(chat);
    else loose.push(chat);
  }

  const leaf = ({ threadId, label, projectId, status, updated }) => ({
    kind: "thread", threadId, label, projectId, ...(status ? { status } : {}), ...(updated > 0 ? { updatedAt: updated } : {}),
  });
  const folder = (key, label, expanded, children) => ({ kind: "folder", key, label, expanded, children });
  const expansion = new Map(Object.entries(preferences.expanded).map(([key, value]) => [canonical(key.slice(projectExpansion.length)), value]));
  const threadOrder = new Map();
  for (const [key, order] of Object.entries(record(prefs["sidebar-project-thread-orders"]))) {
    const projectId = canonical(key);
    if (!threadOrder.has(projectId)) threadOrder.set(projectId, record(order));
  }
  const compareAge = (mode) => (a, b) => mode === "created_at" ? b.created - a.created : b.updated - a.updated;
  const orderProjectThreads = (project) => {
    const manual = threadOrder.get(project.id);
    const order = rankIndex(array(manual?.threadIds));
    const withRanks = sort.projectSortMode === "manual" && sort.manualSortVersion === 1;
    const compare = compareAge(manual?.sortKey);
    return project.chats.sort((a, b) => (withRanks ? relativeRank(order, a.threadId, b.threadId) : 0) || compare(a, b));
  };
  const projectNode = (project, prefix = "project:") => folder(prefix + project.id, label(project.name, "未命名项目"), expansion.get(project.id) === true, orderProjectThreads(project).map(leaf));
  const manualProjects = sort.projectSortMode === "manual" && sort.manualSortVersion === 1;
  const savedProjectOrder = manualProjects ? array(owner["unified-sidebar-project-order-v1"]).map(legacyOrderKey).filter((value) => value?.startsWith("project:")).map((value) => value.slice(8)) : [];
  const projectOrder = rankIndex([...new Set([
    ...array(rendererBuiltin.get("threads")?.projectIds), ...array(renderer?.projectOrder), ...savedProjectOrder, ...array(prefs["project-order"]),
  ].map(canonical))]);
  const orderedProjects = [...projects.values()].sort((a, b) => relativeRank(projectOrder, a.id, b.id)
    || (b.rankUpdated || millis(b.recencyAt)) - (a.rankUpdated || millis(a.recencyAt)));
  const capturedPins = rendererBuiltin.get("pinned")?.projectIds ?? renderer?.pinnedProjectIds;
  const pinnedProjects = [...new Set(array(capturedPins ?? prefs["pinned-project-ids"]).map(canonical))]
    .filter((id) => projects.has(id) && !groupedProjects.has(id));
  if (!capturedPins) pinnedProjects.sort((a, b) => relativeRank(projectOrder, a, b) || 0);
  const pinnedSet = new Set(pinnedProjects);
  pinned.sort((a, b) => a.position - b.position || relativeRank(pinnedThreadIds, a.threadId, b.threadId) || b.updated - a.updated);
  const scopedPinOrder = rankIndex(array(owner["unified-sidebar-pinned-order-v1"]).map(legacyOrderKey));
  const pinnedNodes = [...pinned.map(leaf), ...pinnedProjects.map((id) => projectNode(projects.get(id), "pinned-project:"))];
  const pinKey = (node) => node.kind === "thread" ? `thread:${node.threadId}` : node.key.replace("pinned-project:", "project:");
  pinnedNodes.sort((a, b) => relativeRank(scopedPinOrder, pinKey(a), pinKey(b)) || 0);
  let roots = [];
  const pinnedBuiltin = rendererBuiltin.get("pinned");
  if (pinnedNodes.length || pinnedBuiltin) roots.push(folder("pinned", pinnedBuiltin?.label ?? "置顶", pinnedBuiltin?.expanded ?? (collapsed.pinned !== true), pinnedNodes));
  for (const section of [...sections.values()].sort((a, b) => relativeRank(customSectionOrder, a.id, b.id) || 0)) {
    const projectNodes = array(section.projectIds).map((id) => projectNode(projects.get(id)));
    const chats = section.chats.sort((a, b) => a.position - b.position || b.updated - a.updated).map(leaf);
    const sortChildren = rankIndex(array(section.rowOrder));
    const children = [...projectNodes, ...chats].sort((a, b) => relativeRank(sortChildren, pinKey(a), pinKey(b)) || 0);
    roots.push(folder(`section:${section.id}`, label(section.name, "未命名分组"), section.expanded ?? !sectionCollapsed.has(section.id), children));
  }
  const ungrouped = orderedProjects.filter((project) => !groupedProjects.has(project.id) && !pinnedSet.has(project.id));
  const threadsBuiltin = rendererBuiltin.get("threads");
  const chatSort = owner["codex-sidebar-sort-mode-v1"] !== undefined ? "updated_at" : sort.chatSortMode;
  if (ungrouped.length || loose.length || threadsBuiltin) roots.push(folder("threads", threadsBuiltin?.label ?? "会话",
    threadsBuiltin?.expanded ?? (collapsed.threads !== true && (loose.length > 0 || owner["sidebar-project-list-expanded-v1"] !== false)),
    [...ungrouped.map((project) => projectNode(project)), ...loose.sort(compareAge(chatSort)).map(leaf)]));
  const chatsBuiltin = rendererBuiltin.get("chats");
  if (chatsBuiltin) roots.push(folder("chats", chatsBuiltin.label, chatsBuiltin.expanded, []));
  if (rendererBuiltin.size) {
    const renderedOrder = rankIndex(renderer.sections.map(({ id }) => builtinSections.has(id) ? id : `section:${id}`));
    roots = roots.sort((a, b) => relativeRank(renderedOrder, a.key, b.key) || 0);
  }
  const complete = preferences.complete && placement.complete && catalog.complete && (!sort.mode || sort.mode === "project") && !renderer;
  const source = complete ? "desktop" : "native-fallback";
  const degradedReason = complete ? undefined
    : !catalog.complete ? "native-catalog-partial"
    : !placement.complete ? "sqlite-placement-unavailable"
    : !preferences.complete ? "sqlite-preferences-unavailable"
    : renderer ? "renderer-snapshot-overlay" : "sort-mode-fallback";
  const warning = renderer ? "原会话实时同步。桌面自定义项目分组使用最近一次从桌面读取的布局。"
    : preferences.cloud ? "当前目录同步桌面端的本机 Codex 项目和会话。ChatGPT 云端项目与聊天未纳入。"
    : complete ? undefined : "部分桌面布局信息暂不可读，目前显示原会话的可用目录。";
  const provenance = {
    ...(renderer ? { layoutMode: "renderer-snapshot", ...(renderer.capturedAt ? { capturedAt: renderer.capturedAt } : {}) } : {}),
    ...(degradedReason ? { degradedReason } : {}),
  };
  const payload = { roots, source, ...(warning ? { warning } : {}), ...provenance };
  const encoded = JSON.stringify(payload);
  const snapshot = { version: 1, revision: digest(encoded), ...payload };
  payloadBytes.set(snapshot, Buffer.byteLength(encoded));
  return snapshot;
}

const nodeKey = (node) => node.kind === "folder" ? node.key : `thread:${node.threadId}`;

// The key and kind were checked by the caller. Compare all remaining fields,
// including future scalar properties. Only nested status needs structural comparison.
function sameLeaf(left, right) {
  for (const key in left) {
    if (left[key] === right[key]) continue;
    if (key !== "status" || JSON.stringify(left.status) !== JSON.stringify(right.status)) return false;
  }
  for (const key in right) if (!Object.hasOwn(left, key)) return false;
  return true;
}

function differences(before, after, path = []) {
  const old = new Map(before.map((node) => [nodeKey(node), node]));
  const order = after.map(nodeKey);
  let changed = before.length !== after.length || before.some((node, index) => nodeKey(node) !== order[index]);
  const nodes = [];
  const nested = [];
  for (const node of after) {
    const key = nodeKey(node);
    const previous = old.get(key);
    if (!previous || previous.kind !== node.kind) {
      nodes.push(node);
    } else if (node.kind === "folder") {
      if (previous.label !== node.label || previous.expanded !== node.expanded) nodes.push(node);
      else nested.push(...differences(previous.children, node.children, [...path, key]));
    } else if (!sameLeaf(previous, node)) nodes.push(node);
  }
  changed ||= nodes.length > 0;
  return changed ? [{ path, order, nodes }, ...nested] : nested;
}

export function sidebarResponse(current, revision, previous) {
  if (revision === current.revision) return { version: 1, revision, unchanged: true };
  if (revision !== previous?.revision || !previous) return current;
  const { roots, ...metadata } = current;
  const patches = differences(previous.roots, roots);
  const delta = { ...metadata, baseRevision: revision, patches };
  const size = Buffer.byteLength(JSON.stringify(delta));
  if (size < payloadBytes.get(current)) return delta;
  return size < Buffer.byteLength(JSON.stringify(current)) ? delta : current;
}

export async function listNativePages(rpc, method, params = {}) {
  const records = [];
  const cursors = new Set();
  let cursor;
  for (let page = 0; page < 100; page += 1) {
    const result = await rpc(method, { ...params, limit: 150, ...(cursor ? { cursor } : {}) });
    if (!Array.isArray(result?.data)) throw new Error("Codex 返回了无法识别的目录列表");
    records.push(...result.data);
    cursor = result.nextCursor;
    if (!cursor) return records;
    if (typeof cursor !== "string" || cursors.has(cursor)) break;
    cursors.add(cursor);
  }
  throw new Error("Codex 目录分页未完成，请重试");
}

export async function readNativeSidebarCatalog(rpc) {
  const [projects, sections] = await Promise.all([
    listNativePages(rpc, "project/list").catch(() => null),
    listNativePages(rpc, "threadSection/list").catch(() => null),
  ]);
  return { projects, sections };
}

export function isDesktopConversation(thread) {
  return uuid.test(thread?.id ?? "") && !thread.ephemeral && !thread.attachedToThreadId && !thread.parentThreadId;
}

export async function getSidebar(home, rpc, readMetadata = readDesktopMetadata, rendererFile, readCatalog = () => readNativeSidebarCatalog(rpc)) {
  const [metadata, threads, { projects, sections }, renderer] = await Promise.all([
    readMetadata(home),
    listNativePages(rpc, "thread/list", { archived: false, currentAccountOnly: false, useStateDbOnly: true }),
    readCatalog(),
    readRendererSnapshot(rendererFile),
  ]);
  return projectSidebar({ threads, projects: projects ?? metadata.placement.projects, sections: sections ?? metadata.placement.sections, complete: Boolean(projects && sections) }, { ...metadata, renderer });
}

export function watchSidebarPreferences(home, changed, rendererFile) {
  let closed = false;
  let timer;
  let previous;
  let previousOwner;
  const check = () => {
    timer = undefined;
    void readPreferences(home).then((state) => {
      if (closed) return;
      const current = hash(state);
      const owner = state.global["electron-renderer-content-owner"];
      if (previous !== undefined && current !== previous) changed(owner !== previousOwner);
      previousOwner = owner;
      previous = current;
    }).catch(() => {});
  };
  let watcher;
  let rendererWatcher;
  try {
    watcher = watch(home, { persistent: false }, (_event, filename) => {
      if (!/^\.codex-global-state\.(?:json|sqlite(?:-wal|-shm)?)$/iu.test(filename ?? "") || timer) return;
      timer = setTimeout(check, 500);
      timer.unref();
    });
    watcher.on("error", () => watcher.close());
    check();
  } catch {}
  if (rendererFile) try {
    const filename = basename(rendererFile);
    rendererWatcher = watch(dirname(rendererFile), { persistent: false }, (_event, name) => {
      if (name === filename) changed();
    });
    rendererWatcher.on("error", () => rendererWatcher.close());
  } catch {}
  return () => { closed = true; clearTimeout(timer); watcher?.close(); rendererWatcher?.close(); };
}
