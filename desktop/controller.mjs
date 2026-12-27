import { createHash, randomUUID } from "node:crypto";
import { lstatSync, readFileSync } from "node:fs";
import { join, relative } from "node:path";
import { attachmentUploadLimits, conversationHistory, createAttachmentUploads, createSelectedProject, documentAttachments, execute, methods, object, permissionSummary, projectName } from "./operations.mjs";
import { plainLimit, uuid } from "./protocol.mjs";
import { accountMethods, createAccountSwitch } from "./account-switch.mjs";
import { getSidebar, isDesktopConversation, readNativeSidebarCatalog, sidebarResponse, watchSidebarPreferences } from "./sidebar.mjs";
import { createFileDownloads, downloadMethods, createWorkspaceBrowser, inspectProject, projectFileMethods, workspaceList, workspaceProject } from "./workspace.mjs";

const eventsAllowed = new Set([
  "project/changed", "thread/started", "thread/status/changed", "thread/closed", "thread/name/updated",
  "thread/section/changed", "thread/project/updated", "thread/archived", "thread/unarchived", "thread/deleted",
  "thread/queue/changed", "thread/goal/updated", "thread/goal/cleared", "thread/settings/updated", "thread/reverted",
  "thread/tokenUsage/updated", "thread/compacted", "turn/started", "turn/completed", "turn/diff/updated", "turn/plan/updated",
  "item/started", "item/completed", "item/agentMessage/delta", "item/plan/delta", "item/mcpToolCall/progress",
  "item/commandExecution/outputDelta", "item/fileChange/outputDelta", "item/fileChange/patchUpdated",
  "item/reasoning/summaryTextDelta", "item/reasoning/summaryPartAdded", "model/rerouted", "error",
]);

const approvals = new Set([
  "item/commandExecution/requestApproval", "item/fileChange/requestApproval", "item/permissions/requestApproval",
  "item/tool/requestUserInput", "tool/requestUserInput",
]);

const localReads = new Set(["remote/status", "remote/sync", "remote/operation/status", "remote/pending/list"]);
const readOnly = new Set([
  ...localReads, ...downloadMethods, "project/list", "project/read", "model/list", "threadSection/list",
  "thread/section/list", "thread/list", "thread/read", "thread/turns/list", "thread/items/list", "thread/items/read",
  "thread/timeline/list", conversationHistory, "thread/goal/get", "thread/queue/list", "thread/search", "remote/image/read", "remote/image/info",
  "remote/image/chunk", "remote/sidebar/get", "remote/attachment/status", workspaceList, ...projectFileMethods,
]);

const accountRpcMethods = new Set(["account/read", "accountSession/list", "account/rateLimits/read", "thread/loaded/list"]);
const accountFaults = new Set(["ACCOUNT_BUSY", "ACCOUNT_CHANGED", "ACCOUNT_RECEIPT_UNAVAILABLE",
  "INVALID_PARAMS", "OPERATION_ID_CONFLICT"]);
const desktopMutation = /^(?:turn\/(?:start|steer|interrupt)|review\/start|account(?:Session\/switch|\/logout|\/login\/start)|thread\/(?:start|fork|resume|revert|compact\/start|shellCommand|inject_items|queue\/(?:add|start))|project\/(?:create|update|move))$/u;
const activeStatus = new Set(["active", "inProgress", "in_progress", "running"]);

const sidebarEvents = new Set([
  "project/changed", "thread/started", "thread/archived", "thread/unarchived", "thread/deleted",
  "thread/name/updated", "thread/section/changed", "thread/project/updated", "thread/status/changed", "thread/reverted", "turn/started", "turn/completed",
]);
const catalogMutations = new Set(["project/update", "project/move", "threadSection/create", "threadSection/update"]);
const projectCreate = "remote/project/create";
const remoteMethods = [...methods, ...downloadMethods, "remote/operation/status", workspaceList, workspaceProject, ...projectFileMethods];
const historyPageMethods = new Set(["thread/items/list", "thread/turns/list", "thread/timeline/list"]);
const heavyRead = new Set(["thread/list", ...historyPageMethods, "remote/sidebar/get"]);
const readTimeout = 25_000;
const defaultTimeout = 10_000;
const diagnosticErrors = new Set(["TIMEOUT", "BRIDGE_CLOSED", "RPC_ERROR"]);
const deltaMethods = new Set([
  "item/agentMessage/delta", "item/reasoning/summaryTextDelta", "item/commandExecution/outputDelta",
  "item/fileChange/outputDelta", "item/plan/delta",
]);

const nativePrefix = "codex-remote-bridge:";
const replyBudget = 600_000;
// A page must fit even without gzip, with room for Base64 and the response wrapper.
const sidebarPageBytes = 384 * 1024;
const sidebarMaxBytes = 8 * 1024 * 1024;
const replayPageBudget = replyBudget - 8192;
const activityBudget = 2_000_000;
const eventLimit = 3000;
const sidebarTtl = 30_000;
const sidebarHistoryLimit = 4;
const offlineUploadGrace = 75_000;
const rpcId = (id) => `${typeof id}:${id}`;
const short = (text, limit) => typeof text === "string" ? text.slice(0, limit) : "";
const definedId = (id) => typeof id === "string" || typeof id === "number";

function encodeSize(value) { return Buffer.byteLength(JSON.stringify(value)); }

function operationDigest(method, params) {
  const canonical = JSON.stringify([method, params], (_, value) => object(value)
    ? Object.fromEntries(Object.keys(value).sort().map((key) => [key, value[key]])) : value);
  return createHash("sha256").update(canonical).digest("hex");
}

function operationError(message, code) {
  return Object.assign(new Error(message), { code });
}

function removeUnpublishedDetails(value) {
  if (Array.isArray(value)) return value.map(removeUnpublishedDetails);
  if (!object(value)) return value;
  if (value.type === "reasoning") return { type: "reasoning", id: value.id, summary: value.summary ?? [] };
  return Object.fromEntries(Object.entries(value).map(([key, entry]) => [key, removeUnpublishedDetails(entry)]));
}

// This is a local installation choice. Never accept it from the phone or a relay.
function localHistoryGrant(directory) {
  if (!directory) return null;
  try {
    const path = join(directory, "local-history.enabled");
    const stat = lstatSync(path);
    if (!stat.isFile() || stat.size > 64) return null;
    const value = readFileSync(path, "utf8").trim();
    if (value === "paired-local-control-v2") return "control";
    return value === "paired-local-history-v1" ? "history" : null;
  } catch { return null; }
}

export function createController({ send, deliver, experimental = false, sidebarHome, readMetadata, rendererSidebarFile,
  selectProjectFolder, workspaceRoots, onRpc = () => {}, onNativeTurn = () => {},
  codexVersion, bridgeMode = "stdio", notifyWake = () => {}, accountSwitchEnabled = false,
  accountStateDir, accountProvider, accountSwitchQueue }) {
  let epoch = randomUUID();
  let peerOnline = false;
  const unavailable = new Set();
  const waiting = new Map();
  const pending = new Map();
  const downloads = createFileDownloads();
  const threadWrites = new Map();
  const recentPermissions = new Map();
  function rememberPermissions(threadId, settings) {
    if (typeof threadId !== "string" || !object(settings)) return;
    if (recentPermissions.size >= 256) recentPermissions.delete(recentPermissions.keys().next().value);
    recentPermissions.set(threadId, permissionSummary(settings));
  }
  const settled = new Map();
  const rpcCalls = new Map();
  const historyReads = new Map();
  const operations = new Map();
  const uploads = createAttachmentUploads();
  const workspace = createWorkspaceBrowser(workspaceRoots);
  const replay = [];
  let replayBytes = 0;
  let seq = 0;
  let closed = false;
  let sidebarTimer;
  let sidebarRevision = 0;
  let sidebarCache;
  let sidebarLoad;
  let sidebarCatalog;
  let accountRevision = 0;
  let projectSelection;
  let workspaceSession = new AbortController();
  let offlineUploadTimer;
  let queuedDelta;
  let deltaTimer;
  let nativeActivityRevision = 0;
  let accountReadBarrier;
  let needsOwnerVerification = false;
  const nativeMutations = new Map();
  const remoteMutations = new Set();
  const activeThreads = new Set();
  const allowedThreads = new Set();
  const checkingThreads = new Map();
  const heldEvents = new Map();
  const deniedRequests = new WeakMap();
  const reloadAfterIdentity = new Set();
  const approvalChecks = new WeakMap();
  const grant = accountSwitchEnabled ? localHistoryGrant(accountStateDir) : null;
  const shareHistory = grant !== null;
  // Older grants explicitly promised account-specific approvals. Keep that
  // contract until the computer owner authorizes full session control.
  // Only native receipts for phone-initiated turns in this epoch grant control
  // of a continuation. A delayed turn/started event is not proof of ownership.
  const turnOwners = new Map();
  const requestOwners = new WeakMap();

  function historyUnavailable() {
    return shareHistory && !accountSwitch.verifiedOwner && !accountSwitch.providerOnly;
  }

  function localHistoryActive() {
    return shareHistory && !!accountSwitch.verifiedOwner && !accountChanging();
  }

  function localControlActive() {
    return grant === "control" && localHistoryActive();
  }

  function isContinuation(threadId, turnId) {
    const origin = turnOwners.get(threadId);
    return !!turnId && origin?.id === turnId && origin.continuationEpoch === epoch;
  }

  function rememberTurn(threadId, id, fromPhone = false) {
    if (grant !== "history" || !id || !threadId || !localHistoryActive()) return;
    const known = turnOwners.get(threadId);
    if (known?.id === id && !fromPhone) return;
    if (!known && turnOwners.size >= 1024) turnOwners.delete(turnOwners.keys().next().value);
    turnOwners.set(threadId, { id, owner: accountSwitch.verifiedOwner, continuationEpoch: fromPhone ? epoch : undefined });
  }

  // Only dispatch contents after the active scope has been authorized. A gap
  // during identity verification is repaired from history, never by replaying
  // the old owner's payloads under a new epoch.
  function visibleEvent(threadId, publish, bytes = 0) {
    if (!accountSwitch || !threadId) { publish(); return; }
    if (accountChanging() || historyUnavailable()) {
      if (reloadAfterIdentity.size < 128) reloadAfterIdentity.add(threadId);
      return;
    }
    if (allowedThreads.has(threadId) && !heldEvents.has(threadId)) { publish(); return; }
    const queued = heldEvents.get(threadId);
    if (queued) {
      if (queued.actions.length < 64 && queued.bytes + bytes < 65536) {
        queued.actions.push(publish);
        queued.bytes += bytes;
      } else queued.gap = true;
      return;
    }
    if (!uuid.test(threadId) || heldEvents.size >= 32) return;
    const batch = { actions: [publish], bytes, gap: false };
    const owner = accountRevision;
    void checkThreadAccess(threadId, rpc).then(() => {
      if (owner !== accountRevision || closed || accountChanging()) return;
      for (const action of batch.actions) action();
      if (batch.gap) event("remote/reload", { threadId });
      for (const req of pending.values()) if (!req.visible && req.params.threadId === threadId) {
        heldEvents.delete(threadId);
        exposeRequest(req);
      }
    }).catch(error => {
      if (owner !== accountRevision || accountChanging() || error.code !== "ACCOUNT_THREAD_UNAVAILABLE") return;
      for (const request of pending.values()) {
        if (!request.visible && request.params.threadId === threadId) deniedRequests.set(request, owner);
      }
    }).finally(() => {
      if (heldEvents.get(threadId) === batch) heldEvents.delete(threadId);
    });
    heldEvents.set(threadId, batch);
  }

  function recoverVisible() {
    if (closed || accountChanging() || historyUnavailable()) return;
    for (const id of reloadAfterIdentity) visibleEvent(id, () => event("remote/reload", { threadId: id }));
    reloadAfterIdentity.clear();
    for (const item of pending.values()) if (!item.visible && deniedRequests.get(item) !== accountRevision) exposeRequest(item);
  }

  function visibleApprovals() {
    return [...pending.values()].filter(item => item.visible).length;
  }

  function exposeRequest(request) {
    const { threadId, turnId } = request.params;
    const publish = () => {
      if (pending.get(request.requestId) !== request || request.visible) return;
      if (grant === "history" && localHistoryActive()) requestOwners.set(request, accountSwitch.verifiedOwner);
      request.visible = true;
      event(request.method, { ...request.params, requestId: request.requestId });
      if (!peerOnline) try { notifyWake("approval_needed", visibleApprovals()); } catch {}
    };
    if (shareHistory && (accountChanging() || historyUnavailable())) return;
    if (localControlActive()) {
      // Recheck membership in this installation's desktop catalog. The native
      // request still requires a fresh, explicit response within this epoch.
      if (uuid.test(threadId)) visibleEvent(threadId, publish);
      return;
    }
    if (requestOwners.has(request) && requestOwners.get(request) !== accountSwitch.verifiedOwner) {
      deniedRequests.set(request, accountRevision);
      return;
    }
    if (!shareHistory || isContinuation(threadId, turnId)) {
      visibleEvent(threadId, publish);
      return;
    }
    // A shared sidebar entry must never authorize another account's pending action.
    const owner = accountRevision;
    if (approvalChecks.get(request) === owner) return;
    approvalChecks.set(request, owner);
    void checkThreadAccess(threadId, rpc, true).then(() => {
      if (!closed && !accountChanging() && !historyUnavailable() && owner === accountRevision) publish();
    }).catch(error => {
      if (owner === accountRevision && !accountChanging() && error.code === "ACCOUNT_THREAD_UNAVAILABLE") {
        deniedRequests.set(request, owner);
      }
    }).finally(() => {
      if (approvalChecks.get(request) === owner) approvalChecks.delete(request);
    });
  }

  const accountSwitch = accountSwitchEnabled ? createAccountSwitch({
    rpc: (method, params, guard) => rpc(method, params, method, guard),
    checkIdle, activity: () => ({ running: activeThreads.size, approvals: visibleApprovals(),
      localThreadHistory: localHistoryActive(), localThreadControl: localControlActive() }), onOwnerChange: resetAccountViews,
    directory: accountStateDir, namespace: accountStateDir ?? sidebarHome, provider: accountProvider, queue: accountSwitchQueue,
  }) : undefined;
  const sidebarHistory = new Map();
  // Keep one encoded snapshot per revision at most. The weak keys expire with sidebarHistory.
  const sidebarBuffers = new WeakMap();
  const stopPreferenceWatch = sidebarHome ? watchSidebarPreferences(sidebarHome, (ownerChanged) => {
    if (ownerChanged) observeAccount();
    else invalidateSidebar();
  }, rendererSidebarFile) : () => {};

  function observeAccount() {
    if (!accountSwitch) {
      resetAccountViews();
      return;
    }
    nativeActivityRevision += 1;
    needsOwnerVerification = true;
    const observed = accountSwitch.observe();
    accountReadBarrier = observed;
    void observed.finally(() => {
      if (accountReadBarrier === observed) {
        accountReadBarrier = undefined;
        needsOwnerVerification = !accountSwitch.verifiedScope;
        recoverVisible();
      }
    });
  }

  function accountChanging() {
    return Boolean(needsOwnerVerification || accountReadBarrier || accountSwitch?.committing);
  }

  function desktopBusy(allowRunning) {
    for (const [key, started] of nativeMutations) {
      if (Date.now() - started > 30_000) nativeMutations.delete(key);
    }
    return [...pending.values()].some(req => req.visible || !allowRunning ||
      deniedRequests.get(req) !== accountRevision) || (!allowRunning && activeThreads.size > 0) || nativeMutations.size > 0 ||
      remoteMutations.size > 0 || Boolean(projectSelection);
  }

  async function checkIdle(allowRunning = false) {
    const busy = () => operationError("电脑有未完成的操作，或暂时无法确认任务状态", "ACCOUNT_BUSY");
    const revision = nativeActivityRevision;
    const safe = () => !closed && !needsOwnerVerification && !accountReadBarrier &&
      revision === nativeActivityRevision && !desktopBusy(allowRunning);
    if (!safe()) throw busy();
    const cursors = new Set();
    let cursor;
    do {
      const loaded = await rpc("thread/loaded/list", { limit: 80, ...(cursor ? { cursor } : {}) });
      if (!Array.isArray(loaded?.data) || loaded.data.length > 80 ||
          loaded.data.some((id) => typeof id !== "string" || !uuid.test(id))) throw busy();
      for (let offset = 0; offset < loaded.data.length; offset += 8) {
        if (!safe()) throw busy();
        await Promise.all(loaded.data.slice(offset, offset + 8).map(async (threadId) => {
          const result = await rpc("thread/read", { threadId, includeTurns: false });
          const status = result?.thread?.status;
          if (status?.type === "idle" || status?.type === "systemError") return;
          // Active flags can indicate an outstanding approval or user-input request
          // that predates this bridge. Never bypass those, even with explicit consent.
          if (allowRunning && activeStatus.has(status?.type) &&
              (status.activeFlags === undefined || Array.isArray(status.activeFlags) && !status.activeFlags.length)) return;
          if (status?.type !== "notLoaded") throw busy();
          const turns = await rpc("thread/turns/list", { threadId, limit: 1, itemsView: "notLoaded", sortDirection: "desc" });
          if (!Array.isArray(turns?.data) || turns.data.some((turn) => typeof turn?.status !== "string" ||
              activeStatus.has(turn.status))) throw busy();
        }));
      }
      cursor = loaded.nextCursor;
      if (cursor && (typeof cursor !== "string" || cursors.has(cursor) || cursors.size >= 31)) throw busy();
      if (cursor) cursors.add(cursor);
    } while (cursor);
    return safe;
  }

  function resetAccountViews() {
    accountRevision += 1;
    recentPermissions.clear();
    downloads.clear();
    epoch = randomUUID();
    seq = 0;
    replay.length = 0;
    replayBytes = 0;
    clearTimeout(deltaTimer);
    deltaTimer = undefined;
    queuedDelta = undefined;
    // Keep outstanding native requests only inside this app-server lifetime.
    // Rotate capabilities before a newly authorised context can see them.
    for (const request of [...pending.values()]) {
      pending.delete(request.requestId);
      request.visible = false;
      request.requestId = randomUUID();
      pending.set(request.requestId, request);
    }
    settled.clear();
    operations.clear();
    threadWrites.clear();
    activeThreads.clear();
    allowedThreads.clear();
    checkingThreads.clear();
    heldEvents.clear();
    reloadAfterIdentity.clear();
    historyReads.clear();
    projectSelection?.abort();
    workspaceSession.abort();
    workspaceSession = new AbortController();
    uploads.reset();
    sidebarHistory.clear();
    invalidateSidebar(true);
    event("remote/account/changed", {});
  }

  function invalidateSidebar(catalogChanged = false) {
    if (closed) return;
    if (catalogChanged) sidebarCatalog = undefined;
    sidebarRevision += 1;
    sidebarCache = undefined;
    if (sidebarTimer) return;
    sidebarTimer = setTimeout(() => {
      sidebarTimer = undefined;
      event("remote/sidebar/changed", {});
    }, 400);
    sidebarTimer.unref();
  }

  function loadSidebarCatalog() {
    if (sidebarCatalog && Date.now() < sidebarCatalog.expires) return sidebarCatalog.promise;
    const catalog = { expires: Infinity };
    catalog.promise = readNativeSidebarCatalog(rpc).finally(() => { catalog.expires = Date.now() + sidebarTtl; });
    sidebarCatalog = catalog;
    return catalog.promise;
  }

  function loadSidebar() {
    if (!sidebarHome) throw new Error("电脑未提供 Codex 本地目录位置");
    if (sidebarCache && Date.now() - sidebarCache.time < sidebarTtl) return sidebarCache.data;
    if (sidebarLoad && sidebarLoad.revision === sidebarRevision) return sidebarLoad.promise;
    const revision = sidebarRevision;
    const promise = getSidebar(sidebarHome, rpc, readMetadata, rendererSidebarFile, loadSidebarCatalog).then((data) => {
      if (revision === sidebarRevision) {
        // A metadata refresh can rebuild an identical directory while a phone reads
        // its next page. Keep the original object (and its encoded bytes) in that case.
        data = sidebarHistory.get(data.revision) ?? data;
        sidebarCache = { time: Date.now(), data };
        sidebarHistory.delete(data.revision);
        sidebarHistory.set(data.revision, data);
        if (sidebarHistory.size > sidebarHistoryLimit) sidebarHistory.delete(sidebarHistory.keys().next().value);
      }
      return data;
    }).finally(() => {
      if (sidebarLoad?.promise === promise) sidebarLoad = undefined;
    });
    sidebarLoad = { revision, promise };
    return promise;
  }

  function sidebarPage(snapshot, offset, initial) {
    if (!snapshot || !Number.isSafeInteger(offset) || offset < 0 || offset % sidebarPageBytes !== 0) {
      throw new Error("目录版本已过期或位置无效，请刷新");
    }
    let buffer = sidebarBuffers.get(snapshot);
    if (!buffer && initial) {
      buffer = Buffer.from(initial);
      if (buffer.length > sidebarMaxBytes) throw new Error("目录过大，请使用搜索查找会话");
      sidebarBuffers.set(snapshot, buffer);
    }
    if (!buffer || offset >= buffer.length) throw new Error("目录分块已过期，请刷新");
    return { sidebarPage: 1, revision: snapshot.revision, offset, bytes: buffer.length,
      data: buffer.subarray(offset, offset + sidebarPageBytes).toString("base64") };
  }

  async function sidebar(params) {
    if (params.paged === true && Object.hasOwn(params, "pageRevision")) {
      return sidebarPage(sidebarHistory.get(params.pageRevision), params.offset);
    }
    const revision = typeof params.revision === "string" && /^[\w-]{1,80}$/u.test(params.revision) ? params.revision : undefined;
    const owner = accountRevision;
    let timer;
    try {
      const timeout = new Promise((_, reject) => {
        timer = setTimeout(() => reject(operationError("读取桌面目录超时，请刷新重试", "TIMEOUT")), readTimeout).unref();
      });
      const data = await Promise.race([loadSidebar(), timeout]);
      if (owner !== accountRevision) throw new Error("电脑端已切换账号，请刷新目录");
      if (accountSwitch && !accountChanging()) {
        const nodes = [...(data.roots ?? [])];
        for (let index = 0; index < nodes.length; index += 1) {
          const item = nodes[index];
          if (item?.kind === "thread" && typeof item.threadId === "string") allowedThreads.add(item.threadId);
          else if (Array.isArray(item?.children)) nodes.push(...item.children);
        }
      }
      const value = sidebarResponse(data, revision, sidebarHistory.get(revision));
      if (params.paged !== true || value.unchanged) return value;
      const encoded = JSON.stringify(value);
      if (Buffer.byteLength(encoded) <= replayPageBudget) return value;
      // Always page a full snapshot, never a patch whose base could expire mid-transfer.
      const pinned = sidebarHistory.get(data.revision);
      return sidebarPage(pinned, 0, value === data ? encoded : JSON.stringify(data));
    } finally { clearTimeout(timer); }
  }

  function rpc(method, params, alias = method, guard) {
    if (accountSwitch && (method === "thread/list" || method === "thread/search")) {
      const currentAccountOnly = params.currentAccountOnly === true || !localHistoryActive();
      // An omitted provider list silently restricts thread/list to the active provider.
      // thread/search has no such parameter.
      params = { ...params, currentAccountOnly,
        ...(!currentAccountOnly && method === "thread/list" ? { modelProviders: [] } : {}) };
    }
    if (!readOnly.has(method) && !accountRpcMethods.has(method)) historyReads.clear();
    if (guard || !historyPageMethods.has(method)) return nativeRpc(method, params, alias, guard);
    const key = JSON.stringify([method, alias, params]);
    const pendingRead = historyReads.get(key);
    if (pendingRead) return pendingRead;
    // Reuse only an outstanding read. An intervening desktop change starts a new snapshot.
    const read = nativeRpc(method, params, alias).finally(() => {
      if (historyReads.get(key) === read) historyReads.delete(key);
    });
    historyReads.set(key, read);
    return read;
  }

  function nativeRpc(method, params, alias, guard) {
    if (closed) return Promise.reject(operationError("Codex 桌面连接已关闭", "BRIDGE_CLOSED"));
    if (unavailable.has(alias)) return Promise.reject(operationError(`当前 Codex 版本暂不支持 ${alias}`, -32601));
    const id = nativePrefix + randomUUID();
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        rpcCalls.delete(id);
        reject(operationError("没有收到电脑回执。请先核对原会话，避免重复操作", "TIMEOUT"));
      }, heavyRead.has(method) ? readTimeout : defaultTimeout);
      timer.unref();
      rpcCalls.set(id, { resolve, reject, timer, method, alias, serviceTier: method === "turn/start" ? params.serviceTier : undefined });
      Promise.resolve().then(() => send({ id, method, params }, guard)).catch((error) => {
        clearTimeout(timer);
        rpcCalls.delete(id);
        reject(error);
      });
    });
  }

  function publishEvent(method, params) {
    const message = { type: "event", method, params: removeUnpublishedDetails(params), seq: ++seq, epoch };
    const bytes = encodeSize(message);
    if (bytes > replayPageBudget) {
      const replacement = { type: "event", method: "remote/reload", params: { threadId: params?.threadId }, seq, epoch };
      replay.push({ message: replacement, bytes: encodeSize(replacement) });
      replayBytes += replay.at(-1).bytes;
      deliver(replacement);
    } else {
      replay.push({ message, bytes });
      replayBytes += bytes;
      deliver(message);
    }
    while (replayBytes > activityBudget || replay.length > eventLimit) replayBytes -= replay.shift().bytes;
  }

  function flushDelta() {
    clearTimeout(deltaTimer);
    deltaTimer = undefined;
    if (!queuedDelta) return;
    const { method, params } = queuedDelta;
    queuedDelta = undefined;
    publishEvent(method, params);
  }

  function event(method, params) {
    if (!deltaMethods.has(method) || typeof params?.delta !== "string" || typeof params?.itemId !== "string") {
      flushDelta();
      publishEvent(method, params);
      return;
    }
    const previous = queuedDelta?.params;
    if (queuedDelta?.method === method && previous.threadId === params.threadId && previous.turnId === params.turnId &&
        previous.itemId === params.itemId && previous.summaryIndex === params.summaryIndex &&
        previous.delta.length + params.delta.length <= 64_000) {
      previous.delta += params.delta;
      return;
    }
    flushDelta();
    queuedDelta = { method, params: { ...params } };
    deltaTimer = setTimeout(flushDelta, 32).unref();
  }

  function resolveRequest(id, params = {}) {
    const key = rpcId(id);
    const request = waiting.get(key);
    if (!request) return;
    waiting.delete(key);
    pending.delete(request.requestId);
    if (request.visible) event("serverRequest/resolved", { ...params, requestId: request.requestId, threadId: request.params.threadId });
  }

  function desktopInput(frame) {
    if (typeof frame?.method === "string" && !readOnly.has(frame.method)) historyReads.clear();
    if (frame && !frame.method && definedId(frame.id) && ("result" in frame || "error" in frame)) resolveRequest(frame.id);
    if (accountSwitch && definedId(frame?.id) && desktopMutation.test(frame.method ?? "")) {
      if (accountSwitch.committing) return { id: frame.id, error: { code: -32000, message: "Codex 正在切换账号，请稍后重试" } };
      nativeActivityRevision += 1;
      if (nativeMutations.size < 1_024) nativeMutations.set(rpcId(frame.id), Date.now());
    }
  }

  function desktopOutput(frame) {
    if (!object(frame)) return false;
    if (typeof frame.id === "string" && frame.id.startsWith(nativePrefix) && !frame.method) {
      const call = rpcCalls.get(frame.id);
      if (!call) return true;
      clearTimeout(call.timer);
      rpcCalls.delete(frame.id);
      if (!readOnly.has(call.method) && !accountRpcMethods.has(call.method)) historyReads.clear();
      if (call.serviceTier !== undefined) {
        try { onNativeTurn({ serviceTier: call.serviceTier, accepted: !frame.error }); }
        catch { /* Diagnostics must not delay the native response. */ }
      }
      if (!frame.error) call.resolve(frame.result ?? null);
      else {
        const message = short(frame.error.message, 500);
        if (frame.error.code === -32601 || /unknown method|method not found|requires experimentalApi capability/iu.test(message)) {
          unavailable.add(call.alias);
          call.reject(operationError(`当前 Codex 连接暂不支持 ${call.alias}`, -32601));
        } else call.reject(operationError(message || "Codex 拒绝了此次操作",
          Number.isSafeInteger(frame.error.code) ? frame.error.code : "RPC_ERROR"));
      }
      return true;
    }
    if (!frame.method && definedId(frame.id)) nativeMutations.delete(rpcId(frame.id));
    // An update lacks an unambiguous owner during a switch. Invalidate the
    // native read instead of applying its payload to the new account.
    if (frame.method === "account/rateLimits/updated") accountSwitch?.limitsChanged();
    if (["account/updated", "account/login/completed"].includes(frame.method)) {
      observeAccount();
    }
    if (approvals.has(frame.method) && definedId(frame.id) && typeof frame.params?.threadId === "string") {
      const key = rpcId(frame.id);
      if (waiting.has(key)) return false;
      const params = { ...frame.params, remoteRequestedAtMs: Date.now() };
      const request = { requestId: randomUUID(), method: frame.method, params, nativeId: frame.id };
      nativeActivityRevision += 1;
      if (pending.size >= 64) return false;
      const origin = turnOwners.get(params.threadId);
      if (origin && origin.id === params.turnId) requestOwners.set(request, origin.owner);
      pending.set(request.requestId, request);
      waiting.set(key, request);
      exposeRequest(request);
    } else if (frame.method === "serverRequest/resolved") resolveRequest(frame.params?.requestId, frame.params);
    else if (eventsAllowed.has(frame.method) && object(frame.params)) {
      if (frame.method === "thread/settings/updated") rememberPermissions(frame.params.threadId, frame.params.threadSettings);
      if (frame.method === "thread/closed") {
        recentPermissions.delete(frame.params.threadId);
        turnOwners.delete(frame.params.threadId);
      }
      historyReads.clear();
      if (accountSwitch) {
        const { threadId, status } = frame.params;
        if (typeof threadId === "string" && ["turn/started", "turn/completed", "thread/status/changed", "thread/closed"].includes(frame.method)) {
          nativeActivityRevision += 1;
          if (frame.method === "turn/started" || activeStatus.has(status?.type)) activeThreads.add(threadId);
          else activeThreads.delete(threadId);
        }
      }
      // A task can outlive a switch, including on a thread in both catalogs.
      if (frame.method === "turn/started") rememberTurn(frame.params.threadId, frame.params.turn?.id);
      if (frame.method === "turn/completed") {
        const { threadId, turn } = frame.params;
        if (turnOwners.get(threadId)?.id === turn?.id) turnOwners.delete(threadId);
        for (const request of waiting.values()) {
          if (request.params.threadId === threadId && request.params.turnId === turn?.id) resolveRequest(request.nativeId);
        }
      }
      const thread = frame.params.threadId ?? frame.params.thread?.id;
      visibleEvent(thread, () => {
        if (!peerOnline && frame.method === "turn/completed") {
          const status = frame.params.turn?.status;
          const failed = status === "failed" || status === "systemError";
          try { notifyWake(failed ? "turn_failed" : "turn_completed", 1); } catch {}
        }
        event(frame.method, frame.params);
      }, heldEvents.has(thread) ? encodeSize(frame.params) : 0);
      if (sidebarEvents.has(frame.method)) invalidateSidebar(frame.method === "project/changed" || frame.method === "thread/section/changed");
    }
    return false;
  }

  async function answer(params) {
    const request = pending.get(params.requestId);
    if (!request?.visible) throw new Error("这项请求已处理或不再有效");
    const requiresAnswer = request.method.endsWith("requestUserInput");
    let value;
    if (requiresAnswer) {
      const questions = request.params.questions;
      if (!Array.isArray(questions) || !object(params.answers)) throw new Error("请先填写所需回答");
      const answers = Object.fromEntries(questions.map((question) => {
        const answer = params.answers[question.id]?.answers;
        const permitted = question.isOther === true || !question.options?.length || question.options.some((o) => o.label === answer?.[0]);
        if (!Array.isArray(answer) || answer.length !== 1 || typeof answer[0] !== "string" || !answer[0].trim() || answer[0].length > 3000 || !permitted) throw new Error("请选择有效答案或填写完整回答");
        return [question.id, { answers: answer }];
      }));
      value = { answers };
    } else {
      const { decision } = params;
      const supportedDecisions = ["accept", "acceptForSession", "decline", "cancel"];
      const allowSession = decision === "acceptForSession" && Array.isArray(request.params.availableDecisions) && request.params.availableDecisions.includes("acceptForSession");
      if (!supportedDecisions.includes(decision) || (decision === "acceptForSession" && !allowSession) ||
          (Array.isArray(request.params.availableDecisions) && !request.params.availableDecisions.includes(decision))) {
        throw new Error("当前审批不支持该选项");
      }
      value = request.method === "item/permissions/requestApproval"
        ? { permissions: (decision === "accept" || decision === "acceptForSession") ? request.params.permissions : {}, scope: decision === "acceptForSession" ? "session" : "turn" }
        : { decision };
    }
    pending.delete(request.requestId);
    try { await send({ id: request.nativeId, result: value }, () => waiting.has(rpcId(request.nativeId))); }
    catch (error) {
      if (waiting.has(rpcId(request.nativeId))) pending.set(request.requestId, request);
      throw error;
    }
    resolveRequest(request.nativeId);
    return { threadId: request.params.threadId };
  }

  function synchronize(params) {
    flushDelta();
    const after = Number.isSafeInteger(params.after) && params.after >= 0 ? params.after : 0;
    const complete = (!params.epoch || params.epoch === epoch) && after <= seq && (!replay.length || after >= replay[0].message.seq - 1);
    const target = Number.isSafeInteger(params.through) && params.through >= after ? Math.min(params.through, seq) : seq;
    const messages = [];
    let bytes = 0;
    if (complete) for (const entry of replay) {
      if (entry.message.seq <= after) continue;
      if (entry.message.seq > target) break;
      if (bytes + entry.bytes > replayPageBudget) break;
      bytes += entry.bytes + 1;
      messages.push(entry.message);
    }
    const nextAfter = messages.at(-1)?.seq ?? (complete ? after : seq);
    return { epoch, latest: seq, target, nextAfter, complete, windowAvailable: complete,
      hasMore: complete && nextAfter < target, fullResyncRequired: !complete, events: messages };
  }

  function supportsProjectPicker() {
    return experimental && typeof selectProjectFolder === "function" && !unavailable.has(projectCreate);
  }

  function supportsWorkspaceProject() {
    return experimental && workspace.enabled && !unavailable.has(workspaceProject);
  }

  async function checkThreadAccess(threadId, scopedRpc, ownerOnly = false) {
    if (!accountSwitch || (!ownerOnly && allowedThreads.has(threadId))) return;
    if (!uuid.test(threadId)) throw operationError("无法识别此会话", "INVALID_PARAMS");
    const owner = accountRevision;
    const key = ownerOnly ? "owner:" + threadId : threadId;
    let check = checkingThreads.get(key);
    if (!check) {
      check = Promise.all([false, true].map((archived) => scopedRpc("thread/list", {
        includedThreadIds: [threadId], currentAccountOnly: ownerOnly, archived, limit: 1,
      }))).then((pages) => {
        if (closed || owner !== accountRevision || accountChanging() || !pages.some((page) => page?.data?.some((thread) => thread.id === threadId && isDesktopConversation(thread)))) {
          throw operationError(ownerOnly ? "请在原账号下管理此会话" : "桌面目录中找不到此会话，请刷新后重试",
            "ACCOUNT_THREAD_UNAVAILABLE");
        }
        if (ownerOnly) return;
        if (allowedThreads.size >= 10_000) allowedThreads.clear();
        allowedThreads.add(threadId);
      }).finally(() => { if (checkingThreads.get(key) === check) checkingThreads.delete(key); });
      checkingThreads.set(key, check);
    }
    await check;
  }

  async function createWorkspaceProject(params, id) {
    if (!supportsWorkspaceProject()) throw new Error("当前桌面连接暂不支持从手机选择项目目录");
    const name = projectName(params);
    const signal = workspaceSession.signal;
    const selection = workspace.select(params);
    const guard = () => !signal.aborted && selection.verify();
    let project;
    try {
      project = await createSelectedProject((method, request) => {
        if (!guard() || relative(selection.path, request.roots[0].path)) throw new Error("项目目录已经变更，请重新选择");
        return rpc(method, request, workspaceProject, guard);
      }, name, selection.path, id, signal);
    } catch (error) {
      if (params.folderName !== undefined && guard()) {
        throw operationError(`${short(error?.message, 450) || "Codex 未确认项目创建"}。文件夹已建立，刷新后可以选择该目录。`, error?.code);
      }
      throw error;
    }
    signal.throwIfAborted();
    invalidateSidebar(true);
    return { project };
  }

  function requestProjectSelection(params, id) {
    if (!supportsProjectPicker()) throw new Error("当前桌面连接暂不支持选择项目目录");
    const name = projectName(params);
    if (projectSelection) throw new Error("电脑正在等待选择项目目录，请操作已有窗口");
    const selection = new AbortController();
    projectSelection = selection;
    setImmediate(async () => {
      let result;
      try {
        selection.signal.throwIfAborted();
        const path = await selectProjectFolder(name, selection.signal);
        selection.signal.throwIfAborted();
        if (path) {
          const project = await createSelectedProject(rpc, name, path, id, selection.signal);
          selection.signal.throwIfAborted();
          invalidateSidebar(true);
          result = { ok: true, project };
        } else result = { ok: false, cancelled: true };
      } catch (error) {
        result = selection.signal.aborted
          ? { ok: false, cancelled: true }
          : { ok: false, error: short(error?.message, 300) || "电脑端未能创建项目" };
      } finally { projectSelection = undefined; }
      if (!closed) event("remote/project/create/result", { requestId: id, ...result });
    });
    return { pending: true, requestId: id };
  }

  async function handle(method, params, id, scopedRpc, uploadLanes) {
    if (method === "remote/status") {
      const accountScope = await accountSwitch?.scope();
      if (accountSwitch?.verifiedScope && !accountReadBarrier) needsOwnerVerification = false;
      recoverVisible();
      return {
      ...(accountScope ? { accountScope } : {}),
      protocol: 1, epoch, connected: true, accountChanged: accountRevision > 0,
      ...(codexVersion ? { codexVersion } : {}),
      bridgeMode,
      methods: [...remoteMethods, ...(accountSwitch ? accountMethods : [])].filter((name) => name !== "project/create" && !unavailable.has(name) &&
        (name !== projectCreate || supportsProjectPicker()) && (name !== workspaceList || workspace.enabled) &&
        (name !== workspaceProject || supportsWorkspaceProject())),
      experimental,
      features: { serviceTiers: true, compactUpload: "raw-v1", compression: ["gzip"], documentAttachments: { ...documentAttachments, ...attachmentUploadLimits },
        sidebar: { incremental: true, threadMetadata: true, paged: true }, wakeNotifications: true,
        ...(accountSwitch ? { accountSwitch: true } : {}), ...(localHistoryActive() ? { localThreadHistory: true, localThreadControl: localControlActive() } : {}) },
      };
    }
    if (method === "remote/sync") return synchronize(params);
    if (method === "remote/operation/status") {
      if (typeof params.operationId !== "string" || !uuid.test(params.operationId)) {
        throw new Error("无法识别操作编号");
      }
      if (params.operationEpoch !== epoch) return { state: "differentEpoch" };
      const operation = operations.get(params.operationId);
      if (!operation) return { state: "missing" };
      if (operation.account !== accountRevision) return { state: "differentEpoch" };
      const receipt = settled.get(params.operationId);
      return { state: operation.state,
        ...(receipt?.ok && encodeSize(receipt.result) <= 128_000 ? { receipt: receipt.result } : {}) };
    }
    if (method === "remote/sidebar/get") return sidebar(params);
    if (method === "remote/pending/list") {
      return { data: [...pending.values()].filter(item => item.visible).map(({ nativeId, visible, ...item }) => item) };
    }
    if (method === "remote/pending/respond") return answer(params);
    if (method === projectCreate) return requestProjectSelection(params, id);
    if (method === workspaceList) return workspace.list(params);
    if (projectFileMethods.includes(method)) return inspectProject(method, params, scopedRpc);
    if (method === workspaceProject) return createWorkspaceProject(params, id);
    if (typeof params.threadId === "string") {
      const continueThread = localControlActive() || readOnly.has(method) || method === "thread/resume" || method === "turn/start" ||
        method === "remote/permissions/get" || method === "remote/attachment/start" ||
        (method === "turn/steer" && isContinuation(params.threadId, params.expectedTurnId)) ||
        (method === "turn/interrupt" && isContinuation(params.threadId, params.turnId));
      await checkThreadAccess(params.threadId, scopedRpc, shareHistory && !continueThread);
    }
    if (downloadMethods.includes(method)) return downloads.request(method, params, scopedRpc);
    if (method === "remote/attachment/start") return uploads.start(params, scopedRpc, uploadLanes);
    if (method === "remote/attachment/chunk") return uploads.chunk(params);
    if (method === "remote/attachment/status") return uploads.status(params);
    if (method === "remote/attachment/cancel") return uploads.cancel(params);
    const result = await execute(method, params, id, scopedRpc, uploads, recentPermissions);
    if (localHistoryActive() && (method === "thread/list" || method === "thread/search") && Array.isArray(result?.data)) {
      return { ...result, data: result.data.filter(row => isDesktopConversation(row?.thread ?? row)) };
    }
    if (grant === "history" && localHistoryActive() && method === "turn/start" && typeof result?.turn?.id === "string") {
      rememberTurn(params.threadId, result.turn.id, true);
      // Native approval can arrive before the turn/start response.
      for (const request of pending.values()) {
        if (!request.visible && request.params.threadId === params.threadId && request.params.turnId === result.turn.id) {
          exposeRequest(request);
        }
      }
    }
    if (method === "thread/start" || method === "thread/fork") rememberPermissions(result?.thread?.id, result);
    if (accountSwitch && ["thread/start", "thread/fork"].includes(method) && typeof result?.thread?.id === "string") {
      allowedThreads.add(result.thread.id);
    }
    if (catalogMutations.has(method)) invalidateSidebar(true);
    return result;
  }

  function receive(command) {
    if (closed || !object(command) || typeof command.id !== "string" || !uuid.test(command.id) ||
        !(remoteMethods.includes(command.method) || accountSwitch && accountMethods.includes(command.method))) return;
    const { id, method } = command;
    const reply = (message) => {
      const lanes = command.acceptLanes === 1 && message.ok === true;
      const prepare = lanes && method === "remote/file/open" && message.result?.size >= 2 * 1024 * 1024;
      const downloadWidth = prepare && command.wideDownload === true && message.result.size >= 6 * 1024 * 1024 ? 8 : 4;
      const uploadWidth = method === "remote/attachment/start" && message.ok ? message.result?.uploadLanes : 0;
      if (prepare) {
        message.result.fileLanes = 1;
        if (downloadWidth === 8) message.result.downloadWidth = 8;
      }
      return deliver(message, {
        ...(prepare || uploadWidth ? { prepareLanes: uploadWidth || downloadWidth } : {}),
        gzip: command.acceptCompression === "gzip" && message.ok === true,
        ...(method === "remote/file/chunk" && command.acceptFile === "raw-v1" && message.ok === true
          ? { fileBlock: true, ...(lanes ? { parallel: true } : {}) } : {}),
      });
    };
    const reject = (code, error) => reply({ type: "result", id, ok: false, code, error });
    const params = command.params ?? {};
    if (!object(params)) { reject("INVALID_PARAMS", "操作参数格式无效"); return; }
    if (accountSwitch && accountMethods.includes(method)) {
      if (method !== "remote/account/switch/status" && command.epoch !== epoch) {
        reject("OPERATION_SCOPE_CHANGED", "电脑已重新连接，请刷新账号列表");
        return;
      }
      if (waitingLocalReads.has(id)) return;
      if (waitingLocalReads.size >= 24) { reject("ACCOUNT_BUSY", "电脑端正在核对账号"); return; }
      waitingLocalReads.add(id);
      const operation = method === "remote/account/list" ? () => accountSwitch.list(params)
        : method === "remote/account/switch" ? () => accountSwitch.start(params) : () => accountSwitch.status(params);
      Promise.resolve().then(operation).then((result) => {
        reply({ type: "result", id, ok: true, result });
      }, (error) => {
        const code = accountFaults.has(error?.code) ? error.code : "REQUEST_FAILED";
        reject(code, accountFaults.has(error?.code) ? error.message : "无法读取电脑上的账号状态，请刷新重试");
      }).finally(() => { waitingLocalReads.delete(id); recoverVisible(); });
      return;
    }
    if (historyUnavailable() && !accountChanging() && !localReads.has(method)) {
      reject("ACCOUNT_THREAD_UNAVAILABLE", "请先在电脑上登录 Codex 并刷新账号状态");
      return;
    }
    const mutate = !readOnly.has(method);
    if (accountSwitch && method !== "remote/status" && (accountChanging() ||
        mutate && accountSwitch.busy)) {
      reject("ACCOUNT_BUSY", "电脑正在确认账号，请稍后重试");
      return;
    }
    const remember = mutate && method !== "remote/attachment/chunk" && method !== "remote/attachment/cancel";
    const scopedRead = typeof command.epoch === "string" && command.epoch.length > 0 &&
      method !== "remote/status" && method !== "remote/sync" && method !== "remote/operation/status";
    if ((mutate || scopedRead) && command.epoch !== epoch) {
      reject("OPERATION_SCOPE_CHANGED", "电脑已重新连接。请刷新原会话并核对之前的操作");
      return;
    }
    let operation;
    if (remember) {
      let digest;
      try { digest = operationDigest(method, params); }
      catch { reject("INVALID_PARAMS", "操作参数格式无效"); return; }
      const previous = operations.get(id);
      if (previous) {
        if (previous.account !== accountRevision) reject("OPERATION_SCOPE_CHANGED", "桌面已切换账号，请先核对原操作");
        else if (previous.digest !== digest) reject("OPERATION_ID_CONFLICT", "操作编号已用于不同的内容");
        else if (settled.has(id)) reply(settled.get(id));
        else if (previous.state !== "pending") reject("OPERATION_RECEIPT_EXPIRED", "请在原会话中核对操作结果");
        return;
      }
      operation = { digest, account: accountRevision, state: "pending" };
    } else if (operations.has(id)) {
      reject("OPERATION_ID_CONFLICT", "操作编号已用于不同的请求");
      return;
    }
    if (waitingCommands.has(id) || waitingLocalReads.has(id)) return;
    const lane = typeof params.threadId === "string" && ["turn/start", "turn/steer", "review/start", "thread/compact/start", "remote/permissions/set", "remote/permissions/get"].includes(method)
      ? params.threadId : "";
    if (lane && threadWrites.has(lane)) {
      reject("BRIDGE_BUSY", "此会话正在确认另一项发送。请查看最新状态后再试");
      return;
    }
    const local = localReads.has(method);
    const capacity = mutate ? 24 : 20;
    if ((!local && waitingCommands.size >= capacity) || (remember && operations.size >= 64_000)) {
      reject("BRIDGE_BUSY", "电脑端忙，请稍后刷新");
      return;
    }
    if (operation) operations.set(id, operation);
    if (lane) threadWrites.set(lane, id);
    if (mutate && accountSwitch) {
      remoteMutations.add(id);
      nativeActivityRevision += 1;
    }
    const waitingPool = local ? waitingLocalReads : waitingCommands;
    waitingPool.add(id);
    const owner = accountRevision;
    const started = performance.now();
    let failureCode;
    let applied = false;
    function checkOwner() {
      if (method !== "remote/status" && (owner !== accountRevision || accountChanging())) {
        throw operationError("桌面正在核对账号，请刷新重试", "OPERATION_SCOPE_CHANGED");
      }
    }
    async function scopedRpc(method, parameters, alias) {
      checkOwner();
      const result = await rpc(method, parameters, alias);
      checkOwner();
      return result;
    }
    Promise.resolve().then(async () => {
      checkOwner();
      const native = await handle(method, params, id, scopedRpc, command.uploadLanes === true);
      applied = true;
      const result = removeUnpublishedDetails(native);
      const response = { type: "result", id, ok: true, result };
      if (encodeSize(response) > Math.min(replyBudget, plainLimit)) throw new Error("结果过大，请缩小页面大小后重试");
      return response;
    }).catch((error) => {
      failureCode = Number.isSafeInteger(error?.code) || diagnosticErrors.has(error?.code) ||
        error?.code === "ACCOUNT_THREAD_UNAVAILABLE" ? error.code : "REQUEST_FAILED";
      const code = applied ? "OPERATION_RECEIPT_EXPIRED" : failureCode;
      return { type: "result", id, ok: false, code, error: short(error?.message, 640) || "操作失败" };
    }).then((response) => {
      waitingPool.delete(id);
      remoteMutations.delete(id);
      if (lane && threadWrites.get(lane) === id) threadWrites.delete(lane);
      try { onRpc({ method, durationMs: Math.round(performance.now() - started), ok: response.ok, code: failureCode }); }
      catch { /* Diagnostics must not block the application response. */ }
      if (method !== "remote/status" && (owner !== accountRevision || accountChanging())) {
        reject("OPERATION_SCOPE_CHANGED", "桌面已切换账号，请先核对原操作");
        return;
      }
      if (operation) {
        operation.state = applied || response.ok ? "accepted" : diagnosticErrors.has(failureCode) ? "unknown" : "rejected";
        settled.set(id, response);
        if (settled.size > 128) settled.delete(settled.keys().next().value);
      }
      reply(response);
    });
  }

  const waitingCommands = new Set();
  const waitingLocalReads = new Set();
  return {
    receive, desktopInput, desktopOutput,
    peerChanged(online) {
      if (closed) return;
      peerOnline = Boolean(online);
      if (online) {
        clearTimeout(offlineUploadTimer);
        offlineUploadTimer = undefined;
      } else if (!offlineUploadTimer) {
        offlineUploadTimer = setTimeout(() => {
          offlineUploadTimer = undefined;
          uploads.dropUnsent();
        }, offlineUploadGrace).unref();
      }
    },
    close() {
      closed = true;
      accountSwitch?.close();
      clearTimeout(deltaTimer);
      queuedDelta = undefined;
      projectSelection?.abort();
      workspaceSession.abort();
      uploads.close();
      clearTimeout(offlineUploadTimer);
      clearTimeout(sidebarTimer);
      stopPreferenceWatch();
      sidebarHistory.clear();
      for (const call of rpcCalls.values()) {
        clearTimeout(call.timer);
        call.reject(operationError("Codex 桌面连接已关闭", "BRIDGE_CLOSED"));
      }
      rpcCalls.clear();
      historyReads.clear();
      waiting.clear();
      pending.clear();
    },
  };
}
