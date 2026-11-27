package local.codex.remote;

import android.os.Handler;
import android.util.Base64;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/** Sends a batch of app-private file snapshots. There is at most one chunk awaiting a reply. */
public final class AttachmentTransfer {
    private static final String START = "remote/attachment/start";
    private static final String CHUNK = "remote/attachment/chunk";
    private static final String CANCEL = "remote/attachment/cancel";
    private static final int MAX_CHUNK = 256 * 1024;

    public record Part(String name, File snapshot, int bytes) {}
    private record Reply(JSONObject result, String error) {}
    public interface Call { void send(String method, JSONObject params, RemoteLink.Result callback); }
    public interface Listener {
        void progress(int sent, int total);
        void done(List<String> uploadIds, String error, boolean canceled);
    }

    private final Handler main;
    private final Call remote;
    private final Thread worker;
    private volatile boolean canceled;

    public AttachmentTransfer(Handler main, Call remote, String threadId, List<Part> parts, int chunkSize,
                       Listener listener) {
        this.main = main;
        this.remote = remote;
        int chunk = Math.min(MAX_CHUNK, chunkSize);
        if (chunk < 1 || parts.isEmpty()) throw new IllegalArgumentException("Missing upload parts or chunk size");
        worker = new Thread(() -> run(threadId, parts, chunk, listener), "document-upload");
    }

    public void start() { worker.start(); }

    public void cancel() {
        canceled = true;
        worker.interrupt();
    }

    private void run(String threadId, List<Part> parts, int chunk, Listener listener) {
        List<String> ids = new ArrayList<>();
        int total = 0;
        for (Part part : parts) total += part.bytes;
        int sent = 0;
        int reported = -1;
        String problem = null;
        byte[] buffer = new byte[chunk];
        try {
            for (Part part : parts) {
                Reply started = request(START, Json.of("threadId", threadId, "name", part.name, "bytes", part.bytes));
                requireSuccess(started);
                String uploadId = Json.string(started.result, "uploadId");
                if (uploadId.isEmpty()) throw new IOException("电脑没有返回上传编号，请重试。");
                ids.add(uploadId);
                try (DataInputStream source = new DataInputStream(new FileInputStream(part.snapshot))) {
                    int offset = 0;
                    while (offset < part.bytes) {
                        if (canceled) throw new InterruptedException();
                        int count = Math.min(buffer.length, part.bytes - offset);
                        source.readFully(buffer, 0, count);
                        JSONObject args = Json.of("uploadId", uploadId, "offset", offset,
                            "data", Base64.encodeToString(buffer, 0, count, Base64.NO_WRAP));
                        Reply reply = request(CHUNK, args);
                        // Repeating this offset is safe even if the first reply timed out after the write.
                        if (reply.error != null && reply.error.startsWith("电脑回复超时")) reply = request(CHUNK, args);
                        requireSuccess(reply);
                        if (reply.result == null || reply.result.optLong("received", -1) != offset + count) {
                            throw new IOException("电脑返回的上传进度不一致，请重试。");
                        }
                        offset += count;
                        sent += count;
                        int percent = (int) (100L * sent / total);
                        if (percent > reported) {
                            reported = percent;
                            final int uploaded = sent;
                            final int expected = total;
                            main.post(() -> { if (!canceled) listener.progress(uploaded, expected); });
                        }
                    }
                }
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            if (!canceled) problem = "附件上传已中断，请重试。";
        } catch (RemoteFailure rejected) {
            problem = rejected.getMessage();
        } catch (Exception unreadable) {
            problem = "附件上传失败，请重新选择文件或重试。";
        }
        String error = problem;
        main.post(() -> {
            if (canceled || error != null) {
                release(main, remote, ids);
                listener.done(Collections.emptyList(), error, canceled);
            } else listener.done(ids, null, false);
        });
    }

    private Reply request(String method, JSONObject params) throws InterruptedException, ExecutionException {
        if (canceled) throw new InterruptedException();
        CompletableFuture<Reply> reply = new CompletableFuture<>();
        main.post(() -> {
            if (canceled) return;
            remote.send(method, params, (result, error) -> {
                reply.complete(new Reply(result, error));
                // A start can arrive after the worker was canceled, before it tracked this ID.
                if (canceled && method.equals(START) && error == null) {
                    String id = Json.string(result, "uploadId");
                    if (!id.isEmpty()) release(main, remote, Collections.singletonList(id));
                }
            });
        });
        return reply.get();
    }

    private static void requireSuccess(Reply reply) throws RemoteFailure {
        if (reply.error != null) throw new RemoteFailure(reply.error);
    }

    public static void release(Handler main, Call remote, List<String> ids) {
        for (String id : ids) release(main, remote, id, 2_000);
    }

    private static void release(Handler main, Call remote, String id, long retryDelay) {
        remote.send(CANCEL, Json.of("uploadId", id), (result, error) -> {
            if (error != null && retryDelay <= 8_000) {
                main.postDelayed(() -> release(main, remote, id, retryDelay * 2), retryDelay);
            }
        });
    }

    private static final class RemoteFailure extends Exception {
        RemoteFailure(String reason) { super(reason); }
    }
}
