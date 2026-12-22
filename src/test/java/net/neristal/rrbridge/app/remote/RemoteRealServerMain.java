package net.neristal.rrbridge.app.remote;

import net.neristal.rrbridge.app.Binding;
import net.neristal.rrbridge.app.WireClient;
import net.neristal.rrbridge.common.Json;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * tests/w1/remote_real_server.py から起動する端末側。模擬エージェント＋実際の RemotePlanClient＋W1-C の代わりの最小アップローダ。
 * 引数: Server URL、device_id、vehicle_id、作業ディレクトリ。1行目の標準入力が端末トークン、以降は "ack <command_id>" / "enable"。
 */
public final class RemoteRealServerMain {
    static volatile boolean enabled = true;

    public static void main(String[] a) throws Exception {
        final BufferedReader in = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
        final WireClient server = new WireClient(a[0], in.readLine(), 5000);
        final String device = a[1], vehicle = a[2];
        final Set<String> registered = ConcurrentHashMap.newKeySet();
        final FakeAgent agent = new FakeAgent(device);
        agent.autoMs = 1000;
        RemotePlanClient.Gate gate = new RemotePlanClient.Gate() {
            @Override public boolean remoteEnabled() { return enabled; }
            @Override public boolean suspendRemote() { enabled = false; return true; }
            @Override public boolean profileRegistered(String id) { return registered.contains(id); }
        };
        final RemotePlanClient client = new RemotePlanClient(new Binding(a[0], device, vehicle, "synthetic", new File(a[3])), server,
                new WireClient(agent.url(), FakeAgent.TOKEN, 2000), gate, new File(a[3], "commands.db"));
        daemon(new Body() {
            long sequence;
            @Override public void run() throws Exception {
                upload(server, agent, device, vehicle, registered, sequence++);
                Thread.sleep(500);
            }
        });
        daemon(new Body() {
            @Override public void run() throws Exception {
                String line = in.readLine();
                if (line == null) System.exit(0);
                if (line.equals("enable")) enabled = true;
                else client.acknowledgeUnknown(line.substring(4));
            }
        });
        String shown = "";
        int applies = 0;
        while (true) {
            long wait = client.pollOnce();
            synchronized (agent) {
                for (; applies < agent.requests.size(); applies++)
                    say(Json.obj("event", "apply", "command_id", agent.requests.get(applies).get("command_id"),
                            "at_ms", System.currentTimeMillis() - (System.nanoTime() - agent.requestNanos.get(applies)) / 1000000));
            }
            Object now = Json.obj("last_command", client.status().get("last_command"), "pending_reports", client.status().get("pending_reports"),
                    "last_result", client.status().get("last_result"));
            if (!Json.write(now).equals(shown)) say(Json.obj("event", "status", "at_ms", System.currentTimeMillis(), "status", now));
            shown = Json.write(now);
            Thread.sleep(wait);
        }
    }

    /** いまの profile を登録し、計画の全項目を持つ合成観測を1件送る */
    private static void upload(WireClient server, FakeAgent agent, String device, String vehicle, Set<String> registered, long sequence) throws Exception {
        String profile, run;
        List<Object> ps = new ArrayList<Object>(), values = new ArrayList<Object>();
        synchronized (agent) {
            profile = agent.profile;
            run = agent.runId;
            Object items = Json.parse("[{\"id\":\"P8\",\"unit\":\"rpm\"}]");
            for (Map<String, Object> r : agent.requests) {
                Map<String, Object> s = agent.applies.get(Json.str(r, "command_id"));
                if (s != null && profile.equals(s.get("profile_revision_id"))) items = r.get("parameters");
            }
            for (Object o : (List<?>) items) {
                @SuppressWarnings("unchecked") Map<String, Object> p = (Map<String, Object>) o;
                ps.add(Json.obj("parameter_id", p.get("id"), "name", p.get("id"), "unit", p.get("unit")));
                values.add(Json.obj("parameter_id", p.get("id"), "value", 1.0));
            }
        }
        if (!registered.contains(profile)) {
            WireClient.Result r = server.put("/api/agent/v1/profile-revisions/" + profile, Json.write(Json.obj("protocol_version", 1, "device_id", device, "vehicle_id", vehicle,
                    "profile_revision_id", profile, "logger_definition_fingerprint", "synthetic-def", "parameters", ps)));
            if (r.status != 200 && r.status != 201) throw new IllegalStateException("profile " + r.status);
            registered.add(profile);
        }
        WireClient.Result r = server.post("/api/agent/v1/telemetry/batches", Json.write(Json.obj("protocol_version", 1, "batch_id", UUID.randomUUID().toString(), "device_id", device,
                "vehicle_id", vehicle, "run_id", run, "records", java.util.Collections.singletonList(Json.obj("kind", "observation", "record_id", UUID.randomUUID().toString(),
                        "segment_id", UUID.nameUUIDFromBytes(profile.getBytes("UTF-8")).toString(), "sequence", sequence, "captured_at", CommandJournal.TIME.format(Instant.now()),
                        "source_kind", "synthetic", "profile_revision_id", profile, "values", values)))));
        if (r.status != 200) throw new IllegalStateException("telemetry " + r.status);
    }

    interface Body { void run() throws Exception; }

    private static void daemon(final Body b) {
        Thread t = new Thread() {
            @Override public void run() {
                while (true) try { b.run(); } catch (Exception e) {
                    System.err.println("side thread: " + e);
                    try { Thread.sleep(500); } catch (InterruptedException stop) { return; }
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }

    private static synchronized void say(Object o) { System.out.println(Json.write(o)); System.out.flush(); }
}
