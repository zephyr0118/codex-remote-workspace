import { randomUUID } from "node:crypto";
import { attachmentUploadLimits, createAttachmentUploads, createSelectedProject, documentAttachments, execute, methods, object, projectName } from "./operations.mjs";
import { plainLimit, uuid } from "./protocol.mjs";
import { getSidebar, readNativeSidebarCatalog, sidebarResponse, watchSidebarPreferences } from "./sidebar.mjs";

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

const readOnly = new Set([
  "remote/status", "remote/sync", "remote/pending/list", "project/list", "project/read", "model/list", "threadSection/list",
  "thread/section/list", "thread/list", "thread/read", "thread/turns/list", "thread/items/list", "thread/items/read",
  "thread/timeline/list", "thread/goal/get", "thread/queue/list", "thread/search", "remote/image/read", "remote/sidebar/get",
]);

const sidebarEvents = new Set([
  "project/changed", "thread/started", "thread/archived", "thread/unarchived", "thread/deleted",
  "thread/name/updated", "thread/section/changed", "thread/project/updated", "thread/status/changed", "thread/reverted", "turn/started", "turn/completed",
]);
const catalogMutations = new Set(["project/update", "project/move", "threadSection/create", "threadSection/update"]);
const projectCreate = "remote/project/create";

const nativePrefix = "codex-remote-bridge:";
const replyBudget = 600_000;
const activityBudget = 2_000_000;
const eventLimit = 3000;
const sidebarTtl = 30_000;
const sidebarHistoryLimit = 4;
const offlineUploadGrace = 45_000;
const rpcId = (id) => `${typeof id}:${id}`;
const short = (text, limit) => typeof text === "string" ? text.slice(0, limit) : "";
const definedId = (id) => typeof id === "string" || typeof id === "number";

function encodeSize(value) { return Buffer.byteLength(JSON.stringify(value)); }

function removeUnpublishedDetails(value) {
  if (Array.isArray(value)) return value.map(removeUnpublishedDetails);
  if (!object(value)) return value;
  if (value.type === "reasoning") return { type: "reasoning", id: value.id, summary: value.summary ?? [] };
  return Object.fromEntries(Object.entries(value).map(([key, entry]) => [key, removeUnpublishedDetails(entry)]));
}

export function createController({ send, deliver, experimental = false, sidebarHome, readMetadata, rendererSidebarFile, selectProjectFolder }) {
  const epoch = randomUUID();
  const unavailable = new Set();
  const waiting = new Map();
  const pending = new Map();
  const settled = new Map();
  const rpcCalls = new Map();
  const usedMutationIds = new Set();
  const uploads = createAttachmentUploads();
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
  let offlineUploadTimer;
  const sidebarHistory = new Map();
  const stopPreferenceWatch = sidebarHome ? watchSidebarPreferences(sidebarHome, (ownerChanged) => {
    if (ownerChanged) resetAccountViews();
    else invalidateSidebar();
  }, rendererSidebarFile) : () => {};

  function resetAccountViews() {
    accountRevision += 1;
    projectSelection?.abort();
    uploads.reset();
    sidebarHistory.clear();
    invalidateSidebar(true);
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

  async function sidebar(params) {
    const revision = typeof params.revision === "string" && /^[\w-]{1,80}$/u.test(params.revision) ? params.revision : undefined;
    const owner = accountRevision;
    const data = await loadSidebar();
    if (owner !== accountRevision) throw new Error("电脑端已切换账号，请刷新目录");
    return sidebarResponse(data, revision, sidebarHistory.get(revision));
  }

  function rpc(method, params, alias = method) {
    if (closed) return Promise.reject(new Error("Codex 桌面连接已关闭"));
    if (unavailable.has(alias)) return Promise.reject(new Error(`当前 Codex 版本暂不支持 ${alias}`));
    const id = nativePrefix + randomUUID();
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        rpcCalls.delete(id);
        reject(new Error("没有收到电脑回执。请先核对原会话，避免重复操作"));
      }, 12_000);
      timer.unref();
      rpcCalls.set(id, { resolve, reject, timer, alias });
      Promise.resolve().then(() => send({ id, method, params })).catch((error) => {
        clearTimeout(timer);
        rpcCalls.delete(id);
        reject(error);
      });
    });
  }

  function event(method, params) {
    const message = { type: "event", method, params: removeUnpublishedDetails(params), seq: ++seq, epoch };
    const bytes = encodeSize(message);
    if (bytes > replyBudget) {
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

  function resolveRequest(id, params = {}) {
    const key = rpcId(id);
    const request = waiting.get(key);
    if (!request) return;
    waiting.delete(key);
    pending.delete(request.requestId);
    event("serverRequest/resolved", { ...params, requestId: request.requestId, threadId: request.params.threadId });
  }

  function desktopInput(frame) {
    if (frame && !frame.method && definedId(frame.id) && ("result" in frame || "error" in frame)) resolveRequest(frame.id);
  }

  function desktopOutput(frame) {
    if (!object(frame)) return false;
    if (typeof frame.id === "string" && frame.id.startsWith(nativePrefix) && !frame.method) {
      const call = rpcCalls.get(frame.id);
      if (!call) return true;
      clearTimeout(call.timer);
      rpcCalls.delete(frame.id);
      if (!frame.error) call.resolve(frame.result ?? null);
      else {
        const message = short(frame.error.message, 500);
        if (frame.error.code === -32601 || /unknown method|method not found|requires experimentalApi capability/iu.test(message)) {
          unavailable.add(call.alias);
          call.reject(new Error(`当前 Codex 连接暂不支持 ${call.alias}`));
        } else call.reject(new Error(message || "Codex 拒绝了此次操作"));
      }
      return true;
    }
    if (["account/updated", "account/login/completed"].includes(frame.method)) {
      resetAccountViews();
    }
    if (approvals.has(frame.method) && definedId(frame.id) && typeof frame.params?.threadId === "string") {
      const key = rpcId(frame.id);
      if (waiting.has(key)) return false;
      const request = { requestId: randomUUID(), method: frame.method, params: frame.params, nativeId: frame.id };
      if (pending.size >= 64) return false;
      pending.set(request.requestId, request);
      waiting.set(key, request);
      event(frame.method, { ...frame.params, requestId: request.requestId });
    } else if (frame.method === "serverRequest/resolved") resolveRequest(frame.params?.requestId, frame.params);
    else if (eventsAllowed.has(frame.method) && object(frame.params)) {
      if (frame.method === "turn/completed") {
        const { threadId, turn } = frame.params;
        for (const request of waiting.values()) {
          if (request.params.threadId === threadId && request.params.turnId === turn?.id) resolveRequest(request.nativeId);
        }
      }
      event(frame.method, frame.params);
      if (sidebarEvents.has(frame.method)) invalidateSidebar(frame.method === "project/changed" || frame.method === "thread/section/changed");
    }
    return false;
  }

  async function answer(params) {
    const request = pending.get(params.requestId);
    if (!request) throw new Error("这项请求已处理或不再有效");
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
      if (!["accept", "decline", "cancel"].includes(decision) || (Array.isArray(request.params.availableDecisions) && !request.params.availableDecisions.includes(decision))) {
        throw new Error("当前审批不支持该选项");
      }
      value = request.method === "item/permissions/requestApproval"
        ? { permissions: decision === "accept" ? request.params.permissions : {}, scope: "turn" }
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
    const after = Number.isSafeInteger(params.after) && params.after >= 0 ? params.after : 0;
    const complete = (!params.epoch || params.epoch === epoch) && after <= seq && (!replay.length || after >= replay[0].message.seq - 1);
    const messages = [];
    let bytes = 0;
    if (complete) for (const entry of replay) {
      if (entry.message.seq <= after) continue;
      if (bytes + entry.bytes > replyBudget - 8192) break;
      bytes += entry.bytes + 1;
      messages.push(entry.message);
    }
    return { epoch, latest: seq, nextAfter: messages.at(-1)?.seq ?? (complete ? after : seq), complete, events: messages };
  }

  function supportsProjectPicker() {
    return experimental && typeof selectProjectFolder === "function" && !unavailable.has(projectCreate);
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

  async function handle(method, params, id) {
    if (method === "remote/status") return {
      protocol: 1, epoch, connected: true,
      methods: methods.filter((name) => name !== "project/create" && !unavailable.has(name) && (name !== projectCreate || supportsProjectPicker())),
      experimental,
      features: { documentAttachments: { ...documentAttachments, ...attachmentUploadLimits }, sidebar: { incremental: true, threadMetadata: true } },
    };
    if (method === "remote/sync") return synchronize(params);
    if (method === "remote/sidebar/get") return sidebar(params);
    if (method === "remote/pending/list") {
      return { data: [...pending.values()].map(({ nativeId, ...item }) => item) };
    }
    if (method === "remote/pending/respond") return answer(params);
    if (method === projectCreate) return requestProjectSelection(params, id);
    if (method === "remote/attachment/start") return uploads.start(params, rpc);
    if (method === "remote/attachment/chunk") return uploads.chunk(params);
    if (method === "remote/attachment/cancel") return uploads.cancel(params);
    const result = await execute(method, params, id, rpc, uploads);
    if (catalogMutations.has(method)) invalidateSidebar(true);
    return result;
  }

  function receive(command) {
    if (closed || !object(command) || typeof command.id !== "string" || !uuid.test(command.id) || !methods.includes(command.method)) return;
    const { id, method } = command;
    const mutate = !readOnly.has(method);
    const remember = mutate && method !== "remote/attachment/chunk" && method !== "remote/attachment/cancel";
    if (mutate && command.epoch !== epoch) {
      deliver({ type: "result", id, ok: false, error: "电脑已重新连接。请刷新原会话并核对之前的操作" });
      return;
    }
    const previous = settled.get(id);
    if (previous) { deliver(previous); return; }
    if (waitingCommands.has(id)) return;
    if (waitingCommands.size >= 24 || (remember && usedMutationIds.size >= 64_000)) {
      deliver({ type: "result", id, ok: false, error: "电脑端忙，请稍后刷新" });
      return;
    }
    if (remember && usedMutationIds.has(id)) {
      deliver({ type: "result", id, ok: false, error: "电脑已收到这项操作，请在原会话中查看结果" });
      return;
    }
    if (remember) usedMutationIds.add(id);
    waitingCommands.add(id);
    const params = command.params ?? {};
    Promise.resolve().then(async () => {
      if (!object(params)) throw new Error("操作参数格式无效");
      const result = removeUnpublishedDetails(await handle(method, params, id));
      const response = { type: "result", id, ok: true, result };
      if (encodeSize(response) > Math.min(replyBudget, plainLimit)) throw new Error("结果过大，请缩小页面大小后重试");
      return response;
    }).catch((error) => ({ type: "result", id, ok: false, error: short(error?.message, 640) || "操作失败" })).then((response) => {
      waitingCommands.delete(id);
      if (remember) {
        settled.set(id, response);
        if (settled.size > 128) settled.delete(settled.keys().next().value);
      }
      deliver(response);
    });
  }

  const waitingCommands = new Set();
  return {
    receive, desktopInput, desktopOutput,
    peerChanged(online) {
      if (closed) return;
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
      projectSelection?.abort();
      uploads.close();
      clearTimeout(offlineUploadTimer);
      clearTimeout(sidebarTimer);
      stopPreferenceWatch();
      sidebarHistory.clear();
      for (const call of rpcCalls.values()) {
        clearTimeout(call.timer);
        call.reject(new Error("Codex 桌面连接已关闭"));
      }
      rpcCalls.clear();
      waiting.clear();
      pending.clear();
    },
  };
}
