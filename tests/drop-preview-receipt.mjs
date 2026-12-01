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
const droppedUploads = new Set();
let uploadChunk;
let targetId;
let dropped = false;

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
      if (!targetId && request?.method === "turn/start" &&
          request.params?.input?.some((item) => item.type === "text" && item.text === "preview-drop-ack")) targetId = request.id;
    });
  }

  send(packet) {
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
