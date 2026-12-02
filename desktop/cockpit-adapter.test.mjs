import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { createCockpitAdapter, matchesCockpitAccount, runCockpitCommand } from "./cockpit-adapter.mjs";

const accountId = "codex_test";
const output = (data) => ({ code: 0, stdout: JSON.stringify(data), stderr: "" });

test("lists only selected Cockpit metadata through fixed Codex automation commands", async () => {
  const calls = [];
  const adapter = createCockpitAdapter({
    executable: process.execPath,
    run: async (_, args) => {
      calls.push(args);
      return output([{ id: accountId, email: "alpha@example.test", plan: "Plus",
        password: "ignored test marker", accessToken: "ignored test marker" },
      { id: accountId, name: "duplicate" }, { id: "../bad", email: "beta@example.test" }]);
    },
  });
  assert.deepEqual(await adapter.list(), {
    accounts: [{ sourceId: accountId, label: "a***@example.test", email: "alpha@example.test", plan: "Plus", available: true }],
  });
  assert.deepEqual(calls, [["account", "list", "codex", "--json"]]);
});

test("corroborates canonical account records with workspace identity", () => {
  const seed = "alpha@example.test|workspace-1";
  const id = `codex_${createHash("md5").update(seed).digest("hex")}`;
  assert.equal(matchesCockpitAccount(id, " alpha@example.test ", "workspace-1"), true);
  assert.equal(matchesCockpitAccount(id, "alpha@example.test", undefined), false);
  assert.equal(matchesCockpitAccount(id, "alpha@example.test", "workspace-2"), false);
  assert.equal(matchesCockpitAccount(id, "alpha@example.test", "workspace-1", "org-1"), false);
});

test("only accepts a completed Cockpit summary index with a unique selected mailbox", async (t) => {
  const { DatabaseSync } = await import("node:sqlite");
  const root = mkdtempSync(join(tmpdir(), "codex-cockpit-test-"));
  const db = new DatabaseSync(join(root, "codex_accounts.sqlite"));
  t.after(() => { db.close(); rmSync(root, { recursive: true }); });
  const adapter = createCockpitAdapter({ env: { COCKPIT_TOOLS_DATA_DIR: root } });
  db.exec("CREATE TABLE summaries(source, account_id, email); CREATE TABLE account_index_state(singleton, state)");
  const sourceId = "codex_" + "f".repeat(32);
  const email = "person@example.test";
  const setState = db.prepare("INSERT OR REPLACE INTO account_index_state(rowid, singleton, state) VALUES (1, 1, ?)");
  const addAccount = db.prepare("INSERT INTO summaries VALUES (?, ?, ?)");
  addAccount.run(0, sourceId, email);
  addAccount.run(1, "retired-source", email);
  setState.run(JSON.stringify({ source: 0, current_id: sourceId, complete: false }));
  assert.equal(await adapter.selectedAccount(), undefined);
  setState.run(JSON.stringify({ source: 0, current_id: sourceId, complete: true }));
  assert.deepEqual(await adapter.selectedAccount(), { sourceId, email });
  addAccount.run(0, "second-record", email.toUpperCase());
  assert.equal(await adapter.selectedAccount(), undefined);
});

test("normalizes only validated quota windows and passes refresh through the CLI", async () => {
  let called;
  const adapter = createCockpitAdapter({
    executable: process.execPath,
    run: async (_, args) => {
      called = args;
      return output({ platform: "codex", accountId, quota: { status: "available", updatedAt: 12,
        data: { hourly: { remainingPercent: 33, resetAt: 15, windowMinutes: 300 },
          weekly: { remainingPercent: 101 }, providerUsage: { extra: "discarded" } } } });
    },
  });
  assert.deepEqual(await adapter.quota(accountId, { refresh: true }), { status: "available", updatedAt: 12,
    primary: { usedPercent: 67, resetAt: 15, windowMinutes: 300 }, secondary: undefined });
  assert.deepEqual(called, ["account", "quota", "codex", accountId, "--refresh", "--json"]);
  await assert.rejects(adapter.quota("--help"), { code: "COCKPIT_ACCOUNT_MISSING" });
});

test("serializes local mutation and treats applied credentials as a restart requirement", async () => {
  let deliver;
  const adapter = createCockpitAdapter({
    executable: process.execPath,
    run: (_, args) => {
      assert.deepEqual(args, ["account", "switch", "codex", accountId, "--json"]);
      return new Promise((resolve) => { deliver = resolve; });
    },
  });
  const action = adapter.switchAccount(accountId);
  await assert.rejects(adapter.switchAccount(accountId), { code: "COCKPIT_BUSY" });
  deliver(output({ platform: "codex", accountId, effect: "client_credentials_applied",
    warnings: ["credential_refresh_failed", "ignore untrusted text"] }));
  assert.deepEqual(await action, { applied: true, requiresRestart: true, warnings: ["credential_refresh_failed"] });
});

test("rejects dead or mismatched automation without exposing child output or repeating uncertain writes", async () => {
  let attempts = 0;
  const adapter = createCockpitAdapter({
    executable: process.execPath,
    run: async () => {
      attempts++;
      return { reason: "timeout", stderr: "private provider text" };
    },
  });
  await assert.rejects(adapter.switchAccount(accountId), (error) =>
    error.code === "COCKPIT_SWITCH_UNCERTAIN" && !error.message.includes("private provider text"));
  assert.equal(attempts, 1);
  const missing = createCockpitAdapter({ executable: "relative-cli" });
  await assert.rejects(missing.list(), { code: "COCKPIT_CLI_UNAVAILABLE" });
  const incompatible = createCockpitAdapter({ executable: process.execPath, run: async () =>
    ({ code: 1, stderr: "Error: version_mismatch: private provider text" }) });
  await assert.rejects(incompatible.list(), { code: "COCKPIT_VERSION" });
});

test("bounds actual process time and stdout size", async () => {
  const overrun = await runCockpitCommand(process.execPath, ["-e", "process.stdout.write('x'.repeat(10000))"],
    { timeoutMs: 5_000, outputLimit: 100 });
  assert.deepEqual(overrun, { reason: "oversized" });
  const timeout = await runCockpitCommand(process.execPath, ["-e", "setTimeout(() => {}, 5000)"],
    { timeoutMs: 25 });
  assert.deepEqual(timeout, { reason: "timeout" });
});
