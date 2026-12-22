package net.neristal.rrbridge.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 製品Serverとの接続状態。401/403 で全送信を止める判断を Delivery・StatusReporter・CapabilityPublisher で共有する。 */
final class ServerLink {
    private static final long PROBE_NS = 300000000000L;
    private boolean halted, connected;
    private long probedAt;
    /** 出した側（delivery/status/capability/net）→ 理由。片方の成功がもう片方の失敗を隠さないよう分けて持つ */
    private final Map<String, String> errors = new TreeMap<String, String>();

    /** 次に試すまでの待ち時間を持つ失敗。message は画面に出してよい固定文 */
    static final class Retry extends Exception {
        final long retryAfterSec;
        Retry(String message, long retryAfterSec) { super(message); this.retryAfterSec = retryAfterSec; }
    }

    synchronized boolean halted() { return halted; }
    synchronized boolean connected() { return connected && !halted; }
    synchronized List<String> errors() { return new ArrayList<String>(errors.values()); }
    /** 停止中でも、状態報告だけは5分ごとに試してよい（Server側で直ったら自動で再開する） */
    synchronized boolean probe() { return probe(System.nanoTime()); }
    synchronized boolean probe(long now) {
        if (now - probedAt < PROBE_NS) return false;
        probedAt = now;
        return true;
    }

    synchronized void ok(String who) {
        if (halted) {
            if (!who.equals("status")) return;
            halted = false;
            errors.remove("auth");
        }
        connected = true;
        errors.remove(who);
        errors.remove("net");
    }

    private synchronized Retry down(String who, String why, boolean responded, long retryAfterSec) {
        if (!halted) { connected = responded; errors.put(who, why); }
        return new Retry(why, retryAfterSec);
    }

    /** 送信できなかった応答を分類する。401 と製品Serverの「端末・車両の不一致」はここで停止にする（中継機器の403では止めない）。 */
    synchronized Retry failure(String who, WireClient.Result r) {
        if (r.status == 401 || r.status == 403 && r.errorCode().equals("DEVICE_SCOPE")) {
            if (!halted) probedAt = System.nanoTime();
            halted = true;
            errors.clear();
            String why = "Serverがこの端末を認証しません（" + r.status + "）。再登録が必要です";
            errors.put("auth", why);
            return new Retry(why, -1);
        }
        String code = r.errorCode();
        return down(who, r.status == 426 ? "Serverがこのアプリの通信版に対応していません（426）"
                : "Serverが受け付けませんでした（" + r.status + (code.matches("[A-Z0-9_]{1,64}") ? " " + code : "") + "）", true, r.retryAfterSec);
    }

    Retry failure(String who, String why) { return down(who, why, true, -1); }

    Retry failure(java.io.IOException e) {
        // 例外文にはURL等が入り得るのでクラス名だけ使う
        return down("net", (e instanceof javax.net.ssl.SSLException ? "Serverとの暗号化通信に失敗しました（" : "Serverに接続できません（")
                + e.getClass().getSimpleName() + "）", false, -1);
    }

    /** 連続失敗 n 回目（1から）の待ち時間: 2,4,8…120秒。Retry-After があれば優先（上限1時間） */
    static long backoffMs(int n, long retryAfterSec) {
        if (retryAfterSec >= 0) return Math.min(Math.max(retryAfterSec, 1), 3600) * 1000;
        return Math.min(120, 1L << Math.min(Math.max(n, 1), 7)) * 1000;
    }
}
