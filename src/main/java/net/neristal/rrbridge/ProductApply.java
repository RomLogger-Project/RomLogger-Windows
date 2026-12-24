package net.neristal.rrbridge;

import com.romraider.logger.ecu.EcuLogger;
import net.neristal.rrbridge.common.Json;

import javax.swing.JToggleButton;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 取得項目の切替（POST /v1/apply）。1件ずつ実行し、確認できなければ切替前の選択へ戻す。
 * 途中で利用者・ECUの側の変化を見つけたら、戻さずに local_override で終わる。
 */
final class ProductApply {
    static final int MAX_PARAMETERS = 20;
    static final double MIN_RATE_HZ = 2.0;
    private static final long OBSERVE_MS = 8000, VERIFY_MS = 10000, CSV_SETTLE_MS = 1500, MAX_DELAY_MS = 10000;
    private static final int REMEMBER = 1000;

    private static final class Command {
        final String id;
        final Map<String, String> plan;
        final long expires, requested = System.nanoTime();
        String state = "applying", reason;
        ProductRecorder.First first;
        Double rateHz;
        boolean reverted;
        Command(String id, Map<String, String> plan, long expires) { this.id = id; this.plan = plan; this.expires = expires; }
    }

    static final class Reply {
        final int code;
        final Map<String, Object> body;
        Reply(int code, Map<String, Object> body) { this.code = code; this.body = body; }
    }

    private static final class Failed extends Exception {
        final boolean revert;
        Failed(String reason, boolean revert) { super(reason); this.revert = revert; }
    }

    private final File profiles;
    private final ProductRecorder recorder;
    private final Map<String, Command> commands = new LinkedHashMap<String, Command>();
    private Command current;

    ProductApply(File data, ProductRecorder recorder) {
        profiles = new File(data, "profiles");
        this.recorder = recorder;
    }

    synchronized boolean inProgress() { return current != null; }

    synchronized Map<String, Object> state(String commandId) {
        Command c = commands.get(commandId);
        if (c == null) return null;
        return Json.obj("command_id", c.id, "state", c.state, "reason", c.reason,
                "profile_revision_id", c.first == null ? null : c.first.profileId, "segment_id", c.first == null ? null : c.first.segmentId,
                "first_observation_at", c.first == null ? null : c.first.capturedAt, "rate_hz", c.rateHz, "reverted", c.reverted);
    }

    private static Reply rejected(String reason) { return new Reply(409, Json.obj("result", "rejected", "reason", reason)); }

    /** @throws IllegalArgumentException 形式が不正（400） */
    synchronized Reply request(Map<String, Object> body) throws Exception {
        String id = Json.str(body, "command_id");
        List<Object> list = Json.list(body, "parameters");
        if (!ProductRecorder.isUuid(id) || !ProductRecorder.isUuid(Json.str(body, "plan_revision_id")) || list == null || list.isEmpty())
            throw new IllegalArgumentException("bad apply request");
        final long expires;
        try { expires = OffsetDateTime.parse(String.valueOf(Json.str(body, "expires_at"))).toInstant().toEpochMilli(); }
        catch (DateTimeParseException e) { throw new IllegalArgumentException("bad expires_at"); }
        final Map<String, String> plan = new LinkedHashMap<String, String>();
        for (Object o : list) {
            if (!(o instanceof Map)) throw new IllegalArgumentException("bad parameter");
            @SuppressWarnings("unchecked") Map<String, Object> p = (Map<String, Object>) o;
            String pid = Json.str(p, "id"), unit = Json.str(p, "unit");
            if (pid == null || unit == null || plan.put(pid, unit) != null) throw new IllegalArgumentException("bad parameter");
        }
        if (commands.containsKey(id)) return new Reply(200, Json.obj("result", "duplicate"));
        if (expires <= System.currentTimeMillis()) return rejected("expired");
        if (current != null) return rejected("busy");
        if (plan.size() > MAX_PARAMETERS) return rejected("too_many_parameters");
        if (!recorder.hasLease()) return rejected("no_binding");
        final EcuLogger lg = Agent.logger();
        if (lg == null || !lg.isLogging()) return rejected("not_logging");
        if (!recorder.recordingLive()) return rejected("not_recording");
        final long requested = System.nanoTime();
        String problem = ProductAgent.onEdt(new java.util.concurrent.Callable<String>() { public String call() throws Exception {
            ProductCatalog c = ProductCatalog.read(lg);
            for (Map.Entry<String, String> e : plan.entrySet()) {
                ProductCatalog.Item i = c.items.get(e.getKey());
                if (i == null || i.type == 2) return "unknown_parameter";
                if (!ProductCatalog.units(i.data).contains(e.getValue())) return "unknown_unit";
            }
            return null;
        } });
        if (problem != null) return rejected(problem);
        // 画面が固まっていて遅れた要求は、アプリ側が既に「結果不明」と判断しているので実行しない
        if (System.nanoTime() - requested > MAX_DELAY_MS * 1000000L) return rejected("busy");
        final Command c = new Command(id, plan, expires);
        if (commands.size() >= REMEMBER) commands.remove(commands.keySet().iterator().next());
        commands.put(id, c);
        current = c;
        Thread t = new Thread(new Runnable() { public void run() { execute(c, lg); } }, "RomLogger-apply");
        t.setDaemon(true);
        t.start();
        return new Reply(202, Json.obj("result", "accepted"));
    }

    private void execute(Command c, EcuLogger lg) {
        String reason = null;
        boolean reverted = false;
        try {
            new Switch(c, lg).run();
        } catch (Failed e) {
            reason = e.getMessage();
            reverted = e.revert;
        } catch (Throwable e) {
            reason = "internal_error";
            Agent.log("apply " + c.id + ": " + e);
        } finally {
            recorder.expect(null);
            synchronized (this) {
                c.state = reason == null ? "verified" : "failed";
                c.reason = reason;
                c.reverted = reverted;
                current = null;
            }
            Agent.log("apply " + c.id + " " + c.state + (reason == null ? "" : " " + reason + " reverted=" + reverted) + " rate_hz=" + c.rateHz);
            prune();
        }
    }

    /** 1回の切替。失敗は Failed（revert = 実際に戻せたか）で返す */
    private final class Switch {
        final Command c;
        final EcuLogger lg;
        final String ecuId, planned;
        String original;
        File backup;
        boolean restartCsv;

        Switch(Command c, EcuLogger lg) {
            this.c = c;
            this.lg = lg;
            ecuId = ProductCatalog.ecuId(lg);
            planned = ProductCatalog.signature(c.plan);
        }

        void run() throws Exception {
            String[] xml = ProductAgent.onEdt(new java.util.concurrent.Callable<String[]>() { public String[] call() throws Exception {
                ProductCatalog now = ProductCatalog.read(lg);
                String protocol = lg.getSettings().getLoggerProtocol(); // 違うと RomRaider が確認ダイアログを出す
                return new String[]{now.signature(), now.backupXml(protocol), now.planXml(protocol, c.plan)};
            } });
            original = xml[0];
            backup = write("before-" + c.id + ".xml", xml[1]);
            File plan = write("plan-" + c.id + ".xml", xml[2]);
            try {
                stopCsv();
                String loaded = load(plan, original, planned, c.plan);
                if ("expired".equals(loaded) || "apply_delayed".equals(loaded)) throw new Failed(loaded, false); // まだ何も変えていない
                if (loaded != null) fail(loaded);
                waitFirst();
                startCsv();
                verify();
            } catch (Failed e) {
                throw e;
            } catch (Exception e) {
                // 確認できない計画を残さない。利用者が変えていれば load が見分けて戻さない
                Agent.log("apply " + c.id + ": " + e);
                fail("internal_error");
            } finally {
                startCsv();
            }
        }

        private void waitFirst() throws Exception {
            long end = System.nanoTime() + OBSERVE_MS * 1000000L;
            while (true) {
                ProductRecorder.First f = recorder.firstExpected();
                if (f != null && f.durable()) {
                    synchronized (ProductApply.this) { c.first = f; c.state = "applied"; }
                    return;
                }
                if (overridden()) throw new Failed("local_override", false);
                if (System.nanoTime() > end) fail("no_observation");
                Stream.sleep(100);
            }
        }

        private void verify() throws Exception {
            long n = recorder.observations(), begin = System.nanoTime();
            while (System.nanoTime() - begin < VERIFY_MS * 1000000L) {
                Stream.sleep(200);
                if (overridden()) throw new Failed("local_override", false);
            }
            double rate = (recorder.observations() - n) * 1e9 / (System.nanoTime() - begin);
            synchronized (ProductApply.this) { c.rateHz = Math.round(rate * 100) / 100.0; }
            if (rate < MIN_RATE_HZ) fail("rate_too_low");
            if (!recorder.savedAfter(c.first)) fail("not_recorded");
        }

        private void fail(String reason) throws Exception {
            if (reason.equals("local_override")) throw new Failed(reason, false);
            stopCsv();
            String r = load(backup, planned, original, null);
            if ("local_override".equals(r)) throw new Failed(r, false);
            Stream.sleep(CSV_SETTLE_MS);
            throw new Failed(reason, r == null);
        }

        /**
         * 画面の選択が before のままなら f を読み込む。確認と読込は同じEDTイベントで行い、間に利用者の操作を挟ませない。
         * @return null=選択が after になった、local_override=読む前に変わっていた、load_failed
         */
        private String load(final File f, final String before, final String after, final Map<String, String> expect) throws Exception {
            return ProductAgent.onEdt(new java.util.concurrent.Callable<String>() { public String call() throws Exception {
                // load_failed の後は選択が途中で止まっている可能性があるので、戻すときは before を問わない
                boolean untouched = ProductCatalog.read(lg).signature().equals(before) || expect == null && loadFailed;
                if (!untouched || environmentChanged()) return "local_override";
                if (expect != null && System.currentTimeMillis() >= c.expires) return "expired";
                if (expect != null && System.nanoTime() - c.requested > MAX_DELAY_MS * 1000000L) return "apply_delayed";
                recorder.expect(expect);
                boolean ok = lg.loadUserProfile(f.getAbsolutePath()) && ProductCatalog.read(lg).signature().equals(after);
                loadFailed = !ok;
                return ok ? null : "load_failed";
            } });
        }
        private boolean loadFailed;

        private boolean environmentChanged() {
            String now = ProductCatalog.ecuId(lg);
            return Agent.logger() != lg || !lg.isLogging() || (ecuId == null ? now != null : !ecuId.equals(now));
        }

        private boolean overridden() throws Exception {
            return ProductAgent.onEdt(new java.util.concurrent.Callable<Boolean>() { public Boolean call() throws Exception {
                return environmentChanged() || !ProductCatalog.read(lg).signature().equals(planned);
            } });
        }

        private void stopCsv() throws Exception { if (setCsv(false)) restartCsv = true; }
        private void startCsv() throws Exception { if (restartCsv) { restartCsv = false; setCsv(true); } }

        /** @return 状態を変えたら true */
        private boolean setCsv(final boolean on) throws Exception {
            return ProductAgent.onEdt(new java.util.concurrent.Callable<Boolean>() { public Boolean call() {
                JToggleButton b = Agent.fileButton();
                if (b == null || b.isSelected() == on || on && !lg.isLogging()) return false;
                b.doClick();
                return true;
            } });
        }
    }

    private File write(String name, String xml) throws IOException {
        profiles.mkdirs();
        File f = new File(profiles, name);
        Files.write(f.toPath(), xml.getBytes(StandardCharsets.US_ASCII));
        return f;
    }

    /** 新しい40件だけ残す */
    private void prune() {
        File[] fs = profiles.listFiles();
        if (fs == null || fs.length <= 40) return;
        Arrays.sort(fs, new Comparator<File>() { public int compare(File a, File b) { return Long.compare(b.lastModified(), a.lastModified()); } });
        for (int i = 40; i < fs.length; i++) if (fs[i].getName().matches("(plan|before)-.*\\.xml")) fs[i].delete();
    }
}
