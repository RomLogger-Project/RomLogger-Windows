package net.neristal.rrbridge.app.remote;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import net.neristal.rrbridge.common.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

/** エージェントAPIの模擬。適用の進み方は step() か自動（autoMs）で決める。合成データのみ */
final class FakeAgent implements HttpHandler {
    static final String TOKEN = "fake-agent-token";
    final String deviceId;
    final HttpServer http;
    final Map<String, Map<String, Object>> applies = new HashMap<String, Map<String, Object>>();
    final List<Map<String, Object>> requests = new ArrayList<Map<String, Object>>();
    final List<Long> requestNanos = new ArrayList<Long>();
    String runId = UUID.randomUUID().toString(), profile = UUID.randomUUID().toString();
    boolean logging = true, dropApplyResponse;
    String reject;
    double rate = 5.0;
    /** 0より大きければ applied、verified をこの間隔で自動的に進める */
    long autoMs;

    FakeAgent(String deviceId) throws IOException {
        this.deviceId = deviceId;
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.setExecutor(Executors.newCachedThreadPool());
        http.createContext("/", this);
        http.start();
    }

    String url() { return "http://127.0.0.1:" + http.getAddress().getPort(); }

    synchronized void restart() { applies.clear(); runId = UUID.randomUUID().toString(); profile = UUID.randomUUID().toString(); }
    synchronized void userChangedItems() { profile = UUID.randomUUID().toString(); }

    synchronized void step(String id, String state, String reason) {
        Map<String, Object> a = applies.get(id);
        a.put("state", state);
        a.put("reason", reason);
        if (state.equals("applied") || state.equals("verified") && a.get("profile_revision_id") == null) {
            profile = UUID.randomUUID().toString();
            a.put("profile_revision_id", profile);
        }
        if (state.equals("verified")) a.put("rate_hz", rate);
        if (state.equals("failed")) { profile = UUID.randomUUID().toString(); a.put("reverted", !"local_override".equals(reason)); }
    }

    @Override public void handle(HttpExchange x) throws IOException {
        String path = x.getRequestURI().getPath();
        String text = readAll(x);
        int status = 200;
        Object out;
        synchronized (this) {
            if (!("Bearer " + TOKEN).equals(x.getRequestHeaders().getFirst("Authorization"))) { status = 401; out = Json.obj(); }
            else if (path.equals("/v1/status")) {
                out = Json.obj("agent_version", "fake", "logging", logging, "recording", Json.obj("state", logging ? "recording" : "idle",
                        "device_id", deviceId, "run_id", logging ? runId : null, "profile_revision_id", logging ? profile : null));
            } else if (path.equals("/v1/apply")) {
                Map<String, Object> body = Json.parseObject(text);
                requests.add(body);
                requestNanos.add(System.nanoTime());
                final String id = Json.str(body, "command_id");
                if (reject != null) { status = 409; out = Json.obj("result", "rejected", "reason", reject); }
                else if (applies.containsKey(id)) out = Json.obj("result", "duplicate");
                else {
                    applies.put(id, Json.obj("command_id", id, "state", "applying", "reason", null, "profile_revision_id", null, "rate_hz", null, "reverted", false));
                    if (autoMs > 0) auto(id);
                    status = 202;
                    out = Json.obj("result", "accepted");
                }
                if (dropApplyResponse) { x.close(); return; }
            } else {
                out = applies.get(path.substring("/v1/apply/".length()));
                if (out == null) { status = 404; out = Json.obj("result", "unknown"); }
            }
            text = Json.write(out);
        }
        reply(x, status, text, null);
    }

    private void auto(final String id) {
        Thread t = new Thread() {
            @Override public void run() {
                try { sleep(autoMs); step(id, "applied", null); sleep(autoMs); step(id, "verified", null); } catch (InterruptedException e) { }
            }
        };
        t.setDaemon(true);
        t.start();
    }

    static String readAll(HttpExchange x) throws IOException {
        InputStream in = x.getRequestBody();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        return new String(b.toByteArray(), "UTF-8");
    }

    static void reply(HttpExchange x, int status, String text, String retryAfter) throws IOException {
        byte[] b = text.getBytes("UTF-8");
        x.getResponseHeaders().set("Content-Type", "application/json");
        if (retryAfter != null) x.getResponseHeaders().set("Retry-After", retryAfter);
        x.sendResponseHeaders(status, b.length);
        x.getResponseBody().write(b);
        x.close();
    }
}
