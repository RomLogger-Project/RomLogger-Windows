package net.neristal.rrbridge.app;

import net.neristal.rrbridge.common.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpRetryException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/**
 * JSON over HTTPS の要求1回分。製品Serverとローカルのエージェントの両方に使う。
 * HTTP は loopback リテラルのときだけ許可。リダイレクトには従わない（Bearer を別ホストへ渡さない）。
 * 通信できないときは IOException。HTTP 応答が得られたら status に関わらず Result を返す。
 */
public final class WireClient {
    static final int MAX_RESPONSE = 4 * 1024 * 1024;

    public static final class Result {
        public final int status;
        /** JSON object でない応答（中継機器のHTML等）は空の Map */
        public final Map<String, Object> body;
        /** 秒。無ければ -1 */
        public final long retryAfterSec;
        /** 応答ヘッダー Accept-Encoding に gzip があるか（この URL は gzip の本文を受け付ける。wire v1 §4.6） */
        public final boolean acceptsGzip;

        public Result(int status, Map<String, Object> body, long retryAfterSec) { this(status, body, retryAfterSec, false); }

        Result(int status, Map<String, Object> body, long retryAfterSec, boolean acceptsGzip) {
            this.acceptsGzip = acceptsGzip;
            this.status = status;
            this.body = body;
            this.retryAfterSec = retryAfterSec;
        }

        /** {"error":{"code":...}} の code。無ければ空文字 */
        public String errorCode() {
            Map<String, Object> e = Json.object(body, "error");
            String c = e == null ? null : Json.str(e, "code");
            return c == null ? "" : c;
        }
    }

    private final URI origin;
    private final String token;
    private final int timeoutMs;

    /** @param token null なら Authorization を付けない（ペアリング交換用） */
    public WireClient(String origin, String token, int timeoutMs) {
        this.origin = checkOrigin(origin);
        if (token != null && !token.matches("[\\x21-\\x7e]{1,512}")) throw new IllegalArgumentException("invalid token format");
        this.token = token;
        this.timeoutMs = timeoutMs;
    }

    /** https://host[:port] または loopback の http だけを受け付ける。末尾の / は許す */
    public static URI checkOrigin(String text) {
        URI u;
        try { u = URI.create(text == null ? "" : text.trim()); } catch (IllegalArgumentException e) { throw new IllegalArgumentException("SERVER_URL_INVALID"); }
        String host = u.getHost(), scheme = u.getScheme();
        if (host == null || scheme == null || u.getUserInfo() != null || u.getQuery() != null || u.getFragment() != null
                || !(u.getPath() == null || u.getPath().isEmpty() || u.getPath().equals("/")))
            throw new IllegalArgumentException("SERVER_URL_INVALID");
        boolean loopback = host.equals("127.0.0.1") || host.equals("[::1]") || host.equalsIgnoreCase("localhost");
        if (!scheme.equalsIgnoreCase("https") && !(scheme.equalsIgnoreCase("http") && loopback))
            throw new IllegalArgumentException("SERVER_URL_NOT_HTTPS");
        return URI.create(scheme.toLowerCase(java.util.Locale.ROOT) + "://" + host.toLowerCase(java.util.Locale.ROOT) + (u.getPort() < 0 ? "" : ":" + u.getPort()));
    }

    public Result get(String path) throws IOException { return send("GET", path, null, false); }
    public Result post(String path, String json) throws IOException { return send("POST", path, json, false); }
    /** 本文を gzip にして送る。対応を確かめた Server にだけ使う */
    public Result postGzip(String path, String json) throws IOException { return send("POST", path, json, true); }
    public Result put(String path, String json) throws IOException { return send("PUT", path, json, false); }

    private Result send(String method, String path, String json, boolean gzip) throws IOException {
        if (!path.startsWith("/") || path.startsWith("//") || path.contains("..")) throw new IllegalArgumentException("bad path");
        HttpURLConnection c = (HttpURLConnection) URI.create(origin + path).toURL().openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        c.setUseCaches(false);
        c.setRequestMethod(method);
        // Java 標準の名乗り（Java/1.8…）は、Server の手前の Cloudflare に拒否される（403、error code 1010）
        c.setRequestProperty("User-Agent", "RomLogger-Windows/" + AppPaths.VERSION);
        c.setRequestProperty("Accept", "application/json");
        if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
        try {
            if (json != null) {
                byte[] b = json.getBytes(StandardCharsets.UTF_8);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                if (gzip) {
                    b = gzip(b);
                    c.setRequestProperty("Content-Encoding", "gzip");
                }
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(b.length);
                OutputStream o = c.getOutputStream();
                try { o.write(b); } finally { o.close(); }
            }
            int status = c.getResponseCode();
            if (status < 0) throw new IOException("invalid HTTP response");
            String text = read(status >= 400 ? c.getErrorStream() : c.getInputStream());
            Map<String, Object> body;
            try { body = Json.parseObject(text); } catch (IllegalArgumentException notJson) { body = Collections.<String, Object>emptyMap(); }
            return new Result(status, body, retryAfter(c.getHeaderField("Retry-After")), listsGzip(c.getHeaderFields()));
        } catch (HttpRetryException e) {
            // 固定長送信中の401/407はJDKが応答でなくこの例外にする。通信断と混同しない
            return new Result(e.responseCode(), Collections.<String, Object>emptyMap(), -1);
        } finally {
            c.disconnect();
        }
    }

    private static byte[] gzip(byte[] b) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream(b.length / 4 + 64);
        GZIPOutputStream z = new GZIPOutputStream(o);
        try { z.write(b); } finally { z.close(); }
        return o.toByteArray();
    }

    /** カンマ区切りの一覧（複数行に分かれていてもよい）。大文字小文字は区別せず、q=0 は「受け付けない」 */
    static boolean listsGzip(Map<String, List<String>> headers) {
        for (Map.Entry<String, List<String>> h : headers.entrySet())
            if ("Accept-Encoding".equalsIgnoreCase(h.getKey()))
                for (String line : h.getValue())
                    for (String item : line.split(","))
                        if (item.trim().toLowerCase(Locale.ROOT).matches("gzip(\\s*;(?!\\s*q=0(\\.0*)?\\s*$).*)?")) return true;
        return false;
    }

    private static long retryAfter(String v) {
        return v != null && v.trim().matches("[0-9]{1,6}") ? Long.parseLong(v.trim()) : -1;
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (b.size() + n > MAX_RESPONSE) throw new IOException("response too large");
                b.write(buf, 0, n);
            }
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }
}
