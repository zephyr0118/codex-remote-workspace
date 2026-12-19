package local.codex.remote;

import org.json.JSONException;
import org.json.JSONObject;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** One read, one revision. Never expose a partially decoded directory to the UI or cache. */
final class SidebarPages {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int PAGE_BYTES = 384 * 1024;
    private String revision;
    private int received;
    private byte[] buffer;

    JSONObject next() {
        return Json.of("paged", true, "pageRevision", revision, "offset", received);
    }

    JSONObject append(JSONObject page) throws JSONException, CharacterCodingException {
        String version = Json.string(page, "revision");
        long total = page.optLong("bytes", -1);
        if (page.optInt("sidebarPage") != 1 || version.isEmpty() || version.length() > 80 ||
            page.optLong("offset", -1) != received || total <= received || total > MAX_BYTES) throw invalid();
        if (buffer == null) {
            revision = version;
            buffer = new byte[(int) total];
        }
        if (!revision.equals(version) || total != buffer.length) throw invalid();
        byte[] part = Base64.getDecoder().decode(Json.string(page, "data"));
        if (part.length != Math.min(PAGE_BYTES, buffer.length - received)) throw invalid();
        System.arraycopy(part, 0, buffer, received, part.length);
        received += part.length;
        if (received < buffer.length) return null;
        String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(buffer)).toString();
        JSONObject full = new JSONObject(json);
        if (!revision.equals(Json.string(full, "revision")) || full.optJSONArray("roots") == null ||
            full.has("patches") || full.has("unchanged") || full.optInt("version") != 1) throw invalid();
        return full;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("目录分块不连续或版本已变化");
    }
}
