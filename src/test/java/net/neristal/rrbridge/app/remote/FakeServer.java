package net.neristal.rrbridge.app.remote;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import net.neristal.rrbridge.common.Json;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;

/** 製品Server（product_v1/commands.py）の IF-005/006 の状態遷移だけを写した模擬 */
final class FakeServer implements HttpHandler {
    static final class Cmd { Map<String, Object> lease; String status = "queued"; }
    private static final Map<String, List<String>> NEXT = new HashMap<String, List<String>>();
    static {
        NEXT.put("leased", Arrays.asList("received", "rejected", "failed", "expired", "cancelled", "unknown"));
        NEXT.put("received", Arrays.asList("applying", "rejected", "failed", "expired", "cancelled", "unknown"));
        NEXT.put("applying", Arrays.asList("applied_unverified", "failed", "unknown"));
        NEXT.put("applied_unverified", Arrays.asList("verified", "failed", "unknown"));
        NEXT.put("unknown", Arrays.asList("received", "applying", "applied_unverified", "verified", "failed", "rejected", "cancelled"));
    }

    final HttpServer http;
    final Map<String, Cmd> commands = new LinkedHashMap<String, Cmd>();
    final Map<String, String> reports = new HashMap<String, String>();
    final Set<String> profiles = new HashSet<String>();
    /** 受けた要求（種別 本文）。順番どおり */
    final List<String> log = new ArrayList<String>();
    /** 次の n 回を失敗させる: 種別 → [status, retryAfter]。status 0 は処理後に応答だけ切る、-1 は処理せず切る */
    final Map<String, Object[]> fault = new HashMap<String, Object[]>();
    String expectedPlan, revision, last;
    Map<String, Object> reconciled;

    FakeServer() throws IOException {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.setExecutor(Executors.newCachedThreadPool());
        http.createContext("/", this);
        http.start();
    }

    String url() { return "http://127.0.0.1:" + http.getAddress().getPort(); }
    synchronized void fail(String kind, int times, int status, String retryAfter) { fault.put(kind, new Object[] {times, status, retryAfter}); }

    synchronized String issue(String action, long nowMs, Object... parameters) {
        String id = UUID.randomUUID().toString(), plan = UUID.randomUUID().toString();
        Cmd c = new Cmd();
        c.lease = Json.obj("command_id", id, "action", action, "task_id", UUID.randomUUID().toString(), "plan_revision_id", plan,
                "approval_scope_id", UUID.randomUUID().toString(), "issued_at", Instant.ofEpochMilli(nowMs - 10).toString().replace("Z", "+00:00"),
                "expires_at", Instant.ofEpochMilli(nowMs + 900000).toString(), "expected_profile_revision_id", null, "lease_until", Instant.ofEpochMilli(nowMs + 30000).toString());
        if (action.equals(PlanPolicy.APPLY)) c.lease.put("measurement_plan", Json.obj("schema", PlanPolicy.SCHEMA, "plan_revision_id", plan, "content_hash", "00",
                "purpose", "synthetic", "capability_snapshot_id", UUID.randomUUID().toString(), "parameters", new ArrayList<Object>(Arrays.asList(parameters))));
        commands.put(id, c);
        expectedPlan = plan;
        return id;
    }

    static Map<String, Object> param(String id, Object rate) { return Json.obj("parameter_id", id, "name", "name " + id, "unit", "rpm", "sensor_kind", "ecu", "rate_hz", rate); }

    synchronized List<String> bodies(String kind) {
        List<String> out = new ArrayList<String>();
        for (String l : log) if (l.startsWith(kind + " ")) out.add(l.substring(kind.length() + 1));
        return out;
    }

    synchronized List<String> states(String id) {
        List<String> out = new ArrayList<String>();
        for (String b : bodies("report")) if (id.equals(Json.str(Json.parseObject(b), "command_id"))) out.add(Json.str(Json.parseObject(b), "state"));
        return out;
    }

    @Override public void handle(HttpExchange x) throws IOException {
        String path = x.getRequestURI().getPath(), text = FakeAgent.readAll(x);
        String kind = path.substring(path.lastIndexOf('/') + 1), retry = null;
        Object[] out;
        synchronized (this) {
            log.add(kind + " " + text);
            Object[] f = fault.get(kind);
            if (f != null && (Integer) f[0] == 0) f = null;
            if (f != null) f[0] = (Integer) f[0] - 1;
            if (f != null && (Integer) f[1] == -1) { x.close(); return; }
            Map<String, Object> b = Json.parseObject(text);
            if (f != null && (Integer) f[1] > 0) { out = new Object[] {f[1], error("INJECTED")}; retry = (String) f[2]; }
            else if (kind.equals("reconcile")) out = reconcile(b, text);
            else if (kind.equals("claim")) out = claim(b);
            else out = report(b, text);
            if (f != null && (Integer) f[1] == 0) { x.close(); return; }
        }
        FakeAgent.reply(x, (Integer) out[0], Json.write(out[1]), retry);
    }

    private boolean unresolved() {
        for (Cmd c : commands.values()) if (Arrays.asList("leased", "received", "applying", "applied_unverified", "unknown").contains(c.status)) return true;
        return false;
    }

    private Object[] reconcile(Map<String, Object> b, String text) {
        String rev = Json.str(b, "client_state_revision");
        if (rev.equals(revision) && !text.equals(last)) return new Object[] {409, error("CLIENT_STATE_REVISION_CONFLICT")};
        revision = rev; last = text; reconciled = b;
        String known = Json.str(b, "last_command_id"), status = "aligned", reason = "no_outstanding_execution";
        if (known != null && !commands.containsKey(known)) { status = "unknown"; reason = "last_command_not_known"; }
        else if (unresolved()) { status = "action_required"; reason = "execution_not_confirmed_no_automatic_replay"; }
        else if (!Json.list(b, "local_execution_records").isEmpty()) { status = "action_required"; reason = "local_execution_review_required"; }
        return new Object[] {200, Json.obj("status", status, "server_expected_plan_revision_id", expectedPlan, "reason", reason)};
    }

    private Object[] claim(Map<String, Object> b) {
        if (!b.containsKey("applied_plan_revision_id") || !b.containsKey("current_plan_revision_id")) return new Object[] {422, error("INVALID_REQUEST")};
        Object[] none = {200, Json.obj("status", "none", "command", null)};
        if (!Json.str(b, "client_state_revision").equals(revision) || !Json.list(reconciled, "local_execution_records").isEmpty()) return none;
        for (Cmd c : commands.values()) if (c.status.equals("leased")) return new Object[] {200, Json.obj("status", "leased", "command", c.lease)};
        if (unresolved()) return none;
        for (Cmd c : commands.values()) {
            boolean apply = PlanPolicy.APPLY.equals(c.lease.get("action"));
            Object plan = c.lease.get("plan_revision_id");
            if (!c.status.equals("queued") || (apply ? plan.equals(b.get("applied_plan_revision_id")) : !plan.equals(b.get("current_plan_revision_id")))) continue;
            c.status = "leased";
            return new Object[] {200, Json.obj("status", "leased", "command", c.lease)};
        }
        return none;
    }

    private Object[] report(Map<String, Object> b, String text) {
        String id = Json.str(b, "report_id"), state = Json.str(b, "state"), profile = Json.str(b, "observed_profile_revision_id");
        if (reports.containsKey(id)) return text.equals(reports.get(id)) ? new Object[] {200, Json.obj("status", "already_recorded")} : new Object[] {409, error("REPORT_ID_CONFLICT")};
        Cmd c = commands.get(Json.str(b, "command_id"));
        if (c == null) return new Object[] {404, error("COMMAND_NOT_FOUND")};
        if (!state.equals(c.status) && !(NEXT.containsKey(c.status) && NEXT.get(c.status).contains(state))) return new Object[] {409, error("COMMAND_STATE_CONFLICT")};
        if (PlanPolicy.APPLY.equals(c.lease.get("action")) && (state.equals("applied_unverified") || state.equals("verified"))) {
            if (profile == null) return new Object[] {422, error("OBSERVED_PROFILE_REQUIRED")};
            if (!profiles.contains(profile)) return new Object[] {422, error("UNKNOWN_PROFILE_REVISION")};
        }
        reports.put(id, text);
        c.status = state;
        return new Object[] {200, Json.obj("status", "recorded")};
    }

    private static Object error(String code) { return Json.obj("request_id", "x", "error", Json.obj("code", code, "message", "synthetic", "retryable", false)); }
}
