import { readFileSync } from "node:fs";
import { basename, dirname } from "node:path";
import { unseal, decodeKey } from "../desktop/protocol.mjs";

const path = process.env.CODEX_REMOTE_DESKTOP_CONFIG;
if (!path || basename(dirname(path)) !== "codex-home" || !basename(dirname(dirname(path))).startsWith("codex-remote-usb-")) {
  throw new Error("Receipt fault injection requires an isolated preview configuration");
}
const config = JSON.parse(readFileSync(path, "utf8"));
if (new URL(config.relayUrl).hostname !== "127.0.0.1") throw new Error("Receipt fault injection is loopback-only");
const key = decodeKey(config.key);
const Socket = globalThis.WebSocket;
const dropUploadReceipt = process.env.CODEX_REMOTE_PREVIEW_DROP_UPLOAD_ACK === "1";
const dropQueueReceipt = process.env.CODEX_REMOTE_PREVIEW_DROP_QUEUE_ACK === "1";
const delayStartReceipt = process.env.CODEX_REMOTE_PREVIEW_DELAY_START_ACK === "1";
const queueWrites = new Set(["thread/queue/reorder", "thread/queue/delete", "thread/queue/start"]);
const queueReceipts = new Map();
const droppedQueueReceipts = new Set();
const droppedUploads = new Set();
let uploadChunk;
let targetId;
let dropped = false;
const delayedStarts = new Set();

function decode(packet) {
  try {
    const { sealed } = JSON.parse(packet);
    return typeof sealed === "string" ? unseal(key, sealed) : undefined;
  } catch { return undefined; }
}

globalThis.WebSocket = class PreviewSocket extends Socket {
  constructor(...args) {
    super(...args);
    this.addEventListener("message", ({ data }) => {
      const request = decode(data);
      if (dropUploadReceipt && request?.method === "remote/attachment/chunk" && request.params?.offset > 0 &&
          !droppedUploads.has(request.params.uploadId)) {
        uploadChunk = { id: request.id, uploadId: request.params.uploadId, offset: request.params.offset };
      }
      if (dropQueueReceipt && queueWrites.has(request?.method) && !droppedQueueReceipts.has(request.id)) {
        queueReceipts.set(request.id, request.method);
      }
      if (!targetId && request?.method === "turn/start" &&
          request.params?.input?.some((item) => item.type === "text" && item.text === "preview-drop-ack")) targetId = request.id;
      if (delayStartReceipt && request?.method === "turn/start" &&
          request.params?.input?.some((item) => item.type === "text" && item.text === "preview-format-reading-position")) {
        delayedStarts.add(request.id);
      }
    });
  }

  send(packet) {
    if (delayedStarts.size) {
      const message = decode(packet);
      if (message?.type === "result" && delayedStarts.delete(message.id) && message.ok === true) {
        process.stderr.write("Long reply fixture delayed the normal send acknowledgement\n");
        setTimeout(() => {
          if (this.readyState === Socket.OPEN) super.send(packet);
        }, 4_000).unref();
        return;
      }
    }
    if (queueReceipts.size) {
      const message = decode(packet);
      const method = message?.type === "result" ? queueReceipts.get(message.id) : undefined;
      if (method) {
        queueReceipts.delete(message.id);
        if (message.ok === true) {
          droppedQueueReceipts.add(message.id);
          process.stderr.write(`Queue fixture dropped one successful ${method} receipt\n`);
          return;
        }
      }
    }
    if (uploadChunk) {
      const message = decode(packet);
      if (message?.type === "result" && message.id === uploadChunk.id && message.ok === true) {
        droppedUploads.add(uploadChunk.uploadId);
        process.stderr.write(`Upload fixture held an acknowledgement after offset ${uploadChunk.offset}\n`);
        uploadChunk = undefined;
        return;
      }
    }
    if (!dropped && targetId) {
      const message = decode(packet);
      if (message?.type === "result" && message.id === targetId && message.ok === true) {
        dropped = true;
        process.stderr.write("V3 fixture dropped one successful turn receipt\n");
        return;
      }
    }
    return super.send(packet);
  }
};
