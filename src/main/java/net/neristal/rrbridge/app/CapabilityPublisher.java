package net.neristal.rrbridge.app;

import net.neristal.rrbridge.common.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** IF-004 能力情報。内容が変わったときだけ、最大で1分に1回。本文は送信前に保存し、再送は同じID・同じ本文。 */
final class CapabilityPublisher {
    static final long INTERVAL_MS = 60000;
    private static final int MAX_PARAMETERS = 1000; // Server の上限

    private final Binding binding;
    private final Outbox box;
    private final WireClient server, agent;
    private final ServerLink link;
    private int failures;

    CapabilityPublisher(Binding binding, Outbox box, WireClient server, WireClient agent, ServerLink link) {
        this.binding = binding;
        this.box = box;
        this.server = server;
        this.agent = agent;
        this.link = link;
    }

    long step(AgentView view) throws Exception {
        if (link.halted()) return 5000;
        if (box.meta("capability_id") == null && !prepare(view)) return INTERVAL_MS;
        try {
            WireClient.Result r;
            try { r = server.put("/api/agent/v1/capability-snapshots/" + box.meta("capability_id"), box.meta("capability_body")); }
            catch (IOException e) { throw link.failure(e); }
            boolean refused = (r.status == 409 || r.status == 422) && !r.errorCode().isEmpty();
            if (r.status != 200 && r.status != 201 && !refused) throw link.failure("capability", r);
            // 拒否された内容も「送信済み」として扱い、同じ内容を送り続けない（変われば新しいIDで送る）
            box.tx(() -> {
                box.meta("capability_sent", box.meta("capability_hash"));
                box.meta("capability_error", refused ? r.errorCode() : null);
                box.meta("capability_id", null);
                box.meta("capability_body", null);
                return null;
            });
            failures = 0;
            link.ok("capability");
            return INTERVAL_MS;
        } catch (ServerLink.Retry r) { return Math.max(INTERVAL_MS, ServerLink.backoffMs(++failures, r.retryAfterSec)); }
    }

    /** 変化があれば送る本文を保存して true */
    private boolean prepare(AgentView view) throws Exception {
        if (view.status == null) return false;
        WireClient.Result r;
        try { r = agent.get("/v1/catalog"); } catch (IOException e) { return false; }
        if (r.status != 200) return false;
        String fingerprint = Json.str(r.body, "definition_fingerprint"), version = Json.str(r.body, "logger_version"), ecu = Json.str(r.body, "ecu_id");
        List<Object> list = Json.list(r.body, "parameters");
        if (fingerprint == null || fingerprint.isEmpty() || fingerprint.length() > 256 || version == null || version.isEmpty() || list == null || list.isEmpty()) return false;
        boolean initialized = Boolean.TRUE.equals(r.body.get("ecu_initialized"));
        // ECU応答前の一覧は絞り込み前。起動のたびに往復させないため、一度も送っていないときだけ送る
        if (!initialized && box.meta("capability_sent") != null) return false;

        Set<String> verified = new HashSet<String>(ecu == null ? new ArrayList<String>() : box.column("SELECT parameter_id FROM verified WHERE ecu_id=?", ecu));
        List<Object> first = new ArrayList<Object>(), rest = new ArrayList<Object>();
        Set<String> ids = new HashSet<String>();
        for (Object o : list) {
            if (!(o instanceof Map)) continue;
            Map<?, ?> p = (Map<?, ?>) o;
            String id = p.get("id") instanceof String ? (String) p.get("id") : "", unit = p.get("unit") instanceof String ? (String) p.get("unit") : "";
            String name = p.get("name") instanceof String && !((String) p.get("name")).isEmpty() ? (String) p.get("name") : id;
            if (id.isEmpty() || id.length() > 120 || unit.length() > 64 || !ids.add(id)) continue;
            boolean seen = verified.contains(id);
            Map<String, Object> m = Json.obj("parameter_id", id, "name", name.length() > 256 ? name.substring(0, 256) : name, "unit", unit,
                    "availability", seen ? "verified_readable" : initialized ? "possibly_supported" : "defined");
            if (seen) m.put("evidence", "このECUの実測記録あり");
            (seen ? first : rest).add(m);
        }
        first.addAll(rest); // 上限を超えるときは実測済みを優先して残す
        if (first.size() > MAX_PARAMETERS) first = new ArrayList<Object>(first.subList(0, MAX_PARAMETERS));
        Map<String, Object> body = Json.obj("protocol_version", 1, "device_id", binding.deviceId, "vehicle_id", binding.vehicleId,
                "logger_version", version.length() > 120 ? version.substring(0, 120) : version, "definition_fingerprint", fingerprint, "parameters", first);
        if (ecu != null && !ecu.isEmpty() && ecu.length() <= 256) body.put("ecu_identity", ecu);
        String hash = JournalImporter.hash(Json.write(body).getBytes(StandardCharsets.UTF_8));
        if (hash.equals(box.meta("capability_sent"))) return false;
        body.put("observed_at", AppPaths.time(System.currentTimeMillis()));
        box.tx(() -> {
            box.meta("capability_hash", hash);
            box.meta("capability_body", Json.write(body));
            box.meta("capability_id", UUID.randomUUID().toString());
            return null;
        });
        return true;
    }
}
