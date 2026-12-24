package net.neristal.rrbridge.app;

import net.neristal.rrbridge.common.Json;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** IF-003 状態報告（約10秒ごと）。 */
final class StatusReporter {
    static final long INTERVAL_MS = 10000;
    private static final List<String> LOGGER_STATES = Arrays.asList("not_started", "starting", "logging", "stopped", "error", "unknown");

    private final Binding binding;
    private final Outbox box;
    private final WireClient server;
    private final ServerLink link;
    private int failures;

    StatusReporter(Binding binding, Outbox box, WireClient server, ServerLink link) {
        this.binding = binding;
        this.box = box;
        this.server = server;
        this.link = link;
    }

    long step(AgentView agent) throws Exception {
        if (link.halted() && !link.probe()) return 5000;
        try {
            WireClient.Result r;
            try { r = server.post("/api/agent/v1/status", Json.write(build(agent, box.totals(), System.currentTimeMillis()))); }
            catch (IOException e) { throw link.failure(e); }
            if (r.status != 200 || !"recorded".equals(Json.str(r.body, "status"))) throw link.failure("status", r);
            failures = 0;
            link.ok("status");
            return INTERVAL_MS;
        } catch (ServerLink.Retry r) { return Math.max(INTERVAL_MS, ServerLink.backoffMs(++failures, r.retryAfterSec)); }
    }

    Map<String, Object> build(AgentView agent, Outbox.Totals t, long now) {
        Map<String, Object> s = agent.status, rec = s == null ? null : Json.object(s, "recording");
        String state = s == null ? (agent.running ? "unknown" : "not_started") : Json.str(s, "logger_state");
        boolean mine = rec != null && binding.deviceId.equals(rec.get("device_id")); // 登録し直した直後は前の割当の値が残り得る
        Object hz = !mine ? null : rec.get("recent_hz");
        Long drops = !mine ? null : Json.integer(rec, "drop_count");
        String version = s == null ? null : Json.str(s, "agent_version");
        Map<String, Object> m = Json.obj("protocol_version", 1, "device_id", binding.deviceId, "vehicle_id", binding.vehicleId,
                "reported_at", AppPaths.time(now),
                "agent_version", cut("romlogger-app/" + AppPaths.VERSION + (version == null ? "" : " rrbridge/" + version), 128),
                "logger_state", LOGGER_STATES.contains(state) ? state : "unknown",
                "acquisition", Json.obj("last_observed_at", !mine ? null : Json.str(rec, "last_observed_at"),
                        "recent_hz", hz instanceof Number && ((Number) hz).doubleValue() >= 0 ? hz : null,
                        "drop_count", drops == null || drops < 0 ? 0L : drops),
                "spool", Json.obj("unacked_records", t.unsent, "pending_bytes", t.unsentBytes + Math.max(0, t.waitingBytes) + t.blockedBytes));
        if (rec != null) {
            if (mine)
                for (String k : new String[] {"run_id", "segment_id", "profile_revision_id"}) {
                    String v = Json.str(rec, k);
                    if (v != null && v.matches(AppPaths.UUID_RE)) m.put(k, v);
                }
            String reason = Json.str(rec, "reason");
            Long broken = Json.integer(s, "handler_error_count");
            m.put("ecu_state", cut("recording=" + Json.str(rec, "state") + (Boolean.FALSE.equals(s.get("ready")) ? " ready=false" : "") + (broken != null && broken > 0 ? " processing_errors=" + broken : "") + (reason == null ? "" : " reason=" + reason) + (t.quarantined > 0 ? " quarantined=" + t.quarantined : ""), 256));
            Long errors = Json.integer(s, "link_error_count");
            if (errors != null && errors >= 0) m.put("link_error_count", errors);
        }
        return m;
    }

    private static String cut(String s, int n) { return s.length() <= n ? s : s.substring(0, n); }
}
