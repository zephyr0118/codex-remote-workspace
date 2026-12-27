import assert from "node:assert/strict";
import { createHash, randomUUID } from "node:crypto";
import { mkdtempSync, rmdirSync, unlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as wait } from "node:timers/promises";
import test from "node:test";
import { createController } from "./controller.mjs";

const accounts = {
  a: { userId: "local-user-a", email: "alice@example.test", displayName: "A", workspaceId: "workspace-a", sessionId: "session-a" },
  b: { userId: "local-user-b", email: "bob@example.test", displayName: "B", workspaceId: "workspace-b", sessionId: "session-b" },
  c: { userId: "local-user-c", email: "bob@example.test", displayName: "C", workspaceId: "workspace-c", sessionId: "session-c" },
};

const threadA = randomUUID();
const threadB = randomUUID();
const attachedThread = randomUUID();
const cockpitId = (account) => "codex_" + createHash("md5").update(account.email + "|" + account.workspaceId).digest("hex");

function directory(t) {
  const dir = mkdtempSync(join(tmpdir(), "codex-remote-account-test-"));
  t.after(() => {
    try { unlinkSync(join(dir, "account-switch-receipts.json")); } catch {}
    try { unlinkSync(join(dir, "local-history.enabled")); } catch {}
    rmdirSync(dir);
  });
  return dir;
}

async function waitFor(check) {
  const deadline = Date.now() + 4_000;
  for (;;) {
    const result = await check();
    if (result) return result;
    assert.ok(Date.now() < deadline, "operation did not reach the expected state");
    await wait(20);
  }
}

function fixture(t, dir, { initial = "a", active = false, flags = [], holdSwitch, cockpit, queue, saved = ["a", "b"], sharedThread, archivedThread, signedOut = false, wrappedSearch = false, authType = "chatgpt" } = {}) {
  let current = initial;
  const deliveries = [];
  const calls = [];
  const replies = new Map();
  const controller = createController({
    accountSwitchEnabled: true,
    accountStateDir: dir,
    sidebarHome: dir,
    experimental: true,
    accountProvider: cockpit,
    accountSwitchQueue: queue,
    send(frame, guard) {
      if (guard && !guard()) throw Object.assign(new Error("Busy"), { code: "ACCOUNT_BUSY" });
      calls.push(frame);
      queueMicrotask(async () => {
        let result;
        if (frame.method === "account/read") result = signedOut ? { account: null } : { account: { type: authType, email: accounts[current].email },
          userId: accounts[current].userId, workspaceRouting: { chatgptAccountId: accounts[current].workspaceId } };
        else if (frame.method === "accountSession/list") result = {
          activeSessionId: accounts[current].sessionId,
          sessions: saved.map((key) => [key, accounts[key]]).map(([key, account]) => ({ ...account, isActive: key === current,
            selectedWorkspaceAccountId: account.workspaceId,
            workspaces: [{ accountId: account.workspaceId, name: account.workspaceId }] })),
        };
        else if (frame.method === "account/rateLimits/read") result = {
          ordinaryUsageAllowed: current === "b",
          rateLimitsByLimitId: { codex: { primary: { usedPercent: current === "a" ? 100 : 0, windowDurationMins: 300, resetsAt: 123456 } } },
        };
        else if (frame.method === "thread/loaded/list") result = { data: active ? [threadA] : [], nextCursor: null };
        else if (frame.method === "thread/read") result = { thread: { status: { type: active ? "active" : "idle", activeFlags: flags } } };
        else if (frame.method === "thread/list" || frame.method === "thread/search") {
          const visible = frame.params.currentAccountOnly ? [current === "a" ? threadA : threadB] : [threadA, threadB];
          result = { data: (frame.params.archived ? [!frame.params.currentAccountOnly || current === "a" ? archivedThread : null]
            : [...new Set([...visible, sharedThread, attachedThread])]).filter((id) =>
            id && (!frame.params.includedThreadIds || frame.params.includedThreadIds.includes(id))).map((id) => ({ id,
              ...(id === attachedThread ? { attachedToThreadId: threadA } : {}) })) };
          if (wrappedSearch && frame.method === "thread/search") result.data = result.data.map(thread => ({ thread, snippet: "test" }));
        } else if (frame.method === "turn/start") result = { turn: { id: randomUUID() } };
        else if (frame.method === "accountSession/switch") {
          if (holdSwitch) await holdSwitch;
          assert.equal(frame.params.allowBrowserLogin, false);
          const target = current === "a" ? "b" : "a";
          assert.equal(frame.params.accountId, accounts[target].workspaceId);
          current = target;
          controller.desktopOutput({ method: "account/updated", params: { authMode: "chatgpt" } });
          result = { sessions: [] };
        } else result = { data: [] };
        controller.desktopOutput({ id: frame.id, result });
      });
    },
    deliver(frame) {
      deliveries.push(frame);
      replies.get(frame.id)?.(frame);
    },
  });
  t.after(() => controller.close());
  function call(method, params = {}, epoch, id = randomUUID()) {
    return new Promise((resolve) => {
      replies.set(id, (frame) => { replies.delete(id); resolve(frame); });
      controller.receive({ id, method, params, epoch });
    });
  }
  return { call, controller, deliveries, calls };
}

test("list exposes opaque identifiers, matched Cockpit aliases and safe quota metadata", async (t) => {
  const bridge = fixture(t, directory(t), { cockpit: { async list() { return { accounts: [
    { sourceId: cockpitId(accounts.b), label: "Cockpit B", quota: { status: "stale", primary: { usedPercent: 32, resetAt: 123456, windowMinutes: 300 } } },
    { sourceId: "legacy-cockpit-id", label: "仅 Cockpit 可见", email: accounts.b.email },
  ] }; } } });
  const status = (await bridge.call("remote/status")).result;
  assert.equal(status.features.accountSwitch, true);
  assert.equal((await bridge.call("remote/account/list", {}, status.epoch)).result.localThreadHistory, false);
  assert.match(status.accountScope, /^[a-f0-9]{64}$/u);
  const { result } = await bridge.call("remote/account/list", {}, status.epoch);
  assert.equal(result.currentId, status.accountScope);
  const active = result.accounts.find((item) => item.current);
  assert.equal(active.quota.ordinaryUsageAllowed, false);
  assert.deepEqual(active.quota.windows, [{ key: "codex/primary", source: "codex", readAtMs: active.quota.readAtMs, expired: true, usedPercent: 100, windowMinutes: 300, resetsAt: 123456 }]);
  assert.equal(result.accounts.find((item) => item.label === "Cockpit B").available, true);
  assert.equal(result.accounts.find((item) => item.label === "仅 Cockpit 可见").available, false);
  const encoded = JSON.stringify(result);
  for (const secret of Object.values(accounts).flatMap((item) => [item.userId, item.email, item.sessionId])) {
    assert.equal(encoded.includes(secret), false);
  }
});

test("Cockpit-only worker handoff survives desktop restart and needs exact native identity before success", async (t) => {
  const dir = directory(t);
  const cockpit = { async list() { return { accounts: [
    { sourceId: cockpitId(accounts.b), label: "Cockpit B", email: accounts.b.email },
  ] }; } };
  let job;
  let completions = 0;
  const queue = {
    async ready() { return true; },
    async enqueue(request) { assert.equal(job, undefined); job = { ...request, state: "queued" }; return job; },
    async read(id) { return job?.requestId === id ? job : null; },
    async complete(id) {
      assert.equal(job.requestId, id);
      assert.equal(job.state, "activation_requested");
      completions += 1;
      job.state = "succeeded";
    },
  };
  const before = fixture(t, dir, { cockpit, queue, active: true, saved: ["a"] });
  const { epoch } = (await before.call("remote/status")).result;
  const list = (await before.call("remote/account/list", {}, epoch)).result;
  const choice = list.accounts.find((item) => item.label === "Cockpit B");
  assert.equal(choice.available, true);
  assert.equal(JSON.stringify(list).includes(cockpitId(accounts.b)), false);
  const requestId = randomUUID();
  assert.equal((await before.call("remote/account/switch", { requestId, accountId: choice.id,
    viaCockpit: true, allowRunning: true, expectedAccountId: list.currentId }, epoch)).result.state, "pending");
  await waitFor(() => job);
  assert.equal(before.calls.some((call) => call.method === "accountSession/switch"), false);
  assert.equal((await before.call("thread/read", { threadId: threadA }, epoch)).code, "ACCOUNT_BUSY");
  before.controller.close();

  job.state = "activation_requested";
  const stillOld = fixture(t, dir, { cockpit, queue, saved: ["a"] });
  await stillOld.call("remote/status");
  assert.equal((await stillOld.call("remote/account/switch/status", { requestId })).result.state, "pending");
  assert.equal(completions, 0);
  stillOld.controller.close();
  const wrongWorkspace = fixture(t, dir, { initial: "c", cockpit, queue, saved: ["c"] });
  await wrongWorkspace.call("remote/status");
  assert.equal((await wrongWorkspace.call("remote/account/switch/status", { requestId })).result.state, "pending");
  assert.equal(completions, 0);
  wrongWorkspace.controller.close();
  const verified = fixture(t, dir, { initial: "b", cockpit, queue, saved: ["b"] });
  const { accountScope } = (await verified.call("remote/status")).result;
  const receipt = (await verified.call("remote/account/switch/status", { requestId })).result;
  assert.equal(receipt.state, "succeeded");
  assert.equal(receipt.targetId, choice.id);
  assert.equal(receipt.currentId, accountScope);
  assert.notEqual(receipt.currentId, choice.id);
  assert.notEqual(receipt.currentId, list.currentId);
  assert.equal(completions, 1);
});

test("an organization-scoped Cockpit ID is confirmed only after both local selections agree without ambiguity", async (t) => {
  const dir = directory(t);
  const sourceId = "codex_" + createHash("md5").update(accounts.b.email + "|workspace-b|org-test").digest("hex");
  const choice = { sourceId, email: accounts.b.email, label: "组织账号" };
  let selected;
  let job;
  const cockpit = { list: async () => ({ accounts: [choice] }), selectedAccount: async () => selected };
  const queue = {
    ready: async () => true,
    enqueue: async (request) => { job = { ...request, state: "activation_requested" }; },
    read: async () => job,
    complete: async () => { job.state = "succeeded"; },
  };
  const before = fixture(t, dir, { cockpit, queue, saved: ["a"] });
  const { epoch } = (await before.call("remote/status")).result;
  const list = (await before.call("remote/account/list", {}, epoch)).result;
  const requestId = randomUUID();
  await before.call("remote/account/switch", { requestId,
    accountId: list.accounts.find((item) => item.label === choice.label).id, expectedAccountId: list.currentId }, epoch);
  await waitFor(() => job);
  before.controller.close();
  selected = choice;
  for (const [initial, saved] of [["a", ["a"]], ["c", ["b", "c"]]]) {
    const ambiguous = fixture(t, dir, { initial, saved, cockpit, queue });
    assert.equal((await ambiguous.call("remote/account/switch/status", { requestId })).result.state, "pending");
    ambiguous.controller.close();
  }
  const after = fixture(t, dir, { initial: "b", saved: ["b"], cockpit, queue });
  const status = (await after.call("remote/status")).result;
  assert.equal((await after.call("remote/account/switch/status", { requestId })).result.state, "succeeded");
  const updated = (await after.call("remote/account/list", {}, status.epoch)).result;
  assert.equal(updated.accounts.length, 1);
  assert.equal(updated.accounts[0].label, choice.label);
  assert.equal(updated.accounts[0].current, true);
  assert.equal(updated.accounts[0].id, updated.currentId);
});

test("the original thread remains readable and streams on the new epoch when the target account has access", async (t) => {
  const bridge = fixture(t, directory(t), { sharedThread: threadA });
  const { epoch } = (await bridge.call("remote/status")).result;
  const selector = (await bridge.call("remote/account/list", {}, epoch)).result;
  const params = { requestId: randomUUID(), accountId: selector.accounts.find((item) => !item.current).id,
    expectedAccountId: selector.currentId };
  assert.equal((await bridge.call("thread/items/list", { threadId: threadA }, epoch)).ok, true);
  assert.equal((await bridge.call("remote/account/switch", params, epoch)).result.state, "pending");
  await waitFor(async () => (await bridge.call("remote/account/switch/status", { requestId: params.requestId })).result.state === "succeeded");
  const status = (await bridge.call("remote/status")).result;
  assert.notEqual(status.epoch, epoch);
  assert.equal((await bridge.call("thread/items/list", { threadId: threadA }, status.epoch)).ok, true);
  bridge.controller.desktopOutput({ method: "item/agentMessage/delta", params: { threadId: threadA,
    turnId: randomUUID(), itemId: "new-reply", delta: "继续原会话" } });
  const output = await waitFor(() => bridge.deliveries.find((frame) => frame.method === "item/agentMessage/delta"));
  assert.equal(output.epoch, status.epoch);
  assert.equal(output.params.threadId, threadA);
});

test("an overdue completed Cockpit activation with a confirmed mismatch releases the worker queue", async (t) => {
  t.mock.timers.enable({ apis: ["Date"] });
  const dir = directory(t);
  const cockpit = { async list() {
    return { accounts: [{ sourceId: cockpitId(accounts.b), label: "Cockpit B", email: accounts.b.email }] };
  } };
  let job;
  const queue = {
    async ready() { return true; },
    async enqueue(request) { job = { ...request, state: "activation_requested" }; },
    async read() { return job; },
    async complete() { assert.fail("A different workspace cannot complete the switch"); },
    async rejectVerification(requestId) {
      assert.equal(requestId, job.requestId);
      job.state = "failed";
      job.code = "COCKPIT_IDENTITY_MISMATCH";
    },
  };
  const before = fixture(t, dir, { cockpit, queue, saved: ["a"] });
  const { epoch } = (await before.call("remote/status")).result;
  const catalog = (await before.call("remote/account/list", {}, epoch)).result;
  const requestId = randomUUID();
  await before.call("remote/account/switch", { requestId,
    accountId: catalog.accounts.find((item) => !item.current).id, expectedAccountId: catalog.currentId }, epoch);
  await waitFor(() => job);
  before.controller.close();
  t.mock.timers.tick(175_000);
  const restarted = fixture(t, dir, { initial: "c", cockpit, queue, saved: ["c"] });
  await restarted.call("remote/status");
  const receipt = (await restarted.call("remote/account/switch/status", { requestId })).result;
  assert.equal(receipt.state, "failed");
  assert.equal(receipt.code, "ACCOUNT_COCKPIT_UNVERIFIED");
  assert.equal(job.code, "COCKPIT_IDENTITY_MISMATCH");
});

test("native active turn blocks switch even when bridge missed its initial live event", async (t) => {
  const bridge = fixture(t, directory(t), { active: true });
  const { epoch } = (await bridge.call("remote/status")).result;
  const list = (await bridge.call("remote/account/list", {}, epoch)).result;
  const requestId = randomUUID();
  const start = await bridge.call("remote/account/switch", {
    requestId, accountId: list.accounts.find((item) => !item.current).id, expectedAccountId: list.currentId,
  }, epoch);
  assert.equal(start.result.state, "pending");
  const receipt = await waitFor(async () => {
    const { result } = await bridge.call("remote/account/switch/status", { requestId }, epoch);
    return result.state === "failed" && result;
  });
  assert.equal(receipt.code, "ACCOUNT_BUSY");
  assert.equal(bridge.calls.some((frame) => frame.method === "accountSession/switch"), false);
});

test("a verified switch fences writes and isolates private history, search, events and requests", async (t) => {
  const dir = directory(t);
  let release;
  const holdSwitch = new Promise((resolve) => { release = resolve; });
  const bridge = fixture(t, dir, { holdSwitch });
  const { epoch, accountScope } = (await bridge.call("remote/status")).result;
  const list = (await bridge.call("remote/account/list", {}, epoch)).result;
  const target = list.accounts.find((item) => !item.current).id;
  const requestId = randomUUID();
  const params = { requestId, accountId: target, expectedAccountId: list.currentId };
  const pending = await bridge.call("remote/account/switch", params, epoch);
  assert.equal(pending.result.state, "pending");
  const duplicate = await bridge.call("remote/account/switch", params, epoch);
  assert.equal(duplicate.result.state, "pending");
  await waitFor(() => bridge.calls.some((frame) => frame.method === "accountSession/switch"));
  assert.equal(bridge.controller.desktopInput({ id: 7, method: "turn/start", params: { threadId: threadA } }).error.code, -32000);
  assert.equal((await bridge.call("thread/items/list", { threadId: threadA }, epoch)).code, "ACCOUNT_BUSY");
  release();
  const receipt = await waitFor(async () => {
    const { result } = await bridge.call("remote/account/switch/status", { requestId }, epoch);
    return result.state === "succeeded" && result;
  });
  assert.equal(receipt.currentId, target);
  assert.equal(bridge.calls.filter((frame) => frame.method === "accountSession/switch").length, 1);
  const updated = (await bridge.call("remote/status")).result;
  assert.notEqual(updated.epoch, epoch);
  assert.notEqual(updated.accountScope, accountScope);
  assert.equal((await bridge.call("thread/items/list", { threadId: threadA }, epoch)).code, "OPERATION_SCOPE_CHANGED");
  assert.equal((await bridge.call("thread/items/list", { threadId: threadA }, updated.epoch)).code, "ACCOUNT_THREAD_UNAVAILABLE");
  assert.equal((await bridge.call("thread/items/list", { threadId: threadB }, updated.epoch)).ok, true);
  assert.equal((await bridge.call("thread/items/list", { threadId: attachedThread }, updated.epoch)).code, "ACCOUNT_THREAD_UNAVAILABLE");
  const sidebar = JSON.stringify((await bridge.call("remote/sidebar/get", {}, updated.epoch)).result);
  assert(!sidebar.includes(threadA));
  assert(sidebar.includes(threadB));
  assert(!sidebar.includes(attachedThread));
  const search = await bridge.call("thread/search", { searchTerm: "原会话" }, updated.epoch);
  assert(!search.result.data.some((thread) => thread.id === threadA));
  bridge.controller.desktopOutput({ method: "item/agentMessage/delta", params: { threadId: threadA,
    turnId: randomUUID(), itemId: "stream", delta: "原会话实时内容" } });
  bridge.controller.desktopOutput({ method: "item/commandExecution/requestApproval", id: 982,
    params: { threadId: threadA, command: "private" } });
  await wait(75);
  assert(!bridge.deliveries.some(frame => frame.epoch === updated.epoch && frame.params?.threadId === threadA));
  assert.deepEqual((await bridge.call("remote/pending/list", {}, updated.epoch)).result.data, []);

  bridge.controller.close();
  const restarted = fixture(t, dir, { initial: "b" });
  const restartedStatus = (await restarted.call("remote/status")).result;
  assert.equal(restartedStatus.accountScope, target);
  assert.equal((await restarted.call("remote/account/switch/status", { requestId })).result.state, "succeeded");
  const otherComputer = fixture(t, directory(t));
  const otherStatus = (await otherComputer.call("remote/status")).result;
  assert.notEqual(otherStatus.accountScope, accountScope);
  assert.equal((await otherComputer.call("remote/account/switch/status", { requestId })).result.state, "unknown");
});

test("confirmed mobile switch permits active turns without bypassing approvals or writes", async (t) => {
  for (const mode of ["active", "flag", "approval", "writing", "string", "routeChanged"]) {
    const bridge = fixture(t, directory(t), { active: true, flags: mode === "flag" ? ["waitingOnApproval"] : [] });
    bridge.controller.desktopOutput({ method: "turn/started", params: { threadId: threadA } });
    if (mode === "approval") bridge.controller.desktopOutput({ id: 21, method: "item/fileChange/requestApproval",
      params: { threadId: threadA } });
    if (mode === "writing") bridge.controller.desktopInput({ id: 45, method: "turn/steer", params: { threadId: threadA } });
    const { epoch } = (await bridge.call("remote/status")).result;
    const list = (await bridge.call("remote/account/list", {}, epoch)).result;
    assert.equal(list.runningSwitch, true);
    assert.equal(list.running, 1);
    assert.equal(list.approvals, mode === "approval" ? 1 : 0);
    const requestId = randomUUID();
    await bridge.call("remote/account/switch", { requestId, accountId: list.accounts.find(item => !item.current).id,
      expectedAccountId: list.currentId, viaCockpit: mode === "routeChanged", allowRunning: mode === "string" ? "true" : true }, epoch);
    const receipt = await waitFor(async () => {
      const { result } = await bridge.call("remote/account/switch/status", { requestId });
      return result.state !== "pending" && result;
    });
    assert.equal(receipt.state, mode === "active" ? "succeeded" : "failed", mode);
    assert.equal(bridge.calls.filter(call => call.method === "accountSession/switch").length, mode === "active" ? 1 : 0);
  }
});

test("worker failures affect only external choices, never quota or native sessions", async (t) => {
  let state = "WORKER_OFFLINE";
  const cockpit = { list: async () => ({ accounts: [
    { sourceId: cockpitId(accounts.c), email: accounts.c.email, label: "External",
      quota: { primary: { usedPercent: 0 } } },
    { sourceId: "legacy", label: "Legacy" },
  ] }) };
  const bridge = fixture(t, directory(t), { cockpit, queue: { health: async () => state } });
  const { epoch } = (await bridge.call("remote/status")).result;
  for (state of ["WORKER_OFFLINE", "CLI_MISSING", "WORKER_STARTING", "COCKPIT_UNAVAILABLE", "READY"]) {
    const { result } = await bridge.call("remote/account/list", {}, epoch);
    const choice = result.accounts.find(item => item.label === "External");
    assert.equal(choice.available, state === "READY");
    assert.equal(choice.reason, state === "READY" ? undefined : state);
    assert.equal(choice.quota.windows[0].usedPercent, 0);
    assert.equal(result.accounts.find(item => item.label === "B").available, true);
    assert.equal(result.accounts.find(item => item.label === "Legacy").reason, "UNSUPPORTED_ID");
  }
});

test("three live turns, private request during login, lost receipt and verified switch back", async t => {
  let resume;
  const bridge = fixture(t, directory(t), {active:true, sharedThread:threadB,
    holdSwitch:new Promise(resolve=>{resume=resolve;})});
  const other = fixture(t, directory(t));
  const third = randomUUID();
  const ids = [threadA, threadB, third].map(threadId=>({threadId,turnId:randomUUID()}));
  const status = async () => (await bridge.call("remote/status")).result;
  const old = await status();
  for (const {threadId,turnId} of ids) bridge.controller.desktopOutput({
    method:"turn/started",params:{threadId,turn:{id:turnId,status:"inProgress"}}});
  async function start(epoch) {
    const list=(await bridge.call("remote/account/list",{},epoch)).result;
    const requestId=randomUUID();
    const result=await bridge.call("remote/account/switch",{requestId,allowRunning:true,
      expectedAccountId:list.currentId, accountId:list.accounts.find(row=>!row.current).id},epoch);
    assert.equal(result.result.state,"pending");
    return requestId;
  }
  const first=await start(old.epoch);
  await waitFor(()=>bridge.calls.some(f=>f.method==="accountSession/switch"));
  bridge.controller.desktopOutput({id:123,method:"item/commandExecution/requestApproval",
    params:{...ids[0],command:"private-370"}});
  resume();
  // Deliberately ignore the first receipt. The new epoch, not the response, is authoritative.
  const next=await waitFor(async()=>{const s=await status();return s.epoch!==old.epoch && s;});
  assert.notEqual(next.accountScope,old.accountScope);
  const pending=async epoch=>(await bridge.call("remote/pending/list",{},epoch)).result?.data;
  await waitFor(async()=>Array.isArray(await pending(next.epoch)));
  assert.deepEqual(await pending(next.epoch),[]);
  for (const [index,params] of ids.entries()) {
    if(index===0) continue;
    bridge.controller.desktopOutput({method:"turn/completed",params:{threadId:params.threadId,
      turn:{id:params.turnId,status:index===1?"completed":"interrupted"}}});
  }
  await waitFor(()=>bridge.deliveries.some(f=>f.method==="turn/completed" && f.params.threadId===threadB));
  const delivered = bridge.deliveries.filter(f=>f.epoch===next.epoch);
  assert.equal(delivered.filter(f=>f.method==="turn/completed").length,1);
  assert.ok(!JSON.stringify(delivered).includes("private-370"));
  assert.equal((await other.call("remote/account/switch/status",{requestId:first})).result.state,"unknown");
  const back=await start(next.epoch);
  await waitFor(async()=> (await bridge.call("remote/account/switch/status",{requestId:back})).result.state==="succeeded");
  const returned=await status();
  assert.equal(returned.accountScope,old.accountScope);
  const req=await waitFor(async()=> (await pending(returned.epoch))?.[0]);
  assert.equal(req.params.command,"private-370");
  bridge.controller.desktopInput({id:123,result:{decision:"decline"}});
  assert.deepEqual(await pending(returned.epoch),[]);
  assert.equal(bridge.calls.filter(f=>f.method==="accountSession/switch").length,2);
  assert.equal(bridge.calls.filter(f=>f.method==="turn/interrupt" || f.method==="turn/start").length,0);
});

test("paired local history survives a switch, cold lookup, reconnect and restart without carrying approval rights", async (t) => {
  const dir = directory(t);
  writeFileSync(join(dir, "local-history.enabled"), "paired-local-history-v1\n");
  const archivedThread = randomUUID();
  const bridge = fixture(t, dir, { archivedThread, wrappedSearch: true });
  const before = (await bridge.call("remote/status")).result;
  const first = (await bridge.call("remote/sidebar/get", {}, before.epoch)).result;
  assert.ok(JSON.stringify(first).includes(threadB));
  assert.equal(before.features.localThreadHistory, true);
  assert.equal((await bridge.call("remote/account/list", {}, before.epoch)).result.localThreadHistory, true);
  assert.deepEqual(bridge.calls.find(f => f.method === "thread/list").params.modelProviders, []);
  const list = (await bridge.call("remote/account/list", {}, before.epoch)).result;
  const requestId = randomUUID();
  const target = list.accounts.find(item => !item.current).id;
  const start = await bridge.call("remote/account/switch", { requestId, accountId: target,
    expectedAccountId: list.currentId }, before.epoch);
  assert.equal(start.result.state, "pending");
  await waitFor(async () => (await bridge.call("remote/account/switch/status", { requestId })).result.state === "succeeded");
  const after = (await bridge.call("remote/status")).result;
  assert.equal(after.accountScope, target);
  assert.notEqual(after.epoch, before.epoch);
  const call = (method, params = {}) => bridge.call(method, params, after.epoch);
  const send = { threadId: threadA, input: [{ type: "text", text: "fixture" }] };
  assert.equal((await bridge.call("turn/start", send, before.epoch)).code, "OPERATION_SCOPE_CHANGED");
  assert.equal((await call("thread/items/list", { threadId: threadA })).ok, true);
  assert.equal((await call("thread/read", { threadId: archivedThread })).ok, true);
  assert.equal((await call("thread/read", { threadId: attachedThread })).code, "ACCOUNT_THREAD_UNAVAILABLE");
  assert.equal((await call("thread/read", { threadId: randomUUID() })).code, "ACCOUNT_THREAD_UNAVAILABLE");
  assert.deepEqual((await call("thread/list", { archived: true })).result.data.map(r => r.id), [archivedThread]);
  assert.deepEqual((await call("thread/search", { searchTerm: "test" })).result.data.map(r => r.thread.id), [threadA, threadB]);
  assert.ok(!Object.hasOwn(bridge.calls.find(f => f.method === "thread/search").params, "modelProviders"));
  bridge.controller.peerChanged(false);
  bridge.controller.peerChanged(true);
  const sidebar = JSON.stringify((await call("remote/sidebar/get")).result);
  assert.ok(sidebar.includes(threadA) && sidebar.includes(threadB) && !sidebar.includes(attachedThread));
  assert.equal((await call("thread/revert", { threadId: threadA, beforeTurnId: randomUUID() })).code, "ACCOUNT_THREAD_UNAVAILABLE");
  assert.equal((await call("thread/resume", { threadId: threadA })).ok, true);
  const turn = (await call("turn/start", send)).result.turn;
  assert.equal(bridge.calls.filter(frame => frame.method === "turn/start").length, 1);
  const approval = (id, threadId, turnId) => bridge.controller.desktopOutput({ method: "item/commandExecution/requestApproval",
    id, params: { threadId, turnId, command: "fixture-" + id } });
  approval(41, threadA, randomUUID());
  approval(42, threadA, turn.id);
  approval(43, threadB, randomUUID());
  bridge.controller.desktopOutput({ method: "item/agentMessage/delta",
    params: { threadId: threadA, turnId: turn.id, itemId: "stream", delta: "continued" } });
  await waitFor(() => bridge.deliveries.some(f => f.params?.delta === "continued"));
  const pending = (await call("remote/pending/list")).result.data;
  assert.deepEqual(pending.map(r => r.params.command).sort(), ["fixture-42", "fixture-43"]);
  assert.ok(!JSON.stringify((await call("remote/sync", { after: 0 })).result).includes("fixture-41"));
  bridge.controller.close();
  const restarted = fixture(t, dir, { initial: "b" });
  const status = (await restarted.call("remote/status")).result;
  assert.equal(status.accountScope, target);
  assert.equal((await restarted.call("thread/read", { threadId: threadA }, status.epoch)).ok, true);
  assert.deepEqual((await restarted.call("remote/pending/list", {}, status.epoch)).result.data, []);
  restarted.controller.close();
  unlinkSync(join(dir, "local-history.enabled"));
  const isolated = fixture(t, dir, { initial: "b" });
  const isolatedStatus = (await isolated.call("remote/status")).result;
  assert.equal((await isolated.call("thread/read", { threadId: threadA }, isolatedStatus.epoch)).code, "ACCOUNT_THREAD_UNAVAILABLE");
});

test("another PC, a malformed local grant or signed-out Codex cannot widen history from the phone", async (t) => {
  for (const [flag, signedOut] of [[null, false], ["true", false], ["paired-local-history-v1", true]]) {
    const dir = directory(t);
    if (flag) writeFileSync(join(dir, "local-history.enabled"), flag);
    const bridge = fixture(t, dir, { signedOut });
    const status = (await bridge.call("remote/status")).result;
    assert.equal(status.features.localThreadHistory, undefined);
    const query = await bridge.call("thread/list", { currentAccountOnly: false }, status.epoch);
    if (signedOut) assert.equal(query.ok, false);
    assert.ok(!JSON.stringify(query).includes(threadB));
    assert.equal((await bridge.call("thread/read", { threadId: threadB }, status.epoch)).code, "ACCOUNT_THREAD_UNAVAILABLE");
    assert.ok(bridge.calls.filter(f => f.method === "thread/list").every(f => f.params.currentAccountOnly === true));
  }
});

test("during an active switch a shared thread keeps its stream but its approval stays with the original owner", async t => {
  const dir = directory(t);
  writeFileSync(join(dir, "local-history.enabled"), "paired-local-history-v1");
  const bridge = fixture(t, dir, { sharedThread: threadA, active: true });
  const status = async () => (await bridge.call("remote/status")).result;
  async function switchToOther() {
    const { epoch } = await status();
    const list = (await bridge.call("remote/account/list", {}, epoch)).result;
    const requestId = randomUUID();
    await bridge.call("remote/account/switch", { requestId, allowRunning: true,
      expectedAccountId: list.currentId, accountId: list.accounts.find(item => !item.current).id }, epoch);
    await waitFor(async () => (await bridge.call("remote/account/switch/status", { requestId })).result.state === "succeeded");
    return status();
  }
  const original = await status();
  const turnId = randomUUID();
  const params = { threadId: threadA, turnId };
  bridge.controller.desktopOutput({ method: "turn/started", params: { threadId: threadA, turn: { id: turnId } } });
  const other = await switchToOther();
  assert.notEqual(other.epoch, original.epoch);
  bridge.controller.desktopOutput({ method: "item/tool/requestUserInput", id: 797, params: { ...params, questions: [] } });
  bridge.controller.desktopOutput({ method: "item/agentMessage/delta", params: { ...params, itemId: "msg", delta: "still live" } });
  await waitFor(() => bridge.deliveries.some(f => f.epoch === other.epoch && f.params?.delta === "still live"));
  assert.deepEqual((await bridge.call("remote/pending/list", {}, other.epoch)).result.data, []);
  const back = await switchToOther();
  assert.equal(back.accountScope, original.accountScope);
  await waitFor(async () => (await bridge.call("remote/pending/list", {}, back.epoch)).result.data[0]?.params.turnId === turnId);
  assert.ok(!bridge.calls.some(f => f.method === "turn/start" || f.method === "turn/interrupt"));
});

test("provider-only authentication retains its original restricted catalog", async t => {
  const dir = directory(t);
  writeFileSync(join(dir, "local-history.enabled"), "paired-local-history-v1");
  const bridge = fixture(t, dir, { authType: "apiKey" });
  const status = (await bridge.call("remote/status")).result;
  assert.equal(status.features.localThreadHistory, undefined);
  assert.equal((await bridge.call("thread/read", { threadId: threadA }, status.epoch)).ok, true);
  assert.equal((await bridge.call("thread/read", { threadId: threadB }, status.epoch)).code, "ACCOUNT_THREAD_UNAVAILABLE");
});

test("full local access keeps the same live controls and queue after switching and reconnecting", async t => {
  const dir = directory(t);
  writeFileSync(join(dir, "local-history.enabled"), "paired-local-control-v2");
  const bridge = fixture(t, dir, { active: true });
  const before = (await bridge.call("remote/status")).result;
  const turnId = randomUUID();
  const threadId = threadA;
  bridge.controller.desktopOutput({ method: "turn/started", params: { threadId, turn: { id: turnId } } });
  const list = (await bridge.call("remote/account/list", {}, before.epoch)).result;
  const requestId = randomUUID();
  const target = list.accounts.find(item => !item.current).id;
  await bridge.call("remote/account/switch", { requestId, accountId: target, allowRunning: true,
    expectedAccountId: list.currentId }, before.epoch);
  await waitFor(async () => (await bridge.call("remote/account/switch/status", { requestId })).result.state === "succeeded");
  const after = (await bridge.call("remote/status")).result;
  assert.equal(after.accountScope, target);
  const input = [{ type: "text", text: "fixture" }];
  const steer = { threadId, expectedTurnId: turnId, input };
  assert.equal((await bridge.call("turn/steer", steer, before.epoch)).code, "OPERATION_SCOPE_CHANGED");
  const id = randomUUID();
  const result = await bridge.call("turn/steer", steer, after.epoch, id);
  assert.equal(result.ok, true, result.error);
  assert.equal(after.features.localThreadControl, true);
  assert.equal((await bridge.call("remote/account/list", {}, after.epoch)).result.localThreadControl, true);
  bridge.controller.peerChanged(false);
  bridge.controller.peerChanged(true);
  assert.equal((await bridge.call("turn/steer", steer, after.epoch, id)).ok, true);
  const steers = bridge.calls.filter(c => c.method === "turn/steer");
  assert.equal(steers.length, 1);
  assert.equal(steers[0].params.expectedTurnId, turnId);
  assert.equal(steers[0].params.clientUserMessageId, id);
  const queuedSubmissionId = randomUUID();
  for (const [method, args] of [
    ["remote/queue", { text: "queued" }], ["thread/queue/add", { input }],
    ["thread/queue/update", { queuedSubmissionId, input }],
    ["thread/queue/reorder", { queuedSubmissionIds: [queuedSubmissionId] }],
    ["thread/queue/delete", { queuedSubmissionId }], ["turn/interrupt", { turnId }],
    ["thread/name/set", { name: "fixture" }], ["thread/archive", {}], ["thread/unarchive", {}],
    ["thread/queue/start", { queuedSubmissionId }], ["thread/revert", { beforeTurnId: turnId }],
  ]) {
    const reply = await bridge.call(method, { threadId, ...args }, after.epoch);
    assert.equal(reply.ok, true, method + " " + reply.error);
    assert.equal(bridge.calls.at(-1).params.threadId, threadA);
  }
  assert.equal(bridge.calls.filter(c => c.method === "thread/queue/add").length, 2);
  assert.equal(bridge.calls.find(c => c.method === "turn/interrupt").params.turnId, turnId);
  assert.ok(!bridge.calls.some(c => c.method === "turn/start"));
  assert.equal((await bridge.call("turn/steer", { ...steer, threadId: attachedThread }, after.epoch)).code, "ACCOUNT_THREAD_UNAVAILABLE");
  assert.equal((await bridge.call("remote/permissions/set", { threadId, mode: "full" }, after.epoch)).ok, false);
  bridge.controller.close();
  const reopened = fixture(t, dir, { initial: "b", active: true });
  const status = (await reopened.call("remote/status")).result;
  assert.equal((await reopened.call("turn/steer", steer, status.epoch)).ok, true);
});

test("full control reissues live approvals and questions with fresh IDs, never auto-answers", async t => {
  const dir = directory(t);
  writeFileSync(join(dir, "local-history.enabled"), "paired-local-control-v2");
  let release;
  const bridge = fixture(t, dir, { active: true, holdSwitch: new Promise(resolve => { release = resolve; }) });
  const before = (await bridge.call("remote/status")).result;
  const threadId = threadA, turnId = randomUUID();
  bridge.controller.desktopOutput({ method: "turn/started", params: { threadId, turn: { id: turnId } } });
  const list = (await bridge.call("remote/account/list", {}, before.epoch)).result;
  const requestId = randomUUID();
  await bridge.call("remote/account/switch", { requestId, allowRunning: true,
    expectedAccountId: list.currentId, accountId: list.accounts.find(a => !a.current).id }, before.epoch);
  await waitFor(() => bridge.calls.some(f => f.method === "accountSession/switch"));
  bridge.controller.desktopOutput({ id: 812, method: "item/commandExecution/requestApproval",
    params: { threadId, turnId, availableDecisions: ["accept", "decline"] } });
  assert.equal((await bridge.call("remote/queue", { threadId, text: "blocked" }, before.epoch)).code, "ACCOUNT_BUSY");
  release();
  await waitFor(async () => (await bridge.call("remote/account/switch/status", { requestId })).result.state === "succeeded");
  const { epoch } = (await bridge.call("remote/status")).result;
  bridge.controller.desktopOutput({ id: 813, method: "item/tool/requestUserInput",
    params: { threadId, turnId, questions: [{ id: "choice" }] } });
  const pending = await waitFor(async () => {
    const items = (await bridge.call("remote/pending/list", {}, epoch)).result.data;
    return items.length === 2 && items;
  });
  const command = pending.find(item => item.method.endsWith("requestApproval"));
  const question = pending.find(item => item.method.endsWith("requestUserInput"));
  const answer = { requestId: command.requestId, decision: "decline" };
  assert.equal((await bridge.call("remote/pending/respond", answer, before.epoch)).code, "OPERATION_SCOPE_CHANGED");
  assert.equal((await bridge.call("remote/pending/respond", { ...answer, decision: "acceptForSession" }, epoch)).ok, false);
  assert.ok(!bridge.calls.some(c => c.id === 812 || c.id === 813));
  assert.equal((await bridge.call("remote/pending/respond", answer, epoch)).ok, true);
  assert.equal((await bridge.call("remote/pending/respond", answer, epoch)).ok, false);
  assert.equal((await bridge.call("remote/pending/respond", { requestId: question.requestId,
    answers: { choice: { answers: ["test"] } } }, epoch)).ok, true);
  assert.equal(bridge.calls.filter(c => c.id === 812).length, 1);
  assert.equal(bridge.calls.find(c => c.id === 812).result.decision, "decline");
  assert.equal(bridge.calls.filter(c => c.id === 813).length, 1);
});
