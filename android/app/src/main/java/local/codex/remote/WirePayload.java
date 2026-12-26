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

    static byte[] encodeUpload(JSONObject command) throws Exception {
        JSONObject params = command.getJSONObject("params");
        byte[] header = Json.of("id", command.getString("id"), "epoch", command.optString("epoch", ""),
            "uploadId", params.getString("uploadId"), "offset", params.getInt("offset"))
            .toString().getBytes(StandardCharsets.UTF_8);
        byte[] data = params.opt("uploadBytes") instanceof byte[] block
            ? block : Base64.getDecoder().decode(params.getString("data"));
        if (header.length > 512 || data.length == 0 || data.length > 262144) throw new TooLarge();
        return java.nio.ByteBuffer.allocate(5 + header.length + data.length)
            .put((byte) 0).put((byte) 'U').put((byte) '1').putShort((short) header.length)
            .put(header).put(data).array();
    }

    record Decoded(JSONObject frame, int chars) {}

    // Called after the same authenticated decryption as regular JSON. Rebuild
    // only a successful file reply, never arbitrary commands or notifications.
    private static Decoded decodeFileBlock(byte[] plain) throws Exception {
        if (plain.length < 7 || plain[1] != 'F' || plain[2] != '1') throw new IllegalArgumentException("Bad file prefix");
        int length = (plain[3] & 255) * 256 + (plain[4] & 255);
        int start = 5 + length;
        if (length > 512 || start >= plain.length || plain.length - start > 294912) throw new TooLarge();
        JSONObject meta = new JSONObject(new String(plain, 5, length, StandardCharsets.UTF_8));
        String request = meta.getString("request"), id = meta.getString("id"), hash = meta.getString("sha256");
        long offset = meta.getLong("offset");
        if (!java.util.UUID.fromString(request).toString().equalsIgnoreCase(request) ||
            !java.util.UUID.fromString(id).toString().equalsIgnoreCase(id) ||
            offset < 0 || !hash.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Bad file header");
        JSONObject result = Json.of("id", id, "offset", offset, "sha256", hash,
            "rawBlock", java.util.Arrays.copyOfRange(plain, start, plain.length));
        return new Decoded(Json.of("type", "result", "ok", true, "id", request, "result", result), plain.length);
    }

    static JSONObject decode(byte[] plain) throws Exception {
        return decodeSized(plain).frame();
    }

    static Decoded decodeSized(byte[] plain) throws Exception {
        if (plain.length > MAX_PLAIN_BYTES) throw new TooLarge();
        if (plain.length > 0 && plain[0] == 0) return decodeFileBlock(plain);
        String json = new String(plain, StandardCharsets.UTF_8);
        JSONObject frame = new JSONObject(json);
        String gzip = Json.string(frame, "gzip");
        if (gzip.isEmpty()) return new Decoded(frame, json.length());
        var output = new ByteArrayOutputStream();
        try (var stream = new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(gzip)))) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                if (count > MAX_PLAIN_BYTES - output.size()) throw new TooLarge();
                output.write(buffer, 0, count);
            }
        }
        String expanded = new String(output.toByteArray(), StandardCharsets.UTF_8);
        JSONObject message = new JSONObject(expanded);
        if (!"result".equals(Json.string(frame, "type")) || !"result".equals(Json.string(message, "type"))
            || !Json.string(frame, "id").equals(Json.string(message, "id")) || frame.optBoolean("ok") != message.optBoolean("ok")) {
            throw new IllegalArgumentException("Invalid packed result");
        }
        return new Decoded(message, expanded.length());
    }

    static final class TooLarge extends Exception {}
}
