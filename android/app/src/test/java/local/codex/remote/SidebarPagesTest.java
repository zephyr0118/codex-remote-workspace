package local.codex.remote;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class SidebarPagesTest {
    private static final int SIZE = 384 * 1024;
    private static JSONObject frame(byte[] bytes, int offset, String revision) {
        byte[] chunk = Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + SIZE));
        return Json.of("sidebarPage", 1, "revision", revision, "offset", offset, "bytes", bytes.length,
            "data", Base64.getEncoder().encodeToString(chunk));
    }

    @Test public void assemblesOnlyOneRevisionAcrossUtf8Boundaries() throws Exception {
        String title = "测试📱".repeat(50_000);
        byte[] encoded = Json.of("version", 1, "revision", "rev", "roots", new org.json.JSONArray(),
            "title", title).toString().getBytes(StandardCharsets.UTF_8);
        SidebarPages pages = new SidebarPages();
        assertNull(pages.append(frame(encoded, 0, "rev")));
        assertEquals(SIZE, pages.next().getInt("offset"));
        assertThrows(IllegalArgumentException.class, () -> pages.append(frame(encoded, 0, "rev")));
        assertThrows(IllegalArgumentException.class, () -> pages.append(frame(encoded, SIZE, "wrong")));
        assertEquals(title, pages.append(frame(encoded, SIZE, "rev")).getString("title"));
    }

    @Test public void rejectsTruncationWrongRevisionAndLargeAllocations() {
        byte[] data = Json.of("version", 1, "revision", "other", "roots", new org.json.JSONArray())
            .toString().getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> new SidebarPages().append(frame(data, 0, "rev")));
        assertThrows(IllegalArgumentException.class, () -> new SidebarPages().append(frame(data, 0, "rev").put("bytes", Long.MAX_VALUE)));
        assertThrows(IllegalArgumentException.class, () -> new SidebarPages().append(frame(data, 0, "rev").put("data", "YQ==")));
    }
}
