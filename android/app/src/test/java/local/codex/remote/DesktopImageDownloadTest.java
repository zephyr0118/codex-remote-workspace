package local.codex.remote;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.io.IOException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Random;

import org.junit.Test;

public final class DesktopImageDownloadTest {
    @Test public void assemblesTwoMebibytesFromFullChunksAndTheFinalPartialChunk() throws Exception {
        byte[] original = new byte[DesktopImageDownload.MAX_IMAGE_BYTES];
        new Random(18765).nextBytes(original);
        byte[] output = new byte[original.length];
        int chunk = 384 * 1024;
        int requests = 0;
        for (int offset = 0; offset < original.length; requests++) {
            int end = Math.min(offset + chunk, original.length);
            String encoded = Base64.getEncoder().encodeToString(Arrays.copyOfRange(original, offset, end));
            offset = DesktopImageDownload.appendChunk(output, offset, chunk, offset, encoded);
        }
        assertEquals(6, requests);
        assertArrayEquals(original, output);
    }

    @Test public void rejectsWrongOffsetsAndIncompleteOrInvalidBase64BeforeOverwritingTheImage() {
        byte[] image = new byte[12];
        assertThrows(IOException.class, () -> DesktopImageDownload.appendChunk(image, 3, 3, 0, "YWJj"));
        assertThrows(IOException.class, () -> DesktopImageDownload.appendChunk(image, 0, 3, 0, "YQ=="));
        assertThrows(IOException.class, () -> DesktopImageDownload.appendChunk(image, 0, 3, 0, "%%%%"));
        assertThrows(IOException.class, () -> DesktopImageDownload.appendChunk(image, 10, 3, 10, "YWJj"));
        assertThrows(IOException.class, () -> DesktopImageDownload.appendChunk(image, 0, 0, 0, ""));
        assertArrayEquals(new byte[12], image);
    }
}
