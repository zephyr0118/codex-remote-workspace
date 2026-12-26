import { createHash, randomUUID } from "node:crypto";
import { mkdirSync, readFileSync, renameSync, statSync, unlinkSync, writeFileSync } from "node:fs";
import { hostname } from "node:os";
import { join } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { matchesCockpitAccount } from "./cockpit-adapter.mjs";
import { uuid } from "./protocol.mjs";

export const accountMethods = Object.freeze(["remote/account/list", "remote/account/switch", "remote/account/switch/status"]);

const retryDelays = [0, 150, 400, 900, 1_600];
const receiptLifetime = 15 * 60_000;
const workerFence = 170_000;
const nativeFence = 35_000;
const oldReceiptLimit = 32;
const selector = /^[a-f0-9]{64}$/u;
const cockpitSelector = /^codex_[a-f0-9]{32}$/u;
const text = (value) => typeof value === "string" ? value : "";
const mailbox = (value) => text(value).trim().toLowerCase();
const label = (value) => text(value).replace(/[\p{Cc}\p{Cf}]/gu, "").trim().slice(0, 120);
const isRecord = (value) => !!value && typeof value === "object" && !Array.isArray(value);
const newFault = (code, message) => Object.assign(new Error(message), { code });

function owner(userId, workspaceId) {
  return text(userId) && text(workspaceId) ? { userId, workspaceId } : undefined;
}

function maskedEmail(value) {
  const email = label(value);
  const at = email.indexOf("@");
  return at > 0 ? email[0] + "***" + email.slice(at) : "";
}

function epochSeconds(value) {
  if (!Number.isSafeInteger(value) || value <= 0) return;
  const seconds = value >= 1e12 ? Math.floor(value / 1000) : value;
  return seconds <= 253402300799 ? seconds : undefined;
}

function safeQuota(result, source = "cockpit") {
  if (!isRecord(result)) return;
  const byId = result.rateLimitsByLimitId;
  const buckets = isRecord(byId) && Object.keys(byId).length
    ? Object.entries(byId).sort(([a], [b]) => Number(b === "codex") - Number(a === "codex")).slice(0, 8)
    : [[result.rateLimits?.limitId || "codex", result.rateLimits ?? result]];
  const windows = [];
  for (const [bucket, limits] of buckets) {
    if (!/^[\w.-]{1,64}$/u.test(bucket)) continue;
    for (const slot of ["primary", "secondary"]) {
      const item = limits?.[slot];
      if (!isRecord(item)) continue;
      const minutes = item.windowDurationMins ?? item.windowMinutes;
      const reset = epochSeconds(item.resetsAt ?? item.resetAt);
      const used = item.usedPercent;
      if (!reset && !Number.isFinite(used) && !minutes) continue;
      windows.push({ key: bucket + "/" + slot,
        ...(Number.isFinite(used) && used >= 0 && used <= 100 ? { usedPercent: used } : {}),
        ...(Number.isSafeInteger(minutes) && minutes > 0 ? { windowMinutes: minutes } : {}),
        ...(reset ? { resetsAt: reset } : {}) });
    }
  }
  const sampled = epochSeconds(result.updatedAt);
  const status = ["available", "stale", "failed", "unavailable"].includes(result.status)
    ? result.status : windows.length ? "available" : "unavailable";
  return { status, source, windows,
    ...(sampled ? { sampledAtMs: result.updatedAt >= 1e12 ? result.updatedAt : sampled * 1000 } : {}),
    ...(source === "codex" && typeof result.ordinaryUsageAllowed === "boolean"
      ? { ordinaryUsageAllowed: result.ordinaryUsageAllowed } : {}) };
}

// A reset belongs to a bucket and slot. Do not roll the entire account forward.
const maxQuotaAge = 10 * 60_000;
function mergeQuota(previous, next, at, force) {
  const sampled = next?.sampledAtMs;
  const aged = sampled && at - sampled > maxQuotaAge;
  const unchanged = force && sampled && at - sampled > 30_000 &&
    previous?.sampledAtMs && sampled <= previous.sampledAtMs;
  let rejected = false;
  const old = new Map(previous?.windows.map(w => [w.key, w]));
  const windows = [];
  for (const window of next?.windows ?? []) {
    const prior = old.get(window.key);
    old.delete(window.key);
    // A reset is a forecast, not a sequence number. A newer observation can
    // correct it backwards, but a past cycle must never replace a live one.
    const earlierReset = prior?.resetsAt && window.resetsAt && prior.resetsAt > window.resetsAt;
    const newer = prior?.sampledAtMs && sampled && sampled > prior.sampledAtMs;
    if (prior && ((earlierReset && (!newer || window.resetsAt * 1000 <= at)) ||
        (prior.sampledAtMs && (sampled ? prior.sampledAtMs > sampled : prior.source === "cockpit")) ||
        (prior.usedPercent != null && window.usedPercent == null && prior.resetsAt === window.resetsAt))) {
      rejected = true;
      windows.push({ ...prior, historical: true });
    } else {
      windows.push({ ...window, source: next.source, readAtMs: at,
        ...(next.sampledAtMs ? { sampledAtMs: next.sampledAtMs } : {}),
        ...(next.status !== "available" || aged || unchanged ? { historical: true } : {}) });
    }
  }
  for (const prior of old.values()) windows.push({ ...prior, historical: true });
  const sampledAtMs = Math.max(0, ...windows.map(w => w.sampledAtMs ?? 0));
  return { ...next, status: next?.status ?? "failed", windows: windows.slice(0, 16),
    ...(sampledAtMs ? { sampledAtMs } : {}), readAtMs: at,
    ...(!next?.issue && (unchanged || rejected || aged) ? { issue: force ? "unchanged" : "aged" } : {}) };
}

function createReceipts(directory, now) {
  const file = directory ? join(directory, "account-switch-receipts.json") : undefined;
  const records = new Map();
  let fault;
  try {
    if (file && statSync(file, { throwIfNoEntry: false })?.size > 64_000) throw new Error("Oversize account switch journal");
    const recordsOnDisk = file && statSync(file, { throwIfNoEntry: false })
      ? JSON.parse(readFileSync(file, "utf8")) : [];
    if (!Array.isArray(recordsOnDisk)) throw new Error("Invalid account switch journal");
    for (const value of recordsOnDisk) {
      if (uuid.test(value?.requestId ?? "") && selector.test(value.targetId ?? "") &&
          (value.expectedAccountId === null || selector.test(value.expectedAccountId ?? "")) &&
          (value.sourceId === undefined || cockpitSelector.test(value.sourceId)) &&
          ["checking", "submitted", "restart", "succeeded", "failed"].includes(value.phase) &&
          Number.isFinite(value.createdAt) && now() - value.createdAt < receiptLifetime) {
        records.set(value.requestId, value);
      }
    }
  } catch {
    fault = newFault("ACCOUNT_RECEIPT_UNAVAILABLE", "无法读取本机切号记录，请在电脑端核对后重试");
  }

  function save(value) {
    if (fault) throw fault;
    const copy = [...records.values()].filter((item) => item.requestId !== value.requestId && now() - item.createdAt < receiptLifetime);
    copy.push(value);
    const recent = copy.slice(-oldReceiptLimit);
    if (file) {
      const temporary = file + "." + randomUUID() + ".tmp";
      try {
        mkdirSync(directory, { recursive: true, mode: 0o700 });
        const serial = recent.map(({ requestId, targetId, expectedAccountId, phase, createdAt, submittedAt, code, sourceId }) => ({
          requestId, targetId, expectedAccountId, phase, createdAt, ...(Number.isFinite(submittedAt) ? { submittedAt } : {}),
          ...(code ? { code } : {}), ...(sourceId ? { sourceId } : {}),
        }));
        writeFileSync(temporary, JSON.stringify(serial), { flag: "wx", mode: 0o600, flush: true });
        renameSync(temporary, file);
      } catch {
        fault = newFault("ACCOUNT_RECEIPT_UNAVAILABLE", "无法保存本机切号记录，已停止提交切号");
        throw fault;
      } finally {
        try { unlinkSync(temporary); } catch {}
      }
    }
    records.clear();
    for (const item of recent) records.set(item.requestId, item);
  }
  return { records, save };
}

const messages = {
  ACCOUNT_CHANGED: "桌面账号已改变，请刷新后再选账号",
  ACCOUNT_BUSY: "电脑有待处理请求、未确认的操作或任务状态已变化，请核对后重试",
  ACCOUNT_TARGET_UNAVAILABLE: "当前电脑无法验证这个账号的身份",
  ACCOUNT_SWITCH_REJECTED: "桌面未能应用目标账号，请检查该账号是否仍已登录",
  ACCOUNT_VERIFICATION_PENDING: "等待电脑确认目标账号",
  ACCOUNT_RESTART_REQUIRED: "等待 Codex 桌面重连并确认目标账号",
  ACCOUNT_COCKPIT_UNAVAILABLE: "本机 Cockpit 切换组件未就绪，请检查是否已启动",
  ACCOUNT_COCKPIT_UNVERIFIED: "未能确认 Codex 已切到目标账号，请在电脑端核对",
  ACCOUNT_LOGIN_REQUIRED: "Cockpit 提示此账号需要在电脑上重新登录",
  ACCOUNT_NOT_SENT: "切换请求已过期或被中断，未执行。请刷新后重新确认",
  ACCOUNT_RECEIPT_UNAVAILABLE: "无法保存本机切号记录，请在电脑确认当前账号",
};

export function createAccountSwitch({ rpc, checkIdle, activity = () => ({}), onOwnerChange, directory, namespace = directory,
  provider, queue, now = Date.now, wait = sleep }) {
  const { records, save } = createReceipts(directory, now);
  const hash = (kind, ...values) => createHash("sha256").update(JSON.stringify([
    "codex-remote-account-v1", hostname().toLowerCase(), text(namespace).toLowerCase(), kind, ...values,
  ])).digest("hex");
  const ownerId = (identity) => identity && hash("owner", identity.userId, identity.workspaceId);
  let cached;
  let cachedAt;
  let read;
  let readGeneration = 0;
  let currentId;
  let ownerObserved = false;
  let closed = false;
  let changing = false;
  let job;
  let checkingReceipts;
  let recoveryTimer;
  let ownerChangePending = false;

  async function nativeSnapshot() {
    const details = await rpc("account/read", { refreshToken: false });
    const sessions = await rpc("accountSession/list", { refreshWorkspaceMetadata: false }).catch(() => null);
    const account = details?.account;
    const userId = text(details?.userId);
    const accountWorkspace = text(details?.workspaceRouting?.chatgptAccountId);
    const rows = Array.isArray(sessions?.sessions) ? sessions.sessions.slice(0, 128) : [];
    const active = rows.find((row) => row.sessionId === sessions?.activeSessionId)
      ?? rows.find((row) => row.isActive === true);
    // Missing routing metadata is acceptable only if Codex ties the session to the same verified user.
    const identity = account?.type === "chatgpt" ? owner(userId,
      accountWorkspace || (userId && userId === text(active?.userId) ? active.selectedWorkspaceAccountId : undefined)) : undefined;
    const verified = !!identity || (isRecord(details) && details.account === null);
    const accountId = ownerId(identity);
    const accounts = new Map();
    for (const row of rows) {
      if (!text(row.sessionId) || !text(row.userId) || !Array.isArray(row.workspaces)) continue;
      for (const workspace of row.workspaces.slice(0, 32)) {
        const target = owner(row.userId, workspace?.accountId);
        if (!target) continue;
        const id = ownerId(target);
        if (!accounts.has(id) || row === active) {
          accounts.set(id, { id, label: label(row.displayName) || maskedEmail(row.email) || "Codex 账号", email: text(row.email),
            workspace: label(workspace.name), sessionId: row.sessionId, owner: target });
        }
      }
    }
    if (identity && !accounts.has(accountId)) {
      accounts.set(accountId, { id: accountId, label: maskedEmail(account.email) || "当前账号", email: text(account.email),
        workspace: label(account.workspaceName), owner: identity });
    }
    const email = text(account?.email) || text(active?.email);
    const singleWorkspace = identity && accountWorkspace && identity.userId === active?.userId &&
      accountWorkspace === active.selectedWorkspaceAccountId && active.workspaces?.length === 1 &&
      active.workspaces[0]?.accountId === accountWorkspace && mailbox(account.email) === mailbox(active.email) &&
      sessions.sessions.length === rows.length && rows.filter((item) => mailbox(item.email) === mailbox(email)).length === 1;
    return { verified, accountId, accounts, identity, email, singleWorkspace,
      providerOnly: ["apiKey", "amazonBedrock", "gcp"].includes(account?.type) };
  }

  async function selectedSource(native) {
    if (!native.singleWorkspace || !provider?.selectedAccount) return;
    const selected = await provider.selectedAccount();
    if (selected && mailbox(selected.email) === mailbox(native.email) &&
        ![...native.accounts.values()].some((item) => item.id !== native.accountId &&
          matchesCockpitAccount(selected.sourceId, item.email, item.owner.workspaceId))) return selected.sourceId;
  }

  function invalidate() {
    readGeneration += 1;
    samples.clear();
    cached = undefined;
    read = undefined;
  }

  async function snapshot(fresh = false) {
    if (closed) throw newFault("BRIDGE_CLOSED", "Codex 桌面连接已关闭");
    if (!fresh && cached && now() - cachedAt < 2_000) return cached;
    if (read) return read;
    const generation = readGeneration;
    const query = nativeSnapshot().then((value) => {
      if (closed || generation !== readGeneration) throw newFault("ACCOUNT_CHANGED", messages.ACCOUNT_CHANGED);
      cached = value;
      cachedAt = now();
      if (value.verified || ownerObserved) {
        const next = value.accountId;
        const changed = ownerObserved && next !== currentId;
        ownerObserved = true;
        currentId = next;
        if (changed) {
          invalidate();
          cached = value;
          if (changing) ownerChangePending = true;
          else onOwnerChange();
        }
      }
      return value;
    }).finally(() => { if (read === query) read = undefined; });
    read = query;
    return query;
  }

  function finishOwnerChange() {
    if (ownerChangePending) {
      ownerChangePending = false;
      onOwnerChange();
    }
  }

  async function targets(native) {
    let external = [];
    let service;
    try {
      const result = (await provider?.list())?.accounts;
      if (Array.isArray(result)) external = result;
      else if (provider) service = "COCKPIT_UNAVAILABLE";
    } catch (error) {
      service = error?.code === "COCKPIT_CLI_UNAVAILABLE" ? "CLI_MISSING"
        : error?.code === "COCKPIT_VERSION" ? "COCKPIT_VERSION" : "COCKPIT_UNAVAILABLE";
    }
    const combined = new Map(native.accounts);
    const selected = external.length ? await selectedSource(native) : undefined;
    if (external.length) {
      try {
        const health = queue?.health ? await queue.health() : await queue?.ready() ? "READY" : "WORKER_OFFLINE";
        if (health !== "READY") service = health;
      } catch { service = "QUEUE_ERROR"; }
    }
    for (const item of external.slice(0, 100)) {
      if (!text(item.sourceId)) continue;
      const knownOwner = owner(item.userId, item.workspaceId);
      const matched = [...native.accounts.values()].filter((candidate) =>
        matchesCockpitAccount(item.sourceId, candidate.email, candidate.owner.workspaceId));
      const id = ownerId(knownOwner) ?? (matched.length === 1 ? matched[0].id :
        selected === item.sourceId && mailbox(item.email) === mailbox(native.email) ? native.accountId : hash("cockpit", item.sourceId));
      const entry = combined.get(id);
      const reason = matched.length > 1 ? "AMBIGUOUS"
        : !cockpitSelector.test(item.sourceId) ? "UNSUPPORTED_ID"
        : !/^[^|\s@]+@[^|\s@]+$/u.test(text(item.email).trim()) ? "MISSING_EMAIL"
        : service;
      combined.set(id, { ...entry, id, label: label(item.label) || entry?.label || "Cockpit 账号",
        workspace: label(item.workspace) || entry?.workspace, owner: entry?.owner ?? knownOwner,
        sourceId: item.sourceId, quota: safeQuota(item.quota), external: !reason, reason });
    }
    return { combined, service: native.verified ? service : "IDENTITY_UNVERIFIED" };
  }

  function receipt(value) {
    const phase = value.phase;
    const state = phase === "succeeded" || phase === "failed" ? phase : "pending";
    const code = value.code ?? (phase === "restart" ? "ACCOUNT_RESTART_REQUIRED"
      : phase === "submitted" ? "ACCOUNT_VERIFICATION_PENDING" : undefined);
    return { requestId: value.requestId, targetId: value.targetId, state, ...(currentId ? { currentId } : {}),
      ...(code ? { code, message: messages[code] ?? messages.ACCOUNT_SWITCH_REJECTED } : {}) };
  }

  function change(value, phase, code) {
    save({ ...value, phase, code });
    if (phase === "submitted" || phase === "restart") scheduleRecovery();
  }

  async function verify(value, delays = retryDelays) {
    for (const delay of delays) {
      if (delay) await wait(delay);
      if (closed) return false;
      try {
        const active = await snapshot(true);
        const matched = active.verified && (value.sourceId
          ? !!active.accountId && active.accountId !== value.expectedAccountId &&
            (matchesCockpitAccount(value.sourceId, active.email, active.identity?.workspaceId) ||
             value.sourceId === await selectedSource(active))
          : active.accountId === value.targetId);
        if (matched) {
          if (value.sourceId) await queue.complete(value.requestId);
          change(value, "succeeded");
          return true;
        }
      } catch (error) {
        if (error?.code === "ACCOUNT_RECEIPT_UNAVAILABLE") throw error;
      }
    }
    return false;
  }

  async function resolvePending() {
    if (checkingReceipts) return checkingReceipts;
    if (job || closed) return;
    const pending = [...records.values()].find(({ phase }) => phase === "submitted" || phase === "restart");
    if (!pending) return;
    const verifyPending = async () => {
      if (pending.sourceId) {
        let result;
        try { result = await queue?.read(pending.requestId); }
        catch {
          if (elapsedSinceSubmit(pending) >= workerFence) change(pending, "failed", "ACCOUNT_COCKPIT_UNVERIFIED");
          return;
        }
        if (!result) {
          change(pending, "failed", "ACCOUNT_NOT_SENT");
          return;
        }
        if (result.state === "failed") {
          change(pending, "failed", result.code === "COCKPIT_NOT_SENT" ? "ACCOUNT_NOT_SENT"
            : result.code === "COCKPIT_AUTH_REQUIRED" ? "ACCOUNT_LOGIN_REQUIRED"
            : result.code === "COCKPIT_IDENTITY_MISMATCH"
            ? "ACCOUNT_COCKPIT_UNVERIFIED" : "ACCOUNT_COCKPIT_UNAVAILABLE");
          return;
        }
        if (await verify(pending, [0])) return;
        if (elapsedSinceSubmit(pending) >= workerFence) {
          if (result.state === "activation_requested" && cached?.verified && cached.accountId &&
              !matchesCockpitAccount(pending.sourceId, cached.email, cached.identity?.workspaceId) &&
              pending.sourceId !== await selectedSource(cached)) {
            try { await queue.rejectVerification(pending.requestId); } catch {}
          }
          change(pending, "failed", "ACCOUNT_COCKPIT_UNVERIFIED");
        }
        return;
      }
      if (await verify(pending, [0])) return;
      if (elapsedSinceSubmit(pending) >= nativeFence) change(pending, "failed", "ACCOUNT_VERIFICATION_PENDING");
    };
    checkingReceipts = verifyPending().finally(() => { checkingReceipts = undefined; });
    return checkingReceipts;
  }

  // Keep late local CLI results available on the next list request. A large catalog
  // must not launch a CLI process per account simultaneously or starve later rows.
  const samples = new Map();
  const jobs = new Map();
  const waiting = [];
  let running = 0;
  function drain() {
    while (running < 4 && waiting.length && !closed) {
      running++;
      waiting.shift()().finally(() => { running--; drain(); });
    }
  }

  function sample(key, force, generation, query) {
    const existing = jobs.get(key);
    if (existing && existing.generation === generation) {
      if (!force || existing.force) return existing.promise;
      return existing.promise.then(() => {
        if (generation === readGeneration && !closed) return sample(key, true, generation, query);
      });
    }
    const cached = samples.get(key);
    if (cached && now() - cached.readAtMs < (force ? 1500 : 10000) && (!force || cached.forced)) return;
    const job = { force, generation };
    jobs.set(key, job);
    job.promise = new Promise(resolve => {
      const execute = async () => {
        try {
          if (closed || generation !== readGeneration) return;
          let result;
          try { result = await query(); }
          catch (error) {
            const code = String(error?.code);
            result = { status: "failed", windows: [], issue: /429|RATE_LIMIT/.test(code) ? "limited"
              : /TIMEOUT/.test(code) ? "timeout" : /UNSUPPORTED|-32601/.test(code) ? "unsupported" : "offline" };
          }
          if (closed || generation !== readGeneration || jobs.get(key) !== job) return;
          samples.set(key, { ...mergeQuota(samples.get(key), result, now(), force), forced: force,
            forcedAt: force ? now() : samples.get(key)?.forcedAt });
        } finally {
          if (jobs.get(key) === job) jobs.delete(key);
          resolve();
        }
      };
      if (key.startsWith("native:")) void execute();
      else { waiting.push(execute); drain(); }
    });
    return job.promise;
  }

  async function list({ refresh = false, poll = false, due = false, targetId } = {}) {
    const native = await snapshot(true);
    const generation = readGeneration;
    const { combined, service } = await targets(native);
    const entries = [...combined.values()];
    const nativeKey = "native:" + native.accountId;
    const keys = new Set([nativeKey, ...entries.map(e => e.sourceId).filter(Boolean)]);
    for (const key of samples.keys()) if (!keys.has(key)) samples.delete(key);
    const reads = [];
    const single = refresh === true && typeof targetId === "string";
    if (poll !== true && !changing) {
      if (native.accountId && (!single || native.accountId === targetId)) reads.push(sample(nativeKey, refresh === true || due === true, generation, async () =>
        safeQuota(await rpc("account/rateLimits/read", {}), "codex")));
      for (const entry of entries) {
        const key = entry.sourceId;
        if (!key || !provider?.quota || (single && entry.id !== targetId)) continue;
        const old = samples.get(key) ?? entry.quota;
        const expired = old?.windows.some(w => w.resetsAt && w.resetsAt * 1000 <= now());
        if (due && !expired) continue;
        const aged = old?.sampledAtMs && now() - old.sampledAtMs > maxQuotaAge;
        const force = refresh === true || !!(expired || aged) && (!old.forcedAt || now() - old.forcedAt >= (expired ? 30_000 : maxQuotaAge));
        reads.push(sample(key, force, generation, async () => safeQuota(await provider.quota(key, { refresh: force }))));
      }
    }
    const deadline = new AbortController();
    await Promise.race([Promise.all(reads), sleep(450, undefined, { signal: deadline.signal, ref: false })]);
    deadline.abort();
    if (closed || generation !== readGeneration || currentId !== native.accountId) throw newFault("ACCOUNT_CHANGED", messages.ACCOUNT_CHANGED);
    const bridgeNowMs = now();
    const live = samples.get(nativeKey);
    return { bridgeNowMs, targetedQuota: true, runningSwitch: true, ...activity(), ...(service ? { service } : {}),
      ...(native.accountId ? { currentId: native.accountId } : {}), accounts: entries.map((entry) => {
      const cached = samples.get(entry.sourceId);
      let quota = cached?.windows.length ? cached : entry.quota ?? cached;
      const current = entry.id === native.accountId;
      if (current && live) {
        if (!quota || live.windows.some(w => Number.isFinite(w.usedPercent))) {
          const other = new Map(quota?.windows.map(w => [w.key, w]));
          const windows = live.windows.map(w => {
            const alt = other.get(w.key);
            other.delete(w.key);
            return alt?.usedPercent != null && !alt.historical &&
              (w.historical || w.usedPercent == null || (w.resetsAt * 1000 <= bridgeNowMs && alt.resetsAt * 1000 > bridgeNowMs)) ? alt : w;
          });
          quota = { ...live, windows: [...windows, ...other.values()] };
        } else quota = { ...quota, ordinaryUsageAllowed: live.ordinaryUsageAllowed };
      }
      const syncing = jobs.has(entry.sourceId) || current && jobs.has(nativeKey);
      if (syncing || quota) quota = { ...quota, syncing, windows: (quota?.windows ?? []).map(w => ({
        ...w, expired: !!w.resetsAt && w.resetsAt * 1000 <= bridgeNowMs })) };
      const available = native.verified && (!!entry.owner && !!entry.sessionId || entry.external === true);
      const reason = !native.verified ? "IDENTITY_UNVERIFIED" : entry.reason ?? "NO_SESSION";
      return {
        id: entry.id, label: entry.label, ...(entry.workspace ? { workspace: entry.workspace } : {}),
        current: entry.id === native.accountId, viaCockpit: available && !entry.sessionId,
        available, ...(!available && entry.id !== native.accountId ? { reason } : {}),
        ...(quota ? { quota } : {}),
      };
    }) };
  }

  async function run(value, allowRunning, viaCockpit) {
    let submitted = false;
    try {
      const initial = await snapshot(true);
      if (!initial.verified || (initial.accountId ?? null) !== value.expectedAccountId) {
        change(value, "failed", "ACCOUNT_CHANGED");
        return;
      }
      if (initial.accountId === value.targetId) {
        change(value, "succeeded");
        return;
      }
      const target = (await targets(initial)).combined.get(value.targetId);
      const nativeTarget = target?.owner && target.sessionId;
      if (!nativeTarget && !target?.external) {
        change(value, "failed", target?.reason?.startsWith("WORKER_") ? "ACCOUNT_COCKPIT_UNAVAILABLE" : "ACCOUNT_TARGET_UNAVAILABLE");
        return;
      }
      if (viaCockpit !== undefined && viaCockpit !== !nativeTarget) {
        change(value, "failed", "ACCOUNT_CHANGED");
        return;
      }
      const stillIdle = await checkIdle(allowRunning);
      const latest = await snapshot(true);
      if (closed) return;
      if (!latest.verified || latest.accountId !== initial.accountId) {
        change(value, "failed", "ACCOUNT_CHANGED");
        return;
      }
      if (!stillIdle()) {
        change(value, "failed", "ACCOUNT_BUSY");
        return;
      }
      changing = true;
      const submittedValue = { ...value, submittedAt: now(), ...(!nativeTarget ? { sourceId: target.sourceId } : {}) };
      change(submittedValue, nativeTarget ? "submitted" : "restart");
      submitted = true;
      if (!nativeTarget) {
        // The same-user worker outlives the desktop. Save the request before telling it to close Codex.
        try { await queue.enqueue({ requestId: submittedValue.requestId, sourceId: target.sourceId }); }
        catch (error) {
          if (["COCKPIT_WORKER_UNAVAILABLE", "COCKPIT_BUSY", "COCKPIT_REQUEST_CONFLICT"].includes(error?.code)) {
            change(submittedValue, "failed", "ACCOUNT_COCKPIT_UNAVAILABLE");
          }
        }
        return;
      }
      const result = await rpc("accountSession/switch", { sessionId: target.sessionId,
        accountId: target.owner.workspaceId, allowBrowserLogin: false }, stillIdle);
      if (text(result?.login_id) || text(result?.auth_url)) {
        change(value, "failed", "ACCOUNT_SWITCH_REJECTED");
        return;
      }
      invalidate();
      await verify(value);
    } catch (error) {
      if (closed) return;
      if (submitted) {
        invalidate();
        if (await verify(value).catch(() => false)) return;
        if (["ACCOUNT_BUSY", "ACCOUNT_CHANGED", -32601, -32602].includes(error?.code)) {
          change(value, "failed", error.code === "ACCOUNT_BUSY" ? "ACCOUNT_BUSY" : "ACCOUNT_SWITCH_REJECTED");
        }
      } else change(value, "failed", error?.code === "ACCOUNT_CHANGED" ? "ACCOUNT_CHANGED"
        : error?.code === "ACCOUNT_RECEIPT_UNAVAILABLE" ? "ACCOUNT_RECEIPT_UNAVAILABLE" : "ACCOUNT_BUSY");
    } finally {
      changing = false;
      if (!closed) finishOwnerChange();
    }
  }

  function start(params) {
    const { requestId, accountId: targetId, expectedAccountId } = params;
    if (typeof requestId !== "string" || !uuid.test(requestId) || typeof targetId !== "string" || !selector.test(targetId) ||
        !(expectedAccountId === null || typeof expectedAccountId === "string" && selector.test(expectedAccountId))) {
      throw newFault("INVALID_PARAMS", "请刷新账号列表后重试");
    }
    const prior = records.get(requestId);
    if (prior) {
      if (prior.targetId !== targetId || prior.expectedAccountId !== expectedAccountId) {
        throw newFault("OPERATION_ID_CONFLICT", "此切换编号已用于另一项操作");
      }
      return receipt(prior);
    }
    if (job || [...records.values()].some((value) => ["submitted", "restart"].includes(value.phase) &&
        now() - value.createdAt < receiptLifetime)) throw newFault("ACCOUNT_BUSY", messages.ACCOUNT_BUSY);
    const value = { requestId, targetId, expectedAccountId, phase: "checking", createdAt: now() };
    save(value);
    job = Promise.resolve().then(() => run(value, params.allowRunning === true, params.viaCockpit)).catch(() => {
      const stored = records.get(requestId);
      if (stored?.phase === "checking") records.set(requestId, { ...stored, phase: "failed", code: "ACCOUNT_RECEIPT_UNAVAILABLE" });
    }).finally(() => { job = undefined; });
    return receipt(value);
  }

  async function status(params) {
    const { requestId } = params;
    if (typeof requestId !== "string" || !uuid.test(requestId)) throw newFault("INVALID_PARAMS", "无法识别切换编号");
    let result = records.get(requestId);
    if (result?.phase === "checking" && !job) {
      change(result, "failed", "ACCOUNT_NOT_SENT");
    } else if (result?.phase === "submitted" || result?.phase === "restart") {
      await resolvePending();
    }
    result = records.get(requestId);
    return result ? receipt(result) : { requestId, state: "unknown", ...(currentId ? { currentId } : {}) };
  }

  const inFlight = () => [...records.values()].some((value) => ["restart", "submitted"].includes(value.phase) &&
    elapsedSinceSubmit(value) < (value.sourceId ? workerFence : nativeFence));

  function elapsedSinceSubmit(value) {
    return now() - (Number.isFinite(value.submittedAt) ? value.submittedAt : value.createdAt);
  }

  function scheduleRecovery() {
    if (recoveryTimer || closed) return;
    recoveryTimer = setInterval(() => {
      if (![...records.values()].some(({ phase }) => ["restart", "submitted"].includes(phase))) {
        clearInterval(recoveryTimer);
        recoveryTimer = undefined;
        return;
      }
      void resolvePending().catch(() => {});
    }, 1_200).unref();
  }
  if (inFlight()) {
    scheduleRecovery();
    queueMicrotask(() => { void resolvePending().catch(() => {}); });
  }
  return {
    list, start, status,
    limitsChanged() {
      if (!currentId) return;
      const key = "native:" + currentId;
      jobs.delete(key);
      const item = samples.get(key);
      if (item) item.readAtMs = -Infinity;
    },
    async scope() { await snapshot().catch(() => {}); await resolvePending().catch(() => {}); return cached?.accountId; },
    get busy() { return !!job || changing || inFlight(); },
    get committing() { return changing || inFlight(); },
    get verifiedScope() { return cached?.verified === true; },
    get verifiedOwner() { return cached?.verified ? cached.accountId : undefined; },
    get providerOnly() { return cached?.providerOnly === true; },
    observe() {
      invalidate();
      return snapshot(true).catch(() => undefined);
    },
    close() { closed = true; clearInterval(recoveryTimer); invalidate(); },
  };
}
