package local.codex.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

public final class ConnectionConfig {
    public enum EndpointMode { TLS, LAN, PREVIEW }

    private static final String QR_PREFIX = "codex-remote-pairing:";
    private static final String KEY_ALIAS = "remote-pairing-v1";
    private static final String PREF = "paired-desktop";
    private static final String PREF_VALUE = "encrypted-v1";
    private static final String AES = "AES/GCM/NoPadding";

    final String endpoint;
    final RelayEndpoint target;
    final String token;
    final byte[] key;
    final javax.crypto.spec.SecretKeySpec wireKey;

    public ConnectionConfig(String address, String token, String key) {
        this(address, token, key, false);
    }

    public ConnectionConfig(String address, String token, String key, boolean requireLanAuth) {
        this.target = RelayEndpoint.parse(address, BuildConfig.DEBUG, requireLanAuth);
        this.endpoint = target.uri().toString();
        this.token = token.trim();
        if (this.token.length() < 24 || this.token.length() > 512) {
            throw new IllegalArgumentException("请输入手机端配对令牌。");
        }
        this.key = decodeKey(key.trim());
        if (this.key.length != 32) throw new IllegalArgumentException("配对密钥必须是 32 字节。");
        this.wireKey = new javax.crypto.spec.SecretKeySpec(this.key, "AES");
    }

    public String endpoint() {
        return endpoint;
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
            && token.equals(other.token) && MessageDigest.isEqual(key, other.key);
    }

    private static byte[] decodeKey(String key) {
        try {
            int mode = key.indexOf('-') >= 0 || key.indexOf('_') >= 0 ? Base64.URL_SAFE : Base64.DEFAULT;
            return Base64.decode(key, mode);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("配对密钥格式有误。", invalid);
        }
    }

    public static ConnectionConfig fromPairingText(CharSequence code) {
        try {
            JSONObject data = new JSONObject(code.toString().trim());
            return new ConnectionConfig(Json.first(Json.string(data, "url"), Json.string(data, "endpoint")),
                Json.string(data, "token"), Json.first(Json.string(data, "key"), Json.string(data, "secret")),
                data.optBoolean("lanMode"));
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

    String encodedKey() {
        return Base64.encodeToString(key, Base64.NO_WRAP);
    }

    private static SecretKey localKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey existing = (SecretKey) store.getKey(KEY_ALIAS, null);
        if (existing != null) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    void save(Context context) throws Exception {
        SecretKey key = localKey();
        Cipher cipher = Cipher.getInstance(AES);
        cipher.init(Cipher.ENCRYPT_MODE, key);
        JSONObject pairing = Json.of("url", endpoint, "token", token, "key", encodedKey());
        if (isLanEndpoint()) pairing.put("lanMode", true);
        byte[] plain = pairing.toString().getBytes(StandardCharsets.UTF_8);
        String iv = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP);
        String ciphertext = Base64.encodeToString(cipher.doFinal(plain), Base64.NO_WRAP);
        if (!preferences(context).edit().putString(PREF_VALUE, iv + ":" + ciphertext).commit()) {
            throw new IllegalStateException("联系手机存储失败。");
        }
    }

    public static ConnectionConfig load(Context context) {
        String stored = preferences(context).getString(PREF_VALUE, null);
        if (stored == null) return null;
        try {
            String[] pieces = stored.split(":", 2);
            Cipher cipher = Cipher.getInstance(AES);
            cipher.init(Cipher.DECRYPT_MODE, localKey(),
                new javax.crypto.spec.GCMParameterSpec(128, Base64.decode(pieces[0], Base64.NO_WRAP)));
            byte[] bytes = cipher.doFinal(Base64.decode(pieces[1], Base64.NO_WRAP));
            return fromPairingText(new String(bytes, StandardCharsets.UTF_8));
        } catch (Exception invalid) {
            return null;
        }
    }

    static void forget(Context context) {
        preferences(context).edit().remove(PREF_VALUE).apply();
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }
}
