package net.neristal.rrbridge.app.remote;

import net.neristal.rrbridge.app.Binding;
import net.neristal.rrbridge.app.WireClient;
import net.neristal.rrbridge.common.Json;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/** 遠隔計画の端末側（模擬Server・模擬エージェント、合成データのみ） */
public final class RemotePlanClientTest {
    static int checks;

    static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }
    static void same(Object want, Object got) { check(want == null ? got == null : want.equals(got), "expected " + want + " but was " + got); }

    /** 試験1件分の環境 */
    static final class Env implements RemotePlanClient.Gate, AutoCloseable {
        final String device = UUID.randomUUID().toString(), vehicle = UUID.randomUUID().toString();
        final File dir = Files.createTempDirectory("w1d").toFile();
        final FakeServer server = new FakeServer();
        final FakeAgent agent = new FakeAgent(device);
        boolean enabled = true, registered = true, persists = true;
        int suspended;
        long shift, monoShift;
        RemotePlanClient client;

        Env() throws Exception { restartApp(); }

        void restartApp() throws Exception {
            if (client != null) client.close();
            client = new RemotePlanClient(new Binding(server.url(), device, vehicle, "synthetic", dir), new WireClient(server.url(), "t", 2000),
                    new WireClient(agent.url(), FakeAgent.TOKEN, 2000), this, new File(dir, "commands.db"),
                    new LongSupplier() { @Override public long getAsLong() { return now(); } },
                    new LongSupplier() { @Override public long getAsLong() { return System.nanoTime() / 1000000 + monoShift; } });
        }

        long now() { return System.currentTimeMillis() + shift; }
        void pass(long ms) { shift += ms; monoShift += ms; }
        String apply(Object... ps) { return server.issue(PlanPolicy.APPLY, now(), ps.length == 0 ? new Object[] {FakeServer.param("P8", null)} : ps); }
        long poll() throws Exception { return client.pollOnce(); }
        String state(String id) { return server.commands.get(id).status; }
        /** エージェントを進める。applied にした profile は登録済みとして扱う */
        void step(String id, String state) { agent.step(id, state, null); if (registered) server.profiles.add(agent.profile); }
        void complete(String id) throws Exception { poll(); step(id, "applied"); poll(); step(id, "verified"); poll(); }
        @SuppressWarnings("unchecked") Map<String, Object> last() { return (Map<String, Object>) client.status().get("last_command"); }
        List<?> unknown() { return (List<?>) client.status().get("unknown"); }

        @Override public boolean remoteEnabled() { return enabled; }
        @Override public boolean suspendRemote() { suspended++; enabled = false; return persists; }
        @Override public boolean profileRegistered(String id) { return registered; }
        @Override public void close() {
            client.close(); server.http.stop(0); agent.http.stop(0);
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
    }

    public static void main(String[] args) {
        try {
            all();
            System.out.println("RemotePlanClientTest PASS checks=" + checks);
            System.exit(0);
        } catch (Throwable t) { // HttpServer のスレッドが残るので明示的に終わる
            t.printStackTrace();
            System.exit(1);
        }
    }

    static void all() throws Exception {
        policy();
        happyAndConsecutive();
        redeliveredLease();
        lostClaimResponse();
        expired();
        restartReceived();
        restartApplying();
        restartApplied();
        restartVerifiedUnreported();
        agentRestart();
        agentTrouble();
        reportNetworkLoss();
        receivedNotDelivered();
        stateConflict();
        unknownProfile();
        profileGate();
        superseded();
        localOverride();
        suspend();
        disabled();
        backoff();
        neverPostsTwice();
    }

    static void policy() throws Exception {
        try (Env e = new Env()) {
            String id = e.apply();
            String good = Json.write(e.server.commands.get(id).lease);
            Map<String, Object> agent = new WireClient(e.agent.url(), FakeAgent.TOKEN, 2000).get("/v1/status").body;
            long now = e.now();
            same(null, PlanPolicy.checkApply(Json.parseObject(good), now, agent, e.device, null));
            Object[][] bad = {
                {"task_id", "x", "malformed_id"}, {"action", "restore_basic_logging", "unsupported_action"}, {"issued_at", "2026", "malformed_timestamp"},
                {"issued_at", CommandJournal.TIME.format(java.time.Instant.ofEpochMilli(now + 121000)), "issued_in_future"},
                {"issued_at", "2999-01-01T00:00:00Z", "invalid_validity_window"}, {"expires_at", null, "malformed_timestamp"},
                {"expires_at", CommandJournal.TIME.format(java.time.Instant.ofEpochMilli(now)), "expired_before_apply"},
                {"expected_profile_revision_id", UUID.randomUUID().toString(), "profile_revision_conflict"}, {"expected_profile_revision_id", 3L, "malformed_id"},
                {"measurement_plan", null, "plan_payload_missing"}};
            for (Object[] b : bad) {
                Map<String, Object> l = Json.parseObject(good);
                l.put((String) b[0], b[1]);
                PlanPolicy.Refusal r = PlanPolicy.checkApply(l, now, agent, e.device, null);
                same(b[2], r.reason);
                same(b[2].equals("expired_before_apply") ? "expired" : "rejected", r.state);
            }
            Map<String, Object> skewed = Json.parseObject(good);
            skewed.put("issued_at", CommandJournal.TIME.format(java.time.Instant.ofEpochMilli(now + 119000)));
            same(null, PlanPolicy.checkApply(skewed, now, agent, e.device, null));
            List<Object> many = new ArrayList<Object>();
            for (int i = 0; i < 21; i++) many.add(FakeServer.param("P" + i, null));
            Object[][] plans = {
                {"schema", "v2", "unsupported_plan_schema"}, {"plan_revision_id", UUID.randomUUID().toString(), "plan_revision_mismatch"},
                {"parameters", new ArrayList<Object>(), "plan_parameters_missing"}, {"parameters", many, "too_many_parameters"},
                {"parameters", Arrays.asList(FakeServer.param("P8", null), FakeServer.param("P8", 1L)), "duplicate_parameter"},
                {"parameters", Arrays.asList(FakeServer.param("P8", 0L)), "invalid_rate"}, {"parameters", Arrays.asList(FakeServer.param("P8", 10.1)), "invalid_rate"},
                {"parameters", Arrays.asList(FakeServer.param("P8", "5")), "invalid_rate"}, {"parameters", Arrays.asList(FakeServer.param("P\n8", null)), "malformed_parameter"},
                {"parameters", Arrays.asList((Object) "P8"), "malformed_parameter"},
                {"parameters", Arrays.asList(Json.obj("parameter_id", "gnss.speed", "name", "s", "unit", "m/s", "sensor_kind", "gnss", "rate_hz", null)), "unsupported_sensor_kind"}};
            for (Object[] b : plans) {
                Map<String, Object> l = Json.parseObject(good);
                Json.object(l, "measurement_plan").put((String) b[0], b[1]);
                same(b[2], PlanPolicy.checkApply(l, now, agent, e.device, null).reason);
            }
            many.remove(20);
            Map<String, Object> l20 = Json.parseObject(good);
            Json.object(l20, "measurement_plan").put("parameters", many);
            same(null, PlanPolicy.checkApply(l20, now, agent, e.device, null));
            Map<String, Object> g = Json.parseObject(good);
            same("agent_unreachable", PlanPolicy.checkApply(g, now, null, e.device, null).reason);
            same("agent_binding_mismatch", PlanPolicy.checkApply(g, now, agent, e.vehicle, null).reason);
            same("plan_already_current", PlanPolicy.checkApply(g, now, agent, e.device, Json.str(g, "plan_revision_id")).reason);
        }
    }

    static void happyAndConsecutive() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply(FakeServer.param("P8", null), FakeServer.param("P9", 8.0));
            same(RemotePlanClient.TRACK_MS, e.poll());
            same(1, e.agent.requests.size());
            same(a, e.agent.requests.get(0).get("command_id"));
            same("[{\"id\":\"P8\",\"unit\":\"rpm\"},{\"id\":\"P9\",\"unit\":\"rpm\"}]", Json.write(e.agent.requests.get(0).get("parameters")));
            same(Arrays.asList("received", "applying"), e.server.states(a));
            check(e.server.bodies("claim").get(0).contains("\"applied_plan_revision_id\":null"), "明示null");
            same(RemotePlanClient.TRACK_MS, e.poll());
            e.step(a, "applied"); e.poll();
            same("applied_unverified", e.state(a));
            String profile = e.agent.profile;
            e.step(a, "verified");
            e.poll();
            same("verified", e.state(a));
            Map<String, Object> done = Json.parseObject(e.server.bodies("report").get(3));
            same("measured_rate_hz=5.0; requested_rate_not_met=P9:8.0", done.get("result_reason"));
            same(profile, done.get("observed_profile_revision_id"));
            same("verified", e.last().get("state"));

            // 2件目。適用中の計画を claim に載せ、エージェントが途中を見せずに verified になっても順番どおり報告する
            String b = e.apply();
            e.poll();
            String claim = e.server.bodies("claim").get(e.server.bodies("claim").size() - 1);
            same(e.server.commands.get(a).lease.get("plan_revision_id"), Json.parseObject(claim).get("applied_plan_revision_id"));
            same(e.server.commands.get(b).lease.get("plan_revision_id"), Json.parseObject(claim).get("current_plan_revision_id"));
            e.step(b, "verified"); e.poll();
            same(Arrays.asList("received", "applying", "applied_unverified", "verified"), e.server.states(b));
            same(RemotePlanClient.POLL_MS, e.poll());
            same("no_command", e.client.status().get("last_result"));

            // 利用者が項目を変えたら、同じ計画は「適用中」ではない。run が変わったときも同じ
            check(appliedInClaim(e) != null, "適用中");
            e.agent.userChangedItems(); e.poll();
            same(null, appliedInClaim(e));
            same(2, e.agent.requests.size());
            // 変化のない reconcile は同じ本文
            e.poll(); e.poll();
            List<String> r = e.server.bodies("reconcile");
            same(r.get(r.size() - 2), r.get(r.size() - 1));
        }
    }

    static Object appliedInClaim(Env e) {
        List<String> c = e.server.bodies("claim");
        return Json.parseObject(c.get(c.size() - 1)).get("applied_plan_revision_id");
    }

    static void redeliveredLease() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply();
            e.complete(a);
            List<String> first = e.server.bodies("report");
            e.server.commands.get(a).status = "leased"; // Server が結果を失って再配送した
            e.poll();
            same(1, e.agent.requests.size());
            same("already_handled", e.client.status().get("last_result"));
            e.pass(2001);
            e.server.reports.clear();
            e.poll();
            same("verified", e.state(a));
            List<String> all = e.server.bodies("report");
            same(first, all.subList(4, 8));
            same(1, e.agent.requests.size());
        }
    }

    static void lostClaimResponse() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply();
            e.server.fail("claim", 1, 0, null);
            same(2000L, round(e.poll()));
            same("leased", e.state(a));
            same(0, e.agent.requests.size());
            e.pass(2001);
            e.poll(); // reconcile は action_required だが、同じ lease を受け取り直して1回だけ実行する
            same(1, e.agent.requests.size());
            same("applying", e.state(a));
        }
    }

    static void expired() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply();
            e.shift = 900001;
            e.poll();
            same("expired", e.state(a));
            same(0, e.agent.requests.size());
            e.shift = 0;
            // 受領後、Server へ届く前に期限が過ぎた
            String b = e.apply();
            e.server.fail("report", 1, 503, null);
            e.poll();
            e.pass(900001);
            e.poll();
            same("expired", e.state(b));
            same(0, e.agent.requests.size());
        }
    }

    static void restartReceived() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply();
            e.server.fail("report", 1, 503, null);
            e.poll();
            same("received", e.last().get("state"));
            e.restartApp();
            e.poll();
            same("rejected", e.state(a)); // 依頼前なので何も変えていないと言い切れる
            same("interrupted_before_apply", e.last().get("reason"));
            same(0, e.agent.requests.size());
            String b = e.apply();
            e.poll();
            same("applying", e.state(b)); // 次の計画は人の確認なしで動く
        }
    }

    static void restartApplying() throws Exception {
        try (Env e = new Env()) {
            // エージェントが結果を知っていれば続きから
            String a = e.apply();
            e.poll();
            e.restartApp();
            same(RemotePlanClient.TRACK_MS, e.poll());
            e.step(a, "applied"); e.poll(); e.step(a, "verified"); e.poll();
            same("verified", e.state(a));
            same(1, e.agent.requests.size());
            // 両方が再起動したら結果不明。人が確認するまで次へ進まない
            String b = e.apply();
            e.poll();
            e.agent.restart();
            e.restartApp();
            e.poll();
            same("unknown", e.state(b));
            same("agent_has_no_record", ((Map<?, ?>) e.unknown().get(0)).get("reason"));
            int claims = e.server.bodies("claim").size();
            e.poll();
            same(claims, e.server.bodies("claim").size());
            same(1, Json.list(e.server.reconciled, "local_execution_records").size());
            e.restartApp(); // 再起動しても残る
            same(1, e.unknown().size());
            e.client.acknowledgeUnknown(b);
            same(0, e.unknown().size());
            e.poll();
            same(0, Json.list(e.server.reconciled, "local_execution_records").size());
            e.server.commands.get(b).status = "failed"; // resolve-unknown 相当
            String c = e.apply();
            e.poll();
            same("applying", e.state(c));
            same(3, e.agent.requests.size());
            try { e.client.acknowledgeUnknown(c); check(false, "unknown 以外は確認できない"); } catch (IllegalArgumentException ok) { checks++; }
        }
    }

    static void restartApplied() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply();
            e.poll(); e.step(a, "applied"); e.poll();
            e.restartApp();
            e.step(a, "verified"); e.poll();
            same("verified", e.state(a));
            String b = e.apply();
            e.poll(); e.step(b, "applied"); e.poll();
            e.agent.http.stop(0); // PC再起動直後など、エージェントに届かない
            e.restartApp();
            e.poll();
            same("applied_unverified", e.last().get("state"));
            e.pass(RemotePlanClient.AGENT_LOST_MS);
            e.poll();
            same("unknown", e.state(b));
            same("agent_unreachable", e.last().get("reason"));
        }
    }

    static void restartVerifiedUnreported() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply();
            e.poll(); e.step(a, "applied"); e.poll(); e.step(a, "verified");
            e.server.fail("report", 1, -1, null);
            e.poll();
            same("verified", e.last().get("state"));
            same("applied_unverified", e.state(a));
            same(1, e.client.status().get("pending_reports"));
            e.agent.restart();
            e.restartApp();
            e.poll();
            same("verified", e.state(a));
            List<String> r = e.server.bodies("report");
            same(r.get(r.size() - 2), r.get(r.size() - 1));
            e.poll();
            same(null, appliedInClaim(e)); // 別の run なので適用中とは言わない
            same(1, e.agent.requests.size());
        }
    }

    static void agentRestart() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply();
            e.poll(); e.agent.restart(); e.poll();
            same("unknown", e.state(a));
            same(1, e.agent.requests.size());
        }
    }

    static void agentTrouble() throws Exception {
        try (Env e = new Env()) {
            e.agent.reject = "unknown_parameter";
            String a = e.apply();
            e.poll();
            same(Arrays.asList("received", "applying", "failed"), e.server.states(a));
            same("agent_rejected:unknown_parameter", e.last().get("reason"));
            e.agent.reject = null;
            // 応答だけ失われた適用要求は再送せず、照会で結果を得る
            e.agent.dropApplyResponse = true;
            String b = e.apply();
            e.poll(); e.step(b, "applied"); e.poll(); e.step(b, "verified"); e.poll();
            same("verified", e.state(b));
            same(2, e.agent.requests.size());
            e.agent.dropApplyResponse = false;
            String c = e.apply();
            e.poll(); e.pass(RemotePlanClient.OUTCOME_MS); e.poll();
            same("agent_outcome_timeout", e.last().get("reason"));
            same("unknown", e.state(c));
            e.client.acknowledgeUnknown(c);
            e.server.commands.get(c).status = "failed";
            e.agent.logging = false;
            String d = e.apply();
            e.poll();
            same("rejected", e.state(d));
            same("not_logging", e.last().get("reason"));
        }
    }

    static void reportNetworkLoss() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply();
            e.poll(); e.step(a, "applied");
            e.server.fail("report", 1, 0, null); // 保存されたが応答が届かない
            same(RemotePlanClient.TRACK_MS, e.poll()); // 送信待ちでも適用の追跡は続ける
            int n = e.server.bodies("report").size();
            e.step(a, "verified"); e.poll();
            same(n, e.server.bodies("report").size()); // 待ち時間中は送らない
            same(2, e.client.status().get("pending_reports"));
            String next = e.apply();
            e.pass(2001);
            e.poll();
            same("verified", e.state(a));
            List<String> r = e.server.bodies("report");
            same(r.get(n - 1), r.get(n));
            check(e.server.states(a).equals(Arrays.asList("received", "applying", "applied_unverified", "applied_unverified", "verified")), "順序");
            same("applying", e.state(next));
        }
    }

    static void receivedNotDelivered() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply();
            e.server.fail("report", 2, 503, null);
            same(2000L, round(e.poll()));
            same(0, e.agent.requests.size());
            e.pass(2001);
            same(4000L, round(e.poll()));
            same(0, e.agent.requests.size());
            e.pass(4001);
            e.poll();
            same(1, e.agent.requests.size());
            same("applying", e.state(a));
        }
        // lease を過ぎてから通信が戻った: その間に承認が取り消されていても分からないので適用しない
        for (long late : new long[] {29000, 31000}) try (Env e = new Env()) {
            String a = e.apply();
            e.server.fail("report", 1, 503, null);
            e.poll();
            e.pass(late);
            e.poll();
            same(late < 30000 ? 1 : 0, e.agent.requests.size());
            same(late < 30000 ? "applying" : "rejected", e.state(a));
            if (late > 30000) same("lease_expired_before_apply", e.last().get("reason"));
        }
        // PCの時計だけが変わっても lease の判定は変わらない
        try (Env e = new Env()) {
            String a = e.apply();
            e.server.fail("report", 1, 503, null);
            e.poll();
            e.monoShift += 31000;
            e.poll();
            same("rejected", e.state(a));
            same(0, e.agent.requests.size());
        }
    }

    static void stateConflict() throws Exception {
        try (Env e = new Env()) {
            // 取消済み（受領報告が409）なら実行しない
            String a = e.apply();
            e.server.fail("report", 1, 503, null);
            e.poll();
            e.server.commands.get(a).status = "cancelled";
            e.pass(2001); e.poll();
            same(0, e.agent.requests.size());
            same("server_refused_command", e.last().get("reason"));
            same(0, e.client.status().get("pending_reports"));
            // 適用中に人が終結したら、結果は端末に残し、次へ進む
            String b = e.apply();
            e.poll();
            e.server.commands.get(b).status = "failed";
            e.step(b, "applied"); e.poll(); e.step(b, "verified"); e.poll();
            same("failed", e.state(b));
            same("verified", e.last().get("state"));
            same(0, e.client.status().get("pending_reports"));
            String c = e.apply();
            e.poll();
            same("applying", e.state(c));
        }
    }

    static void unknownProfile() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply();
            e.poll();
            e.agent.step(a, "applied", null); // 登録確認後だが Server はまだ知らない
            e.poll();
            same("report:http_422:UNKNOWN_PROFILE_REVISION", e.client.status().get("last_result"));
            e.server.profiles.add(e.agent.profile);
            e.agent.step(a, "verified", null);
            e.pass(2001); e.poll();
            same("verified", e.state(a));
        }
    }

    static void profileGate() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply();
            e.registered = false;
            e.poll(); e.step(a, "applied"); e.poll(); e.step(a, "verified");
            same(RemotePlanClient.TRACK_MS, e.poll());
            same(2, e.server.states(a).size());
            int claims = e.server.bodies("claim").size();
            e.pass(61000);
            same(RemotePlanClient.POLL_MS, e.poll());
            same(claims, e.server.bodies("claim").size());
            e.registered = true;
            e.server.profiles.add(e.agent.profile);
            e.poll();
            same("verified", e.state(a));
        }
        try (Env e = new Env()) { // 登録されないまま終わったら、適用中のまま放置せず結果不明にする
            String a = e.apply();
            e.registered = false;
            e.poll(); e.agent.step(a, "applied", null); e.poll(); e.agent.step(a, "verified", null); e.poll();
            for (int i = 0; i < 20 && !"unknown".equals(e.state(a)); i++) { e.pass(605000); e.poll(); }
            same("unknown", e.state(a));
            same("profile_not_registered", e.last().get("reason"));
            same(0L, ((Number) e.client.status().get("pending_reports")).longValue());
            same(1, e.unknown().size());
            same(1, e.agent.requests.size());
        }
        for (String end : new String[] {"failed", "unknown"}) try (Env e = new Env()) { // 後に控えた結果は、証拠の報告を取り下げても届く
            String a = e.apply();
            e.registered = false;
            e.poll(); e.agent.step(a, "applied", null); e.poll(); e.agent.step(a, end, "rate_too_low"); e.poll();
            for (int i = 0; i < 20 && ((Number) e.client.status().get("pending_reports")).intValue() > 0; i++) { e.pass(605000); e.poll(); }
            same(end, e.server.commands.get(a).status);
            same(end, e.state(a));
            same(0L, ((Number) e.client.status().get("pending_reports")).longValue());
        }
    }

    static void superseded() throws Exception {
        try (Env e = new Env()) {
            // 適用中に別の計画が承認された: 今の結果を報告し終えてから次を受け取る
            String a = e.apply();
            e.poll();
            String b = e.apply();
            e.step(a, "applied"); e.poll();
            same("queued", e.state(b));
            e.step(a, "verified"); e.poll();
            same("verified", e.state(a));
            same("applying", e.state(b));
            same(2, e.agent.requests.size());
            // 失効した計画は配送されない（Server が none を返す）
            e.step(b, "verified"); e.poll();
            String c = e.apply();
            e.server.commands.get(c).status = "cancelled";
            e.poll();
            same("no_command", e.client.status().get("last_result"));
            same(2, e.agent.requests.size());
        }
    }

    static void localOverride() throws Exception {
        try (Env e = new Env()) {
            String a = e.apply();
            e.poll(); e.step(a, "applied"); e.poll();
            e.agent.step(a, "failed", "local_override"); e.poll();
            same("failed", e.state(a));
            same("local_override", e.last().get("reason"));
            e.poll();
            same(null, appliedInClaim(e));
            String b = e.apply();
            e.poll(); e.agent.step(b, "failed", "rate_too_low"); e.poll();
            same("rate_too_low;reverted", e.last().get("reason"));
            same(2, e.agent.requests.size());
        }
    }

    static void suspend() throws Exception {
        try (Env e = new Env()) {
            String s = e.server.issue(PlanPolicy.SUSPEND, e.now());
            e.poll();
            same(1, e.suspended);
            same("verified", e.state(s));
            same(0, e.agent.requests.size());
            String a = e.apply();
            int n = e.server.log.size();
            same(RemotePlanClient.POLL_MS, e.poll());
            same(n, e.server.log.size());
            same("queued", e.state(a));
            e.enabled = true; // 利用者が戻したら再開
            e.poll();
            same("applying", e.state(a));
        }
        for (long skew : new long[] {-3600000, 3600000}) try (Env e = new Env()) { // 時計がずれていても止める要求は通る
            String s = e.server.issue(PlanPolicy.SUSPEND, e.now());
            e.shift = skew;
            e.poll();
            same(1, e.suspended);
            same("verified", e.state(s));
        }
        try (Env e = new Env()) { // 保存できなければ成功と報告しない
            e.persists = false;
            String s = e.server.issue(PlanPolicy.SUSPEND, e.now());
            e.poll();
            same(1, e.suspended);
            same("failed", e.state(s));
            same("suspend_not_persisted", e.last().get("reason"));
        }
        try (Env e = new Env()) {
            String s = e.server.issue("restore_basic_logging", e.now());
            e.poll();
            same("rejected", e.state(s));
            same("unsupported_action", e.last().get("reason"));
        }
    }

    static void disabled() throws Exception {
        try (Env e = new Env()) {
            e.enabled = false;
            String a = e.apply();
            same(RemotePlanClient.POLL_MS, e.poll());
            same(0, e.server.log.size());
            // 受領後・適用前に切られたら適用しない。結果だけ送る
            e.enabled = true;
            e.server.fail("report", 1, 503, null);
            e.poll();
            e.enabled = false;
            e.pass(2001); e.poll();
            same("rejected", e.state(a));
            same("remote_disabled", e.last().get("reason"));
            same(0, e.agent.requests.size());
            same(1, e.server.bodies("claim").size());
        }
    }

    static void backoff() throws Exception {
        try (Env e = new Env()) {
            e.server.fail("claim", 100, 503, null);
            long want = 2000;
            for (int i = 0; i < 7; i++) {
                same(want, round(e.poll()));
                int n = e.server.log.size();
                e.poll(); // 早く呼ばれても送らない
                same(n, e.server.log.size());
                e.pass(want + 1);
                want = Math.min(60000, want * 2);
            }
            e.server.fail("claim", 1, 429, "7");
            same(7000L, round(e.poll()));
            e.pass(7001);
            same(RemotePlanClient.POLL_MS, e.poll());
            e.server.fail("reconcile", 1, 401, null);
            same(60000L, round(e.poll()));
            e.pass(60001);
            e.server.fail("reconcile", 1, 409, null); // 次は新しい revision
            e.poll();
            e.pass(4001); e.poll();
            List<String> r = e.server.bodies("reconcile");
            check(!r.get(r.size() - 1).equals(r.get(r.size() - 2)), "409 の後は新しい revision");
        }
    }

    /** 全操作を通して、同じ command_id の POST /v1/apply は1回だけ */
    static void neverPostsTwice() throws Exception {
        java.util.Random random = new java.util.Random(20261222);
        for (int round = 0; round < 15; round++) {
            try (Env e = new Env()) {
                List<String> ids = new ArrayList<String>();
                for (int i = 0; i < 60; i++) {
                    int op = random.nextInt(9);
                    if (op == 0 && ids.size() < 4) ids.add(e.apply());
                    else if (op == 1) e.restartApp();
                    else if (op == 2) e.agent.restart();
                    else if (op == 3) e.server.fail(new String[] {"claim", "report", "reconcile"}[random.nextInt(3)], 1, new int[] {0, -1, 503}[random.nextInt(3)], null);
                    else if (op == 4) for (String id : new ArrayList<String>(e.agent.applies.keySet())) if ("applying".equals(e.agent.applies.get(id).get("state"))) e.step(id, "applied");
                    if (op == 5) for (String id : new ArrayList<String>(e.agent.applies.keySet())) if ("applied".equals(e.agent.applies.get(id).get("state"))) e.step(id, "verified");
                    if (op == 6) for (Object u : e.unknown()) { String id = (String) ((Map<?, ?>) u).get("id"); e.client.acknowledgeUnknown(id); if ("unknown".equals(e.state(id))) e.server.commands.get(id).status = "failed"; }
                    e.pass(random.nextInt(3) * 2100);
                    e.poll();
                }
                java.util.Set<Object> seen = new java.util.HashSet<Object>();
                for (Map<String, Object> r : e.agent.requests) check(seen.add(r.get("command_id")), "二重適用");
                for (String id : ids) if ("verified".equals(e.state(id))) check(seen.contains(id), "適用していないのに verified");
            }
        }
    }

    /** 残り時間は数ミリ秒減ることがある */
    static long round(long ms) { return (ms + 999) / 1000 * 1000; }
}
