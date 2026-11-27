import { createCipheriv, createDecipheriv, randomBytes } from "node:crypto";

export const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/iu;
export const plainLimit = 680_000;
const base64 = /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/u;

export function decodeKey(value) {
  if (typeof value !== "string" || value.length !== 44 || !base64.test(value)) throw new Error("中转加密密钥格式无效");
  const key = Buffer.from(value, "base64");
  if (key.length !== 32) throw new Error("中转加密密钥格式无效");
  return key;
}

export function seal(key, message) {
  const plain = Buffer.from(JSON.stringify(message));
  if (plain.length > plainLimit) throw new Error("内容超过单次传输上限");
  const nonce = randomBytes(12);
  const cipher = createCipheriv("aes-256-gcm", key, nonce);
  return JSON.stringify({ sealed: Buffer.concat([nonce, cipher.update(plain), cipher.final(), cipher.getAuthTag()]).toString("base64") });
}

export function unseal(key, sealed) {
  const maximum = Math.ceil((plainLimit + 28) / 3) * 4;
  // Per-character validation avoids regex recursion on large attachments.
  if (typeof sealed !== "string" || sealed.length < 40 || sealed.length > maximum || /[^A-Za-z0-9+/=]/u.test(sealed)) throw new Error("加密数据格式无效");
  const frame = Buffer.from(sealed, "base64");
  if (frame.length < 28) throw new Error("加密数据格式无效");
  const cipher = createDecipheriv("aes-256-gcm", key, frame.subarray(0, 12));
  cipher.setAuthTag(frame.subarray(-16));
  const plain = Buffer.concat([cipher.update(frame.subarray(12, -16)), cipher.final()]);
  if (plain.length > plainLimit) throw new Error("加密内容过大");
  return JSON.parse(plain.toString("utf8"));
}

export function serviceUrl(value) {
  const url = new URL(value);
  if (url.username || url.password || url.search || url.hash) throw new Error("中转地址格式无效");
  const local = ["127.0.0.1", "localhost", "[::1]"].includes(url.hostname);
  if (url.protocol !== "wss:" && !(local && url.protocol === "ws:")) throw new Error("中转地址必须使用 WSS");
  if (!["/", "/v1/desktop"].includes(url.pathname)) {
    throw new Error("中转地址应使用服务根地址或 /v1/desktop 路径");
  }
  url.pathname = "/v1/desktop";
  return url;
}

export function connectRelay(config, receive, onPeer = () => {}) {
  const url = serviceUrl(config.relayUrl);
  const key = decodeKey(config.key);
  if (typeof config.token !== "string" || config.token.length < 24 || config.token.length > 256 || /\s/u.test(config.token)) throw new Error("中转连接凭据格式无效");
  let ws;
  let reconnect;
  let handshake;
  let ready = false;
  let peer = false;
  let stopped = false;
  let delay = 250;

  function start() {
    if (stopped) return;
    const connection = new WebSocket(url);
    ws = connection;
    handshake = setTimeout(() => connection.close(), 10_000);
    handshake.unref();
    connection.addEventListener("open", () => connection.send(JSON.stringify({ token: config.token })));
    connection.addEventListener("message", ({ data }) => {
      if (ws !== connection || typeof data !== "string") return;
      try {
        const frame = JSON.parse(data);
        if (frame.type === "ready") {
          ready = true;
          delay = 250;
          clearTimeout(handshake);
        } else if (ready && frame.type === "peer" && typeof frame.online === "boolean") {
          peer = frame.online;
          onPeer(peer);
        } else if (ready && typeof frame.sealed === "string") receive(unseal(key, frame.sealed));
      } catch {}
    });
    connection.addEventListener("error", () => {});
    connection.addEventListener("close", () => {
      if (ws !== connection) return;
      ready = false;
      peer = false;
      onPeer(false);
      clearTimeout(handshake);
      if (stopped) return;
      reconnect = setTimeout(start, delay + Math.floor(Math.random() * 180));
      reconnect.unref();
      delay = Math.min(delay * 2, 8000);
    });
  }

  start();
  return {
    deliver(message) {
      // A request can arrive before the relay's presence update reaches this socket.
      if (ready && (peer || message.type === "result") && ws?.readyState === WebSocket.OPEN) {
        if (ws.bufferedAmount > 1_000_000) ws.close(4008, "Stream recovery required");
        else try { ws.send(seal(key, message)); return true; } catch {}
      }
      return false;
    },
    close() {
      stopped = true;
      clearTimeout(reconnect);
      clearTimeout(handshake);
      ws?.close();
    },
  };
}
