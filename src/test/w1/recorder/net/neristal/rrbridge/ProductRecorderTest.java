package net.neristal.rrbridge;

import net.neristal.rrbridge.common.Json;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** ProductRecorder の境目・書込失敗・単一Writer の試験（RomRaider 不要、合成値のみ）。引数: 空の作業ディレクトリ */
public final class ProductRecorderTest {
    static final String D1 = "278065da-9a67-4cd4-9e4a-b01597da56b7", D2 = "11111111-2222-4333-8444-555555555555", V = "6f58c2f3-b65d-40a1-8e54-f5eff9b02c23";
    static int passed;

    static final class Gui implements ProductRecorder.Gui {
        final List<Runnable> waiting = new ArrayList<Runnable>();
        boolean hold;
        int polls;
        public void afterCurrentEvent(Runnable r) { if (hold) waiting.add(r); else r.run(); }
        public void requestFreshPoll() { polls++; }
        void release() { hold = false; for (Runnable r : waiting) r.run(); waiting.clear(); }
    }

    static final class Box {
        final File data;
        final Gui gui = new Gui();
        final ProductRecorder r;
        long epoch;
        Box(File data) { this.data = data; r = new ProductRecorder(data, "test", "synthetic", gui); r.setFingerprint("sha256:test"); }
        /** 応答時刻は必ず1ms以上進める（実物は数十ms間隔） */
        void sample(double v, String... idUnit) throws Exception { Thread.sleep(2); at(System.currentTimeMillis(), "ECU1", v, idUnit); }
        void at(long t, String ecu, double v, String... idUnit) {
            int n = idUnit.length / 2;
            String[] ids = new String[n], units = new String[n];
            double[] values = new double[n];
            for (int i = 0; i < n; i++) { ids[i] = idUnit[i * 2]; units[i] = idUnit[i * 2 + 1]; values[i] = v; }
            r.sample(t, System.currentTimeMillis(), ecu, ids, ids, units, values, epoch, Collections.<String>emptyList());
        }
        void settle(double v, String... idUnit) throws Exception { for (int i = 0; i < 7; i++) sample(v, idUnit); }
        String run() { return (String) r.status().get("run_id"); }
        List<String[]> rows(String device, String run) throws Exception {
            while (r.flush()) { }
            List<String[]> out = new ArrayList<String[]>();
            for (String l : new String(Files.readAllBytes(file(device, run).toPath()), StandardCharsets.UTF_8).split("\n")) out.add(l.split("\t", -1));
            return out;
        }
        File file(String device, String run) { return new File(data, "bindings/" + device + "/journal/" + run + ".rlp"); }
    }

    public static void main(String[] a) throws Exception {
        File base = new File(a[0]).getAbsoluteFile();
        String[] rpm = {"P1", "rpm"}, kmh = {"P3", "km/h"}, mph = {"P3", "mph"};

        Box b = box(base, "boundary", D1, "");
        b.settle(1, rpm);
        String run = b.run();
        check(b.r.observations() == 3 && b.gui.polls == 1, "start: the change, the re-poll request and two more samples are skipped (" + b.r.observations() + ")");
        b.gui.hold = true;
        b.settle(2, kmh);
        check(b.r.observations() == 3, "nothing is recorded while the GUI event is still running");
        b.gui.release();
        b.at(System.currentTimeMillis() - 1000, "ECU1", 2, kmh);
        check(b.r.observations() == 3, "a response built before the event ended is skipped");
        b.settle(3, kmh);
        long n = b.r.observations();
        check(n > 3, "recording resumes");
        b.epoch += 2; // 単位が A→B→A
        b.sample(99, kmh);
        check(b.r.observations() == n, "A->B->A unit change is noticed although the set looks equal");
        b.settle(3, kmh);
        b.settle(4, mph);
        List<String[]> rows = b.rows(D1, run);
        for (Map<String, Object> o : observations(rows)) check(((Number) ((Map<?, ?>) Json.list(o, "values").get(0)).get("value")).doubleValue() != 99, "suspect value is not recorded");
        check(count(rows, "P") == 3 && gaps(rows, "profile_transition") == 3, "a segment per set, a gap per transition");

        long before = b.r.observations();
        b.sample(Double.NaN, mph);
        b.sample(Double.POSITIVE_INFINITY, mph);
        check(b.r.observations() == before, "non-finite only: no observation");
        b.sample(5, mph);
        check(gaps(b.rows(D1, run), "no_finite_value") == 1, "and one gap");

        long late = System.currentTimeMillis();
        b.r.loggingStopped();
        b.at(late, "ECU1", 5, mph);
        check(b.run() == null, "a late response does not open a new run");
        b.settle(6, mph);
        check(b.run() != null && !b.run().equals(run), "restart opens a new run");

        // 期待した組になるまで記録しない
        before = b.r.observations();
        b.r.expect(Collections.singletonMap("P1", "rpm"));
        b.settle(6, mph);
        b.settle(6, "P1", "rpm", "P3", "mph");
        check(b.r.observations() == before && b.r.firstExpected() == null, "partial sets during apply are not recorded");
        b.settle(7, rpm);
        check(b.r.firstExpected() != null && !b.r.firstExpected().durable(), "first expected observation is not durable before fsync");
        while (b.r.flush()) { }
        check(b.r.firstExpected().durable(), "durable after fsync");
        b.r.expect(null);

        // 書込失敗と書きかけ
        run = b.run();
        b.rows(D1, run);
        File journal = new File(b.data, "bindings/" + D1 + "/journal"), moved = new File(b.data, "moved");
        Files.move(journal.toPath(), moved.toPath());
        for (int i = 0; i < 10; i++) b.sample(8, rpm);
        for (int i = 0; i < 2; i++) try { b.r.flush(); check(false, "write must fail"); } catch (IOException expected) { passed++; }
        check("write_error".equals(b.r.status().get("reason")) && ((Number) b.r.status().get("queue")).intValue() == 10, "failed rows are kept");
        Files.write(new File(moved, run + ".rlp").toPath(), "R\ttorn".getBytes("UTF-8"), StandardOpenOption.APPEND);
        Files.move(moved.toPath(), journal.toPath());
        for (int i = 0; i < 3; i++) b.sample(9, rpm);
        rows = b.rows(D1, run);
        check("recording".equals(b.r.status().get("state")), "recovers");
        long seq = 0;
        for (Map<String, Object> o : observations(rows)) check(Json.integer(o, "sequence") == seq++, "no hole after recovery");
        for (String[] r : rows) check(r.length == 9 || r[0].equals("P") && r.length == 3, "no torn row");

        // 壊れた応答: RomRaider が古い値で作り直した1件だけを捨てる
        long beforeBad = b.r.observations();
        Thread.sleep(2);
        long bad = System.currentTimeMillis();
        b.at(bad - 1, "ECU1", 9, rpm); // 配信待ちだった正常な応答
        b.r.badFrame(bad);
        b.at(bad + 1, "ECU1", 777, rpm);
        b.r.badFrame(bad + 2);
        b.r.badFrame(bad + 2);
        b.at(bad + 3, "ECU1", 777, rpm);
        b.at(bad + 4, "ECU1", 10, rpm);
        rows = b.rows(D1, run);
        check(b.r.observations() == beforeBad + 2 && gaps(rows, "bad_frame") == 1, "a response rebuilt from a bad frame is not an observation");
        for (Map<String, Object> o : observations(rows)) check(((Number) ((Map<?, ?>) Json.list(o, "values").get(0)).get("value")).doubleValue() != 777, "stale value is not recorded");
        Thread.sleep(10);

        // 原本だけが消された: その run を諦め、次の run で続ける
        String lostRun = run;
        b.sample(1, rpm);
        b.rows(D1, run);
        Files.delete(b.file(D1, run).toPath());
        for (int i = 0; i < 3; i++) b.sample(1, rpm);
        while (b.r.flush()) { }
        check(b.run() == null && !b.file(D1, lostRun).exists() && ((Number) b.r.status().get("queue")).intValue() == 0, "a deleted journal is given up, not recreated");
        b.settle(1, rpm);
        run = b.run();
        rows = b.rows(D1, run);
        check(!run.equals(lostRun) && gaps(rows, "journal_lost") == 1 && "recording".equals(b.r.status().get("state")), "recording continues in a new run and the loss is recorded");
        long lost = ((Number) b.r.status().get("drop_count")).longValue();
        check(lost == 3, "lost samples are counted " + lost);

        // キューあふれ
        for (int i = 0; i < ProductRecorder.SAMPLE_LIMIT + 50; i++) b.at(System.currentTimeMillis() + 1000, "ECU1", 1, rpm);
        long dropped = ((Number) b.r.status().get("drop_count")).longValue();
        check(dropped == lost + 50, "overflow is counted " + dropped);
        b.rows(D1, run);
        b.sample(1, rpm);
        rows = b.rows(D1, run);
        check(gaps(rows, "queue_overflow") == 1, "overflow gap");
        seq = 0;
        for (Map<String, Object> o : observations(rows)) if (Json.integer(o, "sequence") != seq++) check(false, "sequence");

        // 単一Writer・割当
        Box second = new Box(b.data);
        second.r.tick();
        check("writer_locked".equals(second.r.status().get("reason")), "second writer is locked out");
        second.settle(1, rpm);
        check(second.run() == null, "and records nothing");
        bind(b.data, "../../evil", V, "");
        b.r.tick();
        check(run.equals(b.run()), "one unreadable tick does not end the run");
        b.r.tick();
        check(b.run() == null && "no_binding".equals(b.r.status().get("reason")), "invalid device_id is no binding");
        bind(b.data, D2, V, "ecu1");
        b.r.tick();
        check(b.r.status().get("device_id").equals(D2), "new binding");
        b.settle(1, rpm);
        check(b.run() != null, "ecu_ids are case-insensitive");
        b.settle(1, rpm);
        b.at(System.currentTimeMillis(), "OTHER", 1, rpm);
        check(b.run() == null && "ecu_mismatch".equals(b.r.status().get("reason")), "foreign ECU is blocked");
        b.r.flush();
        b.r.tick();
        bind(b.data, D1, V, "");
        second.r.tick();
        check(second.r.hasLease(), "released binding can be taken over");
        second.r.close();
        // 計測中に別の車両へ変わったら、計測を始め直すまで記録しない
        b.r.close();
        b = box(base, "vehicle", D1, "");
        b.settle(1, rpm);
        b.sample(1, rpm);
        check(b.run() != null, "recording for the first vehicle");
        b.r.missed("processing_error");
        bind(b.data, D2, "99999999-2222-4333-8444-555555555555", "");
        b.r.tick();
        b.settle(1, rpm);
        b.sample(1, rpm);
        check(b.run() == null && "vehicle_changed".equals(b.r.status().get("reason")), "vehicle changed while logging: nothing is recorded for the new one");
        b.r.loggingStopped();
        check(b.r.status().get("reason") == null, "stopping clears it");
        Thread.sleep(5);
        b.settle(1, rpm);
        b.sample(1, rpm);
        check(b.run() != null, "recording for the new vehicle after a restart");
        run = b.run();
        b.r.flush();
        check(gaps(b.rows(D2, run), "processing_error") == 0, "counts of the old vehicle do not carry over");
        b.r.close();
        System.out.println("PASS " + passed + " checks");
    }

    static Box box(File base, String name, String device, String ecus) throws IOException {
        File d = new File(base, name);
        d.mkdirs();
        bind(d, device, V, ecus);
        Box b = new Box(d);
        b.r.tick();
        return b;
    }

    static void bind(File data, String device, String vehicle, String ecus) throws IOException {
        Files.write(new File(data, "binding.properties").toPath(), ("device_id=" + device + "\nvehicle_id=" + vehicle + "\necu_ids=" + ecus + "\n").getBytes("UTF-8"));
    }

    static List<Map<String, Object>> observations(List<String[]> rows) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (String[] r : rows) if (r[0].equals("R") && r[2].equals("observation")) out.add(Json.parseObject(r[8]));
        return out;
    }
    static int count(List<String[]> rows, String type) { int n = 0; for (String[] r : rows) if (r[0].equals(type)) n++; return n; }
    static int gaps(List<String[]> rows, String type) {
        int n = 0;
        for (String[] r : rows) if (r[0].equals("R") && r[2].equals("gap") && type.equals(Json.parseObject(r[8]).get("event_type"))) n++;
        return n;
    }
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); passed++; }
}
