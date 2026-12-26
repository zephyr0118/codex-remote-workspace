package local.codex.remote;

import org.json.JSONObject;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.IntConsumer;
import java.util.Arrays;
import java.util.Base64;

final class AttachmentUpload {
    static final String START = "remote/attachment/start";
    static final String STATUS = "remote/attachment/status";
    static final String CHUNK = "remote/attachment/chunk";
    private static final int MIN_RETRY_CHUNK = 16 * 1024;
    private static final long[] RETRY_DELAYS = {300, 750, 1_500, 3_000, 6_000, 8_000, 8_000, 8_000, 8_000, 8_000, 8_000};

    record Reply(JSONObject result, String error, String code) {
        Reply(JSONObject result, String error) { this(result, error, null); }
    }
    record Receipt(int received, int chunkSize) {}
    interface Exchange { Reply send(String method, JSONObject arguments) throws InterruptedException; }
    interface Pause { void await(long millis) throws InterruptedException; }

    private final Exchange exchange;
    private final Pause pause;
    private final boolean resumable;

    AttachmentUpload(Exchange exchange, Pause pause, boolean resumable) {
        this.exchange = exchange;
        this.pause = pause;
        this.resumable = resumable;
    }

    String start(String threadId, String name, int bytes, String uploadId) throws InterruptedException, Failure {
        JSONObject args = resumable
            ? Json.of("threadId", threadId, "name", name, "bytes", bytes, "uploadId", uploadId)
            : Json.of("threadId", threadId, "name", name, "bytes", bytes);
        for (int attempt = 0; ; attempt++) {
            Reply reply = exchange.send(START, args);
            if (reply.error() == null) {
                String returnedId = Json.string(reply.result(), "uploadId");
                if (returnedId.isEmpty() || (resumable && !uploadId.equals(returnedId))) {
                    throw new Failure("电脑未确认本次附件上传，请重试。");
                }
                return returnedId;
            }
            if (!resumable) throw new Failure(reply.error());
            waitToRetry(reply, attempt);
        }
    }

    Receipt chunk(String uploadId, int offset, byte[] buffer, int count, int chunkSize)
        throws InterruptedException, Failure {
        int length = count;
        int attempt = 0;
        while (true) {
            byte[] bytes = length == buffer.length ? buffer : Arrays.copyOf(buffer, length);
            String encoded = Base64.getEncoder().encodeToString(bytes);
            Reply reply = exchange.send(CHUNK, Json.of("uploadId", uploadId, "offset", offset, "data", encoded));
            int end = offset + length;
            if (reply.error() == null) {
                int confirmed = checkedOffset(reply, end, resumable ? offset + count : end);
                return new Receipt(confirmed, chunkSize);
            }
            if (!isTemporary(reply.error(), reply.code())) throw new Failure(reply.error());
            if (resumable) {
                while (true) {
                    Reply progress = exchange.send(STATUS, Json.of("uploadId", uploadId));
                    if (progress.error() == null) {
                        int confirmed = checkedOffset(progress, offset, offset + count);
                        if (confirmed > offset) return new Receipt(confirmed, chunkSize);
                        break;
                    }
                    // Wait for a confirmed desktop offset before sending any more bytes.
                    waitToRetry(progress, attempt++);
                }
                // If the link stays slow, a shorter retry is safe even when the first write arrived.
                if (("TIMEOUT".equals(reply.code()) || reply.error().startsWith("电脑回复超时")) && length > MIN_RETRY_CHUNK) {
                    chunkSize = Math.max(MIN_RETRY_CHUNK, length / 2);
                    length = chunkSize;
                }
            }
            waitToRetry(reply, attempt++);
        }
    }

    interface Submit { CompletableFuture<Reply> send(String method, JSONObject args) throws InterruptedException; }
    private record Flight(int end, CompletableFuture<Reply> reply) {}

    // Only report contiguous, acknowledged bytes. Drain a broken window before
    // asking for the committed prefix and falling back to stop-and-wait.
    int pipeline(String id, RandomAccessFile file, int size, int chunk, int width, Submit submit,
                 IntConsumer progress) throws IOException, InterruptedException {
        ArrayDeque<Flight> queue = new ArrayDeque<>();
        int sent = 0, confirmed = 0;
        boolean recovering = false;
        while (confirmed < size) {
            while (!recovering && sent < size && queue.size() < width) {
                byte[] block = new byte[Math.min(chunk, size - sent)];
                file.readFully(block);
                // The link serializes this private block once, after capability negotiation.
                JSONObject args = Json.of("uploadId", id, "offset", sent, "uploadBytes", block);
                sent += block.length;
                queue.addLast(new Flight(sent, submit.send(CHUNK, args)));
            }
            if (queue.isEmpty()) break;
            Flight first = queue.removeFirst();
            Reply reply;
            try { reply = first.reply().get(); }
            catch (ExecutionException e) { throw new IOException(e); }
            if (recovering) continue;
            if (reply.error() != null) {
                if (!isTemporary(reply.error(), reply.code())) throw new Failure(reply.error());
                recovering = true;
                continue;
            }
            confirmed = checkedOffset(reply, first.end(), first.end());
            progress.accept(confirmed);
        }
        if (!recovering) return confirmed;
        for (int attempt = 0; ; attempt++) {
            Reply status = exchange.send(STATUS, Json.of("uploadId", id));
            if (status.error() == null) {
                int committed = checkedOffset(status, confirmed, sent);
                progress.accept(committed);
                return committed;
            }
            waitToRetry(status, attempt);
        }
    }

    private static int checkedOffset(Reply reply, int first, int last) throws Failure {
        long confirmed = reply.result() == null ? -1 : reply.result().optLong("received", -1);
        if (confirmed < first || confirmed > last) throw new Failure("电脑返回的上传进度不一致，请重试。");
        return (int)confirmed;
    }

    private void waitToRetry(Reply reply, int attempt) throws InterruptedException, Failure {
        if (!isTemporary(reply.error(), reply.code()) || attempt >= RETRY_DELAYS.length) throw new Failure(reply.error());
        pause.await(RETRY_DELAYS[attempt]);
    }

    static boolean isTemporary(String error) {
        return isTemporary(error, null);
    }

    static boolean isTemporary(String error, String code) {
        return error != null && (
            "CONNECTION_LOST".equals(code) || "TIMEOUT".equals(code) || "LOCAL_BUSY".equals(code) ||
            "BRIDGE_BUSY".equals(code) || "NOT_READY".equals(code) ||
            error.startsWith("电脑回复超时") || error.startsWith("连接尚未就绪") ||
            error.startsWith("电脑尚未连接或正在同步") || error.startsWith("连接已断开") || error.startsWith("连接已重置") ||
            error.startsWith("电脑连接中断") || error.startsWith("电脑暂未连接") ||
            error.startsWith("电脑接收繁忙") || error.startsWith("消息未能发送") ||
            error.startsWith("等待电脑返回上一批") || error.startsWith("上一分块仍在处理") ||
            error.startsWith("电脑正在准备附件上传") || error.startsWith("手机网络已断开"));
    }

    static final class Failure extends IOException {
        Failure(String reason) { super(reason); }
    }
}
