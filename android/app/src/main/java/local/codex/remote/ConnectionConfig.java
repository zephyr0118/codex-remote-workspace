package local.codex.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

public final class ConnectionConfig {
    public enum EndpointMode { TLS, LAN, PREVIEW }

    private static final String QR_PREFIX = "codex-remote-pairing:";
    private static final String KEY_ALIAS = "remote-pairing-v1";
    private static final String PREF = "paired-desktop";
    private static final String PREF_VALUE = "encrypted-v1";
    private static final String PROFILES = "paired-desktops-v2";
    private static final String PROFILES_VALUE = "encrypted-v2";
    private static final int MAX_PROFILES = 16;
    private static final String AES = "AES/GCM/NoPadding";

    final String endpoint;
    final RelayEndpoint target;
    final RelayEndpoint fallback;
    private final String id;
    private final String name;
    final String token;
    final byte[] key;
    final javax.crypto.spec.SecretKeySpec wireKey;

    public ConnectionConfig(String address, String token, String key) {
        this(address, token, key, false);
    }

    public ConnectionConfig(String address, String token, String key, boolean requireLanAuth) {
        this(address, token, key, requireLanAuth, "", "");
    }

    public ConnectionConfig(String address, String token, String key, boolean requireLanAuth, String fallbackUrl, String name) {
        this(address, token, key, requireLanAuth, fallbackUrl, name, UUID.randomUUID().toString());
    }

    private ConnectionConfig(String address, String token, String key, boolean requireLanAuth, String fallbackUrl, String name, String id) {
        this.target = RelayEndpoint.parse(address, BuildConfig.DEBUG, requireLanAuth);
        this.endpoint = target.uri().toString();
        this.fallback = fallbackUrl == null || fallbackUrl.trim().isEmpty() ? null : RelayEndpoint.parse(fallbackUrl, false, false);
        if (fallback != null && (fallback.mode() != RelayEndpoint.Mode.TLS || !isLanEndpoint())) {
            throw new IllegalArgumentException("公网备用地址须使用 WSS，主地址须为局域网中转。");
        }
        this.token = token.trim();
        if (this.token.length() < 24 || this.token.length() > 512 || this.token.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("请输入手机端配对令牌。");
        }
        this.key = decodeKey(key.trim());
        if (this.key.length != 32) throw new IllegalArgumentException("配对密钥必须是 32 字节。");
        this.wireKey = new javax.crypto.spec.SecretKeySpec(this.key, "AES");
        this.id = id;
        this.name = name == null || name.trim().isEmpty() ? target.uri().getHost() : name.trim().substring(0, Math.min(64, name.trim().length()));
    }

    public String endpoint() { return endpoint; }
    public String fallbackEndpoint() { return fallback == null ? "" : fallback.uri().toString(); }
    public String id() { return id; }
    public String name() { return name; }

    ConnectionConfig withIdentity(String id) {
        if (id == null || id.trim().isEmpty() || this.id.equals(id)) return this;
        return new ConnectionConfig(endpoint, token, encodedKey(), isLanEndpoint(), fallbackEndpoint(), name, id);
    }

    public static EndpointMode inspectEndpoint(String address, boolean requireLanAuth) {
        return switch (RelayEndpoint.parse(address, BuildConfig.DEBUG, requireLanAuth).mode()) {
            case TLS -> EndpointMode.TLS;
            case LAN -> EndpointMode.LAN;
            case DEBUG_PREVIEW -> EndpointMode.PREVIEW;
        };
    }

    public boolean isLanEndpoint() {
        return target.mode() == RelayEndpoint.Mode.LAN;
    }

    public boolean samePairing(ConnectionConfig other) {
        return other != null && endpoint.equals(other.endpoint) && target.mode() == other.target.mode()
            && fallbackEndpoint().equals(other.fallbackEndpoint())
            && token.equals(other.token) && MessageDigest.isEqual(key, other.key);
    }

    private static byte[] decodeKey(String key) {
        try {
            var decoder = key.indexOf('-') >= 0 || key.indexOf('_') >= 0 ? Base64.getUrlDecoder() : Base64.getDecoder();
            return decoder.decode(key);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("配对密钥格式有误。", invalid);
        }
    }

    public static ConnectionConfig fromPairingText(CharSequence code) {
        try {
            if (code == null || code.length() > 16_384) throw new IllegalArgumentException("配对信息格式有误。");
            return fromJson(new JSONObject(code.toString().trim()));
        } catch (org.json.JSONException invalid) {
            throw new IllegalArgumentException("剪贴板里没有可识别的配对信息。", invalid);
        }
    }

    public static ConnectionConfig fromPairingQr(String code) {
        if (code == null || code.length() > 2048 || !code.startsWith(QR_PREFIX)) {
            throw new IllegalArgumentException("请扫描远程工作台显示的配对码。");
        }
        return fromPairingText(code.substring(QR_PREFIX.length()));
    }

    private static ConnectionConfig fromJson(JSONObject value) {
        String address = Json.first(Json.first(Json.string(value, "primaryUrl"), Json.string(value, "primaryEndpoint")),
            Json.first(Json.string(value, "url"), Json.string(value, "endpoint")));
        String fallbackUrl = Json.first(Json.string(value, "fallbackUrl"), Json.string(value, "fallbackEndpoint"));
        return new ConnectionConfig(address, Json.string(value, "token"), Json.first(Json.string(value, "key"), Json.string(value, "secret")),
            value.optBoolean("lanMode"), fallbackUrl, Json.string(value, "name"));
    }

    private JSONObject json() {
        return Json.of("id", id, "name", name, "primaryUrl", endpoint, "fallbackUrl", fallbackEndpoint(), "token", token,
            "key", encodedKey(), "lanMode", isLanEndpoint());
    }

    String encodedKey() { return Base64.getEncoder().encodeToString(key); }

    private static SecretKey localKey(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey existing = (SecretKey) store.getKey(KEY_ALIAS, null);
        if (existing != null) return existing;
        if (!create) throw new VaultKeyUnavailable();
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    private static final class VaultKeyUnavailable extends Exception {}

    enum VaultState { EMPTY, READY, MIGRATION_PENDING, KEY_UNAVAILABLE, CORRUPT }
    static record VaultReading(VaultState state, List<ConnectionConfig> entries, ConnectionConfig active) {}

    static record Profiles(String activeId, List<ConnectionConfig> entries, boolean legacyMigrationPending) {
        Profiles(String activeId, List<ConnectionConfig> entries) { this(activeId, entries, false); }
        ConnectionConfig active() {
            return entries.stream().filter(profile -> profile.id.equals(activeId)).findFirst().orElse(null);
        }
    }

    static String encodeProfiles(Profiles profiles) {
        var entries = new JSONArray();
        profiles.entries.forEach(profile -> entries.put(profile.json()));
        return Json.of("activeId", profiles.activeId, "profiles", entries).toString();
    }

    static Profiles decodeProfiles(String stored) throws org.json.JSONException {
        var json = new JSONObject(stored);
        var encoded = json.getJSONArray("profiles");
        var values = new ArrayList<ConnectionConfig>();
        for (JSONObject item : Json.rows(encoded)) {
            if (values.size() == MAX_PROFILES) break;
            String id = Json.string(item, "id");
            if (id.length() != 36 || values.stream().anyMatch(profile -> profile.id.equals(id))) continue;
            try { values.add(fromJson(item).withIdentity(UUID.fromString(id).toString())); }
            catch (IllegalArgumentException ignored) {}
        }
        if (encoded.length() > 0 && values.isEmpty()) throw new org.json.JSONException("No readable profile");
        String active = Json.string(json, "activeId");
        if (values.stream().noneMatch(profile -> profile.id.equals(active))) {
            return new Profiles(values.isEmpty() ? "" : values.get(0).id, java.util.Collections.unmodifiableList(values));
        }
        return new Profiles(active, java.util.Collections.unmodifiableList(values));
    }

    private static SharedPreferences vault(Context context) {
        return context.getSharedPreferences(PROFILES, Context.MODE_PRIVATE);
    }

    private static String decrypt(String stored) throws Exception {
        String[] pieces = stored.split(":", 2);
        var decoder = Base64.getDecoder();
        var cipher = Cipher.getInstance(AES);
        SecretKey key;
        try { key = localKey(false); }
        catch (Exception unavailable) { throw new VaultKeyUnavailable(); }
        cipher.init(Cipher.DECRYPT_MODE, key,
            new javax.crypto.spec.GCMParameterSpec(128, decoder.decode(pieces[0])));
        byte[] plain = cipher.doFinal(decoder.decode(pieces[1]));
        try { return new String(plain, StandardCharsets.UTF_8); }
        finally { java.util.Arrays.fill(plain, (byte) 0); }
    }

    private static void writeProfiles(Context context, Profiles current) throws Exception {
        Cipher cipher = Cipher.getInstance(AES);
        cipher.init(Cipher.ENCRYPT_MODE, localKey(true));
        byte[] plain = encodeProfiles(current).getBytes(StandardCharsets.UTF_8);
        var encoder = Base64.getEncoder();
        try {
            String encrypted = encoder.encodeToString(cipher.getIV()) + ":" + encoder.encodeToString(cipher.doFinal(plain));
            if (!vault(context).edit().putString(PROFILES_VALUE, encrypted).commit()) throw new IllegalStateException("无法保存电脑档案。");
        } finally { java.util.Arrays.fill(plain, (byte) 0); }
    }

    private static Profiles readProfiles(Context context) throws Exception {
        String stored = vault(context).getString(PROFILES_VALUE, null);
        if (stored != null) return decodeProfiles(decrypt(stored));
        var legacy = context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String old = legacy.getString(PREF_VALUE, null);
        if (old == null) return new Profiles("", java.util.Collections.emptyList());
        var profile = fromPairingText(decrypt(old));
        var migrated = new Profiles(profile.id, java.util.Collections.singletonList(profile));
        try {
            writeProfiles(context, migrated);
            legacy.edit().remove(PREF_VALUE).apply();
        } catch (Exception ignored) {
            // Keep the earlier encrypted record available if migration could not be committed.
            return new Profiles(migrated.activeId, migrated.entries, true);
        }
        return migrated;
    }

    static synchronized ConnectionConfig upsert(Context context, ConnectionConfig config) throws Exception {
        var profiles = readProfiles(context);
        var entries = new ArrayList<>(profiles.entries);
        for (int i = 0; i < entries.size(); i++) {
            var old = entries.get(i);
            if (!old.id.equals(config.id) && !old.samePairing(config)) continue;
            var updated = config.withIdentity(old.id);
            entries.set(i, updated);
            writeProfiles(context, new Profiles(updated.id, entries));
            return updated;
        }
        if (entries.size() >= MAX_PROFILES) throw new IllegalStateException("已保存 16 台电脑。请先移除一个不用的档案。");
        entries.add(config);
        writeProfiles(context, new Profiles(config.id, entries));
        return config;
    }

    static synchronized ConnectionConfig select(Context context, String id) throws Exception {
        var profiles = readProfiles(context);
        var selected = profiles.entries.stream().filter(value -> value.id.equals(id)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("找不到这个电脑档案。"));
        writeProfiles(context, new Profiles(id, profiles.entries));
        return selected;
    }

    static synchronized ConnectionConfig forget(Context context, String id) throws Exception {
        var profiles = readProfiles(context);
        var entries = profiles.entries.stream().filter(value -> !value.id.equals(id)).collect(java.util.stream.Collectors.toList());
        String active = profiles.activeId.equals(id) ? (entries.isEmpty() ? "" : entries.get(0).id) : profiles.activeId;
        var updated = new Profiles(active, entries);
        writeProfiles(context, updated);
        return updated.active();
    }

    static synchronized VaultReading readVault(Context context) {
        try {
            var profiles = readProfiles(context);
            VaultState state = profiles.legacyMigrationPending ? VaultState.MIGRATION_PENDING :
                profiles.entries.isEmpty() ? VaultState.EMPTY : VaultState.READY;
            return new VaultReading(state, profiles.entries, profiles.active());
        } catch (VaultKeyUnavailable unavailable) {
            return new VaultReading(VaultState.KEY_UNAVAILABLE, java.util.Collections.emptyList(), null);
        } catch (Exception invalid) {
            return new VaultReading(VaultState.CORRUPT, java.util.Collections.emptyList(), null);
        }
    }
}
