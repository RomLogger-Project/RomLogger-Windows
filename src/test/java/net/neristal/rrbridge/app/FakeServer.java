package net.neristal.rrbridge.app;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.neristal.rrbridge.common.Json;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;

/** 製品Serverと同じ全件確定・冪等・エラー形式だけを真似るループバックServer（合成データ専用）。 */
final class FakeServer implements AutoCloseable {
    /** 1回の応答を差し替える。null なら通常処理 */
    interface Fault { Integer apply(FakeServer s, String path, Map<String, Object> body, HttpExchange x) throws IOException; }

    final Map<String, String> records = new ConcurrentHashMap<String, String>(), profiles = new ConcurrentHashMap<String, String>();
    final List<String> requests = new CopyOnWriteArrayList<String>(), bodies = new CopyOnWriteArrayList<String>(), auth = new CopyOnWriteArrayList<String>();
    final List<String> order = new CopyOnWriteArrayList<String>();
    final Set<String> poison = ConcurrentHashMap.newKeySet();
    /** 計測データの要求ごとの Content-Encoding（無ければ "-"）と、受け取った本文の長さ */
    final List<String> encodings = new CopyOnWriteArrayList<String>();
    final List<Integer> wireSizes = new CopyOnWriteArrayList<Integer>();
    /** 計測データの応答に付ける Accept-Encoding。null = 付けない（gzip に対応する前の Server） */
    volatile String accepts;
    /** gzip の本文を断るときの応答。0 = 受け付ける */
    volatile int gzipRefusal = 400;
    volatile String gzipRefusalCode;
    volatile long inserted, duplicates;
    volatile Fault fault;
    volatile String enrollmentBody;
    private final HttpServer http;

    FakeServer() throws IOException {
        http = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        http.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r); t.setDaemon(true); return t; }));
        http.createContext("/", this::handle);
        http.start();
    }

    String url() { return "http://127.0.0.1:" + http.getAddress().getPort(); }
    @Override public void close() { http.stop(0); }

    private synchronized void handle(HttpExchange x) throws IOException {
        try {
            String path = x.getRequestURI().getPath(), encoding = x.getRequestHeaders().getFirst("Content-Encoding");
            byte[] raw = bytes(x.getRequestBody());
            if (path.endsWith("/telemetry/batches")) { encodings.add(encoding == null ? "-" : encoding); wireSizes.add(raw.length); }
            if (accepts != null && path.endsWith("/telemetry/batches")) x.getResponseHeaders().set("Accept-Encoding", accepts);
            boolean unreadable = encoding != null && gzipRefusal != 0;
            String text = new String(encoding == null || unreadable ? raw : bytes(new GZIPInputStream(new ByteArrayInputStream(raw))), StandardCharsets.UTF_8);
            requests.add(x.getRequestMethod() + " " + path);
            bodies.add(text);
            String ua = String.valueOf(x.getRequestHeaders().getFirst("User-Agent"));
            if (!ua.equals("RomLogger-Windows/" + AppPaths.VERSION)) { x.sendResponseHeaders(403, -1); x.close(); return; } // 本番の手前の Cloudflare は Java 標準の名乗りを拒否する
            auth.add(String.valueOf(x.getRequestHeaders().getFirst("Authorization")));
            if (unreadable) {
                if (gzipRefusalCode == null) send(x, gzipRefusal, "{\"detail\":\"There was an error parsing the body\"}"); // 2026-12-23 時点の製品Serverの応答
                else error(x, gzipRefusal, gzipRefusalCode);
                return;
            }
            Map<String, Object> body = text.isEmpty() ? null : Json.parseObject(text);
            Fault f = fault;
            Integer faulted = f == null ? null : f.apply(this, path, body, x);
            if (faulted != null) { if (faulted > 0) error(x, faulted, "FAULT_" + faulted); return; }
            if (path.endsWith("/enrollment/exchange")) send(x, 201, enrollmentBody);
            else if (path.contains("/profile-revisions/")) {
                String id = path.substring(path.lastIndexOf('/') + 1), old = profiles.putIfAbsent(id, text);
                if (old != null && !old.equals(text)) error(x, 409, "PROFILE_REVISION_CONFLICT");
                else send(x, old == null ? 201 : 200, Json.write(Json.obj("status", old == null ? "registered" : "already_registered", "profile_revision_id", id)));
            } else if (path.endsWith("/telemetry/batches")) batch(x, body);
            else if (path.endsWith("/status")) send(x, 200, "{\"status\":\"recorded\"}");
            else if (path.contains("/capability-snapshots/")) send(x, 201, "{\"status\":\"registered\"}");
            else error(x, 404, "HTTP_ERROR");
        } finally { x.close(); }
    }

    /** 保存して受領応答の本文を返す（ACK喪失の試験では応答だけ捨てる） */
    String commit(Map<String, Object> b) {
        List<Object> l = Json.list(b, "records");
        long in = 0, dup = 0;
        for (Object o : l) {
            Map<?, ?> r = (Map<?, ?>) o;
            String id = (String) r.get("record_id");
            if (records.putIfAbsent(id, Json.write(r)) == null) { in++; order.add(id); } else dup++;
        }
        inserted += in;
        duplicates += dup;
        return Json.write(Json.obj("status", "committed", "batch_id", b.get("batch_id"), "record_count", l.size(), "inserted_count", in, "duplicate_count", dup));
    }

    private void batch(HttpExchange x, Map<String, Object> b) throws IOException {
        List<Object> l = Json.list(b, "records");
        if (l.size() > 128) { error(x, 422, "INVALID_REQUEST"); return; }
        Set<String> ids = new HashSet<String>();
        for (Object o : l) {
            Map<?, ?> r = (Map<?, ?>) o;
            String id = (String) r.get("record_id"), old = records.get(id);
            if (!ids.add(id) || poison.contains(id)) { error(x, 422, "PARAMETER_MISMATCH"); return; }
            if (old != null && !old.equals(Json.write(r))) { error(x, 409, "RECORD_ID_CONFLICT"); return; }
            if ("observation".equals(r.get("kind")) && !profiles.containsKey(r.get("profile_revision_id"))) { error(x, 422, "UNKNOWN_PROFILE_REVISION"); return; }
        }
        send(x, 200, commit(b));
    }

    static void error(HttpExchange x, int status, String code) throws IOException {
        send(x, status, Json.write(Json.obj("request_id", "x", "error", Json.obj("code", code, "message", "m", "retryable", false, "details", Json.obj()))));
    }

    static void send(HttpExchange x, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(status, b.length);
        x.getResponseBody().write(b);
    }

    static String read(InputStream in) throws IOException { return new String(bytes(in), StandardCharsets.UTF_8); }

    static byte[] bytes(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        return b.toByteArray();
    }

    int count(String part) { int n = 0; for (String r : requests) if (r.contains(part)) n++; return n; }
    List<String> snapshotOrder() { return new ArrayList<String>(order); }
}
