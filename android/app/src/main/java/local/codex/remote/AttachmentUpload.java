package local.codex.remote;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Arrays;
import java.util.Base64;

final class AttachmentUpload {
    static final String START = "remote/attachment/start";
    static final String STATUS = "remote/attachment/status";
    static final String CHUNK = "remote/attachment/chunk";
    private static final int MIN_RETRY_CHUNK = 16 * 1024;
    private static final long[] RETRY_DELAYS = {300, 750, 1500, 3000, 6000, 8000};

    record Reply(JSONObject result, String error) {}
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
            waitToRetry(reply.error(), attempt);
        }
    }

    Receipt chunk(String uploadId, int offset, byte[] buffer, int count, int chunkSize)
        throws InterruptedException, Failure {
        int length = count;
        for (int attempt = 0; ; attempt++) {
            byte[] bytes = length == buffer.length ? buffer : Arrays.copyOf(buffer, length);
            String encoded = Base64.getEncoder().encodeToString(bytes);
            Reply reply = exchange.send(CHUNK, Json.of("uploadId", uploadId, "offset", offset, "data", encoded));
            int end = offset + length;
            if (reply.error() == null) {
                int confirmed = checkedOffset(reply, end, resumable ? offset + count : end);
                return new Receipt(confirmed, chunkSize);
            }
            if (!isTemporary(reply.error())) throw new Failure(reply.error());
            if (resumable) {
                Reply progress = exchange.send(STATUS, Json.of("uploadId", uploadId));
                if (progress.error() == null) {
                    int confirmed = checkedOffset(progress, offset, offset + count);
                    if (confirmed > offset) return new Receipt(confirmed, chunkSize);
                } else if (!isTemporary(progress.error())) throw new Failure(progress.error());
                // If the link stays slow, a shorter retry is safe even when the first write arrived.
                if (reply.error().startsWith("电脑回复超时") && length > MIN_RETRY_CHUNK) {
                    chunkSize = Math.max(MIN_RETRY_CHUNK, length / 2);
                    length = chunkSize;
                }
            }
            waitToRetry(reply.error(), attempt);
        }
    }

    private static int checkedOffset(Reply reply, int first, int last) throws Failure {
        long confirmed = reply.result() == null ? -1 : reply.result().optLong("received", -1);
        if (confirmed < first || confirmed > last) throw new Failure("电脑返回的上传进度不一致，请重试。");
        return (int)confirmed;
    }

    private void waitToRetry(String error, int attempt) throws InterruptedException, Failure {
        if (!isTemporary(error) || attempt >= RETRY_DELAYS.length) throw new Failure(error);
        pause.await(RETRY_DELAYS[attempt]);
    }

    static boolean isTemporary(String error) {
        return error != null && (
            error.startsWith("电脑回复超时") || error.startsWith("连接尚未就绪") ||
            error.startsWith("电脑尚未连接或正在同步") || error.startsWith("连接已断开") || error.startsWith("连接已重置") ||
            error.startsWith("电脑连接中断") || error.startsWith("电脑暂未连接") ||
            error.startsWith("电脑接收繁忙") || error.startsWith("消息未能发送") ||
            error.startsWith("等待电脑返回上一批") || error.startsWith("上一分块仍在处理") ||
            error.startsWith("电脑正在准备附件上传"));
    }

    static final class Failure extends IOException {
        Failure(String reason) { super(reason); }
    }
}
