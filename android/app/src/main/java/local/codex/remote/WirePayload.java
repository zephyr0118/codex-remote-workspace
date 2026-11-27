package local.codex.remote;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

final class WirePayload {
    static final int MAX_PLAIN_BYTES = 680_000;

    private WirePayload() {}

    static byte[] encode(JSONObject message, boolean gzip) throws Exception {
        byte[] plain = message.toString().replace("\\/", "/").getBytes(StandardCharsets.UTF_8);
        if (plain.length > MAX_PLAIN_BYTES) throw new TooLarge();
        if (!gzip || plain.length <= 4096) return plain;
        var compressed = new ByteArrayOutputStream();
        try (var stream = new GZIPOutputStream(compressed)) { stream.write(plain); }
        byte[] packed = Json.of("gzip", Base64.getEncoder().encodeToString(compressed.toByteArray()))
            .toString().getBytes(StandardCharsets.UTF_8);
        return packed.length < plain.length ? packed : plain;
    }

    static JSONObject decode(byte[] plain) throws Exception {
        if (plain.length > MAX_PLAIN_BYTES) throw new TooLarge();
        JSONObject frame = new JSONObject(new String(plain, StandardCharsets.UTF_8));
        String gzip = Json.string(frame, "gzip");
        if (gzip.isEmpty()) return frame;
        var output = new ByteArrayOutputStream();
        try (var stream = new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(gzip)))) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                if (count > MAX_PLAIN_BYTES - output.size()) throw new TooLarge();
                output.write(buffer, 0, count);
            }
        }
        JSONObject message = new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
        if (!"result".equals(Json.string(frame, "type")) || !"result".equals(Json.string(message, "type"))
            || !Json.string(frame, "id").equals(Json.string(message, "id")) || frame.optBoolean("ok") != message.optBoolean("ok")) {
            throw new IllegalArgumentException("Invalid packed result");
        }
        return message;
    }

    static final class TooLarge extends Exception {}
}
