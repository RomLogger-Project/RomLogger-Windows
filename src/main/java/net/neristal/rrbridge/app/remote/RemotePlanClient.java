package net.neristal.rrbridge.app.remote;

import net.neristal.rrbridge.app.Binding;
import net.neristal.rrbridge.app.WireClient;
import net.neristal.rrbridge.common.Json;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * 人が承認した計測計画を Server から受け取り、エージェントに適用させ、実際の結果を報告する（wire v1.3 IF-005/006）。
 *
 * 守ること: 状態は保存してから動く・報告する。登録済みの command_id は二度と実行しない（POST /v1/apply は1要求1回だけ）。
 * 結果が分からないときは unknown にして人の確認を待つ。未送達の報告がある間は次の要求を取らない。
 * 利用者が遠隔変更を切ったら reconcile/claim を送らない。
 */
public final class RemotePlanClient implements AutoCloseable {
    public interface Gate {
        boolean remoteEnabled();
        /** @return 無効にした設定を保存できたか（できなくてもこの起動中は無効になる） */
        boolean suspendRemote();
        boolean profileRegistered(String profileRevisionId);
    }

    static final long POLL_MS = 2000, TRACK_MS = 250, MAX_BACKOFF_MS = 60000, MAX_RETRY_AFTER_SEC = 3600;
    /** エージェントに届かない時間の上限。超えたら unknown */
    static final long AGENT_LOST_MS = 15000;
    /** 適用の結果が出るまでの上限（契約上は 8秒＋10秒＋復帰） */
    static final long OUTCOME_MS = 60000;
    /** profile の登録待ち。超えたら Server の判定（422）に任せる */
    static final long PROFILE_WAIT_MS = 600000;
    static final int MAX_PROFILE_REJECTIONS = 5;
    /** Server の lease の長さ。承認の取消しは lease 中の要求に届かないので、これを過ぎたら適用を始めない */
    static final long LEASE_MS = 30000;
    private static final String API = "/api/agent/v1";

    private final Binding binding;
    private final WireClient server, agent;
    private final Gate gate;
    private final CommandJournal journal;
    private final LongSupplier wall, mono;

    // 以下は pollOnce の中だけで使う
    private int failures;
    private long serverNotBefore;
    /** この起動中に受け取った要求。これ以外の received は再起動で中断したもの */
    private String liveId;
    private long claimedAt;
    private String trackedId;
    private long trackedSince, agentLostSince;
    private String lastResult;
    /** 直前の reconcile で分かった値。claim に使う */
    private String approvedPlan, clientRevision;

    private volatile String lastPollAt;
    private volatile Map<String, Object> view;

    public RemotePlanClient(Binding b, WireClient server, WireClient agent, Gate gate, File commandsDb) throws Exception {
        this(b, server, agent, gate, commandsDb, new LongSupplier() {
            @Override public long getAsLong() { return System.currentTimeMillis(); }
        }, new LongSupplier() {
            @Override public long getAsLong() { return System.nanoTime() / 1000000L; }
        });
    }

    /** 試験用。mono は単調時計（ミリ秒） */
    RemotePlanClient(Binding b, WireClient server, WireClient agent, Gate gate, File commandsDb, LongSupplier wall, LongSupplier mono) throws Exception {
        this.binding = b;
        this.server = server;
        this.agent = agent;
        this.gate = gate;
        this.wall = wall;
        this.mono = mono;
        this.serverNotBefore = mono.getAsLong();
        this.journal = new CommandJournal(b, commandsDb);
        if (journal.meta("instance") == null) journal.put("instance", UUID.randomUUID().toString());
        refresh();
    }

    /** 1回分。次に呼ぶまでのミリ秒を返す。早く呼ばれても Server への待ち時間は守る */
    public synchronized long pollOnce() throws Exception {
        lastPollAt = CommandJournal.TIME.format(Instant.ofEpochMilli(wall.getAsLong()));
        try {
            return poll();
        } finally {
            refresh();
        }
    }

    public Map<String, Object> status() { return view; }

    /** 利用者が車両側を確認した。reconcile に載せるのをやめるだけで、再実行はしない */
    public void acknowledgeUnknown(String commandId) throws Exception {
        if (!journal.acknowledge(commandId)) throw new IllegalArgumentException("not an unknown command");
        refresh();
    }

    @Override public void close() {
        try { journal.close(); } catch (java.sql.SQLException ignored) { }
    }

    private long poll() throws Exception {
        drive();
        if (busy()) return busyDelay();
        if (!gate.remoteEnabled()) { lastResult = "disabled"; return POLL_MS; }
        if (serverWait() > 0) return serverWait();

        Map<String, Object> status = agentStatus();
        if (!reconcile(status)) return serverWait() > 0 ? serverWait() : POLL_MS;
        Map<String, Object> lease = claim(status);
        if (lease == null) return serverWait() > 0 ? serverWait() : POLL_MS;
        if (accept(lease, status)) drive();
        return busy() ? busyDelay() : serverWait() > 0 ? serverWait() : POLL_MS;
    }

    private boolean busy() throws Exception { return journal.open() != null || !journal.pending().isEmpty(); }

    /** 適用中と profile 登録待ちは短く、Server の失敗待ちだけなら待ち時間どおり */
    private long busyDelay() throws Exception {
        CommandJournal.Command c = journal.open();
        if (c != null && !(c.state.equals("received") && c.id.equals(liveId))) return TRACK_MS;
        if (serverWait() > 0) return serverWait();
        List<CommandJournal.Report> p = journal.pending();
        return !p.isEmpty() && wall.getAsLong() - p.get(0).createdAt > 60000 ? POLL_MS : TRACK_MS;
    }

    // ---- 進行中の要求 ----

    private void drive() throws Exception {
        flush();
        CommandJournal.Command c = journal.open();
        if (c == null) return;
        if (PlanPolicy.SUSPEND.equals(c.action)) {
            // 切るだけなので中断後にもう一度行っても安全。必ず完了させる
            boolean saved = gate.suspendRemote();
            journal.advance(c, saved ? "verified" : "failed", null, saved ? "remote_changes_suspended" : "suspend_not_persisted", null, wall.getAsLong());
            lastResult = saved ? "suspended" : "suspend_not_persisted";
        } else if (c.state.equals("received") && c.id.equals(liveId)) start(c);
        else if (c.state.equals("received")) {
            // applying は適用依頼より先に保存する。received のままなら、中断した要求は何も変えていない
            journal.advance(c, "rejected", null, "interrupted_before_apply", null, wall.getAsLong());
            lastResult = "rejected";
        }
        else track(c);
        flush();
    }

    /** received が Server に届いてから適用を始める（届かないまま車両側だけ変えない） */
    private void start(CommandJournal.Command c) throws Exception {
        String delivery = journal.delivery(c.id, "received");
        if ("undeliverable".equals(delivery)) {
            journal.closeLocally(c, "server_refused_command", wall.getAsLong());
            lastResult = "server_refused_command";
            return;
        }
        Map<String, Object> status = agentStatus();
        PlanPolicy.Refusal no = gate.remoteEnabled()
                ? PlanPolicy.checkApply(c.lease, wall.getAsLong(), status, binding.deviceId, planInEffect(status))
                : new PlanPolicy.Refusal("rejected", "remote_disabled");
        if (no == null && mono.getAsLong() - claimedAt > LEASE_MS) no = new PlanPolicy.Refusal("rejected", "lease_expired_before_apply");
        if (no != null) {
            journal.advance(c, no.state, null, no.reason, null, wall.getAsLong());
            lastResult = no.state;
            return;
        }
        if (!"sent".equals(delivery)) return;
        journal.advance(c, "applying", null, null, Json.str(Json.object(status, "recording"), "run_id"), wall.getAsLong());
        c = journal.get(c.id);
        lastResult = "applying";
        beginTracking(c.id);
        String body = Json.write(Json.obj("command_id", c.id, "plan_revision_id", c.planRevisionId,
                "expires_at", c.lease.get("expires_at"), "parameters", PlanPolicy.agentParameters(c.lease)));
        WireClient.Result r;
        try {
            r = agent.post("/v1/apply", body);
        } catch (ConnectException notSent) {
            fail(c, "agent_unreachable");
            return;
        } catch (IOException ambiguous) {
            return; // 届いたか分からない。再送せず、結果の照会に任せる
        }
        if (r.status == 409) fail(c, "agent_rejected:" + reason(Json.str(r.body, "reason")));
        else if (r.status >= 300 && r.status < 500) fail(c, "agent_http_" + r.status);
    }

    private void track(CommandJournal.Command c) throws Exception {
        if (!c.id.equals(trackedId)) beginTracking(c.id);
        WireClient.Result r = null;
        try { r = agent.get("/v1/apply/" + c.id); } catch (IOException unreachable) { }
        if (r != null && r.status == 404) { unknown(c, "agent_has_no_record"); return; }
        long now = mono.getAsLong();
        if (r == null || r.status != 200) {
            if (agentLostSince < 0) agentLostSince = now;
            if (now - agentLostSince >= AGENT_LOST_MS) unknown(c, "agent_unreachable");
            return;
        }
        agentLostSince = -1;
        String state = Json.str(r.body, "state"), profile = Json.str(r.body, "profile_revision_id");
        boolean done = "applied".equals(state) || "verified".equals(state);
        if (!c.id.equals(Json.str(r.body, "command_id")) || done && !PlanPolicy.uuid(profile)) { unknown(c, "agent_protocol_error"); return; }
        if ("failed".equals(state)) {
            fail(c, reason(Json.str(r.body, "reason")) + (Boolean.TRUE.equals(r.body.get("reverted")) ? ";reverted" : ""));
        } else if ("verified".equals(state)) {
            Object hz = r.body.get("rate_hz");
            journal.advance(c, "verified", profile, PlanPolicy.rateReason(c.lease, hz instanceof Number ? ((Number) hz).doubleValue() : null), null,
                    Json.obj("plan_revision_id", c.planRevisionId, "profile_revision_id", profile, "run_id", c.runId), wall.getAsLong());
            lastResult = "verified";
        } else if (!done && !"applying".equals(state)) {
            unknown(c, "agent_protocol_error");
        } else {
            if (done && !c.state.equals("applied_unverified")) {
                journal.advance(c, "applied_unverified", profile, null, null, wall.getAsLong());
                lastResult = "applied_unverified";
            }
            if (now - trackedSince >= OUTCOME_MS) unknown(journal.get(c.id), "agent_outcome_timeout");
        }
    }

    private void beginTracking(String id) { trackedId = id; trackedSince = mono.getAsLong(); agentLostSince = -1; }

    private void fail(CommandJournal.Command c, String reason) throws Exception {
        journal.advance(c, "failed", null, reason, null, wall.getAsLong());
        lastResult = "failed";
    }

    private void unknown(CommandJournal.Command c, String reason) throws Exception {
        journal.advance(c, "unknown", null, reason, null, wall.getAsLong());
        lastResult = "unknown";
    }

    private static String reason(String r) { return r != null && r.matches("[A-Za-z0-9_.:-]{1,200}") ? r : "unspecified"; }

    // ---- エージェント ----

    private Map<String, Object> agentStatus() {
        try {
            WireClient.Result r = agent.get("/v1/status");
            return r.status == 200 && Json.object(r.body, "recording") != null ? r.body : null;
        } catch (IOException e) { return null; }
    }

    /** 適用した profile が同じ run で今も記録中のときだけ、その計画を「適用中」とする */
    private String planInEffect(Map<String, Object> status) throws Exception {
        String saved = journal.meta("applied_plan");
        if (saved == null || status == null) return null;
        Map<String, Object> a = Json.parseObject(saved), rec = Json.object(status, "recording");
        return "recording".equals(Json.str(rec, "state")) && Json.str(a, "run_id") != null
                && Json.str(a, "run_id").equals(Json.str(rec, "run_id"))
                && Json.str(a, "profile_revision_id").equals(Json.str(rec, "profile_revision_id")) ? Json.str(a, "plan_revision_id") : null;
    }

    // ---- Server ----

    private long serverWait() { return Math.max(0, serverNotBefore - mono.getAsLong()); }
    private void serverOk() { failures = 0; }

    /** @param r 通信断は null */
    private void serverFailed(String what, WireClient.Result r) {
        backoff(r);
        lastResult = what + ":" + error(r);
    }

    private void backoff(WireClient.Result r) {
        failures = Math.min(failures + 1, 20);
        long wait = Math.min(MAX_BACKOFF_MS, POLL_MS << Math.min(failures - 1, 5));
        if (r != null && (r.status == 401 || r.status == 403)) wait = MAX_BACKOFF_MS;
        if (r != null && r.retryAfterSec >= 0) wait = Math.max(POLL_MS, Math.min(r.retryAfterSec, MAX_RETRY_AFTER_SEC) * 1000);
        serverNotBefore = mono.getAsLong() + wait;
    }

    private static String error(WireClient.Result r) {
        return r == null ? "network" : "http_" + r.status + (r.errorCode().matches("[A-Z0-9_]{1,80}") ? ":" + r.errorCode() : "");
    }

    /** 未送達の報告を順番どおりに送る。1件でも待ちになったら後ろは送らない */
    private void flush() throws Exception {
        if (serverWait() > 0) return;
        for (CommandJournal.Report p : journal.pending()) {
            if (p.profileRevisionId != null && !gate.profileRegistered(p.profileRevisionId) && wall.getAsLong() - p.createdAt < PROFILE_WAIT_MS) {
                lastResult = "waiting_profile_registration";
                return;
            }
            WireClient.Result r = null;
            try { r = server.post(API + "/commands/" + p.commandId + "/report", p.body); } catch (IOException e) { }
            String s = r == null ? null : Json.str(r.body, "status"), code = r == null ? "" : r.errorCode();
            if (r != null && r.status == 200 && ("recorded".equals(s) || "already_recorded".equals(s))) {
                journal.delivered(p);
                serverOk();
            } else if (r != null && (r.status == 404 && code.equals("COMMAND_NOT_FOUND")
                    || r.status == 409 && (code.equals("COMMAND_STATE_CONFLICT") || code.equals("REPORT_ID_CONFLICT"))
                    || r.status == 422 && !code.isEmpty() && (!code.equals("UNKNOWN_PROFILE_REVISION") || p.attempts + 1 >= MAX_PROFILE_REJECTIONS))) {
                if (code.equals("UNKNOWN_PROFILE_REVISION")) {
                    // 適用の証拠を Server が受け取れない。黙って捨てると Server は適用中のまま止まるので、結果不明として報告する
                    journal.unproven(p, error(r), "profile_not_registered", wall.getAsLong());
                    lastResult = "unknown";
                    flush();
                    return;
                }
                journal.undeliverable(p, error(r)); // 何度送っても同じ。台帳には残す
                lastResult = "report:" + error(r);
            } else {
                if (code.equals("UNKNOWN_PROFILE_REVISION")) journal.retried(p, error(r));
                serverFailed("report", r);
                return;
            }
        }
    }

    /** 端末の実状態を照合する。claim してよければ true */
    private boolean reconcile(Map<String, Object> status) throws Exception {
        List<Object> records = new ArrayList<Object>();
        for (CommandJournal.Command c : journal.unknown()) {
            if (records.size() == 64) break;
            records.add(Json.obj("command_id", c.id, "action", c.action, "plan_revision_id", c.planRevisionId, "state", c.state,
                    "result_reason", c.reason, "updated_at", CommandJournal.TIME.format(Instant.ofEpochMilli(c.updatedAt))));
        }
        Map<String, Object> rec = status == null ? Collections.<String, Object>emptyMap() : Json.object(status, "recording");
        boolean recording = "recording".equals(Json.str(rec, "state"));
        Map<String, Object> body = Json.obj("protocol_version", 1, "device_id", binding.deviceId, "vehicle_id", binding.vehicleId,
                "current_run_id", recording ? uuidOrNull(rec, "run_id") : null,
                "observed_profile_revision_id", recording ? uuidOrNull(rec, "profile_revision_id") : null,
                "last_command_id", journal.meta("last_command_id"), "local_execution_records", records);
        // 同じ revision で内容が違うと409なので、変化がなければ前回の本文をそのまま送る
        String content = Json.write(body), saved = journal.meta("reconcile");
        Map<String, Object> snap = saved == null ? null : Json.parseObject(saved);
        if (snap == null || !content.equals(Json.str(snap, "content"))) {
            String n = journal.meta("client_state_revision");
            long next = n == null ? 1 : Long.parseLong(n) + 1;
            body.put("client_state_revision", journal.meta("instance") + "-" + next);
            body.put("reported_at", CommandJournal.TIME.format(Instant.ofEpochMilli(wall.getAsLong())));
            snap = Json.obj("content", content, "body", Json.write(body), "revision", body.get("client_state_revision"));
            journal.put("client_state_revision", Long.toString(next));
            journal.put("reconcile", Json.write(snap));
        }
        WireClient.Result r = null;
        try { r = server.post(API + "/reconcile", Json.str(snap, "body")); } catch (IOException e) { }
        String s = r == null ? null : Json.str(r.body, "status");
        if (r == null || r.status != 200 || s == null) {
            if (r != null && r.status == 409) journal.put("reconcile", null);
            serverFailed("reconcile", r);
            return false;
        }
        approvedPlan = uuidOrNull(r.body, "server_expected_plan_revision_id");
        clientRevision = Json.str(snap, "revision");
        if (s.equals("aligned")) { lastResult = "aligned"; return true; }
        serverOk();
        lastResult = "action_required".equals(s) ? "action_required" : "server_state_unknown";
        // claim の応答だけを失うと Server は leased のままで、claim しない限り永久に aligned に戻らない。
        // 端末側に未解決が無いときに限り claim する（返るのは同じ lease だけで、新しい要求は出ない）
        return "action_required".equals(s) && "execution_not_confirmed_no_automatic_replay".equals(Json.str(r.body, "reason")) && records.isEmpty();
    }

    private Map<String, Object> claim(Map<String, Object> status) throws Exception {
        if (!gate.remoteEnabled()) { lastResult = "disabled"; return null; }
        WireClient.Result r = null;
        long sent = mono.getAsLong();
        try {
            r = server.post(API + "/commands/claim", Json.write(Json.obj("protocol_version", 1, "device_id", binding.deviceId, "vehicle_id", binding.vehicleId,
                    "current_plan_revision_id", approvedPlan, "applied_plan_revision_id", planInEffect(status), "client_state_revision", clientRevision)));
        } catch (IOException e) { }
        String s = r == null || r.status != 200 ? null : Json.str(r.body, "status");
        if ("none".equals(s)) {
            serverOk();
            if (!"action_required".equals(lastResult)) lastResult = "no_command";
            return null;
        }
        Map<String, Object> lease = "leased".equals(s) ? Json.object(r.body, "command") : null;
        if (lease == null) { serverFailed("claim", r); return null; }
        claimedAt = sent;
        serverOk();
        return lease;
    }

    /** 新しい要求を台帳へ登録する。実行へ進めるなら true */
    private boolean accept(Map<String, Object> lease, Map<String, Object> status) throws Exception {
        String id = Json.str(lease, "command_id");
        if (!PlanPolicy.uuid(id)) { backoff(null); lastResult = "malformed_command_id"; return false; } // 報告先も作れない
        if (journal.get(id) != null) {
            journal.resend(id);
            backoff(null);
            lastResult = "already_handled";
            return false;
        }
        long now = wall.getAsLong();
        PlanPolicy.Refusal no = PlanPolicy.APPLY.equals(Json.str(lease, "action"))
                ? PlanPolicy.checkApply(lease, now, status, binding.deviceId, planInEffect(status)) : PlanPolicy.checkLease(lease, now);
        if (!journal.insert(lease, no == null ? "received" : no.state, no == null ? null : no.reason, now)) return false;
        if (no == null) liveId = id;
        lastResult = no == null ? "received" : no.state;
        return true;
    }

    private static String uuidOrNull(Map<String, Object> m, String key) { return PlanPolicy.uuid(Json.str(m, key)) ? Json.str(m, key) : null; }

    private void refresh() throws Exception {
        List<Object> unknown = new ArrayList<Object>();
        for (CommandJournal.Command c : journal.unknown()) unknown.add(show(c));
        CommandJournal.Command last = journal.last();
        view = Collections.unmodifiableMap(Json.obj("last_poll_at", lastPollAt, "last_result", lastResult,
                "last_command", last == null ? null : show(last), "pending_reports", journal.pending().size(), "unknown", unknown));
    }

    private static Map<String, Object> show(CommandJournal.Command c) {
        return Json.obj("id", c.id, "plan_revision_id", c.planRevisionId, "state", c.state, "reason", c.reason,
                "updated_at", CommandJournal.TIME.format(Instant.ofEpochMilli(c.updatedAt)));
    }
}
