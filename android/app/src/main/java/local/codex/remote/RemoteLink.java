package local.codex.remote;

import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

final class RemoteLink {
    enum State {
        UNPAIRED, CONNECTING, PEER_OFFLINE, ONLINE, RETRYING, REJECTED
    }

    interface Listener {
        void onState(State state, String detail);
        void onEvent(JSONObject event);
    }

    interface Result {
        void done(JSONObject result, String error);
    }

    private record Pending(Result callback, Runnable expiry) {}

    private static final int LIMIT = 16 * 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private final OkHttpClient http = new OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS).retryOnConnectionFailure(true).build();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Pending> pending = new HashMap<>();
    private final Listener listener;
    private final Runnable retry = this::open;
    private ConnectionConfig config;
    private WebSocket socket;
    private final Runnable handshake = () -> lose(socket, "配对验证超时。", true);
    private State state = State.UNPAIRED;
    private boolean ready;
    private int failures;
    private String epoch;

    RemoteLink(Listener listener) {
        this.listener = listener;
    }

    State state() {
        return state;
    }

    void connect(ConnectionConfig config) {
        detach("连接已切换，待确认操作请到原会话核对。");
        this.config = config;
        this.failures = 0;
        this.epoch = null;
        if (config == null) setState(State.UNPAIRED, "");
        else open();
    }

    void forceReconnect() {
        if (config != null) {
            detach("连接已重置，待确认操作请到原会话核对。");
            failures = 0;
            open();
        }
    }

    private void open() {
        if (config == null || socket != null) return;
        setState(State.CONNECTING, "正在连接服务器");
        if (config == null || socket != null) return;
        ConnectionConfig candidate = config;
        Request request = new Request.Builder().url(candidate.endpoint).build();
        socket = http.newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) {
                main.post(() -> {
                    if (ws == socket) ws.send(Json.of("token", candidate.token).toString());
                    else ws.cancel();
                });
            }

            @Override public void onMessage(WebSocket ws, String text) {
                if (text.length() > LIMIT) {
                    main.post(() -> lose(ws, "收到的数据超出限制。", true));
                    return;
                }
                try {
                    JSONObject frame = new JSONObject(text);
                    boolean encrypted = frame.has("sealed");
                    JSONObject decoded = encrypted ? unseal(frame, candidate.key) : frame;
                    main.post(() -> {
                        if (ws == socket) receive(ws, decoded, encrypted);
                    });
                } catch (Exception malformed) {
                    main.post(() -> {
                        if (ws == socket) lose(ws, "端到端解密失败。请检查配对密钥。", false);
                    });
                }
            }

            @Override public void onClosing(WebSocket ws, int code, String reason) {
                ws.close(1000, null);
                boolean replaced = code == 1001 && "connection replaced".equals(reason);
                boolean retryable = !replaced && code != 1008 && code != 4001 && code != 4003 && code != 4401 && code != 4403;
                String detail = replaced ? "另一台手机已建立连接。" :
                    retryable ? "连接已中断。" : "连接被服务器拒绝。请检查配对令牌。";
                main.post(() -> lose(ws, detail, retryable));
            }

            @Override public void onFailure(WebSocket ws, Throwable failure, Response response) {
                boolean denied = response != null && (response.code() == 401 || response.code() == 403);
                main.post(() -> lose(ws, denied ? "服务器拒绝了配对令牌。" : "无法连接中转服务器。", !denied));
            }
        });
        main.postDelayed(handshake, 12_000);
    }

    private void receive(WebSocket ws, JSONObject frame, boolean encrypted) {
        String type = Json.string(frame, "type");
        if (!encrypted) {
            switch (type) {
                case "ready" -> {
                    ready = true;
                    failures = 0;
                    main.removeCallbacks(handshake);
                    setState(State.PEER_OFFLINE, "等待电脑上线");
                }
                case "peer" -> {
                    if (!ready) return;
                    if (frame.optBoolean("online")) setState(State.ONLINE, "电脑在线");
                    else {
                        failPending("电脑连接中断。请在原会话核对待确认的操作。");
                        setState(State.PEER_OFFLINE, "电脑暂未连接");
                    }
                }
                case "error" -> {
                    String code = Json.string(frame, "code");
                    if (!ready) lose(ws, "服务器拒绝了配对令牌。", false);
                    else if ("peer_offline".equals(code)) {
                        failPending("电脑暂未连接。");
                        setState(State.PEER_OFFLINE, "电脑暂未连接");
                    } else if ("peer_busy".equals(code)) failPending("电脑接收繁忙，请先核对操作状态。");
                }
                default -> {}
            }
            return;
        }
        if (!ready) return;
        if ("event".equals(type)) {
            listener.onEvent(frame);
        } else if ("result".equals(type)) {
            Pending item = pending.remove(Json.string(frame, "id"));
            if (item == null) return;
            main.removeCallbacks(item.expiry);
            if (frame.optBoolean("ok")) {
                Object result = frame.opt("result");
                item.callback.done(result instanceof JSONObject object ? object : Json.of("value", result), null);
            } else {
                item.callback.done(null, Json.first(Json.string(frame, "error"), "电脑拒绝了这项操作。"));
            }
        }
    }

    void setEpoch(String value) {
        if (epoch != null && !value.equals(epoch)) failPending("桌面桥接已重启，请在原会话核对待确认的操作。");
        epoch = value;
    }

    void call(String method, JSONObject params, Result complete) {
        if (socket == null || state != State.ONLINE || !ready || config == null) {
            complete.done(null, "连接尚未就绪。");
            return;
        }
        if (pending.size() >= 64) {
            complete.done(null, "等待电脑返回上一批操作后再试。");
            return;
        }
        String clientId = Json.string(params, "clientUserMessageId");
        String id = (method.equals("turn/start") || method.equals("turn/steer")) && !clientId.isEmpty()
            ? clientId : UUID.randomUUID().toString();
        Runnable expiry = () -> {
            Pending expired = pending.remove(id);
            if (expired != null) expired.callback.done(null, "电脑回复超时。请先核对是否已执行。");
        };
        JSONObject plain = Json.of("id", id, "method", method, "params", params);
        if (epoch != null) {
            try { plain.put("epoch", epoch); }
            catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        try {
            String encrypted = seal(plain, config.key);
            if (!socket.send(encrypted)) {
                complete.done(null, "消息未能发送。");
                return;
            }
        } catch (PayloadTooLarge problem) {
            complete.done(null, "文字与附件合计超过单次发送上限，请减少内容后重试。");
            return;
        } catch (Exception problem) {
            complete.done(null, "无法加密或发送这项操作。");
            return;
        }
        pending.put(id, new Pending(complete, expiry));
        main.postDelayed(expiry, 18_000);
    }

    private void lose(WebSocket ws, String detail, boolean retryable) {
        if (socket != ws || ws == null) return;
        detach("连接已断开。请在原会话核对待确认操作。");
        if (!retryable) {
            setState(State.REJECTED, detail);
            return;
        }
        setState(State.RETRYING, detail);
        long interval = Math.min(25_000L, 650L << Math.min(failures++, 6));
        main.postDelayed(retry, interval + RANDOM.nextInt(260));
    }

    private void detach(String error) {
        main.removeCallbacks(retry);
        main.removeCallbacks(handshake);
        WebSocket previous = socket;
        socket = null;
        ready = false;
        if (previous != null) previous.cancel();
        failPending(error);
    }

    private void failPending(String error) {
        var unsettled = new ArrayList<>(pending.values());
        pending.clear();
        for (Pending item : unsettled) {
            main.removeCallbacks(item.expiry);
            item.callback.done(null, error);
        }
    }

    void close() {
        detach("连接已关闭。");
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }

    private void setState(State state, String detail) {
        if (this.state == state && state == State.ONLINE) return;
        this.state = state;
        listener.onState(state, detail);
    }

    static String seal(JSONObject frame, byte[] key) throws Exception {
        byte[] plain = frame.toString().replace("\\/", "/").getBytes(StandardCharsets.UTF_8);
        if (plain.length > 680_000) throw new PayloadTooLarge();
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance(ALGORITHM);
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] encrypted = cipher.doFinal(plain);
        byte[] envelope = new byte[12 + encrypted.length];
        System.arraycopy(iv, 0, envelope, 0, 12);
        System.arraycopy(encrypted, 0, envelope, 12, encrypted.length);
        return "{\"sealed\":\"" + Base64.encodeToString(envelope, Base64.NO_WRAP) + "\"}";
    }

    private static final class PayloadTooLarge extends Exception {}

    static JSONObject unseal(JSONObject frame, byte[] key) throws Exception {
        byte[] envelope = Base64.decode(frame.getString("sealed"), Base64.NO_WRAP);
        if (envelope.length < 29) throw new IllegalArgumentException("Truncated envelope");
        Cipher cipher = Cipher.getInstance(ALGORITHM);
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, envelope, 0, 12));
        byte[] body = cipher.doFinal(envelope, 12, envelope.length - 12);
        return new JSONObject(new String(body, StandardCharsets.UTF_8));
    }
}
