package local.codex.remote;

import android.os.Handler;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/** Reads one screenshot at a time without decoding Base64 on the UI thread. */
public final class DesktopImageDownload {
    public static final String INFO = "remote/image/info";
    public static final String CHUNK = "remote/image/chunk";
    public static final int MAX_IMAGE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CHUNK_BYTES = 384 * 1024;

    public record Preview(String name, String mime, byte[] bytes) {}
    private record Reply(JSONObject result, String error) {}
    public interface Listener {
        void progress(int percent);
        void done(Preview preview, String error);
    }

    private final Handler main;
    private final AttachmentTransfer.Call remote;
    private final Thread worker;
    private volatile boolean canceled;

    public DesktopImageDownload(Handler main, AttachmentTransfer.Call remote, String threadId, String turnId, String itemId,
                         Listener listener) {
        this.main = main;
        this.remote = remote;
        worker = new Thread(() -> run(threadId, turnId, itemId, listener), "desktop-image-download");
    }

    public void start() { worker.start(); }

    public void cancel() {
        canceled = true;
        worker.interrupt();
    }

    private void run(String threadId, String turnId, String itemId, Listener listener) {
        Preview result = null;
        String problem = null;
        try {
            JSONObject info = request(INFO, Json.of("threadId", threadId, "turnId", turnId, "itemId", itemId));
            long size = info.optLong("bytes");
            long chunkSize = info.optLong("chunkBytes");
            String mime = Json.string(info, "mime");
            String revision = Json.string(info, "revision");
            if (size < 12 || size > MAX_IMAGE_BYTES || chunkSize < 1 || chunkSize > MAX_CHUNK_BYTES
                || !supportedMime(mime) || !revision.matches("[0-9a-f]{64}")) {
                throw new IOException("电脑返回的截图信息无效。");
            }
            byte[] image = new byte[(int) size];
            for (int offset = 0; offset < image.length;) {
                JSONObject part = request(CHUNK, Json.of("threadId", threadId, "turnId", turnId, "itemId", itemId,
                    "revision", revision, "offset", offset));
                offset = appendChunk(image, offset, (int) chunkSize, part.optLong("offset", -1), Json.string(part, "data"));
                int percent = (int) (offset * 100L / image.length);
                main.post(() -> { if (!canceled) listener.progress(percent); });
            }
            result = new Preview(Json.first(Json.string(info, "name"), "截图"), mime, image);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            problem = "截图读取已中断。";
        } catch (IOException unreadable) {
            problem = unreadable.getMessage();
        } catch (ExecutionException | IllegalArgumentException invalid) {
            problem = "截图读取失败，请重试。";
        }
        Preview preview = result;
        String error = problem;
        main.post(() -> { if (!canceled) listener.done(preview, error); });
    }

    private JSONObject request(String method, JSONObject params) throws IOException, InterruptedException, ExecutionException {
        if (canceled) throw new InterruptedException();
        CompletableFuture<Reply> result = new CompletableFuture<>();
        main.post(() -> {
            if (!canceled) remote.send(method, params, (reply, error, code) -> result.complete(new Reply(reply, error)));
        });
        Reply reply = result.get();
        if (reply.error != null || reply.result == null) {
            throw new IOException(Json.first(reply.error, "电脑没有返回截图数据。"));
        }
        return reply.result;
    }

    static boolean supportedMime(String mime) {
        return mime.equals("image/png") || mime.equals("image/jpeg") || mime.equals("image/webp");
    }

    static int appendChunk(byte[] image, int offset, int chunkSize, long declaredOffset, String encoded) throws IOException {
        String incomplete = "电脑返回的截图分块不完整。";
        if (offset < 0 || offset >= image.length || chunkSize < 1 || chunkSize > MAX_CHUNK_BYTES
            || declaredOffset != offset) throw new IOException(incomplete);
        int count = Math.min(chunkSize, image.length - offset);
        if (encoded.length() != (count + 2) / 3 * 4) throw new IOException(incomplete);
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(encoded); }
        catch (IllegalArgumentException malformed) { throw new IOException(incomplete, malformed); }
        if (bytes.length != count) throw new IOException(incomplete);
        System.arraycopy(bytes, 0, image, offset, count);
        return offset + count;
    }
}
