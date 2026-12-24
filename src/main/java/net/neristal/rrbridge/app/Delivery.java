package net.neristal.rrbridge.app;

import net.neristal.rrbridge.common.Json;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

/** outbox → 製品Server。確定は ACK の全項目一致のときだけ（設計書§6）。 */
final class Delivery {
    static final int MAX_RECORDS = 128, MAX_BYTES = 256 * 1024 - 1024; // 残りは封筒分
    private static final long IDLE_MS = 1000, REFUSED_MS = 2000;

    private final Binding binding;
    private final Outbox box;
    private final WireClient server;
    private final ServerLink link;
    private int failures, turn;
    /** 同じものを何回続けて拒否されたら隔離するか。Server側の一時的な不具合で全件を隔離しないため */
    int patience = 10;
    /** 続けてこの回数、対応の印の無い応答で圧縮を断られたら、再起動まで圧縮しない（毎回2度送ることになるため） */
    private static final int GZIP_PATIENCE = 3;
    /** 圧縮してよいか。設定で無効にしたときと、圧縮した本文を Server が読めなかったときは false */
    boolean gzipAllowed = true;
    /** 直近の応答（通信断と 5xx を除く）で Server が対応を知らせたか。非圧縮から始める（wire v1 §4.6） */
    private boolean gzip;
    private int gzipRefused;
    LongSupplier clock = () -> System.nanoTime() / 1000000;
    /** 拒否が続いている run。待っている間はほかの run を先に送る */
    private final Map<String, Refusal> refusals = new HashMap<String, Refusal>();

    private static final class Refusal { int times; long until; }

    Delivery(Binding binding, Outbox box, WireClient server, ServerLink link) {
        this.binding = binding;
        this.box = box;
        this.server = server;
        this.link = link;
    }

    /** 1区切り送る。次に呼ぶまでのミリ秒を返す。停止中（401/403）は何も送らない。 */
    long step() throws Exception {
        if (link.halted()) return 5000;
        try {
            long wait = work();
            failures = 0;
            return wait;
        } catch (ServerLink.Retry r) {
            return ServerLink.backoffMs(++failures, r.retryAfterSec);
        }
    }

    /** 次に呼ぶまでのミリ秒。拒否された run だけを長く待たせ、ほかの run は続けて送る */
    private long work() throws Exception {
        Set<String> waiting = new LinkedHashSet<String>();
        for (Map.Entry<String, Refusal> e : refusals.entrySet()) if (clock.getAsLong() < e.getValue().until) waiting.add(e.getKey());
        Map<String, String> p = box.nextProfile(waiting);
        if (p != null) return profile(p.get("run_id"), p.get("profile_id"), p.get("body"));
        Outbox.Batch b = box.nextBatch(++turn % 4 == 0, MAX_RECORDS, MAX_BYTES, waiting);
        if (b == null) return IDLE_MS;
        List<Outbox.Rec> refused = new ArrayList<Outbox.Rec>();
        List<String> reasons = new ArrayList<String>();
        send(b.runId, b.records, refused, reasons);
        // 1件も通らないときは記録ではなく Server の側を疑い、しばらくは隔離せずに待つ
        if (!refused.isEmpty() && refused.size() == b.records.size() && !giveUp(b.runId)) {
            link.failure("delivery", "Serverがすべての記録を拒否しています（" + reasons.get(0) + "）。未送信のまま送り直します");
            return REFUSED_MS;
        }
        refusals.remove(b.runId);
        for (int i = 0; i < refused.size(); i++) box.quarantine(b.runId, refused.get(i), reasons.get(i));
        if (!refused.isEmpty()) link.ok("delivery"); // 応答は得られている
        return 0;
    }

    private boolean giveUp(String run) {
        Refusal r = refusals.get(run);
        if (r == null) refusals.put(run, r = new Refusal());
        r.until = clock.getAsLong() + ServerLink.backoffMs(++r.times, -1);
        return r.times >= patience;
    }

    private long profile(String run, String id, String body) throws Exception {
        WireClient.Result r;
        try { r = server.put("/api/agent/v1/profile-revisions/" + id, body); } catch (IOException e) { throw link.failure(e); }
        String status = Json.str(r.body, "status");
        if ((r.status == 200 || r.status == 201) && id.equals(Json.str(r.body, "profile_revision_id"))
                && ("registered".equals(status) || "already_registered".equals(status))) {
            box.profileState(id, Outbox.REGISTERED);
            refusals.remove(run);
            link.ok("delivery");
        } else if (rejected(r)) {
            if (!giveUp(run)) { link.failure("delivery", r); return REFUSED_MS; }
            refusals.remove(run);
            box.quarantineProfile(id, r.errorCode());
        }
        else throw link.failure("delivery", r);
        return 0;
    }

    /** 製品Serverのエラー形式を持つ 409/422 だけを恒久的な拒否とみなす（中継機器の応答では隔離しない） */
    private static boolean rejected(WireClient.Result r) { return (r.status == 409 || r.status == 422) && !r.errorCode().isEmpty(); }

    /** 届いた分は確定し、1件ずつにしても拒否されたものを refused へ入れる */
    private void send(String run, List<Outbox.Rec> list, List<Outbox.Rec> refused, List<String> reasons) throws Exception {
        WireClient.Result r = post(run, list);
        // 同時処理の競合は一時的なことがあるので、そのまま1回だけ送り直す
        if (r.status == 409 && r.errorCode().equals("DATABASE_CONSTRAINT_CONFLICT")) r = post(run, list);
        if (r.status == 200) return;
        if (r.status == 422 && r.errorCode().equals("UNKNOWN_PROFILE_REVISION")) {
            // Server側に定義が無い（復元など）。観測は悪くないので定義を登録し直す
            Set<String> ids = new LinkedHashSet<String>();
            for (Outbox.Rec x : list) if (x.profileId != null) ids.add(x.profileId);
            for (String id : ids) box.profileState(id, Outbox.PENDING);
            throw link.failure("delivery", r);
        }
        if (list.size() > 1 && (rejected(r) || r.status == 413)) {
            int half = list.size() / 2;
            send(run, list.subList(0, half), refused, reasons);
            send(run, list.subList(half, list.size()), refused, reasons);
        } else if (rejected(r) || r.status == 413 && !r.errorCode().isEmpty()) {
            refused.add(list.get(0));
            reasons.add(r.errorCode());
        }
        else throw link.failure("delivery", r);
    }

    /**
     * 圧縮が原因で断られたか。記録の拒否（分割・隔離）より先に判定する。
     * 対応の印が無い応答は、対応前の版へ戻った Server か中継機器のもの。
     */
    private boolean gzipRefused(WireClient.Result r) {
        if (r.acceptsGzip) {
            if (r.status != 415 && !(r.status == 400 && r.errorCode().equals("INVALID_CONTENT_ENCODING"))) return false;
            gzipAllowed = false;
        } else {
            if (r.status != 400 && r.status != 413 && r.status != 415 && r.status != 422) return false;
            if (++gzipRefused >= GZIP_PATIENCE) gzipAllowed = false;
        }
        gzip = false;
        return true;
    }

    /** 200 を返すのは ACK が一致して確定済みのときだけ */
    private WireClient.Result post(String run, List<Outbox.Rec> list) throws Exception {
        String batch = UUID.randomUUID().toString();
        StringBuilder b = new StringBuilder("{\"protocol_version\":1,\"batch_id\":\"").append(batch).append("\",\"device_id\":\"").append(binding.deviceId)
                .append("\",\"vehicle_id\":\"").append(binding.vehicleId).append("\",\"run_id\":\"").append(run).append("\",\"records\":[");
        for (int i = 0; i < list.size(); i++) b.append(i == 0 ? "" : ",").append(list.get(i).body); // 原本の文字列をそのまま送る
        String path = "/api/agent/v1/telemetry/batches", json = b.append("]}").toString();
        WireClient.Result r;
        try {
            boolean zipped = gzip && gzipAllowed;
            r = zipped ? server.postGzip(path, json) : server.post(path, json);
            if (zipped && gzipRefused(r)) r = server.post(path, json); // 何も保存されていないので、同じ内容を1回だけ送り直す
            else if (zipped && r.status == 200) gzipRefused = 0;
            if (r.status < 500) gzip = r.acceptsGzip; // 印が無くなったら、200 でも次から非圧縮へ戻す
        } catch (IOException e) { throw link.failure(e); }
        if (r.status != 200) return r;
        Long count = Json.integer(r.body, "record_count"), inserted = Json.integer(r.body, "inserted_count"), dup = Json.integer(r.body, "duplicate_count");
        if (!"committed".equals(Json.str(r.body, "status")) || !batch.equals(Json.str(r.body, "batch_id"))
                || count == null || count != list.size() || inserted == null || dup == null || inserted < 0 || dup < 0 || inserted + dup != count) {
            throw link.failure("delivery", "Serverの受領応答が送信内容と一致しません（未送信のまま保持）");
        }
        box.ack(run, list);
        link.ok("delivery");
        return r;
    }
}
