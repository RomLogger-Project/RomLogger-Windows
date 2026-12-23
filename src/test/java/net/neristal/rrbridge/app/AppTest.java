package net.neristal.rrbridge.app;

import net.neristal.rrbridge.common.Json;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** アプリ側の自己試験。合成データとループバックのみ。RomRaider・ECU・実Serverは使わない。 */
public final class AppTest {
    static int passed;
    static final String TOKEN = "synthetic_device_token_for_tests_only", CODE = "01234567";

    static void check(String name, boolean ok) {
        if (!ok) throw new AssertionError("FAIL " + name);
        passed++;
        System.out.println("PASS " + name);
    }

    static String id() { return UUID.randomUUID().toString(); }
    static File temp() throws IOException { return Files.createTempDirectory("romlogger-app-test").toFile(); }

    /** 合成の計測原本（RLP1）を書く */
    static final class Journal {
        final String run = id(), profile = id(), segment = id();
        final List<String> ids = new ArrayList<String>();
        final File file;
        final Binding b;
        final String source;
        int seq;

        Journal(Binding b, String started, String source, String ecu) throws IOException {
            this.b = b;
            this.source = source;
            file = new File(b.dir, "journal/" + run + ".rlp");
            file.getParentFile().mkdirs();
            raw("H\t1\t" + run + "\t" + b.deviceId + "\t" + b.vehicleId + "\t" + started + "\ttest\t" + source + "\t" + ecu + "\n");
            raw("P\t" + profile + "\t" + Json.write(Json.obj("protocol_version", 1, "device_id", b.deviceId, "vehicle_id", b.vehicleId, "profile_revision_id", profile,
                    "logger_definition_fingerprint", "synthetic", "parameters", java.util.Arrays.asList(Json.obj("parameter_id", "P8", "name", "エンジン回転数", "unit", "rpm")))) + "\n");
        }
        void raw(String s) throws IOException { FileOutputStream o = new FileOutputStream(file, true); try { o.write(s.getBytes(StandardCharsets.UTF_8)); } finally { o.close(); } }
        String line() {
            String r = id(), at = "2026-12-22T10:00:00." + String.format("%03d", seq % 1000) + "Z";
            ids.add(r);
            return "R\t" + r + "\tobservation\t" + segment + "\t" + seq + "\t" + profile + "\t" + at + "\t" + source + "\t" + Json.write(Json.obj("kind", "observation", "record_id", r,
                    "segment_id", segment, "sequence", seq++, "captured_at", at, "source_kind", source, "profile_revision_id", profile,
                    "values", java.util.Arrays.asList(Json.obj("parameter_id", "P8", "value", 800.5 + seq)))) + "\n";
        }
        Journal add(int n) throws IOException { StringBuilder s = new StringBuilder(); for (int i = 0; i < n; i++) s.append(line()); raw(s.toString()); return this; }
    }

    static Binding binding(File data, String server) {
        String d = id();
        return new Binding(server, d, id(), "合成車両", new File(data, "bindings/" + d));
    }

    static void importAll(JournalImporter i, boolean known, String run) throws Exception { i.pass(known, run); while (i.pass(known, run)) { } }

    /** 1構成分の道具 */
    static final class Rig implements AutoCloseable {
        final FakeServer server = new FakeServer();
        final Binding b = binding(temp(), server.url());
        final Outbox box = new Outbox(new File(b.dir, "outbox.db"));
        final ServerLink link = new ServerLink();
        final JournalImporter importer = new JournalImporter(b, box);
        final Delivery delivery = new Delivery(b, box, new WireClient(server.url(), TOKEN, 2000), link);
        Rig() throws Exception { delivery.patience = 1; }
        void drain() throws Exception { for (int i = 0; i < 1000 && delivery.step() == 0; i++) { } }
        @Override public void close() throws Exception { box.close(); server.close(); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("child-import")) { childImport(args[1], args[2]); return; }
        text();
        ackLossAndMismatch();
        gzip();
        haltAndBackoff();
        poison();
        blanketRefusal();
        twoPoisoned();
        profileRejected();
        order();
        killDuringImport();
        broken();
        tornTail();
        ecuAndVerified();
        enrollment();
        repairKeepsOldData();
        statusAndCapability();
        service();
        launcher();
        twoProcesses();
        System.out.println("ALL PASS " + passed);
        System.exit(0);
    }

    static void text() {
        check("コードの全角・区切りを正規化", CODE.equals(Enrollment.normalize(" ０１２３－45 6７\n")) && CODE.equals(Enrollment.normalize("0123-4567")));
        check("8桁以外・文字混在を拒否", Enrollment.normalize("1234567") == null && Enrollment.normalize("0123456a") == null && Enrollment.normalize("012345678") == null && Enrollment.normalize(null) == null);
        check("バックオフ 2,4..120秒、Retry-After優先", ServerLink.backoffMs(1, -1) == 2000 && ServerLink.backoffMs(2, -1) == 4000 && ServerLink.backoffMs(50, -1) == 120000 && ServerLink.backoffMs(5, 7) == 7000);
    }

    static void ackLossAndMismatch() throws Exception {
        try (Rig r = new Rig()) {
            Journal j = new Journal(r.b, "2026-12-22T10:00:00.000Z", "synthetic", "-").add(200);
            r.importer.pass(false, null);
            check("最初の走査では取り込まない（書込直後の行を避ける）", r.box.totals().unsent == 0);
            check("未取込を0件と見せない", r.box.totals().waitingBytes == j.file.length() && Labels.unsent(r.box.totals()).contains("取込待ち") && Labels.unsent(new Outbox.Totals()).contains("確認中"));
            importAll(r.importer, false, null);
            check("200件取込", r.box.totals().unsent == 200 && Labels.unsent(r.box.totals()).equals("200 件"));
            check("先に定義を登録", r.delivery.step() == 0 && r.server.count("profile-revisions") == 1 && r.box.profileRegistered(j.profile));
            // Serverは保存したが応答が届かない
            r.server.fault = (s, p, b, x) -> { if (!p.endsWith("batches")) return null; s.commit(b); return 0; };
            check("ACK喪失は失敗扱いで待つ", r.delivery.step() == 2000 && r.box.totals().unsent == 200 && r.server.records.size() == 128);
            r.server.fault = null;
            r.drain();
            check("再送は重複だけになり、原本は200件", r.server.duplicates == 128 && r.server.inserted == 200 && r.server.records.size() == 200 && r.box.totals().unsent == 0 && r.box.totals().acked == 200);

            j.add(10);
            importAll(r.importer, false, null);
            String[] wrong = {"record_count", "inserted_count", "batch_id", "status"};
            for (String k : wrong) {
                r.server.fault = (s, p, b, x) -> {
                    Map<String, Object> ack = Json.parseObject(s.commit(b));
                    ack.put(k, k.equals("batch_id") ? id() : k.equals("status") ? "partial" : (Object) 9999L);
                    FakeServer.send(x, 200, Json.write(ack));
                    return 0;
                };
                check("ACK不一致(" + k + ")では確定しない", r.delivery.step() > 0 && r.box.totals().unsent == 10);
            }
            r.server.fault = (s, p, b, x) -> { FakeServer.send(x, 200, "<html>portal</html>"); return 0; };
            check("HTMLの200応答では確定しない", r.delivery.step() > 0 && r.box.totals().unsent == 10 && !r.link.errors().isEmpty());
            r.server.fault = null;
            r.drain();
            check("その後正常に確定しエラー表示も消える", r.box.totals().unsent == 0 && r.link.errors().isEmpty() && r.link.connected());
        }
    }

    /** 未送信 n 件を入れ、Serverがgzipに対応している（true）かどうかを決めた1構成 */
    static Rig gzipRig(int n, boolean supported) throws Exception {
        Rig r = new Rig();
        if (supported) { r.server.accepts = "gzip"; r.server.gzipRefusal = 0; }
        new Journal(r.b, "2026-12-22T10:00:00.000Z", "synthetic", "-").add(n);
        importAll(r.importer, false, null);
        return r;
    }

    static boolean complete(Rig r, int n) throws Exception {
        Outbox.Totals t = r.box.totals();
        return r.server.records.size() == n && r.server.duplicates == 0 && t.unsent == 0 && t.acked == n && t.quarantined == 0 && r.link.errors().isEmpty();
    }

    static void gzip() throws Exception {
        String[] yes = {"gzip", "GZIP", "br, gzip", "gzip;q=0.5"}, no = {"", "br", "gzip;q=0", "gzip; q=0.0", "xgzip"};
        for (String v : yes) check("対応の印を読む: " + v, WireClient.listsGzip(java.util.Collections.singletonMap("accept-encoding", java.util.Arrays.asList(v))));
        for (String v : no) check("対応の印とみなさない: '" + v + "'", !WireClient.listsGzip(java.util.Collections.singletonMap("Accept-Encoding", java.util.Arrays.asList(v))));

        try (Rig r = gzipRig(300, false)) {
            r.drain();
            check("対応前のServerには圧縮しない", r.server.encodings.equals(java.util.Arrays.asList("-", "-", "-")) && complete(r, 300));
        }
        try (Rig r = gzipRig(300, true)) {
            r.drain();
            check("最初は非圧縮、対応の印を見てから圧縮", r.server.encodings.equals(java.util.Arrays.asList("-", "gzip", "gzip")) && complete(r, 300));
            check("圧縮すると転送量は半分未満", r.server.wireSizes.get(1) * 2 < r.server.wireSizes.get(0));
        }
        try (Rig r = gzipRig(300, true)) {
            r.delivery.gzipAllowed = false;
            r.drain();
            check("設定で無効なら対応Serverにも圧縮しない", r.server.encodings.equals(java.util.Arrays.asList("-", "-", "-")) && complete(r, 300));
        }
        try (Rig r = gzipRig(640, true)) {
            r.delivery.step(); // 定義
            r.delivery.step(); // 非圧縮で対応を知る
            r.server.accepts = null; // 圧縮は受け付けるが、通知は止めた
            r.delivery.step();
            r.delivery.step();
            r.server.accepts = "gzip";
            r.drain();
            check("200でも印が無くなれば次から非圧縮、戻れば再び圧縮", r.server.encodings.equals(java.util.Arrays.asList("-", "gzip", "-", "-", "gzip")) && complete(r, 640));
        }
        for (int status : new int[] {401, 403, 426, 429}) try (Rig r = gzipRig(384, true)) {
            r.delivery.step();
            r.delivery.step();
            r.server.accepts = null; // 印の無い応答。中継機器のものかもしれない
            r.server.fault = (s, p, b, x) -> status;
            r.delivery.step();
            check("印の無い " + status + " では送り直さず、未送信のまま持つ", r.server.encodings.equals(java.util.Arrays.asList("-", "gzip")) && r.box.totals().unsent == 256 && r.box.totals().quarantined == 0);
            if (status == 401) continue; // 送信が止まる
            r.server.fault = null;
            r.server.accepts = "gzip";
            r.drain();
            check("印の無い " + status + " のあとは非圧縮に戻る", r.server.encodings.equals(java.util.Arrays.asList("-", "gzip", "-", "gzip")) && complete(r, 384));
        }
        for (int status : new int[] {400, 413, 415, 422}) for (String code : new String[] {null, "INVALID_REQUEST"}) try (Rig r = gzipRig(384, true)) {
            r.delivery.step(); // 定義
            r.delivery.step(); // 非圧縮で対応を知る
            r.server.accepts = null;
            r.server.gzipRefusal = status;
            r.server.gzipRefusalCode = code;
            r.drain();
            check("対応前へ戻ったServerの " + status + " " + code + " では分割・隔離せず非圧縮で送り直す",
                    r.server.encodings.equals(java.util.Arrays.asList("-", "gzip", "-", "-")) && complete(r, 384));
        }
        for (Object[] c : new Object[][] {{400, "INVALID_CONTENT_ENCODING"}, {415, "UNSUPPORTED_CONTENT_ENCODING"}}) try (Rig r = gzipRig(384, true)) {
            r.server.gzipRefusal = (Integer) c[0];
            r.server.gzipRefusalCode = (String) c[1];
            r.drain();
            check(c[1] + " のあとは再起動まで圧縮しない", r.server.encodings.equals(java.util.Arrays.asList("-", "gzip", "-", "-")) && complete(r, 384));
        }
        try (Rig r = gzipRig(1000, true)) {
            r.server.gzipRefusal = 400; // 応答には印があるのに、圧縮した要求だけ印の無い応答で断られる
            r.server.fault = (s, p, b, x) -> { x.getResponseHeaders().set("Accept-Encoding", "gzip"); return null; };
            r.server.accepts = null;
            r.drain();
            check("印の無い拒否が3回続いたら圧縮をやめる", java.util.Collections.frequency(r.server.encodings, "gzip") == 3 && complete(r, 1000));
        }
        try (Rig r = gzipRig(200, true)) {
            r.delivery.step();
            r.delivery.step();
            String bad = r.box.text("SELECT record_id FROM records WHERE state=0 ORDER BY id LIMIT 1 OFFSET 7");
            r.server.poison.add(bad);
            r.drain();
            check("印のある422は従来どおり問題の1件だけ隔離し、圧縮を続ける", r.server.records.size() == 199 && !r.server.records.containsKey(bad)
                    && r.box.totals().quarantined == 1 && r.box.totals().unsent == 0 && !r.server.encodings.subList(1, r.server.encodings.size()).contains("-"));
        }
        try (Rig r = gzipRig(300, true)) {
            r.delivery.step();
            r.delivery.step();
            r.server.fault = (s, p, b, x) -> { s.commit(b); return 0; };
            check("圧縮中のACK喪失は未送信のまま待つ", r.delivery.step() == 2000 && r.box.totals().unsent == 172);
            r.server.fault = (s, p, b, x) -> 503;
            check("503でも圧縮の状態は変えない", r.delivery.step() > 0 && r.box.totals().unsent == 172);
            r.server.fault = null;
            r.drain();
            check("再送しても原本は増えず、圧縮のまま", r.server.duplicates == 128 && r.server.records.size() == 300 && r.box.totals().unsent == 0
                    && r.server.encodings.equals(java.util.Arrays.asList("-", "gzip", "gzip", "gzip", "gzip")));
        }
        File data = temp();
        check("設定が無ければ有効", new AppConfig(new AppPaths(data)).gzipEnabled());
        Files.write(new AppPaths(data).config.toPath(), "gzip.enabled=false\n".getBytes(StandardCharsets.US_ASCII));
        check("設定で無効にできる", !new AppConfig(new AppPaths(data)).gzipEnabled());
    }

    static void haltAndBackoff() throws Exception {
        try (Rig r = new Rig()) {
            Journal j = new Journal(r.b, "2026-12-22T10:00:00.000Z", "synthetic", "-").add(5);
            importAll(r.importer, false, null);
            r.server.fault = (s, p, b, x) -> { x.getResponseHeaders().set("Retry-After", "17"); return 503; };
            check("Retry-Afterを守る", r.delivery.step() == 17000);
            r.server.fault = (s, p, b, x) -> 500;
            check("5xxは指数バックオフ", r.delivery.step() == 4000 && r.delivery.step() == 8000);
            r.server.fault = (s, p, b, x) -> { FakeServer.send(x, 422, "proxy says no"); return 0; };
            check("Server形式でない422では隔離しない", r.delivery.step() == 16000 && r.box.totals().quarantined == 0 && r.box.totals().unsent == 5);
            r.server.fault = (s, p, b, x) -> { FakeServer.send(x, 403, "<html>portal</html>"); return 0; };
            check("製品Server以外の403では停止しない", r.delivery.step() > 0 && !r.link.halted());
            r.server.fault = (s, p, b, x) -> 401;
            r.delivery.step();
            check("401で停止", r.link.halted() && r.link.errors().get(0).contains("再登録"));
            int n = r.server.requests.size();
            r.server.fault = null;
            r.delivery.step();
            new StatusReporter(r.b, r.box, new WireClient(r.server.url(), TOKEN, 2000), r.link).step(AgentView.NONE);
            check("停止後は何も送らない", r.server.requests.size() == n);
            j.add(5);
            importAll(r.importer, false, null);
            check("停止中も取込は続き、データは残る", r.box.totals().unsent == 10);
            check("5分たつまで試さず、たてば1回だけ試す", !r.link.probe(System.nanoTime() + 299000000000L) && r.link.probe(System.nanoTime() + 301000000000L) && !r.link.probe(System.nanoTime() + 302000000000L));
            r.link.ok("delivery");
            check("状態報告が通るまでは再開しない", r.link.halted());
            r.link.ok("status");
            r.drain();
            check("Server側で直れば自動で再開する", !r.link.halted() && r.link.errors().isEmpty() && r.box.totals().unsent == 0);
        }
    }

    static void poison() throws Exception {
        try (Rig r = new Rig()) {
            Journal j = new Journal(r.b, "2026-12-22T10:00:00.000Z", "synthetic", "-").add(128);
            r.server.poison.add(j.ids.get(77));
            importAll(r.importer, false, null);
            r.drain();
            check("128件中の問題1件だけ隔離し127件を送信", r.server.records.size() == 127 && r.box.totals().quarantined == 1 && r.box.totals().unsent == 0
                    && !r.server.records.containsKey(j.ids.get(77)));
            check("隔離した本文と理由を保持", r.box.text("SELECT body FROM records WHERE state=2 AND record_id=? AND reason='PARAMETER_MISMATCH'", j.ids.get(77)).contains("\"values\""));
            check("二分の要求数が過大でない", r.server.count("batches") <= 16);
            j.add(100);
            importAll(r.importer, false, null);
            r.server.fault = (s, p, b, x) -> p.endsWith("batches") && Json.list(b, "records").size() > 30 ? (Integer) 413 : null;
            r.drain();
            check("413は分割して全件送信", r.server.records.size() == 227 && r.box.totals().unsent == 0 && r.box.totals().quarantined == 1);
            r.server.fault = null;
            r.server.profiles.clear(); // Serverが古い状態に復元された想定
            j.add(3);
            importAll(r.importer, false, null);
            r.drain();
            r.drain();
            check("Server側に定義が無ければ登録し直して送る（隔離しない）", r.server.records.size() == 230 && r.box.totals().quarantined == 1);
        }
    }

    /** Server側の一時的な不具合で全件が拒否されても、隔離で終わらせない */
    static void blanketRefusal() throws Exception {
        try (Rig r = new Rig()) {
            r.delivery.patience = 3;
            long[] t = {0};
            r.delivery.clock = () -> t[0] += 1000000;
            new Journal(r.b, "2026-12-22T10:00:00.000Z", "synthetic", "-").add(300);
            importAll(r.importer, false, null);
            r.delivery.step();
            r.server.fault = (s, p, b, x) -> 422;
            check("全件拒否では隔離せず待つ", r.delivery.step() > 0 && r.delivery.step() > 0 && r.box.totals().quarantined == 0 && r.box.totals().unsent == 300 && !r.link.errors().isEmpty());
            r.delivery.step();
            check("続けば隔離して先へ進む", r.box.totals().quarantined == 128 && r.box.totals().unsent == 172);
            r.server.fault = null;
            r.drain();
            check("直れば残りは送る", r.server.records.size() == 172 && r.link.errors().isEmpty());
            check("隔離を未送信へ戻せる", r.box.requeue() == 128 && r.box.totals().quarantined == 0 && r.box.totals().unsent == 128);
            r.drain();
            check("戻した分も届き、件数が合う", r.server.records.size() == 300 && r.box.totals().unsent == 0 && r.box.totals().unsentBytes == 0 && r.box.totals().acked == 300);
        }
    }

    /** 送れない run が2つあっても、間の run は送られ、どちらも隔離まで進む */
    static void twoPoisoned() throws Exception {
        try (Rig r = new Rig()) {
            r.delivery.patience = 10;
            long[] t = {0};
            r.delivery.clock = () -> t[0];
            Journal a = new Journal(r.b, "2026-12-22T10:00:00.000Z", "synthetic", "-").add(3), good = new Journal(r.b, "2026-12-22T11:00:00.000Z", "synthetic", "-").add(5), z = new Journal(r.b, "2026-12-22T12:00:00.000Z", "synthetic", "-").add(3);
            importAll(r.importer, false, null);
            r.server.fault = (s, p, b, x) -> p.endsWith("batches") && !String.valueOf(b).contains(good.profile) ? (Integer) 422 : null;
            for (int i = 0; i < 12; i++) t[0] += Math.max(1, r.delivery.step());
            check("拒否が続く run があっても、ほかの run は送る", r.server.records.size() == 5 && r.box.totals().quarantined == 0);
            for (int i = 0; i < 2000 && r.box.totals().unsent > 0; i++) t[0] += Math.max(1, r.delivery.step());
            check("2つとも隔離まで進む", r.box.totals().quarantined == 6 && r.box.totals().unsent == 0);
        }
    }

    static void profileRejected() throws Exception {
        try (Rig r = new Rig()) {
            Journal bad = new Journal(r.b, "2026-12-22T10:00:00.000Z", "synthetic", "-").add(5), good = new Journal(r.b, "2026-12-22T11:00:00.000Z", "synthetic", "-").add(5);
            importAll(r.importer, false, null);
            r.server.fault = (s, p, b, x) -> p.endsWith(bad.profile) ? (Integer) 422 : null;
            r.drain();
            check("拒否された定義の観測だけ隔離", r.server.records.size() == 5 && r.box.totals().quarantined == 5 && r.server.records.containsKey(good.ids.get(0)));
            bad.add(2);
            importAll(r.importer, false, null);
            check("後から来た観測も隔離に入る", r.box.totals().quarantined == 7 && r.box.totals().unsent == 0);
        }
    }

    static void order() throws Exception {
        try (Rig r = new Rig()) {
            Journal old = new Journal(r.b, "2026-12-01T10:00:00.000Z", "synthetic", "-").add(1000), now = new Journal(r.b, "2026-12-22T10:00:00.000Z", "synthetic", "-").add(10);
            importAll(r.importer, false, null);
            r.delivery.step(); r.delivery.step(); // 定義2件
            for (int i = 0; i < 4; i++) r.delivery.step();
            List<String> o = r.server.snapshotOrder();
            check("3回古い順のあと4回目に最新run", o.size() == 3 * 128 + 10 && o.get(0).equals(old.ids.get(0)) && o.subList(384, 394).equals(now.ids));
            for (int i = 0; i < r.server.bodies.size(); i++) if (r.server.bodies.get(i).length() > 256 * 1024) check("256KiB以下", false);
            r.drain();
            check("run内は記録順", new ArrayList<String>(r.server.snapshotOrder().subList(0, 384)).equals(old.ids.subList(0, 384)) && r.server.records.size() == 1010);
        }
    }

    static Process child(String dataProperty, String... args) throws IOException {
        List<String> c = new ArrayList<String>();
        c.add(new File(System.getProperty("java.home"), "bin/java").getPath());
        if (dataProperty != null) c.add("-Dromlogger.data=" + dataProperty);
        c.add("-Djava.awt.headless=true");
        c.add("-cp");
        c.add(System.getProperty("java.class.path"));
        c.addAll(java.util.Arrays.asList(args));
        return new ProcessBuilder(c).redirectErrorStream(true).start();
    }

    static void childImport(String dir, String vehicle) throws Exception {
        File d = new File(dir);
        Binding b = new Binding("http://127.0.0.1:1", d.getName(), vehicle, "", d);
        JournalImporter i = new JournalImporter(b, new Outbox(new File(d, "outbox.db")), 7, 0);
        System.out.println("ready");
        while (true) if (!i.pass(false, null)) Thread.sleep(1);
    }

    static void killDuringImport() throws Exception {
        try (FakeServer s = new FakeServer()) {
            Binding b = binding(temp(), s.url());
            Journal j = new Journal(b, "2026-12-22T10:00:00.000Z", "synthetic", "-").add(4000);
            int kills = 0;
            boolean partial = false;
            for (int i = 0; i < 6; i++) {
                Process p = child(null, "net.neristal.rrbridge.app.AppTest", "child-import", b.dir.getPath(), b.vehicleId);
                java.io.BufferedReader out = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
                for (String l; (l = out.readLine()) != null && !l.equals("ready"); ) { }
                Thread.sleep(40 + i * 23);
                p.destroyForcibly().waitFor();
                kills++;
                try (Outbox box = new Outbox(new File(b.dir, "outbox.db"))) {
                    long n = box.number("SELECT count(*) FROM records"), offset = box.number("SELECT offset FROM journals");
                    if (n > 0 && n < 4000) partial = true;
                    String head = new String(java.util.Arrays.copyOf(Files.readAllBytes(j.file.toPath()), (int) offset), StandardCharsets.UTF_8);
                    if (n != head.split("\nR\t", -1).length - 1 || n != box.totals().unsent) check("強制終了後も位置と件数が一致", false);
                }
            }
            check("取込の途中で強制終了できている（" + kills + "回）", partial);
            try (Outbox box = new Outbox(new File(b.dir, "outbox.db"))) {
                importAll(new JournalImporter(b, box, 500, 0), false, null);
                check("強制終了後の再開で欠落・重複なし（4000件、順序一致）", box.column("SELECT record_id FROM records ORDER BY id").equals(j.ids));
            }
        }
    }

    static void broken() throws Exception {
        try (Rig r = new Rig()) {
            Journal cut = new Journal(r.b, "2026-12-22T10:00:00.000Z", "synthetic", "-").add(50), ok = new Journal(r.b, "2026-12-22T11:00:00.000Z", "synthetic", "-").add(5);
            importAll(r.importer, false, null);
            byte[] original = Files.readAllBytes(cut.file.toPath());
            try (RandomAccessFile f = new RandomAccessFile(cut.file, "rw")) { f.setLength(original.length - 500); }
            ok.add(5);
            importAll(r.importer, false, null);
            check("切り詰めを表示し、他のファイルは続ける", r.importer.errors().get(cut.run).contains("切り詰め") && r.importer.errors().size() == 1 && r.box.totals().unsent == 60);
            byte[] swapped = original.clone();
            swapped[original.length - 100] ^= 1;
            Files.write(cut.file.toPath(), swapped);
            cut.add(1);
            importAll(r.importer, false, null);
            check("差し替えを検出して取り込まない", r.importer.errors().get(cut.run).contains("差し替え") && r.box.totals().unsent == 60);
            Files.write(cut.file.toPath(), original);
            cut.add(1);
            importAll(r.importer, false, null);
            check("元に戻れば続きから取り込む", r.importer.errors().isEmpty() && r.box.totals().unsent == 61);
            cut.raw(cut.line() + "garbage\n" + cut.line());
            importAll(r.importer, false, null);
            check("壊れた行の手前までは確定し、そこで止めて表示", r.box.totals().unsent == 62 && r.importer.errors().containsKey(cut.run));

            Binding other = binding(temp(), r.server.url());
            Journal foreign = new Journal(other, "2026-12-22T12:00:00.000Z", "synthetic", "-").add(3);
            Files.copy(foreign.file.toPath(), new File(r.b.dir, "journal/" + foreign.run + ".rlp").toPath());
            Journal fake = new Journal(r.b, "2026-12-22T12:30:00.000Z", "synthetic", "-");
            fake.raw(fake.line().replace("\tsynthetic\t", "\tecu\t").replace("\"source_kind\":\"synthetic\"", "\"source_kind\":\"ecu\""));
            importAll(r.importer, false, null);
            check("別の端末・車両の原本を取り込まない", r.importer.errors().get(foreign.run).contains("別の端末") && r.box.totals().unsent == 62);
            check("合成runの中のecu観測を取り込まない", r.importer.errors().get(fake.run).contains("取得元"));
        }
    }

    static void tornTail() throws Exception {
        String first = null;
        try (Rig r = new Rig()) {
            Journal j = new Journal(r.b, "2026-12-22T10:00:00.000Z", "synthetic", "-").add(3);
            j.raw(j.line().substring(0, 40));
            JournalImporter i = new JournalImporter(r.b, r.box, 500, 0);
            importAll(i, true, j.run);
            check("記録中の書きかけは待つ", r.box.totals().unsent == 3);
            importAll(i, true, null);
            importAll(i, true, null);
            check("終わったrunの書きかけはgap 1件になる", r.box.totals().unsent == 4 && r.box.number("SELECT finished FROM journals") == 1);
            first = r.box.text("SELECT body FROM records ORDER BY id DESC LIMIT 1");
            check("gapは最後の記録時刻と欠けたバイト数を持つ", first.contains("torn_tail") && first.contains("\"discarded_bytes\":40") && first.contains("2026-12-22T10:00:00.002Z"));
            try (Outbox again = new Outbox(new File(temp(), "outbox.db"))) {
                JournalImporter k = new JournalImporter(r.b, again, 500, 0);
                importAll(k, true, null);
                importAll(k, true, null);
                check("台帳を作り直しても同じID・同じ本文", first.equals(again.text("SELECT body FROM records ORDER BY id DESC LIMIT 1")));
            }
            r.drain();
            check("gapも送信できる", r.server.records.size() == 4 && r.box.totals().quarantined == 0);
            j.raw("x");
            importAll(i, true, null);
            check("終了済みの原本が増えたら表示", i.errors().containsKey(j.run));
        }
    }

    static void ecuAndVerified() throws Exception {
        try (Rig r = new Rig()) {
            new Journal(r.b, "2026-12-22T09:00:00.000Z", "synthetic", "-").add(2);
            importAll(r.importer, false, null);
            check("合成データでは実測済みにしない", r.box.number("SELECT count(*) FROM verified") == 0);
            new Journal(r.b, "2026-12-22T10:00:00.000Z", "ecu", "3D12594006").add(2);
            importAll(r.importer, false, null);
            r.importer.allowedEcus(java.util.Arrays.asList(r.importer.earliestEcu()));
            Journal other = new Journal(r.b, "2026-12-22T09:30:00.000Z", "ecu", "4B12785207").add(2);
            importAll(r.importer, false, null);
            check("固定後は別のECUのrunを取り込まずに表示する", r.importer.errors().get(other.run).contains("4B12785207") && r.box.number("SELECT count(*) FROM journals WHERE run_id=?", other.run) == 0);
            check("最初のECUは開始時刻で選ぶ", "4B12785207".equals(r.importer.earliestEcu()));
            check("実ECUの観測だけ実測済みにする", r.box.column("SELECT ecu_id||parameter_id FROM verified").equals(java.util.Arrays.asList("3D12594006P8")));
        }
    }

    static String enrolled(String device, String vehicle) {
        return Json.write(Json.obj("device_id", device, "vehicle_id", vehicle, "vehicle_display_name", "合成テスト車両", "device_token", TOKEN));
    }

    static void enrollment() throws Exception {
        try (FakeServer s = new FakeServer()) {
            AppPaths p = new AppPaths(temp());
            BindingStore store = new BindingStore(p, new SecretStore());
            Enrollment e = new Enrollment(store, 500);
            String d1 = id(), v1 = id();
            s.enrollmentBody = enrolled(d1, v1);
            Enrollment.Outcome o = e.enroll(s.url() + "/", "０１２３-4567");
            Binding b = store.load();
            check("登録成功", o.ok() && o.message().contains("合成テスト車両") && b.deviceId.equals(d1) && b.vehicleId.equals(v1) && b.vehicleName.equals("合成テスト車両") && TOKEN.equals(store.token(b)));
            check("要求はcodeだけ、認証ヘッダーなし", s.bodies.get(0).equals("{\"code\":\"01234567\"}") && s.auth.get(0).equals("null"));
            check("binding.propertiesに秘密なし、credentialは0600", !new String(Files.readAllBytes(p.binding.toPath())).contains(TOKEN)
                    && (AppPaths.WINDOWS || java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(new File(b.dir, "credential").toPath())).equals("rw-------")));

            Object[][] table = {{400, "ENROLLMENT_CODE_REJECTED", Enrollment.Status.CODE_REJECTED}, {422, "INVALID_REQUEST", Enrollment.Status.BAD_REQUEST}, {403, "HTTPS_REQUIRED", Enrollment.Status.HTTPS_REQUIRED}, {403, "", Enrollment.Status.REFUSED},
                {503, "ENROLLMENT_UNAVAILABLE", Enrollment.Status.UNAVAILABLE}, {404, "HTTP_ERROR", Enrollment.Status.UNAVAILABLE}, {302, "", Enrollment.Status.WRONG_SERVER}};
            HashSet<String> messages = new HashSet<String>();
            for (Object[] t : table) {
                int n = s.requests.size();
                s.fault = (x, path, body, h) -> { FakeServer.error(h, (Integer) t[0], (String) t[1]); return 0; };
                o = e.enroll(s.url(), CODE);
                messages.add(o.message());
                check("登録エラー " + t[0] + " " + t[1] + " → " + t[2] + "、再送なし", o.status == t[2] && s.requests.size() == n + 1 && !o.message().contains(CODE));
            }
            check("エラーごとに文が違う", messages.size() == 6);
            check("失敗しても以前の登録のまま", store.load().deviceId.equals(d1));

            for (int mode = 0; mode < 3; mode++) {
                final int m = mode, n = s.requests.size();
                String d2 = id();
                s.enrollmentBody = enrolled(d2, v1);
                s.fault = (x, path, body, h) -> {
                    if (x.requests.size() == n + 1) { if (m == 1) FakeServer.error(h, 503, "STORAGE_UNAVAILABLE"); return 0; }
                    if (m == 1) return null;
                    FakeServer.error(h, m == 0 ? 400 : 500, "ENROLLMENT_CODE_REJECTED");
                    return 0;
                };
                o = e.enroll(s.url(), CODE);
                check("結果不明は同じコードで1回だけ再送 (" + m + ")", s.requests.size() == n + 2 && s.bodies.get(n).equals(s.bodies.get(n + 1))
                        && (m == 1 ? o.ok() && store.load().deviceId.equals(d2) : o.status == Enrollment.Status.UNKNOWN_FINAL));
            }
            s.fault = null;
            String kept = store.load().deviceId;
            // 保存失敗: 資格情報の保存、割当ファイルの置換
            for (int mode = 0; mode < 3; mode++) {
                final int m = mode;
                SecretStore ss = new SecretStore() {
                    @Override void check(File dir) throws IOException { if (m == 2) throw new IOException(); }
                    @Override void store(File f, String t) throws IOException { if (m == 0) throw new IOException("disk"); super.store(f, t); }
                };
                BindingStore failing = new BindingStore(p, ss) { @Override void writeBinding(java.util.Properties x) throws IOException { if (m == 1) throw new IOException("disk"); super.writeBinding(x); } };
                String d3 = id();
                int n = s.requests.size();
                s.enrollmentBody = enrolled(d3, id());
                o = new Enrollment(failing, 500).enroll(s.url(), CODE);
                check("保存失敗では成功と言わず旧割当のまま (" + m + ")", !o.ok() && store.load().deviceId.equals(kept) && TOKEN.equals(store.token(store.load())) && !new File(p.bindings, d3 + "/credential").exists()
                        && o.status == (m == 2 ? Enrollment.Status.STORE_UNAVAILABLE : Enrollment.Status.SAVE_FAILED) && s.requests.size() == (m == 2 ? n : n + 1));
            }
            s.fault = (x, path, body, h) -> { h.getResponseHeaders().set("Retry-After", "42"); FakeServer.error(h, 429, "ENROLLMENT_RATE_LIMITED"); return 0; };
            o = e.enroll(s.url(), CODE);
            int n = s.requests.size();
            check("429は待ち時間を表示し、その間は送らない", o.waitSec == 42 && o.message().contains("42秒") && e.enroll(s.url(), CODE).status == Enrollment.Status.RATE_LIMITED && s.requests.size() == n);
            Enrollment f = new Enrollment(store, 500);
            check("httpと不正URLを拒否", f.enroll("http://example.com", CODE).status == Enrollment.Status.NOT_HTTPS && f.enroll("server", CODE).status == Enrollment.Status.INVALID_URL && s.requests.size() == n);
            s.close();
            check("接続できないときはコード未使用と案内", f.enroll(s.url(), CODE).status == Enrollment.Status.NOT_REACHED);
        }
    }

    static boolean until(java.util.concurrent.Callable<Boolean> c, long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) { if (c.call()) return true; Thread.sleep(50); }
        return false;
    }

    static void repairKeepsOldData() throws Exception {
        try (FakeServer one = new FakeServer(); FakeServer two = new FakeServer()) {
            AppPaths p = new AppPaths(temp());
            one.enrollmentBody = enrolled(id(), id());
            two.enrollmentBody = enrolled(id(), id());
            one.fault = (s, path, b, x) -> path.contains("/enrollment/") ? null : (Integer) 500; // 旧Serverには届かない
            try (AppService a = new AppService(p, new SecretStore(), null)) {
                a.start();
                check("旧割当の登録", a.enroll(one.url(), CODE).ok());
                Binding old = a.view().binding;
                Journal j = new Journal(old, "2026-12-22T10:00:00.000Z", "synthetic", "-").add(20);
                check("旧割当の未送信がある", until(() -> a.view().totals.unsent == 20, 60000));
                check("登録し直し", a.enroll(two.url(), CODE).ok());
                Binding now = a.view().binding;
                Journal k = new Journal(now, "2026-12-22T11:00:00.000Z", "synthetic", "-").add(7);
                check("新しい記録は送る", until(() -> two.records.size() == 7 && a.view().totals.acked == 7, 60000));
                check("旧記録は新しいServer・車両へ送らない", !two.records.containsKey(j.ids.get(0)) && a.view().totals.unsent == 0 && two.records.containsKey(k.ids.get(0)));
                try (Outbox box = new Outbox(new File(old.dir, "outbox.db"))) { check("旧記録は旧台帳に残る", box.totals().unsent == 20 && j.file.isFile()); }
            }
            StringBuilder all = new StringBuilder();
            for (File f : new File(p.data, "logs").listFiles()) all.append(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            check("ログにトークン・コードなし", all.length() > 0 && all.indexOf(TOKEN) < 0 && all.indexOf(CODE) < 0);
        }
    }

    static Map<String, Object> agentStatus(Binding b, String state, String reason, String ecu) {
        return Json.obj("agent_version", "t", "time", "x", "ready", true, "logging", true, "logger_state", "logging", "ecu_id", ecu, "source_kind", "ecu", "link_error_count", 3, "selected", new ArrayList<Object>(),
                "recording", Json.obj("state", state, "reason", reason, "device_id", b.deviceId, "run_id", null, "segment_id", null, "profile_revision_id", null, "last_observed_at", null, "recent_hz", 9.5, "drop_count", 0, "queue", 0));
    }

    static void statusAndCapability() throws Exception {
        try (Rig r = new Rig(); FakeServer agent = new FakeServer()) {
            WireClient ac = new WireClient(agent.url(), "x", 1000), sc = new WireClient(r.server.url(), TOKEN, 1000);
            boolean[] init = {false};
            agent.fault = (s, p, b, x) -> {
                FakeServer.send(x, 200, Json.write(p.endsWith("status") ? agentStatus(r.b, "recording", null, "3D12594006") : Json.obj("definition_fingerprint", "f1", "logger_version", "v", "ecu_id", "3D12594006",
                        "ecu_initialized", init[0], "parameters", java.util.Arrays.asList(Json.obj("id", "P8", "name", "Engine Speed", "unit", "rpm", "units", new ArrayList<Object>(), "type", "parameter"),
                                Json.obj("id", "P9", "name", "Speed", "unit", "km/h", "units", new ArrayList<Object>(), "type", "parameter")))));
                return 0;
            };
            AgentView v = AgentView.fetch(ac);
            StatusReporter rep = new StatusReporter(r.b, r.box, sc, r.link);
            check("状態報告は約10秒間隔", rep.step(v) == 10000);
            Map<String, Object> body = Json.parseObject(r.server.bodies.get(0));
            check("状態報告の内容", body.get("logger_state").equals("logging") && Json.object(body, "acquisition").get("recent_hz").equals(9.5) && Json.object(body, "spool").get("unacked_records").equals(0L));
            Map<String, Object> foreign = Json.object(rep.build(AgentView.fetch(ac), new Outbox.Totals(), 0), "acquisition");
            check("同じ端末なら取得速度を報告", foreign.get("recent_hz") != null);
            foreign = Json.object(new StatusReporter(binding(temp(), r.server.url()), r.box, sc, r.link).build(v, new Outbox.Totals(), 0), "acquisition");
            check("前の割当の値を新しい端末の値として報告しない", foreign.get("recent_hz") == null && foreign.get("drop_count").equals(0L));
            check("RomRaider停止中はnot_started", rep.build(AgentView.NONE, new Outbox.Totals(), 0).get("logger_state").equals("not_started"));

            CapabilityPublisher c = new CapabilityPublisher(r.b, r.box, sc, ac, r.link);
            r.server.fault = (s, p, b, x) -> 500;
            c.step(v);
            r.server.fault = null;
            c.step(v);
            int n = r.server.bodies.size();
            check("能力情報の再送は同じID・同じ本文", r.server.bodies.get(n - 1).equals(r.server.bodies.get(n - 2)) && r.server.requests.get(n - 1).equals(r.server.requests.get(n - 2)) && !r.server.bodies.get(n - 1).contains("verified_readable"));
            c.step(v);
            check("変化がなければ送らない", r.server.bodies.size() == n);
            init[0] = true;
            c.step(v);
            new Journal(r.b, "2026-12-22T10:00:00.000Z", "ecu", "3D12594006").add(1);
            importAll(r.importer, false, null);
            c.step(v);
            String last = r.server.bodies.get(r.server.bodies.size() - 1);
            check("実測した項目だけverified_readable", r.server.count("capability") == 4 && last.contains("\"P8\",\"name\":\"Engine Speed\",\"unit\":\"rpm\",\"availability\":\"verified_readable\"") && last.contains("\"P9\",\"name\":\"Speed\",\"unit\":\"km/h\",\"availability\":\"possibly_supported\""));
        }
    }

    /** エージェントAPIと実Serverの代わりを置いた通し動作: ECU固定、許可、遠隔の継ぎ目 */
    static void service() throws Exception {
        try (FakeServer s = new FakeServer(); FakeServer agent = new FakeServer()) {
            AppPaths p = new AppPaths(temp());
            Files.write(p.config.toPath(), ("agent.port=" + agent.url().substring(17) + "\n").getBytes());
            s.enrollmentBody = enrolled(id(), id());
            boolean[] closed = {false};
            RemoteRunner.Gate[] gate = {null};
            String[] now = {"3D12594006"};
            RemoteRunner.Factory f = (b, server, ag, g, db) -> { gate[0] = g; return new RemoteRunner() {
                public long pollOnce() { return 100; }
                public Map<String, Object> status() { return Json.obj("unknown", java.util.Arrays.asList("c1")); }
                public void acknowledgeUnknown(String c) {}
                public void close() { closed[0] = true; }
            }; };
            AppService a = new AppService(p, new SecretStore(), f);
            a.start();
            check("未登録でRomRaiderが応答しなければ、起動していない表示", !a.view().agent.running || a.view().agent.status == null);
            agent.fault = (x, path, body, h) -> { FakeServer.send(h, 200, "{\"logging\":false,\"recording\":{\"state\":\"blocked\",\"reason\":\"no_binding\"}}"); return 0; };
            check("未登録でも、起動したRomRaiderを画面に出す", until(() -> Labels.recording(a.view().agent).equals("未登録のため記録していません"), 10000));
            check("未登録なら計測中でも登録できる", a.pair(s.url(), CODE).startsWith("登録しました"));
            Binding b = a.view().binding;
            agent.fault = (x, path, body, h) -> {
                if (path.endsWith("status")) FakeServer.send(h, 200, Json.write(agentStatus(b, now[0].equals("3D12594006") ? "recording" : "blocked", now[0].equals("3D12594006") ? null : "ecu_mismatch", now[0])));
                else FakeServer.error(h, 404, "x");
                return 0;
            };
            Journal j = new Journal(b, "2026-12-22T10:00:00.000Z", "ecu", "3D12594006").add(3);
            check("最初の実ECU runでIDを固定", until(() -> a.bindings.ecuIds().equals(java.util.Arrays.asList("3D12594006")), 60000));
            int asked = s.count("exchange");
            check("計測中は登録し直さない（コードも送らない）", a.pair(s.url(), CODE).equals(AppService.STOP_LOGGING_FIRST) && s.count("exchange") == asked && a.view().binding.deviceId.equals(b.deviceId));
            now[0] = "4B12785207";
            check("違うECUを表示（自動では許可しない）", until(() -> "4B12785207".equals(a.view().ecuToAllow), 60000) && a.bindings.ecuIds().size() == 1);
            a.allowEcu("4B12785207");
            check("利用者の許可で追加", a.bindings.ecuIds().equals(java.util.Arrays.asList("3D12594006", "4B12785207")) && until(() -> a.view().ecuToAllow == null, 60000));
            check("定義の登録確認を遠隔側へ渡す", until(() -> gate[0] != null && gate[0].profileRegistered(j.profile), 60000) && !gate[0].profileRegistered(id()));
            check("遠隔は既定で無効", !gate[0].remoteEnabled());
            a.config.setRemoteEnabled(true);
            check("有効化と、Serverからの停止を保存", gate[0].remoteEnabled());
            gate[0].suspendRemote();
            check("停止後は無効", !gate[0].remoteEnabled() && !new AppConfig(p).remoteEnabled() && "c1".equals(Labels.unknown(a.view())));
            check("制御トークンでエージェントを呼ぶ", agent.auth.contains("Bearer " + a.config.controlToken()));
            a.close();
            check("終了時に遠隔側も閉じる", closed[0]);
        }
    }

    static void launcher() throws Exception {
        File rr = new File(temp(), "Rom Raider"), bridge = new File(temp(), "rrbridge.jar");
        AppPaths p = new AppPaths(temp());
        AppConfig c = new AppConfig(p);
        c.setRomRaiderDir(rr.getPath());
        c = new AppConfig(p);
        Launcher l = new Launcher(p, c, bridge, 0);
        check("存在しない場所を拒否", refused(l).contains("見つかりません"));
        new File(rr, "runtime/bin").mkdirs();
        check("RomRaider.jarなしを拒否", refused(l).contains("RomRaider.jar"));
        Files.write(new File(rr, "RomRaider.jar").toPath(), new byte[0]);
        check("javaw.exeなしを拒否", refused(l).contains("javaw.exe"));
        File out = new File(p.data, "ran");
        File javaw = new File(rr, "runtime/bin/javaw.exe");
        Files.write(javaw.toPath(), ("#!/bin/sh\npwd > '" + out + "'\nprintf '%s\\n' \"$@\" >> '" + out + "'\nls '" + p.token + "' >> '" + out + "'\nmv '" + out + "' '" + out + "2'\nsleep 5\n").getBytes());
        javaw.setExecutable(true);
        check("rrbridge.jarなしを拒否", refused(l).contains("rrbridge.jar"));
        Files.write(bridge.toPath(), new byte[0]);
        try (java.net.ServerSocket busy = new java.net.ServerSocket(0)) { check("RomRaider起動中（既定ポート使用中）なら起動しない", refused(new Launcher(p, c, bridge, busy.getLocalPort())).contains("既に起動")); }
        if (AppPaths.WINDOWS) return; // 以下は偽の javaw.exe（シェル）を使う
        l.launch();
        File done = new File(out.getPath() + "2");
        check("起動した", until(done::isFile, 5000));
        List<String> got = Files.readAllLines(done.toPath());
        check("作業フォルダーと引数、起動前のcontrol.token", got.get(0).equals(rr.getCanonicalPath()) && got.contains("-javaagent:" + bridge) && got.contains("-Dromlogger.data=" + p.data) && got.get(got.size() - 2).equals("-logger") && got.get(got.size() - 1).equals(p.token.getPath()));
        check("二重に起動しない", refused(l).contains("既に起動"));
        Files.write(javaw.toPath(), "#!/bin/sh\nexit 7\n".getBytes());
        check("すぐに終わったら起動したと言わない", refused(new Launcher(p, c, bridge, 0)).contains("終了コード 7"));
    }

    static String refused(Launcher l) throws IOException { try { l.launch(); return ""; } catch (Launcher.Refused e) { return e.getMessage(); } }

    static void twoProcesses() throws Exception {
        File data = temp();
        Process first = child(data.getPath(), "net.neristal.rrbridge.app.Main", "run");
        java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(first.getInputStream(), StandardCharsets.UTF_8));
        String line;
        while ((line = r.readLine()) != null && !line.contains("Ctrl")) { }
        check("1つ目は動作", line != null && first.isAlive());
        Process second = child(data.getPath(), "net.neristal.rrbridge.app.Main", "run");
        check("2つ目は終了コード3で終わる", second.waitFor(20, java.util.concurrent.TimeUnit.SECONDS) && second.exitValue() == 3 && first.isAlive());
        first.destroyForcibly().waitFor();
        Process third = child(data.getPath(), "net.neristal.rrbridge.app.Main", "selftest");
        String text = FakeServer.read(third.getInputStream());
        check("selftest", third.waitFor() == 0 && text.contains("OK"));
    }
}
