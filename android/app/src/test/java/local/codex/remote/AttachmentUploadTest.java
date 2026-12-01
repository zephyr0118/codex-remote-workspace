package local.codex.remote;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

public final class AttachmentUploadTest {
    @Test public void aLostUploadStartReusesItsReservation() throws Exception {
        String id = UUID.randomUUID().toString();
        List<String> reservations = new ArrayList<>();
        var upload = new AttachmentUpload((method, args) -> {
            assertEquals(AttachmentUpload.START, method);
            reservations.add(args.optString("uploadId"));
            return reservations.size() == 1 ? timeout() : ok("uploadId", id);
        }, delay -> {}, true);
        assertEquals(id, upload.start("thread", "report.pdf", 1_000, id));
        assertEquals(Arrays.asList(id, id), reservations);
    }

    @Test public void theCommittedOffsetRecoversALostReplyWithoutResendingBytes() throws Exception {
        List<String> methods = new ArrayList<>();
        int size = 256 * 1024;
        var upload = new AttachmentUpload((method, args) -> {
            methods.add(method);
            return method.equals(AttachmentUpload.CHUNK) ? timeout() : ok("received", size);
        }, delay -> {}, true);
        assertEquals(new AttachmentUpload.Receipt(size, size), upload.chunk("id", 0, new byte[size], size, size));
        assertEquals(Arrays.asList(AttachmentUpload.CHUNK, AttachmentUpload.STATUS), methods);
    }

    @Test public void phoneNetworkLossChecksTheCommittedOffsetWithoutResendingTheChunk() throws Exception {
        List<String> methods = new ArrayList<>();
        int size = 64 * 1024;
        var upload = new AttachmentUpload((method, args) -> {
            methods.add(method);
            if (method.equals(AttachmentUpload.CHUNK)) {
                return new AttachmentUpload.Reply(null, "手机网络已断开，请在原会话核对待确认的操作。");
            }
            return ok("received", size * 2);
        }, delay -> {}, true);
        assertEquals(new AttachmentUpload.Receipt(size * 2, size), upload.chunk("id", size, new byte[size], size, size));
        assertEquals(List.of(AttachmentUpload.CHUNK, AttachmentUpload.STATUS), methods);
    }

    @Test public void waitsPastTwentySecondsAndQueriesTheOffsetBeforeSendingAgain() throws Exception {
        AtomicInteger pauseMs = new AtomicInteger();
        AtomicInteger chunks = new AtomicInteger();
        int size = 32 * 1024;
        var upload = new AttachmentUpload((method, args) -> {
            if (method.equals(AttachmentUpload.CHUNK)) {
                chunks.incrementAndGet();
                return new AttachmentUpload.Reply(null, "Network changed", "CONNECTION_LOST");
            }
            assertEquals(AttachmentUpload.STATUS, method);
            return pauseMs.get() < 25_000
                ? new AttachmentUpload.Reply(null, "Synchronizing", "NOT_READY") : ok("received", size);
        }, millis -> pauseMs.addAndGet((int) millis), true);
        assertEquals(new AttachmentUpload.Receipt(size, size), upload.chunk("id", 0, new byte[size], size, size));
        assertEquals(1, chunks.get());
    }

    @Test public void aSlowLinkShrinksAnUncommittedChunkAndRejectsImpossibleOffsets() throws Exception {
        byte[] data = new byte[64 * 1024];
        Arrays.fill(data, (byte) 0x59);
        AtomicInteger chunks = new AtomicInteger();
        var upload = new AttachmentUpload((method, args) -> {
            if (method.equals(AttachmentUpload.STATUS)) return ok("received", 23);
            byte[] sent = Base64.getDecoder().decode(args.optString("data"));
            if (chunks.incrementAndGet() == 1) {
                assertArrayEquals(data, sent);
                return timeout();
            }
            assertArrayEquals(Arrays.copyOf(data, data.length / 2), sent);
            return ok("received", 23 + sent.length);
        }, delay -> {}, true);
        assertEquals(new AttachmentUpload.Receipt(23 + data.length / 2, data.length / 2),
            upload.chunk("id", 23, data, data.length, data.length));
        var wrong = new AttachmentUpload((method, args) -> ok("received", 99), delay -> {}, true);
        assertThrows(AttachmentUpload.Failure.class, () -> wrong.chunk("id", 0, data, data.length, data.length));
    }

    @Test public void aPreviousBridgeStillRetriesTheSameChunkAndProfileChangesAreTerminal() throws Exception {
        AtomicInteger times = new AtomicInteger();
        byte[] buffer = {10, 30, 60};
        var upload = new AttachmentUpload((method, args) -> {
            assertEquals(AttachmentUpload.CHUNK, method);
            assertEquals(6, args.optInt("offset"));
            assertArrayEquals(buffer, Base64.getDecoder().decode(args.optString("data")));
            return times.incrementAndGet() < 3
                ? new AttachmentUpload.Reply(null, "连接尚未就绪。") : ok("received", 9);
        }, delay -> {}, false);
        assertEquals(new AttachmentUpload.Receipt(9, 3), upload.chunk("old-id", 6, buffer, 3, 3));
        assertFalse(AttachmentUpload.isTemporary("桌面连接已更新，请重试。"));
    }

    private static AttachmentUpload.Reply ok(String key, Object value) {
        return new AttachmentUpload.Reply(Json.of(key, value), null);
    }

    private static AttachmentUpload.Reply timeout() {
        return new AttachmentUpload.Reply(null, "电脑回复超时。请核对。");
    }
}
