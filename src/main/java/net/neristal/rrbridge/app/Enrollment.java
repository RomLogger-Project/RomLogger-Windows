package net.neristal.rrbridge.app;

import net.neristal.rrbridge.common.Json;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

/** ペアリング登録（device_enrollment_v1）。コードとトークンはログ・例外・画面へ出さない。 */
final class Enrollment {
    enum Status {
        OK("登録しました"),
        INVALID_URL("Server URL の形式が正しくありません。https://ホスト名 の形で入力してください"),
        NOT_HTTPS("Server URL は https:// で始めてください"),
        INVALID_CODE("ペアリングコードは8桁の数字で入力してください"),
        STORE_UNAVAILABLE("このPCに登録情報を安全に保存できないため、登録を始めませんでした（コードは未使用です）"),
        CODE_REJECTED("コードが無効・期限切れ・使用済みのいずれかです。コードを確認するか、管理者に新しいコードを発行してもらってください"),
        BAD_REQUEST("Serverが要求を受け付けませんでした。コードを確認してください"),
        RATE_LIMITED("試行回数が多すぎます。%d秒ほど待ってからやり直してください"),
        NOT_REACHED("Serverに接続できません。URLと通信状態を確認してください（コードは未使用です）"),
        TLS("Serverの証明書を検証できません。URLを確認してください（コードは未使用です）"),
        HTTPS_REQUIRED("ServerがHTTPS接続を確認できませんでした。URLを確認するか、管理者に連絡してください"),
        UNAVAILABLE("Serverでペアリング登録が使えません。URLを確認するか、管理者に連絡してください"),
        REFUSED("Serverの手前で接続を拒否されました（403）。URLを確認し、正しければ管理者に連絡してください（コードは未使用です）"),
        WRONG_SERVER("URL の先が RomLogger Server ではないようです。URLを確認してください"),
        UNKNOWN_FINAL("登録結果を確認できませんでした。管理者に新しいコードを発行してもらってください（前回分の端末の失効も依頼してください）"),
        SAVE_FAILED("登録情報を保存できませんでした。以前の登録はそのままです。空き容量などを確認し、管理者に新しいコードを発行してもらってください");

        final String text;
        Status(String text) { this.text = text; }
    }

    static final class Outcome {
        final Status status;
        final long waitSec;
        final Binding binding;
        Outcome(Status s, long waitSec, Binding b) { status = s; this.waitSec = waitSec; binding = b; }
        boolean ok() { return status == Status.OK; }
        String message() {
            return status == Status.RATE_LIMITED ? String.format(status.text, waitSec)
                    : ok() ? status.text + "（車両: " + binding.vehicleName + "）" : status.text;
        }
    }

    private final BindingStore store;
    private final int timeoutMs;
    private long blockedUntil;

    Enrollment(BindingStore store, int timeoutMs) {
        this.store = store;
        this.timeoutMs = timeoutMs;
    }

    /** 全角数字・空白・ハイフン類を正規化する。8桁にならなければ null */
    static String normalize(String input) {
        if (input == null || input.length() > 64) return null;
        StringBuilder b = new StringBuilder();
        for (char c : input.toCharArray()) {
            if (c >= '0' && c <= '9') b.append(c);
            else if (c >= '０' && c <= '９') b.append((char) ('0' + (c - '０')));
            else if ("-‐‑‒–—―−－ー_.・/".indexOf(c) < 0 && !Character.isWhitespace(c) && c != '\u00a0') return null;
        }
        return b.length() == 8 ? b.toString() : null;
    }

    synchronized Outcome enroll(String url, String codeInput) {
        String origin;
        try { origin = WireClient.checkOrigin(url).toString(); }
        catch (IllegalArgumentException e) { return fail("SERVER_URL_NOT_HTTPS".equals(e.getMessage()) ? Status.NOT_HTTPS : Status.INVALID_URL); }
        String code = normalize(codeInput);
        if (code == null) return fail(Status.INVALID_CODE);
        long now = System.currentTimeMillis();
        if (now < blockedUntil) return new Outcome(Status.RATE_LIMITED, (blockedUntil - now + 999) / 1000, null);
        try { store.secrets.check(store.paths.data); } catch (IOException e) { return fail(Status.STORE_UNAVAILABLE); }

        WireClient client = new WireClient(origin, null, timeoutMs);
        String body = Json.write(Json.obj("code", code));
        Outcome first = exchange(client, origin, body);
        if (first != null) return first;
        // 結果不明（契約§6）: 同じコードで1回だけ再送。成功以外は確定済みかもしれないので新しいコードを案内する
        Outcome second = exchange(client, origin, body);
        return second != null && (second.ok() || second.status == Status.SAVE_FAILED) ? second : fail(Status.UNKNOWN_FINAL);
    }

    private static Outcome fail(Status s) { return new Outcome(s, 0, null); }

    /** null = Server側で確定したか不明 */
    private Outcome exchange(WireClient client, String origin, String body) {
        WireClient.Result r;
        try { r = client.post("/api/agent/v1/enrollment/exchange", body); }
        catch (UnknownHostException | ConnectException | NoRouteToHostException e) { return fail(Status.NOT_REACHED); }
        catch (SSLHandshakeException | SSLPeerUnverifiedException e) { return fail(Status.TLS); }
        catch (SocketTimeoutException e) {
            return String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT).startsWith("connect") ? fail(Status.NOT_REACHED) : null;
        }
        catch (IOException e) { return null; }

        String error = r.errorCode();
        switch (r.status) {
            case 201: return accept(origin, r.body);
            case 400: return fail(error.equals("ENROLLMENT_CODE_REJECTED") ? Status.CODE_REJECTED : Status.BAD_REQUEST);
            case 413: case 422: return fail(Status.BAD_REQUEST);
            case 429: {
                long wait = r.retryAfterSec > 0 ? Math.min(r.retryAfterSec, 3600) : 30;
                blockedUntil = System.currentTimeMillis() + wait * 1000;
                return new Outcome(Status.RATE_LIMITED, wait, null);
            }
            case 403: return fail(error.equals("HTTPS_REQUIRED") ? Status.HTTPS_REQUIRED : Status.REFUSED);
            case 404: case 405: return fail(Status.UNAVAILABLE);
            case 503: return error.equals("ENROLLMENT_UNAVAILABLE") ? fail(Status.UNAVAILABLE) : null;
            default: return r.status >= 300 && r.status < 500 && r.status != 408 ? fail(Status.WRONG_SERVER) : null;
        }
    }

    private Outcome accept(String origin, Map<String, Object> body) {
        String device = Json.str(body, "device_id"), vehicle = Json.str(body, "vehicle_id"),
                name = Json.str(body, "vehicle_display_name"), token = Json.str(body, "device_token");
        if (device == null || !device.matches(AppPaths.UUID_RE) || vehicle == null || !vehicle.matches(AppPaths.UUID_RE)
                || name == null || token == null || !token.matches("[\\x21-\\x7e]{1,512}")) return null;
        try { return new Outcome(Status.OK, 0, store.save(origin, device, vehicle, name.replaceAll("\\p{Cntrl}", " ").trim(), token)); }
        catch (IOException | RuntimeException e) { return fail(Status.SAVE_FAILED); }
    }
}
