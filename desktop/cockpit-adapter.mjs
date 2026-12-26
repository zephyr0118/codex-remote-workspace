import { spawn } from "node:child_process";
import { createHash } from "node:crypto";
import { lstatSync, readFileSync, statSync } from "node:fs";
import { homedir } from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const accountIdPattern = /^[A-Za-z0-9][A-Za-z0-9._@+-]{0,159}$/u;
const resultStatuses = new Set(["available", "stale", "failed", "unavailable"]);
const warningCodes = new Set(["client_launch_failed", "credential_refresh_failed", "client_sync_warning"]);
const failureCodes = {
  version_mismatch: ["COCKPIT_VERSION", "Cockpit 自动化接口版本不兼容。"],
  unauthorized: ["COCKPIT_UNAVAILABLE", "Cockpit 本机自动化连接不可用。"],
  host_unavailable: ["COCKPIT_UNAVAILABLE", "请先在这台电脑启动 Cockpit Tools。"],
  account_not_found: ["COCKPIT_ACCOUNT_MISSING", "Cockpit 中已找不到此账号。"],
  invalid_account_id: ["COCKPIT_ACCOUNT_MISSING", "Cockpit 账号标识无效。"],
  switch_busy: ["COCKPIT_BUSY", "Cockpit 正在处理另一次切换。"],
  quota_rate_limited: ["COCKPIT_RATE_LIMIT", "额度请求过于频繁。"],
  quota_unsupported: ["COCKPIT_QUOTA_UNSUPPORTED", "此 Cockpit 账号暂不提供额度。"],
  quota_refresh_failed: ["COCKPIT_QUOTA_UNAVAILABLE", "Cockpit 未能刷新此账号的额度。"],
  CODEX_SWITCH_AUTH_REQUIRED: ["COCKPIT_AUTH_REQUIRED", "此 Cockpit 账号需要在电脑上重新登录。"],
  APP_PATH_NOT_FOUND: ["COCKPIT_APP_PATH", "Cockpit 无法定位已安装的 Codex。"],
};
const localDirectory = path.dirname(fileURLToPath(import.meta.url));
const maxOutputBytes = 256 * 1024;

function fail(code, message) {
  return Object.assign(new Error(message), { code });
}

function validAccountId(value) {
  return typeof value === "string" && accountIdPattern.test(value);
}

export function matchesCockpitAccount(sourceId, email, workspaceId, organizationId) {
  if (typeof email !== "string" || !/^[^|\s@]+@[^|\s@]+$/u.test(email.trim()) ||
      typeof workspaceId !== "string" || !/^[A-Za-z0-9_-]{1,160}$/u.test(workspaceId.trim())) return false;
  if (organizationId != null && (typeof organizationId !== "string" ||
      !/^[A-Za-z0-9_-]{1,160}$/u.test(organizationId.trim()))) return false;
  const parts = [email.trim(), workspaceId.trim()];
  if (organizationId) parts.push(organizationId.trim());
  return sourceId === `codex_${createHash("md5").update(parts.join("|")).digest("hex")}`;
}

function isFile(filename) {
  try {
    return statSync(filename).isFile();
  } catch {
    return false;
  }
}

// Cockpit 1.5.x preserves historical and organization-scoped account IDs. Its
// summary index names the selected record without opening any credential file.
async function selectedAccount(env) {
  let db;
  try {
    const home = homedir();
    const suffix = env.COCKPIT_TOOLS_PROFILE?.trim().toLowerCase() === "dev" ? "_dev" : "";
    let root = env.COCKPIT_TOOLS_DATA_DIR?.trim();
    if (!root) {
      const preference = path.join(home, ".cockpit_tools" + suffix + "-data-root.json");
      if (lstatSync(preference, { throwIfNoEntry: false })) root = JSON.parse(readFileSync(preference, "utf8"));
      if (!root) {
        const legacy = path.join(home, ".antigravity_cockpit" + suffix);
        root = lstatSync(legacy, { throwIfNoEntry: false }) ? legacy : path.join(home, ".cockpit_tools" + suffix);
      }
    }
    if (typeof root !== "string" || !path.isAbsolute(root)) return;
    const { DatabaseSync } = await import("node:sqlite");
    db = new DatabaseSync(path.join(root, "codex_accounts.sqlite"), { readOnly: true });
    const row = db.prepare(`SELECT s.account_id AS sourceId, s.email FROM account_index_state i
        JOIN summaries s ON s.source = json_extract(i.state, '$.source')
          AND s.account_id = json_extract(i.state, '$.current_id')
        WHERE i.singleton = 1 AND json_extract(i.state, '$.complete') = 1
          AND NOT EXISTS (SELECT 1 FROM summaries other WHERE other.source = s.source
            AND other.account_id <> s.account_id AND lower(trim(other.email)) = lower(trim(s.email)))`).get();
    if (/^codex_[a-f0-9]{32}$/u.test(row?.sourceId) && /^[^|\s@]+@[^|\s@]+$/u.test(row.email)) {
      return { sourceId: row.sourceId, email: row.email };
    }
  } catch {
    // Older Cockpit/Node builds and incomplete or locked indexes may have no corroborating evidence.
  } finally {
    db?.close();
  }
}

export function findCockpitCli({ executable, env = process.env, platform = process.platform } = {}) {
  const configured = executable ?? env.CODEX_REMOTE_COCKPIT_CLI;
  if (configured) return path.isAbsolute(configured) && isFile(configured) ? configured : null;

  const cli = platform === "win32" ? "cockpit-cli.exe" : "cockpit-cli";
  const directories = [localDirectory];
  if (platform === "win32") {
    for (const folder of [env.LOCALAPPDATA, env.ProgramFiles, env["ProgramFiles(x86)"]]) {
      if (folder && path.isAbsolute(folder)) {
        directories.push(path.join(folder, "Cockpit Tools"));
        if (folder === env.LOCALAPPDATA) directories.push(path.join(folder, "Programs", "Cockpit Tools"));
      }
    }
  }
  directories.push(...(env.Path ?? env.PATH ?? "").split(path.delimiter).filter((entry) => path.isAbsolute(entry)));
  for (const directory of new Set(directories)) {
    const filename = path.join(directory, cli);
    if (isFile(filename)) return filename;
  }
  return null;
}

export function runCockpitCommand(executable, args, { env = process.env, timeoutMs, outputLimit = maxOutputBytes }) {
  return new Promise((resolve) => {
    const child = spawn(executable, args, { env, cwd: path.dirname(executable), shell: false, windowsHide: true,
      stdio: ["ignore", "pipe", "pipe"] });
    const stdout = [];
    const stderr = [];
    let bytes = 0;
    let finished = false;
    function complete(result) {
      if (finished) return;
      finished = true;
      clearTimeout(timer);
      resolve(result);
    }
    function abort(reason) {
      child.kill();
      complete({ reason });
    }
    const timer = setTimeout(() => abort("timeout"), timeoutMs);
    timer.unref();
    function collect(output, chunk) {
      if (finished) return;
      bytes += chunk.length;
      if (bytes > outputLimit) abort("oversized");
      else output.push(chunk);
    }
    child.stdout.on("data", (chunk) => collect(stdout, chunk));
    child.stderr.on("data", (chunk) => collect(stderr, chunk));
    child.once("error", () => complete({ reason: "unavailable" }));
    child.once("close", (code) => complete({ code, stdout: Buffer.concat(stdout).toString("utf8"),
      stderr: Buffer.concat(stderr).toString("utf8") }));
  });
}

function displayText(value, limit) {
  if (typeof value !== "string") return undefined;
  return value.replace(/[\p{Cc}\p{Cf}]/gu, "").trim().slice(0, limit) || undefined;
}

function maskedEmail(email) {
  if (!email) return undefined;
  const split = email.lastIndexOf("@");
  return split > 0 ? `${email[0]}***${email.slice(split)}` : undefined;
}

function normalizeAccounts(value) {
  if (!Array.isArray(value) || value.length > 512) throw fail("COCKPIT_RESPONSE", "Cockpit 返回了无法识别的账号列表。");
  const accounts = new Map();
  for (const record of value) {
    if (!record || !validAccountId(record.id) || accounts.has(record.id)) continue;
    const email = displayText(record.email, 254);
    const plan = displayText(record.plan, 40);
    const label = displayText(record.name, 100) ?? maskedEmail(email) ?? `Cockpit ${accounts.size + 1}`;
    accounts.set(record.id, { sourceId: record.id, label, email, plan, available: true });
  }
  return { accounts: [...accounts.values()] };
}

function number(value, minimum, maximum) {
  return typeof value === "number" && Number.isFinite(value) && value >= minimum && value <= maximum ? value : undefined;
}

function normalizeWindow(value) {
  const remaining = number(value?.remainingPercent, 0, 100);
  if (remaining === undefined) return undefined;
  return { usedPercent: 100 - remaining, resetAt: number(value.resetAt, 0, Number.MAX_SAFE_INTEGER),
    windowMinutes: number(value.windowMinutes, 1, 60 * 24 * 366) };
}

function normalizeQuota(value, sourceId) {
  const quota = value?.quota;
  if (value?.platform !== "codex" || value?.accountId !== sourceId || !resultStatuses.has(quota?.status)) {
    throw fail("COCKPIT_RESPONSE", "Cockpit 返回了无法识别的额度数据。");
  }
  const primary = normalizeWindow(quota.data?.hourly);
  const secondary = normalizeWindow(quota.data?.weekly);
  return { status: quota.status, updatedAt: number(quota.updatedAt, 0, Number.MAX_SAFE_INTEGER), primary, secondary };
}

function normalizeSwitch(value, sourceId) {
  if (value?.platform !== "codex" || value?.accountId !== sourceId || value?.effect !== "client_credentials_applied") {
    throw fail("COCKPIT_SWITCH_UNCERTAIN", "Cockpit 的切换结果需要从 Codex 核实。");
  }
  const warnings = Array.isArray(value.warnings) ? value.warnings.filter((warning) => warningCodes.has(warning)) : [];
  return { applied: true, requiresRestart: true, warnings };
}

function processFailure(output, mutates) {
  if (output.reason === "unavailable") return fail("COCKPIT_CLI_UNAVAILABLE", "本机 Cockpit 命令行无法启动。");
  const code = /(?:^|\n)(?:Error:\s*)?([a-zA-Z0-9_]+):/mu.exec(output.stderr ?? "")?.[1];
  if (Object.hasOwn(failureCodes, code)) return fail(...failureCodes[code]);
  if (mutates) return fail("COCKPIT_SWITCH_UNCERTAIN", "Cockpit 切换结果未知，请先核实当前 Codex 账号。");
  if (output.reason === "timeout") return fail("COCKPIT_TIMEOUT", "Cockpit 本机请求超时。");
  return fail("COCKPIT_UNAVAILABLE", "Cockpit 本机自动化不可用，请检查进程和命令行版本。");
}

export function createCockpitAdapter({ executable, env = process.env, platform = process.platform,
  run = runCockpitCommand } = {}) {
  let switching = false;
  async function invoke(args, timeoutMs, mutates = false) {
    const cli = findCockpitCli({ executable, env, platform });
    if (!cli) throw fail("COCKPIT_CLI_UNAVAILABLE", "本机尚未配置 Cockpit 命令行。");
    const result = await Promise.resolve().then(() => run(cli, ["account", ...args, "--json"], { env, timeoutMs }))
      .catch(() => ({}));
    if (result.code !== 0) throw processFailure(result, mutates);
    try {
      return JSON.parse(result.stdout);
    } catch {
      throw mutates ? fail("COCKPIT_SWITCH_UNCERTAIN", "Cockpit 的切换结果需要从 Codex 核实。")
        : fail("COCKPIT_RESPONSE", "Cockpit 返回了无法识别的数据。");
    }
  }

  function requireId(sourceId) {
    if (!validAccountId(sourceId)) throw fail("COCKPIT_ACCOUNT_MISSING", "Cockpit 账号标识无效。");
  }

  return {
    selectedAccount: () => selectedAccount(env),
    async list() {
      return normalizeAccounts(await invoke(["list", "codex"], 15_000));
    },
    async quota(sourceId, { refresh = false } = {}) {
      requireId(sourceId);
      const args = ["quota", "codex", sourceId];
      if (refresh) args.push("--refresh");
      return normalizeQuota(await invoke(args, refresh ? 35_000 : 15_000), sourceId);
    },
    async switchAccount(sourceId) {
      requireId(sourceId);
      if (switching) throw fail("COCKPIT_BUSY", "Cockpit 正在处理另一次切换。");
      switching = true;
      try {
        return normalizeSwitch(await invoke(["switch", "codex", sourceId], 125_000, true), sourceId);
      } finally {
        switching = false;
      }
    },
  };
}
