package local.codex.remote;

import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.Test;
import static org.junit.Assert.*;

public class UploadWindowTest {
    @Test public void fillsWindowAndReconcilesLostReceipts() throws Exception {
        var path = Files.createTempFile("synthetic", ".bin");
        try (var file = new RandomAccessFile(path.toFile(), "rw")) {
            file.write(new byte[509]);
            for (boolean lost : List.of(false, true)) {
                file.seek(0);
                var sent = new ArrayList<CompletableFuture<AttachmentUpload.Reply>>();
                var progress = new ArrayList<Integer>();
                var upload = new AttachmentUpload((method, args) -> {
                    assertEquals(AttachmentUpload.STATUS, method);
                    return new AttachmentUpload.Reply(Json.of("received", 256), null);
                }, delay -> fail(), true);
                int end = upload.pipeline("fake", file, 509, 64, 4, (method, args) -> {
                    var reply = new CompletableFuture<AttachmentUpload.Reply>();
                    assertEquals(sent.size()*64, args.optInt("offset"));
                    sent.add(reply);
                    if (sent.size()%4 == 0) for (int i=sent.size()-1;i>=sent.size()-4;i--) {
                        sent.get(i).complete(lost && i == 0 ? new AttachmentUpload.Reply(null,"timeout","TIMEOUT")
                            : new AttachmentUpload.Reply(Json.of("received", Math.min(509,64*(i+1))),null));
                    }
                    return reply;
                }, progress::add);
                assertEquals(lost ? 256 : 509, end);
                assertEquals(lost ? 4 : 8, sent.size());
                assertEquals(end, (int)progress.get(progress.size()-1));
            }
        } finally { Files.deleteIfExists(path); }
    }
}
