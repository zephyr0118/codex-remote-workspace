package local.codex.remote;

import android.os.Handler;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.function.Consumer;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

// Lives only for the owning primary connection. The regular request/epoch map
// is the sole authority for accepting a reply, including on auxiliary sockets.
final class FileLanes {
    private final Handler main;
    private final OkHttpClient client;
    private final Request endpoint;
    private final String hello;
    private final Consumer<byte[]> receiver;
    private final ArrayList<WebSocket> lanes = new ArrayList<>();
    private final ArrayList<Runnable> waiting = new ArrayList<>();
    private final Runnable flush = this::flush;
    private int confirmed;
    private long lastProgress;
    private boolean warming;
    private final Runnable stop = this::close;
    private String transfer = "";

    FileLanes(Handler main, OkHttpClient client, RelayEndpoint target, String ticket, String token,
              Consumer<byte[]> receiver) {
        this.main = main;
        this.client = client;
        this.receiver = receiver;
        this.hello = Json.of("lane", ticket, "credential", token).toString();
        Request.Builder request = new Request.Builder().url(target.socketUrl());
        if (target.mode() != RelayEndpoint.Mode.TLS) request.header("Host", target.uri().getRawAuthority());
        endpoint = request.build();
    }

    void start(String id) {
        transfer = id;
        lastProgress = SystemClock.uptimeMillis();
        keepAlive();
        if (lanes.isEmpty()) {
            warming = true;
            confirmed = 0;
            main.postDelayed(flush, 1500);
        }
        while (lanes.size() < 4) {
            WebSocket channel = client.newWebSocket(endpoint, new WebSocketListener() {
                @Override public void onOpen(WebSocket ws, Response response) { ws.send(hello); }
                @Override public void onMessage(WebSocket ws, String text) {
                    if ("{\"type\":\"fileReady\"}".equals(text)) main.post(() -> {
                        if (lanes.contains(ws) && ++confirmed == 4) flush();
                    });
                }
                @Override public void onMessage(WebSocket ws, ByteString bytes) {
                    if (bytes.size() < 29 || bytes.size() > 295457) { ws.cancel(); return; }
                    receiver.accept(bytes.toByteArray());
                }
                @Override public void onClosing(WebSocket ws, int code, String reason) {
                    ws.close(1000, null);
                    main.post(() -> lanes.remove(ws));
                }
                @Override public void onFailure(WebSocket ws, Throwable t, Response response) {
                    main.post(() -> lanes.remove(ws));
                }
            });
            lanes.add(channel);
        }
    }

    void whenReady(Runnable request) {
        if (warming && waiting.size() < 8) waiting.add(request);
        else request.run();
    }

    private void flush() {
        warming = false;
        main.removeCallbacks(flush);
        for (Runnable request : waiting) request.run();
        waiting.clear();
    }

    private void keepAlive() {
        main.removeCallbacks(stop);
        main.postDelayed(stop, 20000);
    }

    boolean active(String id) {
        if (id.isEmpty() || !transfer.equals(id) || lanes.isEmpty()) return false;
        keepAlive();
        return true;
    }

    void received(String id) {
        if (transfer.equals(id)) lastProgress = SystemClock.uptimeMillis();
    }

    // Keep the first slow window from triggering a second wave of reads.
    // Never postpone the fallback indefinitely if one lane is a straggler.
    void rescue(Object owner, Runnable retry) {
        long start = SystemClock.uptimeMillis();
        Runnable check = new Runnable() {
            @Override public void run() {
                long now = SystemClock.uptimeMillis();
                long due = Math.min(start + 18000, lastProgress + 3500);
                if (due > now) main.postAtTime(this, owner, due);
                else retry.run();
            }
        };
        main.postAtTime(check, owner, start + 8000);
    }

    void close() {
        main.removeCallbacks(stop);
        main.removeCallbacks(flush);
        warming = false;
        waiting.clear();
        transfer = "";
        for (WebSocket channel : lanes) channel.cancel();
        lanes.clear();
    }
}
