import { execFile, execFileSync, spawn } from "node:child_process";
import { closeSync, existsSync, openSync, readFileSync, unlinkSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { basename, dirname, isAbsolute, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { createController } from "./controller.mjs";
import { connectRelay } from "./protocol.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const powershell = join(process.env.SystemRoot ?? "C:\\Windows", "System32", "WindowsPowerShell", "v1.0", "powershell.exe");

export function officialCodex() {
  const command = [
    "$p=Get-AppxPackage -Name OpenAI.Codex | Sort-Object Version -Descending | Select-Object -First 1",
    "if (!$p -or !$p.InstallLocation) { exit 4 }",
    "[Console]::OutputEncoding=[Text.Encoding]::UTF8",
    "Join-Path $p.InstallLocation 'app\\resources\\codex.exe'",
  ].join("; ");
  const executable = execFileSync(powershell, ["-NoProfile", "-NonInteractive", "-Command", command], {
    encoding: "utf8", timeout: 8000, windowsHide: true,
  }).trim();
  if (!/^[a-z]:\\.+\\OpenAI\.Codex_[^\\]+\\app\\resources\\codex\.exe$/iu.test(executable) || !existsSync(executable)) {
    throw new Error("找不到当前已登记的 Codex 桌面程序");
  }
  return resolve(executable);
}

function chooseProjectFolder(name, signal) {
  const script = `
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Windows.Forms
$owner = New-Object Windows.Forms.Form
$owner.Text = '远程工作台 · 新增项目'
$owner.ShowInTaskbar = $true
$owner.TopMost = $true
$owner.StartPosition = 'CenterScreen'
$owner.ClientSize = New-Object Drawing.Size(380, 100)
$owner.FormBorderStyle = 'FixedDialog'
$owner.MinimizeBox = $false
$owner.MaximizeBox = $false
$notice = New-Object Windows.Forms.Label
$notice.Text = '请在文件夹选择窗口完成选择。'
$notice.AutoSize = $true
$notice.Location = New-Object Drawing.Point(18, 24)
$owner.Controls.Add($notice)
$dialog = New-Object Windows.Forms.FolderBrowserDialog
$dialog.Description = 'Codex Remote 要在电脑上添加项目“' + $env:CODEX_REMOTE_PROJECT_NAME + '”。请选择文件夹，或新建文件夹。'
$dialog.ShowNewFolderButton = $true
$hint = $env:CODEX_REMOTE_PROJECT_FOLDER_HINT
if ($hint -and (Test-Path -LiteralPath $hint -PathType Container)) { $dialog.SelectedPath = $hint }
try {
  $owner.Show()
  $owner.Activate()
  if ($dialog.ShowDialog($owner) -eq 'OK') {
    [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($dialog.SelectedPath))
  }
} finally {
  $dialog.Dispose()
  $owner.Dispose()
}
`;
  const encoded = Buffer.from(script, "utf16le").toString("base64");
  return new Promise((resolve, reject) => {
    execFile(powershell, ["-NoProfile", "-NonInteractive", "-STA", "-EncodedCommand", encoded], {
      encoding: "utf8", timeout: 120_000, windowsHide: false, maxBuffer: 32_768, signal,
      env: { ...process.env, CODEX_REMOTE_PROJECT_NAME: name },
    }, (error, stdout) => {
      if (error) {
        reject(new Error(error.killed ? "电脑端目录选择已超时" : "无法打开电脑端目录选择窗口"));
        return;
      }
      const selected = stdout.trim();
      resolve(selected ? Buffer.from(selected, "base64").toString("utf8") : null);
    });
  });
}

// Keep the official transport byte-for-byte, including an oversized frame.
// Injection is allowed between complete JSONL records only.
export function pipeFrames(source, target, receive, afterFrame = () => {}) {
  const maximum = 8 * 1024 * 1024;
  let buffered = [];
  let count = 0;
  let passthrough = false;
  let blocked = false;

  function output(bytes) {
    if (target.destroyed) return;
    if (!target.write(bytes) && !blocked) {
      blocked = true;
      source.pause();
      target.once("drain", () => { blocked = false; source.resume(); });
    }
  }

  source.on("data", (chunk) => {
    for (let start = 0; start < chunk.length;) {
      const end = chunk.indexOf(10, start);
      const piece = chunk.subarray(start, end === -1 ? chunk.length : end + 1);
      start += piece.length;
      if (passthrough || count + piece.length > maximum) {
        for (const item of buffered) output(item);
        output(piece);
        buffered = [];
        count = 0;
        passthrough = end === -1;
      } else if (end === -1) {
        buffered.push(piece);
        count += piece.length;
      } else {
        const line = count ? Buffer.concat([...buffered, piece], count + piece.length) : piece;
        buffered = [];
        count = 0;
        let transformed;
        try { transformed = receive(JSON.parse(line.toString("utf8"))); } catch {}
        if (typeof transformed === "string") output(Buffer.from(transformed));
        else if (transformed !== true) output(line);
      }
    }
    if (!passthrough && count === 0) afterFrame();
  });
  source.on("end", () => { for (const item of buffered) output(item); });
  return () => !passthrough && count === 0;
}

function acquire(folder) {
  const filename = join(folder, "desktop-owner.lock");
  for (let attempt = 0; attempt < 2; attempt += 1) {
    let handle;
    try {
      handle = openSync(filename, "wx");
      writeFileSync(handle, String(process.pid));
      return () => {
        try { unlinkSync(filename); } catch {}
      };
    } catch (error) {
      if (error.code !== "EEXIST") throw error;
      try {
        const pid = Number(readFileSync(filename, "utf8"));
        if (!Number.isInteger(pid) || pid <= 0) return undefined;
        try { process.kill(pid, 0); return undefined; }
        catch (checking) { if (checking.code !== "ESRCH") return undefined; }
        unlinkSync(filename);
      } catch { return undefined; }
    } finally { if (handle !== undefined) closeSync(handle); }
  }
}

export function wireDesktop(child, { config, lockFolder, streams = process }) {
  const trace = process.env.CODEX_REMOTE_PREVIEW_TRACE === "1";
  let controller;
  let relay;
  let release;
  let desktopExperimental = false;
  let desktopInitialized = false;
  let initializeRequestId;
  let isolatedDiff = false;
  let codexHome = process.env.CODEX_HOME || join(homedir(), ".codex");
  let finished = false;
  const additions = [];

  function flush() {
    if (!atBoundary() || child.stdin.destroyed || finished) return;
    for (const pending of additions.splice(0)) {
      clearTimeout(pending.timer);
      if (pending.guard && !pending.guard()) pending.reject(new Error("这项请求已在电脑端处理"));
      else child.stdin.write(JSON.stringify(pending.frame) + "\n", (error) => error ? pending.reject(error) : pending.resolve());
    }
  }

  function send(frame, guard) {
    if (trace && frame.method) streams.stderr.write(`App Server ← ${frame.method}\n`);
    if (finished || child.stdin.destroyed) return Promise.reject(new Error("Codex 桌面连接已关闭"));
    return new Promise((resolve, reject) => {
      const task = { frame, guard, resolve, reject };
      task.timer = setTimeout(() => {
        const index = additions.indexOf(task);
        if (index >= 0) additions.splice(index, 1);
        reject(new Error("电脑正在接收其他内容，请稍后重试"));
      }, 1800);
      task.timer.unref();
      additions.push(task);
      flush();
    });
  }

  function enable() {
    if (!config || controller || finished) return;
    try {
      if (lockFolder) {
        release = acquire(lockFolder);
        if (!release) return;
      }
      controller = createController({
        send, deliver: (message) => relay?.deliver(message), experimental: desktopExperimental, sidebarHome: codexHome,
        ...(process.platform === "win32" ? { selectProjectFolder: chooseProjectFolder } : {}),
        ...(lockFolder ? { rendererSidebarFile: join(lockFolder, "renderer-sidebar.json") } : {}),
      });
      relay = connectRelay(config, (command) => {
        if (trace && typeof command?.method === "string") {
          streams.stderr.write(`手机 → ${JSON.stringify(command.method.slice(0, 100))}\n`);
        }
        controller.receive(command);
      }, controller.peerChanged);
    } catch {
      controller?.close();
      controller = undefined;
      release?.();
      release = undefined;
      streams.stderr.write("Codex Remote bridge could not enable the relay. Check pairing settings.\n");
    }
  }

  function markInitialized() {
    if (desktopInitialized) return;
    desktopInitialized = true;
    enable();
  }

  const atBoundary = pipeFrames(streams.stdin, child.stdin, (frame) => {
    if (frame?.method === "initialize" && (typeof frame.id === "string" || typeof frame.id === "number")) {
      initializeRequestId = frame.id;
      desktopExperimental = frame.params?.capabilities?.experimentalApi === true;
      const optOut = frame.params?.capabilities?.optOutNotificationMethods;
      isolatedDiff = Boolean(config && Array.isArray(optOut) && optOut.includes("turn/diff/updated"));
      if (isolatedDiff) {
        const capabilities = { ...frame.params.capabilities, optOutNotificationMethods: optOut.filter((method) => method !== "turn/diff/updated") };
        return JSON.stringify({ ...frame, params: { ...frame.params, capabilities } }) + "\n";
      }
    }
    if (frame?.method === "initialized") markInitialized();
    controller?.desktopInput(frame);
    return false;
  }, flush);
  pipeFrames(child.stdout, streams.stdout, (frame) => {
    // The official Windows client can continue on the initialize response alone.
    if (!desktopInitialized && initializeRequestId !== undefined && frame?.id === initializeRequestId &&
        !frame.method && !frame.error && frame.result && typeof frame.result === "object") {
      if (typeof frame.result.codexHome === "string" && isAbsolute(frame.result.codexHome)) codexHome = frame.result.codexHome;
      markInitialized();
    }
    const consumed = controller?.desktopOutput(frame) === true;
    return consumed || (isolatedDiff && frame?.method === "turn/diff/updated");
  });
  child.stdin.on("error", () => {});
  streams.stdin.on("end", () => child.stdin.end());
  return () => {
    if (finished) return;
    finished = true;
    controller?.close();
    relay?.close();
    release?.();
    for (const item of additions.splice(0)) {
      clearTimeout(item.timer);
      item.reject(new Error("Codex 桌面连接已关闭"));
    }
  };
}

function main() {
  const real = officialCodex();
  const args = process.argv.slice(2);
  let config;
  try { config = JSON.parse(readFileSync(process.env.CODEX_REMOTE_DESKTOP_CONFIG ?? join(here, "desktop-pairing.json"), "utf8")); }
  catch (error) {
    if (error.code !== "ENOENT") process.stderr.write("Codex Remote bridge pairing settings are invalid.\n");
  }
  const previous = config?.chainPrevious;
  const chained = typeof previous === "string" && isAbsolute(previous) && /\.exe$/iu.test(previous)
    && basename(previous).toLowerCase() !== "codex-remote-launcher.exe" && existsSync(previous);
  const env = { ...process.env, CODEX_APP_RUNTIME_CLI_PATH: real };
  delete env.CODEX_CLI_PATH;
  const capture = config && args.includes("app-server") && !args.some((arg) => /^(?:ws|wss|unix):\/\//u.test(arg));
  const child = spawn(chained ? previous : real, args, { env, windowsHide: true, stdio: capture ? ["pipe", "pipe", "inherit"] : "inherit" });
  const cleanup = capture ? wireDesktop(child, { config, lockFolder: dirname(process.env.CODEX_REMOTE_DESKTOP_CONFIG ?? join(here, "desktop-pairing.json")) }) : () => {};
  if (capture) process.stdout.on("error", () => { cleanup(); child.kill(); });
  child.once("error", (error) => {
    process.stderr.write(`Codex Remote bridge could not start Codex (${error.code ?? "unknown"}).\n`);
    process.exitCode = 1;
  });
  child.once("close", (status) => {
    cleanup();
    if (capture) { process.stdin.pause(); process.stdin.unref?.(); }
    process.exitCode = status ?? 1;
  });
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  try { main(); }
  catch (error) { process.stderr.write(`Codex Remote bridge could not find the official Codex executable (${error.code ?? "registration"}).\n`); process.exitCode = 1; }
}
