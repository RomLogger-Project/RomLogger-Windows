package net.neristal.rrbridge.app.remote;

import net.neristal.rrbridge.common.Json;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Server から受けた要求の端末側検査。状態を持たない。エージェントも実際の項目一覧と独立に照合する。 */
final class PlanPolicy {
    static final String APPLY = "apply_measurement_plan", SUSPEND = "suspend_ai_changes";
    static final String SCHEMA = "romlogger.measurement_plan.v1";
    static final long CLOCK_SKEW_MS = 120000L;
    static final int MAX_PARAMETERS = 20;
    static final double MAX_RATE_HZ = 10.0;

    /** 実行しない理由。state は rejected か expired */
    static final class Refusal {
        final String state, reason;
        Refusal(String state, String reason) { this.state = state; this.reason = reason; }
    }

    private PlanPolicy() {}

    static boolean uuid(String s) { return s != null && s.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"); }

    /** 実行してよければ null。action の許可リスト、ID、有効期間を見る（期限に猶予は付けない） */
    static Refusal checkLease(Map<String, Object> lease, long nowMs) {
        String action = Json.str(lease, "action");
        if (!APPLY.equals(action) && !SUSPEND.equals(action)) return rejected("unsupported_action");
        for (String k : new String[] {"command_id", "task_id", "plan_revision_id", "approval_scope_id"})
            if (!uuid(Json.str(lease, k))) return rejected("malformed_id");
        if (lease.get("expected_profile_revision_id") != null && !uuid(Json.str(lease, "expected_profile_revision_id"))) return rejected("malformed_id");
        // 止めるだけの要求は、PCの時計がずれていても断らない（有効かどうかは Server が配送時に確かめている）
        if (SUSPEND.equals(action)) return null;
        long issued, expires;
        try {
            issued = millis(Json.str(lease, "issued_at"));
            expires = millis(Json.str(lease, "expires_at"));
        } catch (DateTimeParseException e) { return rejected("malformed_timestamp"); }
        if (expires <= issued) return rejected("invalid_validity_window");
        if (issued > nowMs + CLOCK_SKEW_MS) return rejected("issued_in_future");
        return nowMs >= expires ? new Refusal("expired", "expired_before_apply") : null;
    }

    /**
     * 計測計画の適用可否。
     * @param agent GET /v1/status の本文。届かないときは null
     * @param planInEffect いま実際に記録中の計画（無ければ null）
     */
    static Refusal checkApply(Map<String, Object> lease, long nowMs, Map<String, Object> agent, String deviceId, String planInEffect) {
        Refusal base = checkLease(lease, nowMs);
        if (base != null) return base;
        String bad = checkPlan(Json.object(lease, "measurement_plan"), Json.str(lease, "plan_revision_id"));
        if (bad != null) return rejected(bad);
        if (Json.str(lease, "plan_revision_id").equals(planInEffect)) return rejected("plan_already_current");
        if (agent == null) return rejected("agent_unreachable");
        if (!Boolean.TRUE.equals(agent.get("logging"))) return rejected("not_logging");
        Map<String, Object> rec = Json.object(agent, "recording");
        if (rec == null || !"recording".equals(Json.str(rec, "state"))) return rejected("not_recording");
        if (!deviceId.equals(Json.str(rec, "device_id"))) return rejected("agent_binding_mismatch");
        String expected = Json.str(lease, "expected_profile_revision_id");
        return expected != null && !expected.equals(Json.str(rec, "profile_revision_id")) ? rejected("profile_revision_conflict") : null;
    }

    private static String checkPlan(Map<String, Object> plan, String planRevisionId) {
        if (plan == null) return "plan_payload_missing";
        if (!SCHEMA.equals(Json.str(plan, "schema"))) return "unsupported_plan_schema";
        if (!planRevisionId.equals(Json.str(plan, "plan_revision_id"))) return "plan_revision_mismatch";
        List<Object> ps = Json.list(plan, "parameters");
        if (ps == null || ps.isEmpty()) return "plan_parameters_missing";
        if (ps.size() > MAX_PARAMETERS) return "too_many_parameters";
        Set<String> ids = new HashSet<String>();
        for (Object o : ps) {
            if (!(o instanceof Map)) return "malformed_parameter";
            @SuppressWarnings("unchecked") Map<String, Object> p = (Map<String, Object>) o;
            String id = Json.str(p, "parameter_id");
            // unit の上限は profile 登録側の32。超えると登録できず結果を報告できない
            if (!text(id, 1, 120) || !text(Json.str(p, "name"), 1, 256) || !text(Json.str(p, "unit"), 0, 32)) return "malformed_parameter";
            if (!"ecu".equals(Json.str(p, "sensor_kind"))) return "unsupported_sensor_kind";
            if (!ids.add(id)) return "duplicate_parameter";
            Object rate = p.get("rate_hz");
            if (rate != null && !(rate instanceof Number && ((Number) rate).doubleValue() > 0 && ((Number) rate).doubleValue() <= MAX_RATE_HZ)) return "invalid_rate";
        }
        return null;
    }

    /** エージェントへ渡す [{id,unit}]。検査済みの lease にだけ使う */
    static List<Object> agentParameters(Map<String, Object> lease) {
        List<Object> out = new ArrayList<Object>();
        for (Map<String, Object> p : parameters(lease)) out.add(Json.obj("id", p.get("parameter_id"), "unit", p.get("unit")));
        return out;
    }

    /** verified の result_reason。RomRaider は項目別周期を指定できないので、実測値と届かなかった希望値を書く */
    static String rateReason(Map<String, Object> lease, Double measured) {
        if (measured == null) return "measured_rate_hz=unknown";
        StringBuilder b = new StringBuilder("measured_rate_hz=").append(Math.round(measured * 100) / 100.0);
        String sep = "; requested_rate_not_met=";
        for (Map<String, Object> p : parameters(lease)) {
            Number want = (Number) p.get("rate_hz");
            if (want == null || measured >= want.doubleValue()) continue;
            b.append(sep).append(p.get("parameter_id")).append(':').append(want.doubleValue());
            sep = ",";
        }
        return b.length() <= 1024 ? b.toString() : b.substring(0, 1021) + "...";
    }

    static long millis(String rfc3339) {
        return OffsetDateTime.parse(rfc3339 == null ? "" : rfc3339).toInstant().toEpochMilli();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> parameters(Map<String, Object> lease) {
        return (List<Map<String, Object>>) (List<?>) Json.list(Json.object(lease, "measurement_plan"), "parameters");
    }

    private static boolean text(String s, int min, int max) {
        if (s == null || s.codePointCount(0, s.length()) < min || s.codePointCount(0, s.length()) > max) return false;
        for (int i = 0; i < s.length(); i++) if (Character.isISOControl(s.charAt(i))) return false;
        return true;
    }

    private static Refusal rejected(String reason) { return new Refusal("rejected", reason); }
}
