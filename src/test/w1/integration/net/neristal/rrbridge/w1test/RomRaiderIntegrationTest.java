package net.neristal.rrbridge.w1test;

import net.neristal.rrbridge.common.Json;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.*;

/**
 * 本物の RomRaider ロガー（GUI）＋ rrbridge.jar 製品モード ＋ 合成ECU の結合試験。
 * 引数: java実行ファイル RomRaiderのディレクトリ rrbridge.jar fake-ecu.jar 隔離home 作業ディレクトリ（空）
 */
public final class RomRaiderIntegrationTest {
    static final String VEHICLE = "6f58c2f3-b65d-40a1-8e54-f5eff9b02c23", ECU = "2F04785006", TOKEN = "integration-test-control-token";
    static String device = "278065da-9a67-4cd4-9e4a-b01597da56b7";
    static String java;
    static File romraider, agentJar, fakeJar, home, work, data;
    static int api, fake, passed;
    static final List<Process> processes = new ArrayList<Process>();

    /** 合成ECUの既定値（アドレスの下位バイト）から決まる正しい値。取り違え・単位違いはここで見つかる */
    static final Map<String, Double> EXPECTED = new HashMap<String, Double>();
    static {
        String[] k = {"P1|rpm", "P2|\u00b0C", "P2|\u00b0F", "P3|km/h", "P3|mph", "P4|%", "P5|kPa", "P5|psi <g>", "P6|AFR", "P40|g/rev", "S20|On/Off", "S1|On/Off"};
        double[] v = {224, -32, -25.6, 16, 16 * 0.621371192, 21 * 100 / 255.0, -64, -64 * 0.1450377, 21, 1600 / 224.0, 1, 0};
        for (int i = 0; i < k.length; i++) EXPECTED.put(k[i], v[i]);
        for (int i = 10; i < 32; i++) EXPECTED.put("P" + i + "|raw", (double) i);
    }

    public static void main(String[] a) throws Exception {
        java = a[0];
        romraider = new File(a[1]).getAbsoluteFile();
        agentJar = new File(a[2]).getAbsoluteFile();
        fakeJar = new File(a[3]).getAbsoluteFile();
        home = new File(a[4]).getAbsoluteFile();
        work = new File(a[5]).getAbsoluteFile();
        data = new File(work, "data");
        data.mkdirs();
        int code = 0;
        try { run(); System.out.println("PASS " + passed + " checks"); }
        catch (Throwable e) { e.printStackTrace(); code = 1; tail(new File(data, "logs/agent.log")); tail(new File(work, "romraider.log")); }
        finally { for (Process p : processes) p.destroy(); }
        System.exit(code);
    }

    static void run() throws Exception {
        api = freePort();
        fake = freePort();
        write(new File(data, "config.properties"), "agent.port=" + api + "\n");
        final long definitionTime = new File(home, "logger_test.xml").lastModified();
        Process first = start("romraider.log", home, fake, false);

        section("API access");
        check(waitApi() == 401, "no control.token file -> refused");
        write(new File(data, "control.token"), TOKEN + "\n");
        check(raw("GET", "/v1/status", null, null, null, null).code == 401, "missing token refused");
        check(raw("GET", "/v1/status", "wrong-token-wrong-token", null, null, null).code == 401, "wrong token refused");
        check(raw("GET", "/v1/status", TOKEN, null, "http://127.0.0.1:" + api, null).code == 403, "Origin refused");
        check(raw("GET", "/v1/status", TOKEN, "evil.example:" + api, null, null).code == 403, "foreign Host refused");
        check(raw("POST", "/v1/status", TOKEN, null, null, "{}").code == 405, "wrong method refused");
        check(raw("GET", "/nothing", TOKEN, null, null, null).code == 404, "unknown path");
        waitStatus("ready", new Cond() { public boolean ok(Map<String, Object> s) { return Boolean.TRUE.equals(s.get("ready")); } });
        check("synthetic".equals(status().get("source_kind")), "source is synthetic");
        check("not_started".equals(status().get("logger_state")), "logger_state not_started");

        section("binding and ECU allow list");
        fake("/logging?on=true");
        waitState("blocked", "no_binding");
        waitLogging();
        check("no_binding".equals(apply(plan("P1", "rpm")).body.get("reason")), "apply without binding rejected");
        bind(device, "AAAAAAAAAA");
        waitState("blocked", "ecu_mismatch");
        check(journals(device).isEmpty(), "nothing recorded for a foreign ECU");
        bind(device, ECU.toLowerCase(Locale.ROOT));
        waitState("recording", null);
        waitObservations(5);
        String run1 = rec("run_id");
        bind(device, ECU + ",1111111111");
        Thread.sleep(1200);
        check(run1.equals(rec("run_id")), "changing only ecu_ids keeps the run");
        List<String[]> rows = journal(device, run1);
        check(Arrays.asList(rows.get(0)).subList(0, 5).equals(Arrays.asList("H", "1", run1, device, VEHICLE)) && rows.get(0)[7].equals("synthetic") && rows.get(0)[8].equals(ECU), "H row");
        check(tree("P1|rpm", "P3|km/h").equals(segments(rows).get(0)), "initial set is the user's selection");

        section("catalog");
        Reply c = raw("GET", "/v1/catalog", TOKEN, null, null, null);
        check(c.code == 200 && ECU.equals(c.body.get("ecu_id")) && Boolean.TRUE.equals(c.body.get("ecu_initialized")), "catalog header");
        check(String.valueOf(c.body.get("definition_fingerprint")).matches("sha256:[0-9a-f]{64}"), "definition fingerprint");
        Map<String, Object> p5 = find(Json.list(c.body, "parameters"), "P5");
        check("Boost \"Rel\"".equals(p5.get("name")) && Arrays.asList("kPa", "psi <g>").equals(p5.get("units")) && "parameter".equals(p5.get("type")), "catalog item");
        check("switch".equals(find(Json.list(c.body, "parameters"), "S1").get("type")), "catalog switch");

        section("user changes units and items at random moments");
        fake("/ecu?delay=7");
        Random random = new Random(20261222);
        String[] units = {"/unit?id=P3&unit=mph", "/unit?id=P3&unit=km/h", "/unit?id=P2&unit=" + enc("\u00b0F"), "/unit?id=P2&unit=" + enc("\u00b0C"), "/unit?id=P5&unit=" + enc("psi <g>"), "/unit?id=P5&unit=kPa"};
        String[] items = {"P2", "P4", "P5", "P10", "P11", "P12", "S20", "S1", "P40"};
        for (int i = 0; i < 150; i++) {
            if (random.nextInt(3) == 0) fake(units[random.nextInt(units.length)]);
            else fake("/select?id=" + items[random.nextInt(items.length)] + "&on=" + random.nextBoolean() + (random.nextInt(4) == 0 ? "&tab=graphTab" : ""));
            Thread.sleep(random.nextInt(4) == 0 ? 250 : random.nextInt(40));
        }
        waitObservations(5);
        check(run1.equals(rec("run_id")), "item changes keep the run");
        check(segments(journal(device, run1)).size() > 5, "each new set opens a segment (" + segments(journal(device, run1)).size() + ")");
        check(events(journal(device, run1), "gap", "profile_transition") > 5, "transitions are recorded as gaps");

        section("whole profile switches never record a partial set");
        TreeSet<String> setA = tree("P1|rpm", "P2|\u00b0F", "P3|mph", "P10|raw", "P12|raw", "P14|raw"), setB = tree("P1|rpm", "P2|\u00b0C", "P11|raw", "P13|raw", "P15|raw", "S1|On/Off");
        File fa = profile("a.xml", setA), fb = profile("b.xml", setB);
        fake("/profile?path=" + enc(fa.getPath()));
        fake("/logging?on=false");
        waitState("idle", null);
        fake("/logging?on=true");
        waitObservations(5);
        String run2 = rec("run_id");
        check(!run2.equals(run1), "stop/start makes a new run");
        check("logging_stop".equals(lastEvent(device, run1).get("event_type")), "stopped run is closed");
        for (int i = 0; i < 30; i++) {
            fake("/profile?path=" + enc((i % 2 == 0 ? fb : fa).getPath()));
            Thread.sleep(random.nextInt(400));
        }
        waitObservations(5);
        for (TreeSet<String> s : segments(journal(device, run2))) check(s.equals(setA) || s.equals(setB), "only complete sets: " + s);
        check(segments(journal(device, run2)).size() > 3, "several switches were recorded");
        fake("/ecu?delay=40");

        section("ECU silence and recovery");
        waitObservations(5);
        String segment = rec("segment_id");
        fake("/ecu?mode=silent");
        waitStatus("link error state", new Cond() { public boolean ok(Map<String, Object> s) { return "error".equals(s.get("logger_state")); } });
        Thread.sleep(500);
        long quiet = observations(run2);
        Thread.sleep(1500);
        check(observations(run2) == quiet, "no observation is invented while the ECU is silent");
        check(((Number) status().get("link_error_count")).longValue() > 0, "errors are counted");
        fake("/ecu?mode=normal");
        waitObservations(5);
        check(run2.equals(rec("run_id")) && segment.equals(rec("segment_id")), "reconnection keeps run and segment");

        section("a corrupted frame is not a new observation");
        long badBefore = dropped(run2, "bad_frame"), errorsBefore = ((Number) status().get("link_error_count")).longValue();
        fake("/ecu?bad=3");
        waitStatus("bad frames counted", new Cond() { public boolean ok(Map<String, Object> s) { return ((Number) s.get("link_error_count")).longValue() >= errorsBefore + 3; } });
        waitObservations(5);
        check(dropped(run2, "bad_frame") == badBefore + 3, "each response rebuilt from the previous frame is dropped and counted");
        check(run2.equals(rec("run_id")) && segment.equals(rec("segment_id")), "the run and segment continue");

        section("definition file replaced while RomRaider is open");
        File definition = new File(home, "logger_test.xml");
        byte[] original = Files.readAllBytes(definition.toPath());
        Files.write(definition.toPath(), " ".getBytes("UTF-8"), StandardOpenOption.APPEND);
        for (int i = 0; i < 40 && raw("GET", "/v1/catalog", TOKEN, null, null, null).code == 200; i++) Thread.sleep(250);
        check(raw("GET", "/v1/catalog", TOKEN, null, null, null).code == 503, "a changed file is not presented as the loaded definition");
        Files.write(definition.toPath(), original);
        definition.setLastModified(definitionTime);
        for (int i = 0; i < 40 && raw("GET", "/v1/catalog", TOKEN, null, null, null).code != 200; i++) Thread.sleep(250);
        check(raw("GET", "/v1/catalog", TOKEN, null, null, null).code == 200, "restored file is recognised");
        waitObservations(5);

        section("apply: refusals");
        check("unknown_parameter".equals(apply(plan("P1", "rpm", "NOPE", "x")).body.get("reason")), "unknown item");
        check("unknown_unit".equals(apply(plan("P1", "km/h")).body.get("reason")), "unknown unit");
        String[] many = new String[42];
        for (int i = 0; i < 21; i++) { many[i * 2] = "P" + (10 + i); many[i * 2 + 1] = "raw"; }
        check("too_many_parameters".equals(apply(plan(many)).body.get("reason")), "21 items");
        check("expired".equals(raw("POST", "/v1/apply", TOKEN, null, null, applyBody(uuid(), plan("P1", "rpm"), "2020-01-01T00:00:00Z")).body.get("reason")), "expired plan");
        check(raw("POST", "/v1/apply", TOKEN, null, null, "{\"command_id\":1}").code == 400, "malformed body");
        check(raw("POST", "/v1/apply", TOKEN, null, null, spaces(66000)).code == 413, "64KiB limit");
        check(raw("GET", "/v1/apply/" + uuid(), TOKEN, null, null, null).code == 404, "unknown command");
        check(raw("POST", "/v1/selftest", TOKEN, null, null, "{\"count\":5,\"hz\":10}").code == 409, "selftest refused while logging");

        section("apply: success while CSV is on");
        check("true".equals(fake("/csv?on=true")), "csv on");
        Thread.sleep(1100); // CSV のファイル名は秒単位
        Map<String, String> good = plan("P1", "rpm", "P2", "\u00b0F", "P5", "psi <g>", "S20", "On/Off");
        String id = uuid();
        Reply accepted = raw("POST", "/v1/apply", TOKEN, null, null, applyBody(id, good, null));
        check(accepted.code == 202 && "accepted".equals(accepted.body.get("result")), "accepted " + accepted.body);
        check("busy".equals(apply(plan("P1", "rpm")).body.get("reason")), "second plan is busy");
        check(Boolean.TRUE.equals(status().get("remote_apply_in_progress")), "progress flag");
        Map<String, Object> r = waitCommand(id, "applied");
        check(r.get("first_observation_at") != null && r.get("segment_id") != null && r.get("profile_revision_id") != null, "applied has evidence " + r);
        check(units(good).equals(set(journal(device, run2), (String) r.get("profile_revision_id"))), "applied profile revision is exactly the plan");
        r = waitCommand(id, "verified");
        check(((Number) r.get("rate_hz")).doubleValue() >= 2 && Boolean.FALSE.equals(r.get("reverted")), "verified " + r);
        Reply again = raw("POST", "/v1/apply", TOKEN, null, null, applyBody(id, plan("P1", "rpm"), null));
        check(again.code == 200 && "duplicate".equals(again.body.get("result")), "same command_id is not executed again");
        check(units(good).equals(selected()), "selection is the plan");
        fake("/csv?on=false");
        File[] csv = new File(home, "csv").listFiles();
        check(csv != null && csv.length == 2, "csv was split and restarted: " + Arrays.toString(csv));
        for (File f : csv) check(new String(Files.readAllBytes(f.toPath()), StandardCharsets.ISO_8859_1).split("Time", -1).length == 2, "one header per csv");

        section("apply: no observation -> revert");
        fake("/ecu?mode=silent");
        id = accept(plan("P10", "raw"));
        r = waitCommand(id, "failed");
        check("no_observation".equals(r.get("reason")) && Boolean.TRUE.equals(r.get("reverted")), "reverted " + r);
        check(units(good).equals(selected()), "previous selection restored");
        fake("/ecu?mode=normal");
        waitObservations(5);

        section("apply: slow -> revert (graph selection restored too)");
        fake("/select?id=P4&on=true&tab=graphTab");
        waitObservations(5);
        fake("/ecu?delay=700");
        id = accept(plan("P11", "raw", "P12", "raw"));
        r = waitCommand(id, "failed");
        check("rate_too_low".equals(r.get("reason")) && Boolean.TRUE.equals(r.get("reverted")) && ((Number) r.get("rate_hz")).doubleValue() < 2, "reverted " + r);
        TreeSet<String> before = units(good);
        before.add("P4|%");
        check(before.equals(selected()), "previous selection restored " + selected());
        fake("/ecu?delay=40");
        waitObservations(3);

        section("apply: local override");
        id = accept(plan("P1", "rpm", "P3", "km/h"));
        waitCommand(id, "applied");
        fake("/unit?id=P3&unit=mph");
        r = waitCommand(id, "failed");
        check("local_override".equals(r.get("reason")) && Boolean.FALSE.equals(r.get("reverted")), "user change wins " + r);
        check(tree("P1|rpm", "P3|mph").equals(selected()), "user selection kept");
        waitObservations(3);
        id = accept(plan("P1", "rpm", "P4", "%"));
        waitCommand(id, "applied");
        String runBefore = rec("run_id");
        fake("/ecu?id=1111111111&mode=silent");
        Thread.sleep(500);
        fake("/ecu?mode=normal");
        r = waitCommand(id, "failed");
        check("local_override".equals(r.get("reason")) && Boolean.FALSE.equals(r.get("reverted")), "another ECU ends the apply " + r);
        fake("/profile?path=" + enc(fa.getPath()));
        waitStatus("run for the other ECU", new Cond() { public boolean ok(Map<String, Object> s) { return "1111111111".equals(s.get("ecu_id")) && "recording".equals(Json.object(s, "recording").get("state")); } });
        waitObservations(3);
        check(!runBefore.equals(rec("run_id")) && journal(device, rec("run_id")).get(0)[8].equals("1111111111"), "another ECU makes a new run");
        id = accept(plan("P1", "rpm", "P4", "%"));
        waitCommand(id, "applied");
        fake("/logging?on=false");
        r = waitCommand(id, "failed");
        check("local_override".equals(r.get("reason")), "stopping wins " + r);
        check("not_logging".equals(apply(plan("P1", "rpm")).body.get("reason")), "apply while stopped");
        check("stopped".equals(status().get("logger_state")), "logger_state stopped");

        section("selftest");
        Reply st = raw("POST", "/v1/selftest", TOKEN, null, null, "{\"count\":20,\"hz\":20}");
        check(st.code == 202, "selftest accepted");
        waitState("idle", null);
        Thread.sleep(500);
        List<String[]> self = journal(device, (String) st.body.get("run_id"));
        check(self.get(0)[7].equals("synthetic") && self.get(0)[8].equals("-") && observationRows(self).size() == 20, "selftest run");

        section("non-finite values");
        fake("/profile?path=" + enc(profile("c.xml", tree("P1|rpm", "P6|AFR")).getPath()));
        fake("/logging?on=true");
        waitObservations(3);
        fake("/raw?address=70&value=0"); // 1470/0 → RomRaider は 0.0 を返す
        Thread.sleep(1500);
        List<String[]> nan = journal(device, rec("run_id"));
        List<Map<String, Object>> obs = observationRows(nan);
        check(Json.list(obs.get(obs.size() - 1), "values").size() == 1, "non-finite value is omitted, others stay");
        check(events(nan, "event", "value_unavailable") == 1, "omission is reported once");
        fake("/select?id=P1&on=false");
        Thread.sleep(1500);
        long n = observations(rec("run_id"));
        Thread.sleep(700);
        check(observations(rec("run_id")) == n, "no empty observation");
        fake("/raw?address=70&value=70");
        waitObservations(3);
        check(events(journal(device, rec("run_id")), "gap", "no_finite_value") == 1, "fully missing samples are counted in a gap");

        section("journal write failure is retained and retried");
        String wrun = rec("run_id");
        File dir = new File(data, "bindings/" + device + "/journal"), moved = new File(data, "bindings/" + device + "/journal.moved");
        rename(dir, moved);
        waitState("blocked", "write_error");
        Thread.sleep(1000);
        check(((Number) recording().get("queue")).longValue() > 3, "samples are held in the queue");
        Files.write(new File(moved, wrun + ".rlp").toPath(), "R\ttorn".getBytes("UTF-8"), StandardOpenOption.APPEND);
        rename(moved, dir);
        waitState("recording", null);
        waitObservations(3);
        check(recording().get("last_error") != null && ((Number) recording().get("drop_count")).longValue() == 0, "error is reported, nothing dropped");
        check(wrun.equals(rec("run_id")), "same run continues");

        section("second RomRaider on the same data directory");
        int api1 = api, fake2 = freePort();
        File home2 = new File(work, "home2");
        copy(home, home2);
        api = freePort();
        write(new File(data, "config.properties"), "agent.port=" + api + "\n");
        Process second = start("romraider2.log", home2, fake2, true);
        waitApi();
        waitState("blocked", "writer_locked");
        waitStatus("ready", new Cond() { public boolean ok(Map<String, Object> s) { return Boolean.TRUE.equals(s.get("ready")); } });
        int count = journals(device).size();
        fake("/logging?on=true", fake2);
        waitLogging();
        Thread.sleep(1500);
        check("writer_locked".equals(rec("reason")) && journals(device).size() == count, "second instance records nothing");
        fake("/exit", fake2);
        check(second.waitFor() == 0, "second instance exits");
        api = api1;
        waitObservations(3);

        section("new binding");
        String old = rec("run_id"), oldDevice = device;
        device = "11111111-2222-4333-8444-555555555555";
        bind(device, "");
        waitStatus("new device", new Cond() { public boolean ok(Map<String, Object> s) { return device.equals(Json.object(s, "recording").get("device_id")) && "recording".equals(Json.object(s, "recording").get("state")); } });
        waitObservations(3);
        check(!old.equals(rec("run_id")) && journal(device, rec("run_id")).get(0)[3].equals(device), "new device records to its own directory");
        check("binding_changed".equals(Json.object(lastEvent(oldDevice, old), "data").get("reason")), "old run closed");

        section("exit");
        String lastRun = rec("run_id");
        fake("/exit");
        check(first.waitFor() == 0, "RomRaider exits normally");
        check("logging_stop".equals(lastEvent(device, lastRun).get("event_type")), "last run is closed on exit");

        section("every journal");
        long total = 0;
        for (String d : new String[]{oldDevice, device})
            for (String run : journals(d)) total += validate(d, journal(d, run), new File(data, "bindings/" + d + "/journal/" + run + ".rlp"));
        System.out.println("validated " + total + " observations in " + (journals(oldDevice).size() + journals(device).size()) + " runs");
        check(total > 500, "enough observations");
        String log = new String(Files.readAllBytes(new File(data, "logs/agent.log").toPath()), StandardCharsets.UTF_8);
        check(!log.contains(TOKEN), "token is not logged");
        check(!new File(data, "inbox").exists() && !new File(home, "Documents").exists(), "PoC lane was not started");
    }

    static long dropped(String run, String type) throws Exception {
        long n = 0;
        for (String[] r : journal(device, run))
            if (r[0].equals("R") && r[2].equals("gap")) {
                Map<String, Object> b = Json.parseObject(r[8]);
                if (type.equals(b.get("event_type"))) n += Json.integer(Json.object(b, "data"), "dropped_samples");
            }
        return n;
    }

    // ---------- 原本の検査 ----------
    static final Set<String> OBSERVATION = tree("kind", "record_id", "segment_id", "sequence", "captured_at", "source_kind", "profile_revision_id", "values");
    static final Set<String> EVENT = tree("kind", "record_id", "captured_at", "source_kind", "event_type", "data");
    static final Set<String> PROFILE = tree("protocol_version", "device_id", "vehicle_id", "profile_revision_id", "logger_definition_fingerprint", "parameters");

    static long validate(String dev, List<String[]> rows, File f) throws Exception {
        byte[] b = Files.readAllBytes(f.toPath());
        must(b[b.length - 1] == '\n', "complete tail " + f);
        must(rows.get(0)[0].equals("H") && rows.get(0).length == 9, "header first");
        Map<String, Map<String, Object>> profiles = new HashMap<String, Map<String, Object>>();
        Map<String, String> segmentProfile = new HashMap<String, String>();
        Set<String> ids = new HashSet<String>();
        long next = 0;
        for (String[] r : rows.subList(1, rows.size())) {
            if (r[0].equals("P")) {
                Map<String, Object> p = Json.parseObject(r[2]);
                must(p.keySet().equals(PROFILE) && dev.equals(p.get("device_id")) && r[1].equals(p.get("profile_revision_id")), "P row " + r[2]);
                profiles.put(r[1], p);
                continue;
            }
            must(r[0].equals("R") && r.length == 9, "row type");
            Map<String, Object> o = body(r);
            must(ids.add(r[1]) && r[1].equals(o.get("record_id")) && r[2].equals(o.get("kind")) && r[6].equals(o.get("captured_at"))
                    && r[7].equals(o.get("source_kind")) && r[7].equals("synthetic"), "columns match JSON " + r[8]);
            if (!r[2].equals("observation")) {
                Set<String> k = new TreeSet<String>(o.keySet());
                k.remove("segment_id");
                must(k.equals(EVENT) && r[4].equals("-") && r[5].equals("-"), "event keys " + r[8]);
                continue;
            }
            must(o.keySet().equals(OBSERVATION) && r[3].equals(o.get("segment_id")) && r[5].equals(o.get("profile_revision_id")) && r[4].equals(String.valueOf(o.get("sequence"))), "observation keys");
            must(((Long) o.get("sequence")) == next++, "sequence has no hole at " + next);
            String known = segmentProfile.put(r[3], r[5]);
            must(known == null || known.equals(r[5]), "one profile per segment");
            Map<String, String> unit = new HashMap<String, String>();
            for (Object x : Json.list(profiles.get(r[5]), "parameters")) unit.put((String) map(x).get("parameter_id"), (String) map(x).get("unit"));
            for (Object x : Json.list(o, "values")) {
                String pid = (String) map(x).get("parameter_id");
                must(unit.containsKey(pid), "value belongs to the profile");
                if (pid.startsWith("TEST_")) continue;
                double v = ((Number) map(x).get("value")).doubleValue(), e = EXPECTED.get(pid + "|" + unit.get(pid));
                must(Math.abs(v - e) < 1e-6, "mislabelled value: " + pid + " " + unit.get(pid) + " = " + v + ", expected " + e + " in " + r[8]);
            }
            if (!unit.containsKey("P6")) must(Json.list(o, "values").size() == unit.size(), "every item of the set is present");
        }
        return next;
    }

    static List<TreeSet<String>> segments(List<String[]> rows) {
        List<TreeSet<String>> out = new ArrayList<TreeSet<String>>();
        for (String[] r : rows) if (r[0].equals("P")) out.add(set(rows, r[1]));
        return out;
    }

    static TreeSet<String> set(List<String[]> rows, String profile) {
        TreeSet<String> s = new TreeSet<String>();
        for (String[] r : rows) if (r[0].equals("P") && r[1].equals(profile))
            for (Object x : Json.list(Json.parseObject(r[2]), "parameters")) s.add(map(x).get("parameter_id") + "|" + map(x).get("unit"));
        return s;
    }

    static List<Map<String, Object>> observationRows(List<String[]> rows) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (String[] r : rows) if (r[0].equals("R") && r[2].equals("observation")) out.add(body(r));
        return out;
    }

    static int events(List<String[]> rows, String kind, String type) {
        int n = 0;
        for (String[] r : rows) if (r[0].equals("R") && r[2].equals(kind) && type.equals(body(r).get("event_type"))) n++;
        return n;
    }

    static Map<String, Object> lastEvent(String dev, String run) throws IOException {
        List<String[]> rows = journal(dev, run);
        return body(rows.get(rows.size() - 1));
    }

    static Map<String, Object> body(String[] r) { return Json.parseObject(r[8]); }
    static long observations(String run) throws Exception { return observationRows(journal(device, run)).size(); }

    static List<String> journals(String dev) {
        List<String> out = new ArrayList<String>();
        String[] fs = new File(data, "bindings/" + dev + "/journal").list();
        if (fs != null) for (String f : fs) if (f.endsWith(".rlp")) out.add(f.substring(0, f.length() - 4));
        return out;
    }

    static List<String[]> journal(String dev, String run) throws IOException {
        List<String[]> out = new ArrayList<String[]>();
        String s = new String(Files.readAllBytes(new File(data, "bindings/" + dev + "/journal/" + run + ".rlp").toPath()), StandardCharsets.UTF_8);
        for (String line : s.substring(0, s.lastIndexOf('\n') + 1).split("\n")) out.add(line.split("\t", -1));
        return out;
    }

    // ---------- RomRaider と API ----------
    static Process start(String log, File userHome, int control, boolean bypassSingleInstance) throws Exception {
        List<String> c = new ArrayList<String>(Arrays.asList(java, "-Xmx512M", "-Djava.library.path=lib/" + (File.separatorChar == '\\' ? "windows" : "linux") + "/" + bits(), "-Duser.home=" + userHome.getPath(),
                "-Dromlogger.data=" + data.getPath(), "-Dromlogger.source=synthetic", "-javaagent:" + fakeJar.getPath() + "=" + control, "-javaagent:" + agentJar.getPath()));
        if (bypassSingleInstance) c.addAll(Arrays.asList("-cp", new File(romraider, "RomRaider.jar").getPath(), "net.neristal.rrbridge.w1test.FakeEcuAgent", "-logger"));
        else c.addAll(Arrays.asList("-jar", "RomRaider.jar", "-logger"));
        ProcessBuilder b = new ProcessBuilder(c).directory(romraider).redirectErrorStream(true).redirectOutput(new File(work, log));
        b.environment().remove("JAVA_TOOL_OPTIONS");
        b.environment().remove("_JAVA_OPTIONS");
        Process p = b.start();
        processes.add(p);
        return p;
    }

    static String bits() throws Exception {
        Process p = new ProcessBuilder(java, "-XshowSettings:properties", "-version").redirectErrorStream(true).start();
        return new String(readAll(p.getInputStream()), StandardCharsets.ISO_8859_1).contains("sun.arch.data.model = 32") ? "32" : "64";
    }

    static final class Reply { int code; Map<String, Object> body; }

    /** Host・Origin を自由に付けるため HttpURLConnection を使わない */
    static Reply raw(String method, String path, String token, String host, String origin, String body) throws Exception {
        Socket s = new Socket(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), api);
        try {
            s.setSoTimeout(20000);
            byte[] b = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            String h = method + " " + path + " HTTP/1.1\r\nHost: " + (host == null ? "127.0.0.1:" + api : host) + "\r\nConnection: close\r\nContent-Length: " + b.length + "\r\n"
                    + (token == null ? "" : "Authorization: Bearer " + token + "\r\n") + (origin == null ? "" : "Origin: " + origin + "\r\n") + "\r\n";
            s.getOutputStream().write(h.getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().write(b);
            s.getOutputStream().flush();
            String r = new String(readAll(s.getInputStream()), StandardCharsets.UTF_8);
            Reply out = new Reply();
            out.code = Integer.parseInt(r.split(" ", 3)[1]);
            out.body = Json.parseObject(r.substring(r.indexOf("\r\n\r\n") + 4));
            return out;
        } finally { s.close(); }
    }

    static int waitApi() throws Exception {
        long end = System.currentTimeMillis() + 60000;
        while (true) {
            try { return raw("GET", "/v1/status", TOKEN, null, null, null).code; }
            catch (IOException e) { if (System.currentTimeMillis() > end) throw e; Thread.sleep(200); }
        }
    }

    static Map<String, Object> status() throws Exception {
        Reply r = raw("GET", "/v1/status", TOKEN, null, null, null);
        must(r.code == 200, "status " + r.code);
        return r.body;
    }
    static Map<String, Object> recording() throws Exception { return Json.object(status(), "recording"); }
    static String rec(String key) throws Exception { return (String) recording().get(key); }

    static TreeSet<String> selected() throws Exception {
        Thread.sleep(1300); // 選択の写しは1秒ごと
        TreeSet<String> s = new TreeSet<String>();
        for (Object o : Json.list(status(), "selected")) s.add(map(o).get("id") + "|" + map(o).get("unit"));
        return s;
    }

    static String applyBody(String id, Map<String, String> plan, String expires) {
        List<Object> ps = new ArrayList<Object>();
        for (Map.Entry<String, String> e : plan.entrySet()) ps.add(Json.obj("id", e.getKey(), "unit", e.getValue()));
        return Json.write(Json.obj("command_id", id, "plan_revision_id", uuid(), "expires_at", expires == null ? "2099-01-01T00:00:00+09:00" : expires, "parameters", ps));
    }
    static Reply apply(Map<String, String> plan) throws Exception { return raw("POST", "/v1/apply", TOKEN, null, null, applyBody(uuid(), plan, null)); }
    static String accept(Map<String, String> plan) throws Exception {
        String id = uuid();
        Reply r = raw("POST", "/v1/apply", TOKEN, null, null, applyBody(id, plan, null));
        must(r.code == 202, "accepted " + r.body);
        return id;
    }

    static Map<String, Object> waitCommand(String id, String state) throws Exception {
        long end = System.currentTimeMillis() + 40000;
        while (true) {
            Map<String, Object> r = raw("GET", "/v1/apply/" + id, TOKEN, null, null, null).body;
            if (state.equals(r.get("state"))) return r;
            must(System.currentTimeMillis() < end && ("applying".equals(r.get("state")) || "applied".equals(r.get("state"))), "waiting for " + state + ", got " + r);
            Thread.sleep(50);
        }
    }

    interface Cond { boolean ok(Map<String, Object> status); }
    static void waitStatus(String what, Cond c) throws Exception {
        long end = System.currentTimeMillis() + 30000;
        Map<String, Object> s;
        do {
            s = status();
            if (c.ok(s)) { passed++; return; }
            Thread.sleep(100);
        } while (System.currentTimeMillis() < end);
        throw new AssertionError("timeout: " + what + " " + s);
    }
    static void waitState(final String state, final String reason) throws Exception {
        waitStatus(state + "/" + reason, new Cond() { public boolean ok(Map<String, Object> s) {
            Map<String, Object> r = Json.object(s, "recording");
            return state.equals(r.get("state")) && (reason == null ? r.get("reason") == null : reason.equals(r.get("reason")));
        } });
    }
    static void waitLogging() throws Exception {
        waitStatus("logging", new Cond() { public boolean ok(Map<String, Object> s) { return "logging".equals(s.get("logger_state")); } });
    }
    /** 今から n 件以上、原本へ書かれるまで待つ */
    static void waitObservations(int n) throws Exception {
        String run = null;
        long begin = 0, end = System.currentTimeMillis() + 30000;
        while (System.currentTimeMillis() < end) {
            String now = rec("run_id");
            if (now != null && new File(data, "bindings/" + device + "/journal/" + now + ".rlp").isFile()) {
                long c = observations(now);
                if (!now.equals(run)) { run = now; begin = c; }
                if (c >= begin + n) { passed++; return; }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("no new observations: " + status());
    }

    static String fake(String path) throws Exception { return fake(path, fake); }
    static String fake(String path, int port) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        String s = new String(readAll(c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream()), "UTF-8");
        must(c.getResponseCode() == 200, path + " " + s);
        return s;
    }

    // ---------- 補助 ----------
    static void bind(String dev, String ecus) throws IOException {
        File t = new File(data, "binding.properties.tmp");
        write(t, "server=https://example.invalid\ndevice_id=" + dev + "\nvehicle_id=" + VEHICLE + "\nvehicle_name=test\necu_ids=" + ecus + "\n");
        Files.move(t.toPath(), new File(data, "binding.properties").toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    static File profile(String name, Set<String> set) throws IOException {
        StringBuilder p = new StringBuilder(), s = new StringBuilder();
        for (String x : set) {
            String[] kv = x.split("\\|");
            if (kv[0].startsWith("S")) s.append("<switch id=\"").append(kv[0]).append("\" livedata=\"selected\"/>");
            else p.append("<parameter id=\"").append(kv[0]).append("\" livedata=\"selected\" units=\"").append(kv[1]).append("\"/>");
        }
        File f = new File(work, name);
        Files.write(f.toPath(), ("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><profile protocol=\"SSM\"><parameters>" + p + "</parameters><switches>" + s + "</switches></profile>").getBytes(StandardCharsets.ISO_8859_1));
        return f;
    }

    static Map<String, String> plan(String... kv) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }
    static TreeSet<String> units(Map<String, String> plan) {
        TreeSet<String> s = new TreeSet<String>();
        for (Map.Entry<String, String> e : plan.entrySet()) s.add(e.getKey() + "|" + e.getValue());
        return s;
    }
    static TreeSet<String> tree(String... s) { return new TreeSet<String>(Arrays.asList(s)); }

    static void rename(File a, File b) throws Exception {
        for (int i = 0; ; i++) {
            try { Files.move(a.toPath(), b.toPath()); return; }
            catch (IOException busy) { if (i == 100) throw busy; Thread.sleep(20); } // Windows: 書込みと重なると移動できない
        }
    }
    static void copy(File from, File to) throws IOException {
        if (from.isDirectory()) { to.mkdirs(); for (File f : from.listFiles()) copy(f, new File(to, f.getName())); }
        else Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }
    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while (in != null && (n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
    }
    @SuppressWarnings("unchecked") static Map<String, Object> map(Object o) { return (Map<String, Object>) o; }
    static Map<String, Object> find(List<Object> list, String id) { for (Object o : list) if (id.equals(map(o).get("id"))) return map(o); throw new AssertionError("no " + id); }
    static String enc(String s) throws IOException { return URLEncoder.encode(s, "UTF-8"); }
    static String uuid() { return UUID.randomUUID().toString(); }
    static String spaces(int n) { char[] c = new char[n]; Arrays.fill(c, ' '); return new String(c); }
    static int freePort() throws IOException { ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")); try { return s.getLocalPort(); } finally { s.close(); } }
    static void write(File f, String s) throws IOException { Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8)); }
    static void section(String s) { System.out.println("== " + s); }
    static void must(boolean ok, String what) { if (!ok) throw new AssertionError(what); }
    static void check(boolean ok, String what) { must(ok, what); passed++; }
    static void tail(File f) throws Exception {
        if (!f.isFile()) return;
        List<String> l = Files.readAllLines(f.toPath(), StandardCharsets.ISO_8859_1);
        System.out.println("---- " + f.getName());
        for (String s : l.subList(Math.max(0, l.size() - 40), l.size())) System.out.println(s);
    }
}
