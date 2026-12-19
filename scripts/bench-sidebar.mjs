import assert from "node:assert/strict";
import { projectSidebar, sidebarResponse } from "../desktop/sidebar.mjs";

const metadata = { preferences: { global: {}, owner: {}, expanded: {}, complete: true },
  placement: { threads: [], complete: true } };
const catalog = {
  complete: true, sections: [],
  projects: Array.from({ length: 100 }, (_, i) => ({ id: "p" + i, name: "项目 " + i })),
  threads: Array.from({ length: 10000 }, (_, i) => ({
    id: "00000000-0000-4000-8000-" + String(i).padStart(12, "0"), name: "会话 " + i,
    projectId: "p" + (i % 100), updatedAt: i + 1, status: { type: "idle", activeFlags: [] },
  })),
};
const old = projectSidebar(catalog, metadata);
catalog.threads[503].status = { type: "active", activeFlags: ["waitingOnApproval"] };
const next = projectSidebar(catalog, metadata);
const bytes = value => Buffer.byteLength(JSON.stringify(value));
const run = () => sidebarResponse(next, old.revision, old);
const result = run();
assert.equal(result.patches.length, 1);
assert.equal(result.patches[0].nodes.length, 1);
assert.deepEqual(result.patches[0].nodes[0].status, catalog.threads[503].status);
for (let i = 0; i < 8; i++) run();
const ms = Array.from({ length: 41 }, () => {
  const start = performance.now();
  const patch = run();
  const time = performance.now() - start;
  assert.deepEqual(patch, result);
  return time;
}).sort((a,b) => a-b);
console.log(JSON.stringify({node:process.version, threads: catalog.threads.length, full:bytes(next),
  delta:bytes(result), median:ms[20], p95:ms[38], ms }));
