import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import test from "node:test";
import { execute } from "./operations.mjs";

const model = "gpt-6.3-astra";
const threadId = randomUUID();
const input = [{ type: "text", text: "fixture" }];
const row = (model, ...levels) => ({ model, supportedReasoningEfforts: levels.map(reasoningEffort => ({ reasoningEffort })) });

function fixture(catalog) {
  const calls = [];
  const rpc = async (method, params) => {
    calls.push({ method, params });
    if (method === "model/list") return catalog(params);
    if (method === "thread/read") return { thread: { status: { type: "notLoaded" } } };
    if (method === "thread/resume") return {};
    assert.equal(method, "turn/start");
    return params;
  };
  return { calls, start: (effort, options = {}) => execute("turn/start", {
    model, threadId, input, effort, serviceTier: "default", ...options,
  }, randomUUID(), rpc) };
}

test("persistent, ultra and future advertised efforts reach Codex unchanged", async () => {
  for (const level of ["persistent", "ultra", "future-v2"]) {
    const { start, calls } = fixture(({ cursor }) => cursor ?
      { data: [row(model, level)] } : { data: [row("other", "low")], nextCursor: "second" });
    const result = await start(level);
    assert.equal(result.effort, level);
    assert.equal(result.model, model);
    assert.equal(result.serviceTier, "default");
    assert.equal(calls.filter(c => c.method === "turn/start").length, 1);
    assert.equal(calls.filter(c => c.method === "model/list").length, 2);
  }
});

test("unsupported or stale levels cannot resume a thread, silently downgrade or send", async () => {
  for (const catalog of [
    () => ({ data: [row("another", "persistent"), row(model, "ultra")] }),
    () => ({ data: [{ ...row(model, "persistent"), hidden: true }] }),
    () => ({ data: [], nextCursor: "repeat" }),
    () => { throw new Error("catalog offline"); },
  ]) {
    const { start, calls } = fixture(catalog);
    await assert.rejects(start("persistent"), /推理档位/u);
    assert.ok(calls.length <= 3);
    assert.ok(calls.every(c => ["model/list", "thread/read"].includes(c.method)));
  }
});

test("legacy settings avoid catalog reads and malformed values fail before native calls", async () => {
  const { start, calls } = fixture(() => assert.fail("unexpected catalog read"));
  for (const level of [null, "", 1, {}, "x".repeat(301), "per\nsistent"]) {
    await assert.rejects(start(level), /参数无效/u);
  }
  assert.equal(calls.length, 0);
  for (const level of [undefined, "none", "minimal", "low", "medium", "high", "xhigh", "max"]) {
    assert.equal((await start(level)).effort, level);
  }
  assert.ok(calls.every(c => c.method !== "model/list"));
});
