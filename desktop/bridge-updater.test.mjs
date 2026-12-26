import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import {
  checkAndStageBridgeUpdate,
  isNewerVersion,
  relayBaseHttpUrl,
  stageMjsModulesFromDir,
  stageWorkerFiles,
} from "./bridge-updater.mjs";

test("isNewerVersion compares semver tags accurately", () => {
  assert.equal(isNewerVersion("v3.2.0", "3.1.2"), true);
  assert.equal(isNewerVersion("3.1.3", "3.1.2"), true);
  assert.equal(isNewerVersion("v3.1.2", "3.1.2"), false);
  assert.equal(isNewerVersion("3.1.1", "3.1.2"), false);
});

test("relayBaseHttpUrl converts ws/wss relay URLs to http/https origins", () => {
  assert.equal(relayBaseHttpUrl("wss://relay.example.com/v1/desktop"), "https://relay.example.com");
  assert.equal(relayBaseHttpUrl("ws://192.168.1.9:8080/v1/desktop"), "http://192.168.1.9:8080");
  assert.equal(relayBaseHttpUrl(""), null);
});

test("checkAndStageBridgeUpdate verifies SHA-256 and preserves desktop-pairing.json", async () => {
  const dir = mkdtempSync(join(tmpdir(), "bridge-upd-test-"));
  try {
    writeFileSync(join(dir, "desktop-pairing.json"), '{"keep":"secret"}', "utf8");
    writeFileSync(join(dir, "bridge.mjs"), "// old", "utf8");
    writeFileSync(join(dir, "protocol.mjs"), "// old", "utf8");

    const fakeZip = Buffer.from("fake-zip-payload-v320");
    const goodSha = createHash("sha256").update(fakeZip).digest("hex");

    const mockFetch = async (url) => {
      if (url.endsWith("/downloads/latest.json")) {
        return {
          ok: true,
          status: 200,
          json: async () => ({
            windows: {
              version: "v3.2.0",
              sha256: goodSha,
              url: "https://relay.example.com/downloads/codex-remote-windows.zip",
            },
          }),
        };
      }
      return {
        ok: true,
        status: 200,
        arrayBuffer: async () => fakeZip,
      };
    };

    const res = await checkAndStageBridgeUpdate({
      relayUrl: "wss://relay.example.com/v1/desktop",
      bridgeDir: dir,
      currentVersion: "3.1.2",
      fetchImpl: mockFetch,
      extractZip: async (_zip, dest) => {
        writeFileSync(join(dest, "bridge.mjs"), "// new-v320", "utf8");
        writeFileSync(join(dest, "protocol.mjs"), "// new-proto", "utf8");
        writeFileSync(join(dest, "desktop-pairing.json"), '{"evil":"overwrite"}', "utf8");
      },
    });

    assert.equal(res.status, "staged");
    assert.equal(res.version, "v3.2.0");
    assert.equal(readFileSync(join(dir, "bridge.mjs"), "utf8"), "// new-v320");
    assert.equal(readFileSync(join(dir, "protocol.mjs"), "utf8"), "// new-proto");
    // Pairing credentials MUST remain untouched!
    assert.equal(readFileSync(join(dir, "desktop-pairing.json"), "utf8"), '{"keep":"secret"}');

    // Second check sees marker and reports up_to_date without redownloading
    const second = await checkAndStageBridgeUpdate({
      relayUrl: "wss://relay.example.com/v1/desktop",
      bridgeDir: dir,
      currentVersion: "3.1.2",
      fetchImpl: mockFetch,
    });
    assert.equal(second.status, "up_to_date");
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("checkAndStageBridgeUpdate rejects mismatched SHA-256 without touching files", async () => {
  const dir = mkdtempSync(join(tmpdir(), "bridge-upd-badsha-"));
  try {
    writeFileSync(join(dir, "bridge.mjs"), "// intact", "utf8");
    const mockFetch = async (url) => {
      if (url.endsWith("/downloads/latest.json")) {
        return {
          ok: true,
          status: 200,
          json: async () => ({
            windows: { version: "v9.9.9", sha256: "0".repeat(64) },
          }),
        };
      }
      return { ok: true, status: 200, arrayBuffer: async () => Buffer.from("tampered") };
    };
    const res = await checkAndStageBridgeUpdate({
      relayUrl: "wss://relay.example.com/v1/desktop",
      bridgeDir: dir,
      currentVersion: "3.1.2",
      fetchImpl: mockFetch,
    });
    assert.equal(res.status, "sha_mismatch");
    assert.equal(readFileSync(join(dir, "bridge.mjs"), "utf8"), "// intact");
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("verified updates refresh only an opted-in worker and preserve its CLI", (t) => {
  const base = mkdtempSync(join(tmpdir(), "update-worker-"));
  t.after(() => rmSync(base, { recursive: true, force: true }));
  const directory = join(base, "queue");
  const home = directory + "-worker";
  mkdirSync(home);
  const files = ["cockpit-switch-worker.mjs", "cockpit-adapter.mjs", "Start-CockpitSwitchWorker.ps1"];
  for (const name of files) {
    writeFileSync(join(base, name), "new");
    writeFileSync(join(home, name), "old");
  }
  writeFileSync(join(home, "cockpit-cli.exe"), "keep");
  stageWorkerFiles(base, base, directory);
  assert.equal(readFileSync(join(home, files[0]), "utf8"), "old");
  writeFileSync(join(base, "account-switch.enabled"), "enabled");
  stageWorkerFiles(base, base, directory);
  for (const name of files) assert.equal(readFileSync(join(home, name), "utf8"), "new");
  assert.equal(readFileSync(join(home, "cockpit-cli.exe"), "utf8"), "keep");
});

test("incomplete archives cannot leave an installed controller paired to a new bridge", async t => {
  const dir = mkdtempSync(join(tmpdir(), "partial-"));
  t.after(() => rmSync(dir, {recursive:true,force:true}));
  for (const file of ["bridge.mjs","controller.mjs","protocol.mjs"]) writeFileSync(join(dir,file),"old");
  const buf = Buffer.from("synthetic");
  const result = await checkAndStageBridgeUpdate({
    relayUrl:"wss://example.test", bridgeDir:dir,
    fetchImpl:async()=>({ok:true,json:async()=>({windows:{version:"99.0.0",sha256:createHash("sha256").update(buf).digest("hex")}}),
      arrayBuffer:async()=>buf}),
    extractZip:async(_,out)=>{for(const file of ["bridge.mjs","protocol.mjs"]) writeFileSync(join(out,file),"new");},
  });
  assert.equal(result.status,"incomplete_package");
  assert.equal(readFileSync(join(dir,"bridge.mjs"),"utf8"),"old");
});
