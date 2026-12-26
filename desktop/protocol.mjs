import { createCipheriv, createDecipheriv, createHash, createHmac, randomBytes } from "node:crypto";
import { lookup } from "node:dns/promises";
import http from "node:http";
import { isIPv4 } from "node:net";
import { gzipSync, gunzipSync } from "node:zlib";

export const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/iu;
export const plainLimit = 680_000;
const base64 = /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/u;
const loopback = new Set(["127.0.0.1", "localhost", "[::1]"]);
const localHostname = /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+local$/u;
const handshakeTimeout = 10_000;
const heartbeatCadence = 15_000;
const receiveTimeout = 45_000;
const watchdogCadence = 2_000;
const resumeGap = 6_000;
const resumeProbeTimeout = 4_000;
const outboundHighWater = 1_000_000;
const outboundDrainInterval = 50;
const outboundStallTimeout = 8_000;

export function decodeKey(value) {
  if (typeof value !== "string" || value.length !== 44 || !base64.test(value)) throw new Error("中转加密密钥格式无效");
  const key = Buffer.from(value, "base64");
  if (key.length !== 32) throw new Error("中转加密密钥格式无效");
  return key;
}

// Only offered by a file/chunk caller. The authenticated outer envelope is
// unchanged, but already-compressed APK bytes need no inner Base64 pass.
function packFile(message) {
  const { id, offset, sha256, data } = message.result;
  if (message.type !== "result" || message.ok !== true || !uuid.test(message.id) || !uuid.test(id) ||
      !Number.isSafeInteger(offset) || offset < 0 || !/^[a-f0-9]{64}$/u.test(sha256) ||
      typeof data !== "string" || data.length > 393216) throw new Error("Invalid file block");
  const header = Buffer.from(JSON.stringify({ request: message.id, id, offset, sha256 }));
  const bytes = Buffer.from(data, "base64");
  if (!bytes.length || bytes.length > 294912 || header.length > 512) throw new Error("Invalid file size");
  const prefix = Buffer.from([0, 70, 49, 0, 0]);
  prefix.writeUInt16BE(header.length, 3);
  return Buffer.concat([prefix, header, bytes]);
}

export function seal(key, message, compression = false, fileBlock = false) {
  let plain = fileBlock ? packFile(message) : Buffer.from(JSON.stringify(message));
  if (plain.length > plainLimit) throw new Error("内容超过单次传输上限");
  if (!fileBlock && compression && plain.length > 4096) {
    const data = gzipSync(plain, { level: 1 }).toString("base64");
    // Keep result IDs readable after decryption for other paired devices using older clients.
    const header = message.type === "result" ? { type: "result", id: message.id, ok: message.ok } : {};
    const packed = Buffer.from(JSON.stringify({ ...header, gzip: data }));
    if (packed.length < plain.length) plain = packed;
  }
  return JSON.stringify({ sealed: encryptEnvelope(key, plain).toString("base64") });
}

function encryptEnvelope(key, plain) {
  const nonce = randomBytes(12);
  const cipher = createCipheriv("aes-256-gcm", key, nonce);
  return Buffer.concat([nonce, cipher.update(plain), cipher.final(), cipher.getAuthTag()]);
}

// Reconstruct only the upload operation. The client cannot inject a method,
// destination path or a different set of parameters in a compact header.
function unpackUpload(plain, binary = false) {
  if (plain.length < 7 || plain[0] !== 0 || plain[1] !== 85 || plain[2] !== 49) throw new Error("Invalid block prefix");
  const length = plain.readUInt16BE(3), start = 5 + length;
  if (length > 512 || start >= plain.length || plain.length - start > 262144) throw new Error("Invalid upload size");
  const { id, uploadId, epoch, offset } = JSON.parse(plain.toString("utf8", 5, start));
  if (typeof id !== "string" || !uuid.test(id) || typeof uploadId !== "string" || !uuid.test(uploadId) ||
      typeof epoch !== "string" || epoch.length > 128 || !Number.isSafeInteger(offset) || offset < 0) {
    throw new Error("Invalid upload header");
  }
  return { id, method: "remote/attachment/chunk", ...(epoch ? { epoch } : {}),
    params: { uploadId, offset, data: binary ? plain.subarray(start) : plain.toString("base64", start) } };
}

export function unseal(key, sealed) {
  const maximum = Math.ceil((plainLimit + 28) / 3) * 4;
  // Per-character validation avoids regex recursion on large attachments.
  if (typeof sealed !== "string" || sealed.length < 40 || sealed.length > maximum || /[^A-Za-z0-9+/=]/u.test(sealed)) throw new Error("加密数据格式无效");
  return openEnvelope(key, Buffer.from(sealed, "base64"));
}

export function openUpload(key, frame) {
  if (!Buffer.isBuffer(frame) || frame.length > 262144 + 545) throw new Error("Invalid upload envelope");
  return openEnvelope(key, frame, true);
}

function openEnvelope(key, frame, uploadOnly = false) {
  if (frame.length < 28) throw new Error("加密数据格式无效");
  const cipher = createDecipheriv("aes-256-gcm", key, frame.subarray(0, 12));
  cipher.setAuthTag(frame.subarray(-16));
  const plain = Buffer.concat([cipher.update(frame.subarray(12, -16)), cipher.final()]);
  if (plain.length > plainLimit) throw new Error("加密内容过大");
  if (plain[0] === 0) return unpackUpload(plain, uploadOnly);
  if (uploadOnly) throw new Error("Only compact upload blocks are allowed");
  const frameData = JSON.parse(plain.toString("utf8"));
  if (typeof frameData?.gzip !== "string") return frameData;
  const decoded = gunzipSync(Buffer.from(frameData.gzip, "base64"), { maxOutputLength: plainLimit });
  const message = JSON.parse(decoded.toString("utf8"));
  if (frameData.type === "result" && (message?.type !== "result" || message.id !== frameData.id || message.ok !== frameData.ok)) {
    throw new Error("压缩回执格式无效");
  }
  return message;
}

function privateIpv4(host) {
  if (!isIPv4(host)) return false;
  const [first, second] = host.split(".").map(Number);
  return first === 10 || (first === 172 && second >= 16 && second <= 31) ||
    (first === 192 && second === 168) || (first === 100 && second >= 64 && second <= 127);
}

export function serviceUrl(value) {
  const url = new URL(value);
  if (url.username || url.password || url.search || url.hash) throw new Error("中转地址格式无效");
  if (url.protocol === "ws:") {
    const host = url.hostname;
    const original = /^ws:\/\/(\[[a-f0-9:]+\]|[a-z0-9.-]+)(?::[0-9]+)?(?:\/|$)/iu.exec(String(value));
    if (original?.[1].toLowerCase() !== host ||
        !(loopback.has(host) || privateIpv4(host) || (host.length <= 253 && localHostname.test(host)))) {
      throw new Error("公网中转必须使用 WSS，WS 仅支持局域网或回环地址");
    }
  } else if (url.protocol !== "wss:") throw new Error("中转地址必须使用 WSS");
  if (!["/", "/v1/desktop"].includes(url.pathname)) {
    throw new Error("中转地址应使用服务根地址或 /v1/desktop 路径");
  }
  url.pathname = "/v1/desktop";
  return url;
}

// Only honor a user-configured, credential-free loopback HTTPS proxy. Keep
// local endpoints direct. Scope Node's dispatcher to synchronous construction
// of this one socket; it is restored before any asynchronous work can run.
export function loopbackProxy(endpoint, env = process.env) {
  const url = new URL(endpoint);
  if (url.protocol !== "wss:" || loopback.has(url.hostname) || privateIpv4(url.hostname) ||
      url.hostname.endsWith(".local") || url.hostname.startsWith("127.") || url.hostname.startsWith("169.254.") ||
      url.hostname.includes(":") ||
      env.CODEX_REMOTE_DIRECT === "1" || env.NODE_USE_ENV_PROXY === "1") return null;
  const proxy = env.https_proxy || env.HTTPS_PROXY || "";
  if (!/^http:\/\/(?:127\.0\.0\.1|\[::1\]):[1-9][0-9]{0,4}\/?$/iu.test(proxy)) return null;
  try { return new URL(proxy).href; } catch { return null; }
}

export function relaySocket(endpoint, useProxy = true) {
  const proxy = useProxy && loopbackProxy(endpoint);
  let reset;
  if (proxy && typeof http.setGlobalProxyFromEnv === "function") {
    const skip = process.env.no_proxy || process.env.NO_PROXY || "";
    try {
      reset = http.setGlobalProxyFromEnv({ https_proxy: proxy, HTTPS_PROXY: proxy, no_proxy: skip, NO_PROXY: skip });
    } catch { /* Older Node versions retain their normal transport. */ }
  }
  try { return new WebSocket(endpoint); }
  finally { reset?.(); }
}

// Child sockets carry only authenticated file blocks. A fresh primary
// owns a fresh ticket. Never put credentials in query strings or replay queues.
export function fileLanes(endpoint, token, ticket, useProxy, receiveUpload) {
  const lanes = [];
  let idle, warm, cursor = 0, lastAttempt = 0, width = 4;
  const waiting = [];
  function close() {
    clearTimeout(idle);
    clearTimeout(warm);
    waiting.length = 0;
    for (const lane of lanes.splice(0)) {
      clearTimeout(lane.timeout);
      try { lane.ws.close(); } catch {}
    }
  }
  function dispatch(block) {
    let best, load = 768 * 1024;
    for (let i = 0; i < lanes.length; i++) {
      const lane = lanes[(cursor + i) % lanes.length];
      if (lane.ready && lane.ws.readyState === WebSocket.OPEN && lane.ws.bufferedAmount < load) {
        best = lane;
        load = lane.ws.bufferedAmount;
      }
    }
    if (!best) return false;
    cursor = (lanes.indexOf(best) + 1) % lanes.length;
    try { best.ws.send(block); return true; } catch { return false; }
  }
  function flush() {
    clearTimeout(warm);
    for (const { block, fallback } of waiting.splice(0)) if (!dispatch(block)) fallback();
  }
  function touch() {
    clearTimeout(idle);
    idle = setTimeout(close, 20000).unref();
  }
  function prepare(requested = width) {
    touch();
    const next = receiveUpload && requested === 8 ? 8 : 4;
    if (lanes.length >= next || (next <= width && Date.now() - lastAttempt < 4000)) return;
    width = next;
    lastAttempt = Date.now();
    while (lanes.length < width) {
      let ws;
      try { ws = relaySocket(endpoint, useProxy); } catch { return; }
      ws.binaryType = "arraybuffer";
      const lane = { ws, ready: false };
      lanes.push(lane);
      lane.timeout = setTimeout(() => ws.close(), 6000).unref();
      ws.onopen = () => {
        if (lanes.includes(lane)) ws.send(JSON.stringify({ lane: ticket, credential: token }));
      };
      ws.onmessage = ({data}) => {
        if (lane.ready && receiveUpload && data instanceof ArrayBuffer && lanes.includes(lane)) {
          try { receiveUpload(Buffer.from(data)); touch(); } catch { ws.close(); }
          return;
        }
        if (data !== '{"type":"fileReady"}' || !lanes.includes(lane)) { ws.close(); return; }
        clearTimeout(lane.timeout);
        lane.ready = true;
        if (lanes.every(item => item.ready)) flush();
      };
      ws.onerror = () => {};
      ws.onclose = () => {
        clearTimeout(lane.timeout);
        const index = lanes.indexOf(lane);
        if (index >= 0) lanes.splice(index, 1);
      };
    }
  }
  return { prepare, close, send(block, fallback) {
    prepare();
    if (Date.now() - lastAttempt < 1500 && lanes.some(lane => !lane.ready) && waiting.length < 8) {
      if (!waiting.length) warm = setTimeout(flush, 1500).unref();
      waiting.push({ block, fallback });
      return true;
    }
    return dispatch(block);
  } };
}

export function connectRelay(config, receive, onPeer = () => {}, onConnection = () => {}) {
  const url = serviceUrl(config.relayUrl);
  const key = decodeKey(config.key);
  if (typeof config.token !== "string" || config.token.length < 24 || config.token.length > 256 || /\s/u.test(config.token)) throw new Error("中转连接凭据格式无效");
  const lan = url.protocol === "ws:" && (config.lanMode === true || !loopback.has(url.hostname));
  const verifier = lan ? createHash("sha256").update(config.token, "utf8").digest() : null;
  let active;
  let reconnect;
  let stopped = false;
  let delay = 250;
  let attempts = 0;
  let proxyBackoff = 0;
  let phase = "connecting";
  let code;
  let lastHeartbeat = 0;
  let retryAt = null;
  const maxReplayBuffer = 128;
  const replayTtlMs = 30_000;
  const outboundBuffer = [];

  function cancelDrain(attempt) {
    if (attempt.drainTimer) clearTimeout(attempt.drainTimer);
    attempt.drainTimer = undefined;
    attempt.backpressureSince = undefined;
  }

  function waitForDrain(attempt, now) {
    attempt.backpressureSince ??= now;
    if (now - attempt.backpressureSince >= outboundStallTimeout) {
      retire(attempt, 4008, "Stream recovery required");
      return;
    }
    attempt.drainTimer ??= setTimeout(() => {
      attempt.drainTimer = undefined;
      flushOutbound(attempt);
    }, outboundDrainInterval).unref();
  }

  function flushOutbound(attempt) {
    if (!attempt?.ready || active !== attempt || !attempt.peer || attempt.socket?.readyState !== WebSocket.OPEN) return;
    const now = Date.now();
    while (outboundBuffer.length > 0) {
      const next = outboundBuffer[0];
      if (now - next.queuedAt > replayTtlMs) {
        outboundBuffer.shift();
        continue;
      }
      if (attempt.socket.bufferedAmount > outboundHighWater) {
        waitForDrain(attempt, now);
        return;
      }
      cancelDrain(attempt);
      try {
        attempt.socket.send(next.sealed);
        next.sent = true;
        outboundBuffer.shift();
      } catch {
        retire(attempt, 4000, "Relay send failed");
        return;
      }
    }
    cancelDrain(attempt);
  }

  function report(next, observed) {
    phase = next === "closed" ? "offline" : next;
    if (next === "closed") code = observed;
    if (next === "ready") code = undefined;
    try { onConnection({ phase: next, reconnects: attempts - 1, code: observed }); } catch {}
  }

  function retire(attempt, code, reason, observedCode = code) {
    if (active !== attempt) return;
    active = undefined;
    if (!stopped && !attempt.ready && attempt.useProxy) proxyBackoff = Date.now() + 5 * 60_000;
    clearTimeout(attempt.handshake);
    clearInterval(attempt.watchdog);
    attempt.files?.close();
    cancelDrain(attempt);
    if (code !== undefined) attempt.socket?.close(code, reason);
    if (!stopped) {
      const wait = delay + Math.floor(Math.random() * 180);
      retryAt = Date.now() + wait;
      reconnect = setTimeout(start, wait).unref();
      delay = Math.min(delay * 2, 8000);
    }
    report("closed", observedCode);
    if (!stopped) onPeer(false);
  }

  function send(attempt, frame) {
    try { attempt.socket.send(JSON.stringify(frame)); }
    catch { retire(attempt, 4000, "Relay send failed"); }
  }

  function watchdog(attempt) {
    if (active !== attempt) return;
    const now = Date.now();
    const resumed = now - attempt.lastCheck > resumeGap;
    attempt.lastCheck = now;
    if (attempt.heartbeat && (now - attempt.received >= receiveTimeout ||
        (attempt.resumeDeadline && now >= attempt.resumeDeadline))) {
      retire(attempt, 4000, "Relay heartbeat expired");
    } else if (resumed && !attempt.heartbeat) {
      // Old relays do not expose control-frame Pongs to Node's WebSocket API.
      retire(attempt, 4000, "Desktop resumed");
    } else if (attempt.heartbeat && (resumed || now - attempt.lastPing >= heartbeatCadence)) {
      if (resumed) attempt.resumeDeadline = now + resumeProbeTimeout;
      attempt.lastPing = now;
      send(attempt, { type: "ping" });
    }
  }

  function attach(attempt, endpoint) {
    if (active !== attempt) return;
    let socket;
    try {
      const primary = new URL(endpoint);
      if (!lan) primary.search = "?files=1&duplex=1";
      attempt.useProxy = Date.now() >= proxyBackoff && Boolean(loopbackProxy(primary));
      socket = relaySocket(primary, attempt.useProxy);
    }
    catch { retire(attempt, 4000, "Relay connection failed"); return; }
    attempt.socket = socket;
    socket.addEventListener("open", () => {
      if (active === attempt) send(attempt, lan ? { type: "hello" } : { token: config.token });
    });
    socket.addEventListener("message", ({ data }) => {
      if (active !== attempt || typeof data !== "string") return;
      try {
        const frame = JSON.parse(data);
        if (!attempt.ready) {
          if (lan && !attempt.authenticated && frame.type === "challenge" &&
              typeof frame.nonce === "string" && /^[A-Za-z0-9_-]{22,86}$/u.test(frame.nonce)) {
            const proof = createHmac("sha256", verifier).update(`codex-remote-lan-v1:desktop:${frame.nonce}`).digest("hex");
            attempt.authenticated = true;
            send(attempt, { type: "authenticate", proof });
          } else if (attempt.authenticated && frame.type === "ready") {
            attempt.ready = true;
            if (!lan && typeof frame.fileTicket === "string" && /^[a-f0-9]{64}$/u.test(frame.fileTicket)) {
              attempt.duplex = frame.duplex === 8;
              attempt.files = fileLanes(endpoint, config.token, frame.fileTicket, attempt.useProxy,
                attempt.duplex ? bytes => {
                  if (active === attempt && attempt.peer) receive(openUpload(key, bytes));
                } : undefined);
            }
            attempt.heartbeat = frame.heartbeat === true;
            attempt.received = attempt.lastCheck = attempt.lastPing = Date.now();
            lastHeartbeat = attempt.received;
            delay = 250;
            clearTimeout(attempt.handshake);
            attempt.watchdog = setInterval(() => watchdog(attempt), watchdogCadence);
            attempt.watchdog.unref();
            report("ready");
          }
          return;
        }
        if (frame.type === "peer" && typeof frame.online === "boolean") {
          attempt.peer = frame.online;
          attempt.phoneCount = !attempt.peer ? 0 : Number.isInteger(frame.count) && frame.count >= 1 && frame.count <= 4 ? frame.count : 1;
          if (attempt.peer) flushOutbound(attempt);
          else cancelDrain(attempt);
          if (active === attempt) onPeer(attempt.peer);
        } else if (typeof frame.sealed === "string") {
          const command = unseal(key, frame.sealed);
          if (!attempt.duplex && command && typeof command === "object") {
            delete command.uploadLanes;
            delete command.wideDownload;
          }
          receive(command);
        }
        else if (frame.type === "pong" && attempt.heartbeat) lastHeartbeat = Date.now();
        else return;
        attempt.received = Date.now();
        attempt.resumeDeadline = 0;
      } catch {}
    });
    socket.addEventListener("error", () => retire(attempt, 4000, "Relay transport failed"));
    socket.addEventListener("close", (event) => retire(attempt, undefined, undefined, event.code));
  }

  function start() {
    if (stopped) return;
    retryAt = null;
    attempts += 1;
    report("connecting");
    const attempt = { authenticated: !lan, ready: false, peer: false, resumeDeadline: 0 };
    active = attempt;
    attempt.handshake = setTimeout(() => retire(attempt, 4000, "Relay handshake expired"), handshakeTimeout);
    attempt.handshake.unref();
    if (lan && localHostname.test(url.hostname)) {
      // Pin the socket to the checked result so DNS cannot change it after validation.
      lookup(url.hostname, { all: true, family: 4 }).then((answers) => {
        const address = answers.find((answer) => privateIpv4(answer.address))?.address;
        if (!address) { retire(attempt, 4000, "Relay hostname has no private address"); return; }
        const endpoint = new URL(url);
        endpoint.hostname = address;
        attach(attempt, endpoint);
      }, () => retire(attempt, 4000, "Relay hostname lookup failed"));
    } else attach(attempt, url);
  }

  start();
  return {
    status() { return { phase, code, lastHeartbeat, retryAt, phoneCount: active?.phoneCount ?? 0 }; },
    sendControl(frame) {
      const attempt = active;
      if (attempt?.ready && attempt.socket.readyState === WebSocket.OPEN) {
        try { attempt.socket.send(JSON.stringify(frame)); return true; } catch {}
      }
      return false;
    },
    deliver(message, { gzip = false, fileBlock = false, prepareLanes = false, parallel = false } = {}) {
      const attempt = active;
      if (attempt?.files && attempt.peer) {
        if (prepareLanes) attempt.files.prepare(prepareLanes);
        if (parallel && fileBlock) {
          try {
            const block = encryptEnvelope(key, packFile(message));
            if (attempt.files.send(block, () => {
              if (attempt === active && attempt.peer) this.deliver(message, { fileBlock: true });
            })) return true;
          } catch { return false; }
        }
      }
      let sealed;
      try { sealed = seal(key, message, gzip, fileBlock); } catch { return false; }
      // A request can arrive before the relay's presence update reaches this socket.
      if (attempt?.ready && !attempt.peer && message.type === "result" &&
          attempt.socket.readyState === WebSocket.OPEN && attempt.socket.bufferedAmount <= outboundHighWater) {
        try { attempt.socket.send(sealed); return true; }
        catch { retire(attempt, 4000, "Relay send failed"); }
      }
      if (!stopped && (message.type === "event" || message.type === "result")) {
        const frame = { sealed, queuedAt: Date.now(), sent: false };
        outboundBuffer.push(frame);
        while (outboundBuffer.length > maxReplayBuffer) outboundBuffer.shift();
        flushOutbound(attempt);
        return frame.sent;
      }
      return false;
    },
    close() {
      stopped = true;
      clearTimeout(reconnect);
      retryAt = null;
      if (active) retire(active, 1000, "Bridge closed");
    },
  };
}
