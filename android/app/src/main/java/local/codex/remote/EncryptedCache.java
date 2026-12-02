package local.codex.remote;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public final class EncryptedCache {
    private static final String ROOT = "codex-remote-cache-v1";
    private static final String ALIAS = "codex-remote-cache-key-v1";
    private static final String AES = "AES/GCM/NoPadding";
    private static final int MAX_RECORD_BYTES = 2_000_000;
    private static final int MAX_CHAT_RECORD_BYTES = 7_000_000;
    private static final int MAX_CHAT_BYTES = 96_000_000;
    private static final int MAX_CHATS = 256;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final int VERSION = 1;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "codex-local-cache");
        thread.setDaemon(true);
        return thread;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final File directory;
    private final String partition;
    private final AtomicBoolean enabled = new AtomicBoolean(true);

    private EncryptedCache(File directory, String partition) {
        this.directory = directory;
        this.partition = partition;
    }

    public static EncryptedCache forPairing(Context context, ConnectionConfig config) {
        return forAccount(context, config, "");
    }

    static EncryptedCache forAccount(Context context, ConnectionConfig config, String accountScope) {
        if (config == null || accountScope == null) return null;
        MessageDigest identity = digest();
        identity.update(config.key);
        identity.update(config.endpoint.getBytes(StandardCharsets.UTF_8));
        identity.update((byte) 0);
        identity.update(config.token.getBytes(StandardCharsets.UTF_8));
        if (!accountScope.isEmpty()) {
            identity.update((byte) 0);
            identity.update(accountScope.getBytes(StandardCharsets.UTF_8));
        }
        String partition = hex(identity.digest());
        File base = new File(context.getApplicationContext().getNoBackupFilesDir(), ROOT);
        return new EncryptedCache(new File(base, partition), partition);
    }

    boolean samePairing(EncryptedCache other) {
        return other != null && partition.equals(other.partition);
    }

    public void read(String record, Consumer<JSONObject> ready) {
        read(record, Function.identity(), ready);
    }

    public <T> void read(String record, Function<JSONObject, T> decode, Consumer<T> ready) {
        AtomicFile entry = entry(record);
        if (entry == null || !enabled.get()) {
            MAIN.post(() -> ready.accept(null));
            return;
        }
        IO.execute(() -> {
            JSONObject loaded = enabled.get() ? decrypt(entry, record) : null;
            if (loaded != null) entry.getBaseFile().setLastModified(System.currentTimeMillis());
            T decoded = null;
            try {
                if (loaded != null && enabled.get()) decoded = decode.apply(loaded);
            } catch (RuntimeException malformed) { /* Obsolete cache records can be downloaded again. */ }
            T value = decoded;
            MAIN.post(() -> ready.accept(enabled.get() ? value : null));
        });
    }

    void write(String record, JSONObject value) {
        write(record, () -> value);
    }

    public void write(String record, Supplier<JSONObject> snapshot) {
        writeConfirmed(record, snapshot, ignored -> {});
    }

    public void readConfirmed(String record, BiConsumer<JSONObject, Boolean> ready) {
        AtomicFile entry = entry(record);
        if (entry == null || !enabled.get()) {
            MAIN.post(() -> ready.accept(null, false));
            return;
        }
        IO.execute(() -> {
            File file = entry.getBaseFile();
            boolean exists = file.exists() || new File(file.getPath() + ".bak").exists();
            JSONObject value = exists && enabled.get() ? decrypt(entry, record) : null;
            MAIN.post(() -> ready.accept(value, enabled.get() && (!exists || value != null)));
        });
    }

    public void writeConfirmed(String record, Supplier<JSONObject> snapshot, Consumer<Boolean> complete) {
        AtomicFile entry = entry(record);
        if (entry == null || snapshot == null || !enabled.get()) {
            MAIN.post(() -> complete.accept(false));
            return;
        }
        IO.execute(() -> {
            boolean saved = false;
            try {
                JSONObject value = enabled.get() ? snapshot.get() : null;
                saved = value != null && encrypt(entry, record, value);
                if (saved && record.startsWith("chat-")) pruneChats();
            } catch (RuntimeException unavailable) { /* Report failure without serializing the exception. */ }
            boolean result = saved;
            MAIN.post(() -> complete.accept(result));
        });
    }

    public <T> void readForPrefetch(String record, Function<JSONObject, T> decode, BiConsumer<T, Long> ready) {
        AtomicFile entry = entry(record);
        if (entry == null || !enabled.get()) {
            MAIN.post(() -> ready.accept(null, -1L));
            return;
        }
        IO.execute(() -> {
            JSONObject stored = enabled.get() ? decrypt(entry, record) : null;
            long modified = entry.getBaseFile().lastModified();
            T decoded = null;
            if (stored != null) {
                try { decoded = decode.apply(stored); }
                catch (RuntimeException malformed) { /* The history can be rebuilt from the desktop. */ }
            }
            T value = decoded;
            MAIN.post(() -> ready.accept(enabled.get() ? value : null, enabled.get() ? modified : -1L));
        });
    }

    public void writePrefetchedChat(String record, long previousModified, Supplier<JSONObject> snapshot) {
        AtomicFile entry = entry(record);
        if (entry == null || !record.startsWith("chat-") || previousModified < 0) return;
        IO.execute(() -> {
            // Foreground reads and writes take priority over an older background snapshot.
            if (!enabled.get() || entry.getBaseFile().lastModified() != previousModified) return;
            try {
                if (encrypt(entry, record, snapshot.get())) pruneChats();
            } catch (RuntimeException unavailable) { /* Prefetch is opportunistic. */ }
        });
    }

    public void remove(String record) {
        AtomicFile entry = entry(record);
        if (entry != null && enabled.get()) IO.execute(entry::delete);
    }

    void clear() {
        if (!enabled.getAndSet(false)) return;
        IO.execute(() -> {
            File[] records = directory.listFiles();
            if (records != null) for (File record : records) {
                if (record.isFile() && record.getName().matches("(?:chat|sidebar|drafts|outbox|composer|account-switch)-[0-9a-f]{64}\\.bin(?:\\.new|\\.bak)?")) {
                    record.delete();
                }
            }
            directory.delete();
        });
    }

    private AtomicFile entry(String record) {
        if (record == null || !record.matches("sidebar-v1|drafts-v1|outbox-v1|account-switch-v1|(?:chat|composer)-[a-fA-F0-9-]{36}")) return null;
        String prefix = record.substring(0, record.indexOf('-') + 1);
        String safeName = prefix
            + hex(digest().digest(record.getBytes(StandardCharsets.UTF_8)));
        return new AtomicFile(new File(directory, safeName + ".bin"));
    }

    private JSONObject decrypt(AtomicFile entry, String record) {
        try (FileInputStream start = entry.openRead()) {
            ByteArrayOutputStream storage = new ByteArrayOutputStream();
            byte[] buffer = new byte[16_384];
            int length;
            while ((length = start.read(buffer)) >= 0) {
                if (storage.size() + length > maxRecordBytes(record) + NONCE_BYTES + TAG_BYTES + 1) return null;
                storage.write(buffer, 0, length);
            }
            byte[] bytes = storage.toByteArray();
            if (bytes.length <= NONCE_BYTES + TAG_BYTES + 1 || bytes[0] != VERSION) return null;
            Cipher cipher = Cipher.getInstance(AES);
            cipher.init(Cipher.DECRYPT_MODE, localKey(), new GCMParameterSpec(128, bytes, 1, NONCE_BYTES));
            cipher.updateAAD(aad(record));
            byte[] plain = cipher.doFinal(bytes, 1 + NONCE_BYTES, bytes.length - NONCE_BYTES - 1);
            return new JSONObject(new String(plain, StandardCharsets.UTF_8));
        } catch (Exception unavailable) {
            return null;
        }
    }

    private boolean encrypt(AtomicFile entry, String record, JSONObject value) {
        FileOutputStream stage = null;
        try {
            byte[] plain = value.toString().getBytes(StandardCharsets.UTF_8);
            if (plain.length == 0 || plain.length > maxRecordBytes(record)) return false;
            Cipher cipher = Cipher.getInstance(AES);
            cipher.init(Cipher.ENCRYPT_MODE, localKey());
            byte[] nonce = cipher.getIV();
            if (nonce.length != NONCE_BYTES) return false;
            cipher.updateAAD(aad(record));
            byte[] encrypted = cipher.doFinal(plain);
            if (!enabled.get()) return false;
            stage = entry.startWrite();
            stage.write(VERSION);
            stage.write(nonce);
            stage.write(encrypted);
            entry.finishWrite(stage);
            return true;
        } catch (Exception unavailable) {
            if (stage != null) entry.failWrite(stage);
            return false;
        }
    }

    private byte[] aad(String record) {
        return (ROOT + "/" + partition + "/" + record).getBytes(StandardCharsets.UTF_8);
    }

    private static int maxRecordBytes(String record) {
        return record.startsWith("chat-") ? MAX_CHAT_RECORD_BYTES : MAX_RECORD_BYTES;
    }

    private void pruneChats() {
        File[] records = directory.listFiles((parent, name) -> name.startsWith("chat-") && name.endsWith(".bin"));
        if (records == null) return;
        Arrays.sort(records, Comparator.comparingLong(File::lastModified).reversed());
        long keptBytes = 0;
        int kept = 0;
        for (File record : records) {
            long bytes = record.length();
            if (kept >= MAX_CHATS || keptBytes + bytes > MAX_CHAT_BYTES) new AtomicFile(record).delete();
            else {
                kept++;
                keptBytes += bytes;
            }
        }
    }

    private static SecretKey localKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey current = (SecretKey) store.getKey(ALIAS, null);
        if (current != null) return current;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException("SHA-256 unavailable", unavailable); }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(Character.forDigit((value & 0xff) >>> 4, 16));
            result.append(Character.forDigit(value & 0x0f, 16));
        }
        return result.toString();
    }
}
