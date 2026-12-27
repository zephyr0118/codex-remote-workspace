import { execFile, execFileSync, spawn } from "node:child_process";
import { closeSync, existsSync, openSync, readFileSync, statSync, unlinkSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { basename, dirname, isAbsolute, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { isAppServerRpc } from "./app-server-invocation.mjs";
import { createBridgeLogger, diagnosticMethod } from "./bridge-logger.mjs";
import { createCockpitAdapter } from "./cockpit-adapter.mjs";
import { createCockpitSwitchQueue, resolveCockpitSwitchDirectory } from "./cockpit-switch-worker.mjs";
import { createBridgeStatusWriter } from "./bridge-status.mjs";
import { BRIDGE_VERSION, scheduleBridgeAutoUpdate } from "./bridge-updater.mjs";
import { createController } from "./controller.mjs";
import { connectRelay, serviceUrl } from "./protocol.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const powershell = join(process.env.SystemRoot ?? "C:\\Windows", "System32", "WindowsPowerShell", "v1.0", "powershell.exe");

// Only repair the user's already registered component. A remote list or switch
// request never starts a process. Explorer owns it independently of Codex.
function requestMonitor(directory) {
  const command = `
    $ErrorActionPreference = 'Stop'
    $queue = $env:CODEX_REMOTE_COCKPIT_QUEUE
    $work = $queue + '-worker'
    $script = Join-Path $work 'Start-CockpitSwitchWorker.ps1'
    $link = Join-Path ([Environment]::GetFolderPath('Startup')) 'Codex Remote Cockpit Worker.lnk'
    $installed = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
    if (!(Test-Path -LiteralPath $link -PathType Leaf) -or
        !(Test-Path -LiteralPath (Join-Path $installed 'account-switch.enabled') -PathType Leaf) -or
        !(Test-Path -LiteralPath $script -PathType Leaf)) { return }
    $registration = (New-Object -ComObject WScript.Shell).CreateShortcut($link)
    $ps = Join-Path $env:SystemRoot 'System32\\WindowsPowerShell\\v1.0\\powershell.exe'
    $node = $env:CODEX_REMOTE_MONITOR_NODE
    $arguments = '-NoProfile -NonInteractive -WindowStyle Hidden -File "{0}" -QueueDirectory "{1}" -NodePath "{2}"' -f $script,$queue,$node
    if ($registration.TargetPath -ne $ps -or $registration.WorkingDirectory -ne $work -or
        $registration.Description -cne 'Starts the independent Codex Remote Cockpit switch worker.') { return }
    $canonical = $arguments.Substring(0,$arguments.LastIndexOf(' -NodePath '))
    $legacy = $canonical.Replace(' -File ', ' -ExecutionPolicy Bypass -File ')
    $suffix = ' -NodePath "[A-Za-z]:[\\\\][^"\\r\\n]*[\\\\]node[.]exe"$'
    if ($registration.Arguments -notmatch ('^(' + [regex]::Escape($canonical) + '|' + [regex]::Escape($legacy) + ')' + $suffix)) { return }
    # Never execute stored arguments. Rewrite only the exact product registration.
    if ($registration.Arguments -cne $arguments) {
        $registration.Arguments = $arguments
        $registration.Save()
    }
    $desktop = (New-Object -ComObject Shell.Application).Windows().FindWindowSW(0,0,8,0,1)
    $desktop.Document.Application.ShellExecute($ps,$arguments,$work,'open',0)
  `;
  execFile(powershell, ["-NoProfile", "-NonInteractive", "-Command", command], {
    windowsHide: true, timeout: 12_000,
    env: { ...process.env, CODEX_REMOTE_COCKPIT_QUEUE: directory, CODEX_REMOTE_MONITOR_NODE: process.execPath },
  }, () => {});
}

export function monitorRecoveryCheck({ queue, directory, enabled, launch = requestMonitor, now = Date.now }) {
  let next = 0;
  let delay = 30_000;
  return async () => {
    if (!directory || !enabled()) return;
    if (await queue.health() !== "WORKER_OFFLINE") {
      next = 0;
      delay = 30_000;
      return;
    }
    if (now() < next || !enabled()) return;
    next = now() + delay;
    delay = Math.min(delay * 2, 300_000);
    // Old workers lack the restart fence. Never wake one with queued work.
    if (existsSync(join(directory, "active.json"))) {
      try {
        const installed = readFileSync(join(directory + "-worker", "cockpit-switch-worker.mjs"));
        if (!installed.equals(readFileSync(join(here, "cockpit-switch-worker.mjs")))) return;
      } catch { return; }
    }
    launch(directory);
  };
}

function usableCodex(path) {
  return typeof path === "string" && isAbsolute(path) && /\.exe$/iu.test(path) &&
    basename(path).toLowerCase() !== "codex-remote-launcher.exe" &&
    statSync(path, { throwIfNoEntry: false })?.isFile();
}

export function officialCodex(configPath, { environment = process.env, run = execFileSync } = {}) {
  for (const [source, specified] of [["codexPath", configPath], ["CODEX_REMOTE_OFFICIAL_PATH", environment.CODEX_REMOTE_OFFICIAL_PATH]]) {
    if (specified === undefined || specified === "") continue;
    if (usableCodex(specified)) return resolve(specified);
    throw Object.assign(new Error("Configured Codex executable is invalid"), { code: source });
  }
  const args = { encoding: "utf8", timeout: 8000, windowsHide: true };
  const command = String.raw`
    [Console]::OutputEncoding=[Text.Encoding]::UTF8
    $subpaths = @('app\resources\codex.exe','resources\codex.exe','resources\bin\codex.exe','bin\codex.exe','codex.exe')
    $pkgs = @()
    foreach ($pattern in @('OpenAI.Codex','OpenAI.ChatGPT*','OpenAI.Codex*')) {
      $pkgs += @(Get-AppxPackage -Name $pattern -ErrorAction SilentlyContinue | Sort-Object Version -Descending)
    }
    $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    foreach ($pkg in $pkgs) {
      if (!$pkg.InstallLocation -or !$seen.Add($pkg.InstallLocation)) { continue }
      foreach ($rel in $subpaths) { Join-Path $pkg.InstallLocation $rel }
    }
  `;
  const localRoots = [
    environment.LOCALAPPDATA ? join(environment.LOCALAPPDATA, "OpenAI", "Codex", "codex.exe") : "",
    environment.LOCALAPPDATA ? join(environment.LOCALAPPDATA, "Programs", "OpenAI", "codex.exe") : "",
    join(homedir(), ".codex", "bin", "codex.exe"),
  ].filter(Boolean);
  const searches = [
    () => run(powershell, ["-NoProfile", "-NonInteractive", "-Command", command], args),
    () => localRoots.join("\n"),
    () => run(join(environment.SystemRoot ?? "C:\\Windows", "System32", "where.exe"), ["codex.exe"], args),
  ];
  for (const search of searches) {
    try {
      const candidate = search().split(/\r?\n/u).map((line) => line.trim()).find(usableCodex);
      if (candidate) return resolve(candidate);
    } catch {}
  }
  throw new Error("找不到 Codex 桌面程序");
}

function cacheResolvedCodex(executable, folder = here) {
  try {
    writeFileSync(join(folder, "resolved-codex.json"), JSON.stringify({ path: executable, updatedAt: new Date().toISOString() }));
  } catch {}
}

function detectCodexVersion(executable) {
  try {
    const output = execFileSync(executable, ["--version"], { encoding: "utf8", timeout: 3000, windowsHide: true }).trim();
    return output.split(/\r?\n/u)[0]?.slice(0, 120) || undefined;
  } catch { return undefined; }
}

export function chooseProjectFolder(name, signal) {
  const script = String.raw`
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Windows.Forms
Add-Type -Language CSharp -TypeDefinition @'
using System;
using System.Runtime.InteropServices;

public static class CodexProjectFolderPicker {
    private const uint PickFolders = 0x20;
    private const uint ForceFileSystem = 0x40;
    private const uint DontAddToRecent = 0x02000000;
    private const uint FileSystemPath = 0x80058000;
    private const int UserCancelled = unchecked((int)0x800704C7);

    // Preserve the Windows SDK vtable order, including the inherited Show slot.
    [ComImport, Guid("42F85136-DB7E-439C-85F1-E4075D135FC8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IFileDialog {
        [PreserveSig] int Show(IntPtr owner);
        void SetFileTypes(uint count, IntPtr filters);
        void SetFileTypeIndex(uint index);
        void GetFileTypeIndex(out uint index);
        void Advise(IntPtr events, out uint cookie);
        void Unadvise(uint cookie);
        void SetOptions(uint options);
        void GetOptions(out uint options);
        void SetDefaultFolder(IShellItem item);
        void SetFolder(IShellItem item);
        void GetFolder(out IShellItem item);
        void GetCurrentSelection(out IShellItem item);
        void SetFileName([MarshalAs(UnmanagedType.LPWStr)] string name);
        void GetFileName(out IntPtr name);
        void SetTitle([MarshalAs(UnmanagedType.LPWStr)] string title);
        void SetOkButtonLabel([MarshalAs(UnmanagedType.LPWStr)] string label);
        void SetFileNameLabel([MarshalAs(UnmanagedType.LPWStr)] string label);
        void GetResult(out IShellItem item);
    }

    [ComImport, Guid("43826D1E-E718-42EE-BC55-A1E261C37BFE"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IShellItem {
        void BindToHandler(IntPtr bindContext, ref Guid handler, ref Guid iid, out IntPtr target);
        void GetParent(out IShellItem parent);
        void GetDisplayName(uint kind, out IntPtr name);
    }

    [DllImport("shell32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern int SHCreateItemFromParsingName(string path, IntPtr bindContext, ref Guid iid, out IShellItem item);

    public static string Choose(IntPtr owner, string title, string hint) {
        var implementation = Type.GetTypeFromCLSID(new Guid("DC1C5A9C-E88A-4DDE-A5A1-60F82A20AEF7"));
        var dialog = (IFileDialog)Activator.CreateInstance(implementation);
        IShellItem folder = null;
        IShellItem selected = null;
        IntPtr path = IntPtr.Zero;
        try {
            uint options;
            dialog.GetOptions(out options);
            dialog.SetOptions(options | PickFolders | ForceFileSystem | DontAddToRecent);
            dialog.SetTitle(title);
            if (!String.IsNullOrEmpty(hint)) {
                var iid = typeof(IShellItem).GUID;
                if (SHCreateItemFromParsingName(hint, IntPtr.Zero, ref iid, out folder) >= 0)
                    dialog.SetFolder(folder);
            }
            var result = dialog.Show(owner);
            if (result == UserCancelled) return null;
            Marshal.ThrowExceptionForHR(result);
            dialog.GetResult(out selected);
            selected.GetDisplayName(FileSystemPath, out path);
            return Marshal.PtrToStringUni(path);
        } finally {
            if (path != IntPtr.Zero) Marshal.FreeCoTaskMem(path);
            if (selected != null) Marshal.ReleaseComObject(selected);
            if (folder != null) Marshal.ReleaseComObject(folder);
            Marshal.ReleaseComObject(dialog);
        }
    }
}
'@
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
$title = '远程工作台 · 为“' + $env:CODEX_REMOTE_PROJECT_NAME + '”选择文件夹'
$hint = $env:CODEX_REMOTE_PROJECT_FOLDER_HINT
if (!$hint -or !(Test-Path -LiteralPath $hint -PathType Container)) { $hint = '' }
try {
  $owner.Show()
  $owner.Activate()
  $selected = [CodexProjectFolderPicker]::Choose($owner.Handle, $title, $hint)
  if ($selected) {
    [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($selected))
  }
} finally {
  $owner.Dispose()
}
`;
  const encoded = Buffer.from(script, "utf16le").toString("base64");
  return new Promise((resolve, reject) => {
    execFile(powershell, ["-NoProfile", "-NonInteractive", "-STA", "-EncodedCommand", encoded], {
      encoding: "utf8", timeout: 120_000, windowsHide: true, maxBuffer: 32_768, signal,
      env: { ...process.env, CODEX_REMOTE_PROJECT_NAME: name },
    }, (error, stdout) => {
      if (error) {
        if (error.name === "AbortError") { resolve(null); return; }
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
function extractBridgeReplyId(chunks, piece) {
  let head = "";
  for (const item of chunks) {
    head += item.subarray(0, Math.max(0, 256 - head.length)).toString("utf8");
    if (head.length >= 256) break;
  }
  if (head.length < 256 && piece) {
    head += piece.subarray(0, 256 - head.length).toString("utf8");
  }
  const match = /"id"\s*:\s*"(codex-remote-bridge:[^"]+)"/u.exec(head);
  return match ? match[1] : null;
}

export function pipeFrames(source, target, receive, afterFrame = () => {}, maximum = 32 * 1024 * 1024) {
  let buffered = [];
  let count = 0;
  let passthrough = false;
  let dropOversized = false;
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
      if (dropOversized) {
        if (end !== -1) dropOversized = false;
      } else if (passthrough) {
        output(piece);
        if (end !== -1) passthrough = false;
      } else if (count + piece.length > maximum) {
        const bridgeId = extractBridgeReplyId(buffered, piece);
        const pending = buffered;
        buffered = [];
        count = 0;
        if (bridgeId) {
          dropOversized = end === -1;
          try { receive({ id: bridgeId, error: { code: -32000, message: "结果过大，请缩小页面大小后重试" } }); } catch {}
        } else {
          for (const item of pending) output(item);
          output(piece);
          passthrough = end === -1;
        }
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
    if (!passthrough && !dropOversized && count === 0) afterFrame();
  });
  source.on("end", () => { for (const item of buffered) output(item); });
  return () => !passthrough && !dropOversized && count === 0;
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

export function wireDesktop(child, { config, lockFolder, streams = process, logger, writeStatus, codexVersion, bridgeMode = "stdio",
  accountSwitchEnabled = false, accountProvider, accountSwitchQueue }) {
  const trace = process.env.CODEX_REMOTE_PREVIEW_TRACE === "1";
  let controller;
  const relays = [];
  let statusTimer;
  let ownerRetryTimer;
  let release;
  let desktopExperimental = bridgeMode === "sidecar";
  let desktopInitialized = false;
  // The standalone initialize request goes directly to the child, bypassing pipeFrames.
  let initializeRequestId = desktopExperimental ? "codex-remote-sidecar-init" : undefined;
  let isolatedDiff = false;
  let codexHome = process.env.CODEX_HOME || join(homedir(), ".codex");
  let finished = false;
  let peerOnline = false;
  const onlineRelays = new Map();
  const additions = [];
  const desktopResponses = [];

  function publishStatus(running = true, failure) {
    if (!writeStatus) return undefined;
    return writeStatus(relays.map(({ kind, link }) => ({ kind, ...link.status() })), running, failure);
  }

  function flush() {
    if (!atBoundary() || child.stdin.destroyed || finished) return;
    for (const pending of additions.splice(0)) {
      clearTimeout(pending.timer);
      if (pending.guard && !pending.guard()) {
        const account = pending.frame.method === "accountSession/switch";
        const message = account ? "电脑开始了其他任务，请稍后重试切换账号"
          : pending.frame.method === "project/create" ? "项目目录已经变更，请重新选择" : "这项请求已在电脑端处理";
        pending.reject(Object.assign(new Error(message), account ? { code: "ACCOUNT_BUSY" } : {}));
      } else child.stdin.write(JSON.stringify(pending.frame) + "\n", (error) => error ? pending.reject(error) : pending.resolve());
    }
  }

  function send(frame, guard) {
    if (trace && frame.method) streams.stderr.write(`App Server ← ${diagnosticMethod(frame.method)}\n`);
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
        if (!release) {
          ownerRetryTimer ??= setTimeout(() => {
            ownerRetryTimer = undefined;
            enable();
          }, 1_000).unref();
          return;
        }
      }
      const routes = [{ kind: "primary", config }];
      if (config.fallbackRelayUrl) {
        const fallback = serviceUrl(config.fallbackRelayUrl);
        if (fallback.protocol !== "wss:" || fallback.href === serviceUrl(config.relayUrl).href) {
          throw new Error("公网备用中转须使用独立的 WSS 地址");
        }
        routes.push({ kind: "fallback", config: { ...config, relayUrl: config.fallbackRelayUrl, lanMode: false } });
      }
      controller = createController({
        send, deliver: (message, options) => {
          let delivered = false;
          for (const { link } of relays) delivered = link.deliver(message, options) || delivered;
          return delivered;
        }, notifyWake: (eventKind, count = 1) => {
          const frame = { type: "wake", event: eventKind, count, ts: Date.now() };
          for (const { link } of relays) link.sendControl?.(frame);
        }, codexVersion, bridgeMode, experimental: desktopExperimental, sidebarHome: codexHome,
        workspaceRoots: config.workspaceRoots, onRpc: logger?.recordRpc, onNativeTurn: logger?.recordNativeTurn,
        accountSwitchEnabled, accountStateDir: lockFolder, accountProvider, accountSwitchQueue,
        ...(process.platform === "win32" ? { selectProjectFolder: chooseProjectFolder } : {}),
        ...(lockFolder ? { rendererSidebarFile: join(lockFolder, "renderer-sidebar.json") } : {}),
      });
      const receive = (command) => {
        if (trace && typeof command?.method === "string") {
          streams.stderr.write(`手机 → ${diagnosticMethod(command.method)}\n`);
        }
        controller.receive(command);
      };
      for (const route of routes) {
        const link = connectRelay(route.config, receive, (online) => {
          onlineRelays.set(route.kind, online);
          const reachable = [...onlineRelays.values()].some(Boolean);
          if (reachable !== peerOnline) logger?.recordBridge(reachable ? "peer_online" : "peer_offline");
          peerOnline = reachable;
          controller.peerChanged(reachable);
        }, logger?.recordRelay);
        relays.push({ kind: route.kind, link });
      }
      if (writeStatus) {
        void publishStatus();
        statusTimer = setInterval(() => { void publishStatus(); }, 2_000);
        statusTimer.unref();
      }
      logger?.recordBridge("bridge_enabled");
    } catch {
      for (const { link } of relays.splice(0)) link.close();
      if (release || !lockFolder) void publishStatus(false, "CONFIGURATION");
      controller?.close();
      controller = undefined;
      release?.();
      release = undefined;
      logger?.recordBridge("bridge_enable_failed");
      streams.stderr.write("Codex Remote bridge could not enable the relay. Check pairing settings.\n");
    }
  }

  function markInitialized() {
    if (desktopInitialized) return;
    desktopInitialized = true;
    enable();
  }

  function flushDesktopResponses() {
    if (streams.stdout.destroyed || !atDesktopOutputBoundary()) return;
    for (const response of desktopResponses.splice(0)) {
      streams.stdout.write(JSON.stringify(response) + "\n");
    }
  }
  const atDesktopOutputBoundary = pipeFrames(child.stdout, streams.stdout, (frame) => {
    // The official Windows client can continue on the initialize response alone.
    if (!desktopInitialized && initializeRequestId !== undefined && frame?.id === initializeRequestId &&
        !frame.method && !frame.error && frame.result && typeof frame.result === "object") {
      if (typeof frame.result.codexHome === "string" && isAbsolute(frame.result.codexHome)) codexHome = frame.result.codexHome;
      if (bridgeMode === "sidecar") child.stdin.write('{"method":"initialized"}\n');
      markInitialized();
    }
    const consumed = controller?.desktopOutput(frame) === true;
    return consumed || (isolatedDiff && frame?.method === "turn/diff/updated");
  }, flushDesktopResponses);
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
    const blocked = controller?.desktopInput(frame);
    if (!blocked) return false;
    desktopResponses.push(blocked);
    flushDesktopResponses();
    return true;
  }, flush);
  child.stdin.on("error", () => {});
  function cleanup() {
    if (finished) return;
    finished = true;
    clearTimeout(ownerRetryTimer);
    clearInterval(statusTimer);
    const statusFinished = relays.length ? publishStatus(false) : undefined;
    controller?.close();
    for (const { link } of relays.splice(0)) link.close();
    if (logger) {
      logger.recordBridge("bridge_closed");
      void logger.flush();
    }
    if (statusFinished) void Promise.allSettled([statusFinished]).then(() => release?.());
    else release?.();
    for (const item of additions.splice(0)) {
      clearTimeout(item.timer);
      item.reject(new Error("Codex 桌面连接已关闭"));
    }
  }
  // The app server can exit while its output pipes remain open.
  child.once?.("exit", cleanup);
  streams.stdin.once("end", () => { child.stdin.end(); cleanup(); });
  return cleanup;
}

function main() {
  const rawArgs = process.argv.slice(2);
  const sidecar = rawArgs.includes("--sidecar");
  const args = sidecar ? ["app-server"] : rawArgs;
  let config;
  try { config = JSON.parse(readFileSync(process.env.CODEX_REMOTE_DESKTOP_CONFIG ?? join(here, "desktop-pairing.json"), "utf8")); }
  catch (error) {
    if (error.code !== "ENOENT") process.stderr.write("Codex Remote bridge pairing settings are invalid.\n");
  }
  const real = officialCodex(config?.codexPath);
  cacheResolvedCodex(real);
  const previous = config?.chainPrevious;
  const managementCommand = args.includes("app-server") && !isAppServerRpc(args);
  const chained = !sidecar && !managementCommand && typeof previous === "string" && isAbsolute(previous) && /\.exe$/iu.test(previous)
    && basename(previous).toLowerCase() !== "codex-remote-launcher.exe" && existsSync(previous);
  const env = { ...process.env, CODEX_APP_RUNTIME_CLI_PATH: real };
  delete env.CODEX_CLI_PATH;
  const capture = Boolean(config) && (sidecar || isAppServerRpc(args));
  const codexVersion = capture ? detectCodexVersion(real) : undefined;
  const bridgeMode = sidecar ? "sidecar" : "stdio";
  const child = spawn(chained ? previous : real, args, { env, windowsHide: true, stdio: capture ? ["pipe", "pipe", "inherit"] : "inherit" });
  const logDir = process.env.CODEX_REMOTE_LOG_DIR;
  const statusFolder = logDir && isAbsolute(logDir) ? logDir
    : process.env.LOCALAPPDATA && join(process.env.LOCALAPPDATA, "CodexRemotePairing");
  const logger = capture ? createBridgeLogger({ file: statusFolder ? join(statusFolder, "bridge.log") : undefined }) : undefined;
  const writeStatus = capture && statusFolder && isAbsolute(statusFolder)
    ? createBridgeStatusWriter(join(statusFolder, "bridge-status.json"), {
      executable: real, pid: process.pid, childPid: child.pid, bridgeMode, bridgeVersion: BRIDGE_VERSION,
    })
    : undefined;
  const bridgeDir = dirname(process.env.CODEX_REMOTE_DESKTOP_CONFIG ?? join(here, "desktop-pairing.json"));
  const stopAutoUpdate = capture && config?.relayUrl
    ? scheduleBridgeAutoUpdate({ relayUrl: config.relayUrl, bridgeDir, logger })
    : () => {};
  const accountSwitchEnabled = process.env.CODEX_REMOTE_ACCOUNT_SWITCH === "1" ||
    (process.platform === "win32" && existsSync(join(bridgeDir, "account-switch.enabled")));
  const accountSwitchQueue = capture && accountSwitchEnabled && process.platform === "win32"
    ? createCockpitSwitchQueue() : undefined;
  // New and legacy module-only updates both arrive through this entry point.
  // Keep registration off the native initialization and relay critical path.
  if (accountSwitchQueue && !process.env.CODEX_REMOTE_DESKTOP_CONFIG && process.env.LOCALAPPDATA &&
      resolve(bridgeDir).toLowerCase() === resolve(process.env.LOCALAPPDATA, "CodexRemoteBridge").toLowerCase()) {
    void import("./cockpit-launcher.mjs").then(m => m.ensureCockpitLauncher()).catch(() => {
      process.stderr.write("Codex Remote: could not verify Cockpit desktop launcher.\n");
    });
  }
  let monitor;
  if (accountSwitchQueue && !sidecar && process.env.LOCALAPPDATA) {
    const enabled = () => existsSync(join(bridgeDir, "account-switch.enabled"));
    const check = monitorRecoveryCheck({ queue: accountSwitchQueue, directory: resolveCockpitSwitchDirectory(), enabled });
    void check().catch(() => {});
    monitor = setInterval(() => check().catch(() => {}), 15_000);
    monitor.unref();
  }
  const wireCleanup = capture ? wireDesktop(child, {
    config, logger, writeStatus, codexVersion, bridgeMode,
    lockFolder: bridgeDir,
    accountSwitchEnabled,
    accountProvider: accountSwitchEnabled && process.platform === "win32" ? createCockpitAdapter() : undefined,
    accountSwitchQueue,
  }) : () => {};
  const cleanup = () => {
    clearInterval(monitor);
    stopAutoUpdate();
    wireCleanup();
  };
  if (sidecar && capture) {
    const owner = Number(process.env.CODEX_REMOTE_DESKTOP_PID);
    if (Number.isSafeInteger(owner) && owner > 0) {
      // A fallback must not outlive the desktop session or hold its relay on switch.
      const monitor = setInterval(() => {
        try {
          process.kill(owner, 0);
          if (existsSync(join(bridgeDir, "account-switch.enabled"))) return;
        } catch {}
        clearInterval(monitor);
        cleanup();
        child.kill();
      }, 1000);
      monitor.unref();
    }
    child.stdin.write(JSON.stringify({
      id: "codex-remote-sidecar-init",
      method: "initialize",
      params: { clientInfo: { name: "codex_remote_sidecar", title: "Codex Remote Sidecar", version: "1.4.0" }, capabilities: { experimentalApi: true } },
    }) + "\n");
  }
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
