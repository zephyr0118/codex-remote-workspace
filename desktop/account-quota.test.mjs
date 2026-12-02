import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import test from "node:test";
import { createAccountSwitch } from "./account-switch.mjs";

test("queries all Cockpit accounts and uses the current account's Cockpit quota when Codex returns no windows", async (t) => {
  const accounts = Array.from({ length: 7 }, (_, i) => {
    const email = `account${i}@example.test`;
    const workspaceId = `workspace-${i}`;
    const sourceId = "codex_" + createHash("md5").update(email + "|" + workspaceId).digest("hex");
    return { email, workspaceId, sourceId, label: `Account ${i}` };
  });
  const queried = new Set();
  let inFlight = 0;
  let peak = 0;
  const bridge = createAccountSwitch({
    provider: {
      async list() { return { accounts }; },
      async quota(sourceId) {
        queried.add(sourceId);
        peak = Math.max(peak, ++inFlight);
        await new Promise((resolve) => setImmediate(resolve));
        inFlight--;
        return { status: "available", primary: { usedPercent: 15 } };
      },
    },
    async rpc(method) {
      if (method === "account/read") return { userId: "current", account: { type: "chatgpt", email: accounts[0].email },
        workspaceRouting: { chatgptAccountId: accounts[0].workspaceId } };
      if (method === "accountSession/list") return { sessions: [] };
      if (method === "account/rateLimits/read") return { rateLimits: {}, ordinaryUsageAllowed: false };
      throw new Error("unexpected call");
    },
  });
  t.after(() => bridge.close());
  const result = await bridge.list();
  assert.equal(queried.size, 7);
  assert.equal(peak, 4);
  assert.equal(result.accounts.length, 7);
  assert.ok(result.accounts.every((entry) => entry.quota.windows[0].usedPercent === 15));
  assert.equal(result.accounts.find((entry) => entry.current).quota.ordinaryUsageAllowed, false);
});
