package net.neristal.rrbridge.app;

import net.neristal.rrbridge.common.Json;

import java.io.IOException;
import java.net.ConnectException;
import java.util.Map;

/** エージェントAPI（127.0.0.1）の GET /v1/status の1回分。 */
final class AgentView {
    static final AgentView NONE = new AgentView(false, null);

    /** 何かが応答した（または応答待ちになった）か。false = 接続拒否 = 動いていない */
    final boolean running;
    /** 正しく取得できた本文。できなければ null */
    final Map<String, Object> status;

    private AgentView(boolean running, Map<String, Object> status) { this.running = running; this.status = status; }

    static WireClient client(AppConfig c) throws IOException { return new WireClient("http://127.0.0.1:" + c.agentPort(), c.controlToken(), 3000); }

    static AgentView fetch(WireClient agent) {
        try {
            WireClient.Result r = agent.get("/v1/status");
            return new AgentView(true, r.status == 200 && Json.object(r.body, "recording") != null ? r.body : null);
        } catch (ConnectException refused) { return NONE; }
        catch (IOException e) { return new AgentView(true, null); }
    }

    boolean logging() { return status != null && Boolean.TRUE.equals(status.get("logging")); }

    Object recording(String key) {
        Map<String, Object> r = status == null ? null : Json.object(status, "recording");
        return r == null ? null : r.get(key);
    }
}
