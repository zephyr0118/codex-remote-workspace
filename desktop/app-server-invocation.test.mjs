import test from "node:test";
import assert from "node:assert/strict";
import { isAppServerRpc } from "./app-server-invocation.mjs";

test("only stdio servers and stdio proxies enter the desktop bridge", () => {
  assert.equal(isAppServerRpc(["app-server", "--analytics-default-enabled", "-c", "a=b", "--plugin-mcp-launch-cwd", "p", "m", "C:/one two", "--mcp-launch-cwd", "server", "C:/root", "C:/cwd"]), true);
  assert.equal(isAppServerRpc(["app-server", "--analytics-default-enabled", "-c", "a=b", "--plugin-mcp-launch-cwd", "p", "m", "C:/one two", "--mcp-launch-cwd", "server", "C:/root", "C:/cwd", "daemon", "stop"]), false);
  assert.equal(isAppServerRpc(["app-server"]), true);
  assert.equal(isAppServerRpc(["app-server", "--listen", "stdio://"]), true);
  assert.equal(isAppServerRpc(["app-server", "proxy", "--sock", "C:/temp/control.sock"]), true);
  assert.equal(isAppServerRpc(["app-server", "--code-mode-host", "ws://127.0.0.1:8999"]), true);
  assert.equal(isAppServerRpc(["app-server", "-c", "sandbox_mode=\"read-only\"", "daemon", "stop"]), false);
  assert.equal(isAppServerRpc(["app-server", "daemon", "restart"]), false);
  assert.equal(isAppServerRpc(["app-server", "generate-json-schema", "--out", "C:/temp/schema"]), false);
  assert.equal(isAppServerRpc(["app-server", "--listen=unix://C:/temp/codex.sock"]), false);
  assert.equal(isAppServerRpc(["app-server", "--print-startup-config"]), false);
  assert.equal(isAppServerRpc(["app-server", "proxy", "--help"]), false);
  assert.equal(isAppServerRpc(["--version"]), false);
});
