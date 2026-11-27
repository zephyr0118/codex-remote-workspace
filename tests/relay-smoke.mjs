import assert from "node:assert/strict";
import { createCipheriv, createDecipheriv, randomBytes } from "node:crypto";
import { performance } from "node:perf_hooks";

const origin = new URL(process.env.CODEX_RELAY_TEST_URL ?? "ws://127.0.0.1:18765");
const desktopToken = process.env.CODEX_RELAY_TEST_DESKTOP;
const phoneToken = process.env.CODEX_RELAY_TEST_PHONE;
assert(desktopToken && phoneToken && desktopToken !== phoneToken, "Provide two test role tokens.");

class Peer {
  queue = [];
  waiter;
  constructor(role) {
    this.socket = new WebSocket(new URL("/v1/" + role, origin));
    this.socket.addEventListener("message", ({ data }) => {
      const message = { data, json: JSON.parse(data) };
      if (this.waiter) this.waiter(message);
      else this.queue.push(message);
    });
  }
  async open(token) {
    await event(this.socket, "open");
    this.socket.send(JSON.stringify({ token }));
    assert.equal((await this.read()).json.type, "ready");
    return this;
  }
  read() {
    if (this.queue.length) return Promise.resolve(this.queue.shift());
    assert.equal(this.waiter, undefined);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.waiter = undefined;
        reject(new Error("Timed out waiting for a relay message."));
      }, 5000);
      this.waiter = (value) => {
        clearTimeout(timer);
        this.waiter = undefined;
        resolve(value);
      };
    });
  }
  async matching(predicate) {
    for (let index = 0; index < 12; index++) {
      const message = await this.read();
      if (predicate(message.json)) return message;
    }
    throw new Error("The expected relay message did not arrive.");
  }
  close() {
    this.socket.close();
  }
}

function event(socket, type) {
  return new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(new Error("Timed out waiting for websocket " + type)), 6000);
    socket.addEventListener(type, (value) => {
      clearTimeout(timeout);
      resolve(value);
    }, { once: true });
  });
}

const key = randomBytes(32);
function seal(input) {
  const nonce = randomBytes(12);
  const cipher = createCipheriv("aes-256-gcm", key, nonce);
  return Buffer.concat([nonce, cipher.update(input), cipher.final(), cipher.getAuthTag()]).toString("base64");
}
function open(input) {
  const bytes = Buffer.from(input, "base64");
  const decipher = createDecipheriv("aes-256-gcm", key, bytes.subarray(0, 12));
  decipher.setAuthTag(bytes.subarray(-16));
  return Buffer.concat([decipher.update(bytes.subarray(12, -16)), decipher.final()]).toString("utf8");
}

const health = new URL("/healthz", origin);
health.protocol = origin.protocol === "wss:" ? "https:" : "http:";
assert((await fetch(health, { signal: AbortSignal.timeout(6000) })).ok, "Relay health endpoint failed.");

const unauthorized = new WebSocket(new URL("/v1/desktop", origin));
await event(unauthorized, "open");
const badRoleClosed = event(unauthorized, "close");
unauthorized.send(JSON.stringify({ token: phoneToken }));
await badRoleClosed;

const desktop = await new Peer("desktop").open(desktopToken);
const phone = await new Peer("phone").open(phoneToken);
try {
  await Promise.all([
    desktop.matching((message) => message.type === "peer" && message.online),
    phone.matching((message) => message.type === "peer" && message.online),
  ]);
  const timings = [];
  for (let i = 0; i < 100; i++) {
    const request = JSON.stringify({ id: "sample-" + i, method: "thread/read", params: { threadId: "测试会话" } });
    const frame = JSON.stringify({ sealed: seal(request) });
    const start = performance.now();
    phone.socket.send(frame);
    const delivered = await desktop.matching((message) => typeof message.sealed === "string");
    assert.equal(delivered.data, frame, "Relay changed the encrypted frame.");
    assert.equal(open(delivered.json.sealed), request);
    desktop.socket.send(JSON.stringify({ sealed: seal(request) }));
    const returned = await phone.matching((message) => typeof message.sealed === "string");
    assert.equal(open(returned.json.sealed), request);
    timings.push(performance.now() - start);
  }
  phone.close();
  await desktop.matching((message) => message.type === "peer" && !message.online);
  const rejoined = await new Peer("phone").open(phoneToken);
  try {
    await desktop.matching((message) => message.type === "peer" && message.online);
  } finally {
    rejoined.close();
  }
  timings.sort((a, b) => a - b);
  console.log(JSON.stringify({
    passing: ["health", "role separation", "opaque bytes", "bidirectional GCM", "disconnect and reconnect"],
    samples: timings.length,
    medianRelayRoundTripMs: +timings[49].toFixed(3),
    p95RelayRoundTripMs: +timings[94].toFixed(3),
  }));
} finally {
  phone.close();
  desktop.close();
}
