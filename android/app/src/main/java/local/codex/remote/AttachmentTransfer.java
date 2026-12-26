package local.codex.remote;

import android.os.Handler;

import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/** Sends a batch of app-private file snapshots. Only negotiated, resumable transfers pipeline data. */
public final class AttachmentTransfer {
    private static final String CANCEL = "remote/attachment/cancel";
    private static final int MAX_CHUNK = 256 * 1024;

    public record Part(String name, File snapshot, int bytes) {}
    public interface Call { void send(String method, JSONObject params, RemoteLink.DetailedResult callback); }
    public interface Listener {
        void progress(int sent, int total);
        void done(List<String> uploadIds, String error, boolean canceled);
    }

    private final Handler main;
    private final Call remote;
    private final Thread worker;
    private final boolean resumable;
    private final int window;
    private volatile boolean canceled;

    public AttachmentTransfer(Handler main, Call remote, String threadId, List<Part> parts, int chunkSize,
                              boolean resumable, int window, Listener listener) {
        this.main = main;
        this.remote = remote;
        this.resumable = resumable;
        this.window = resumable ? Math.max(1, Math.min(window, 4)) : 1;
        int chunk = Math.min(MAX_CHUNK, chunkSize);
        if (chunk < 1 || parts.isEmpty()) throw new IllegalArgumentException("Missing upload parts or chunk size");
        worker = new Thread(() -> run(threadId, parts, chunk, listener), "document-upload");
    }

    public void start() { worker.start(); }

    public void cancel() {
        canceled = true;
        worker.interrupt();
    }

    private void run(String threadId, List<Part> parts, int chunkSize, Listener listener) {
        List<String> ids = new ArrayList<>();
        AttachmentUpload upload = new AttachmentUpload(this::request, Thread::sleep, resumable);
        int total = 0;
        for (Part part : parts) total += part.bytes;
        int sent = 0;
        int reported = -1;
        String problem = null;
        byte[] buffer = new byte[chunkSize];
        try {
            for (Part part : parts) {
                String reservedId = resumable ? UUID.randomUUID().toString() : null;
                if (reservedId != null) ids.add(reservedId);
                String uploadId = upload.start(threadId, part.name, part.bytes, reservedId);
                if (reservedId == null) ids.add(uploadId);
                try (RandomAccessFile source = new RandomAccessFile(part.snapshot, "r")) {
                    final int base = sent;
                    final int expectedTotal = total;
                    int offset = window > 1 ? upload.pipeline(uploadId, source, part.bytes, chunkSize, window,
                        this::submit, confirmed -> main.post(() -> {
                            if (!canceled) listener.progress(base + confirmed, expectedTotal);
                        })) : 0;
                    sent += offset;
                    while (offset < part.bytes) {
                        if (canceled) throw new InterruptedException();
                        int count = Math.min(chunkSize, part.bytes - offset);
                        source.seek(offset);
                        source.readFully(buffer, 0, count);
                        AttachmentUpload.Receipt receipt = upload.chunk(uploadId, offset, buffer, count, chunkSize);
                        sent += receipt.received() - offset;
                        offset = receipt.received();
                        chunkSize = receipt.chunkSize();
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
        } catch (AttachmentUpload.Failure rejected) {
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

    private AttachmentUpload.Reply request(String method, JSONObject params) throws InterruptedException {
        try { return submit(method, params).get(); }
        catch (ExecutionException error) { throw new IllegalStateException(error); }
    }

    private CompletableFuture<AttachmentUpload.Reply> submit(String method, JSONObject params) throws InterruptedException {
        if (canceled) throw new InterruptedException();
        CompletableFuture<AttachmentUpload.Reply> reply = new CompletableFuture<>();
        if (!main.post(() -> {
            if (canceled) return;
            remote.send(method, params, (result, error, code) -> {
                reply.complete(new AttachmentUpload.Reply(result, error, code));
                // Acknowledgement can arrive after the worker was canceled.
                if (canceled && method.equals(AttachmentUpload.START) && error == null) {
                    String id = Json.string(result, "uploadId");
                    if (!id.isEmpty()) release(main, remote, Collections.singletonList(id));
                }
            });
        })) throw new InterruptedException();
        return reply;
    }

    public static boolean isTemporaryFailure(String reason) { return AttachmentUpload.isTemporary(reason); }

    public static void release(Handler main, Call remote, List<String> ids) {
        for (String id : ids) release(main, remote, id, 2_000);
    }

    private static void release(Handler main, Call remote, String id, long retryDelay) {
        remote.send(CANCEL, Json.of("uploadId", id), (result, error, code) -> {
            if (AttachmentUpload.isTemporary(error, code) && retryDelay <= 8_000) {
                main.postDelayed(() -> release(main, remote, id, retryDelay * 2), retryDelay);
            }
        });
    }
}
