package net.neristal.rrbridge;

import net.neristal.rrbridge.common.Json;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 計測原本 RLP1（docs/design/w1_product_architecture.md §3）を書く。RomRaider のクラスは参照しない。
 * sample() は RomRaider の配信スレッドから呼ばれる: 行を作ってキューへ積むだけで、I/O も例外送出もしない。
 * ファイルへ触るのは書込スレッド（flush）と管理スレッド（tick: 割当と writer.lock）だけ。
 */
final class ProductRecorder {
    static final int SAMPLE_LIMIT = 20000;
    private static final int BATCH = 2000;
    private static final int RING = 512;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    /** RomRaider 側への依頼（試験では差し替える） */
    interface Gui {
        /** 画面処理（EDT）が一区切りついた後に実行する。項目の組の入替えは1つのEDTイベント内で終わる */
        void afterCurrentEvent(Runnable r);
        /** 次の周期で現在の項目一覧を ECU へ要求し直させる */
        void requestFreshPoll();
    }

    /** writer.lock を持っている間の割当 */
    private static final class Lease {
        final String deviceId, vehicleId;
        final File dir;
        final RandomAccessFile lockFile;
        final FileLock lock;
        final AtomicInteger unwritten = new AtomicInteger();
        volatile Set<String> ecuIds;

        Lease(String deviceId, String vehicleId, File dir, RandomAccessFile lockFile, FileLock lock) {
            this.deviceId = deviceId;
            this.vehicleId = vehicleId;
            this.dir = dir;
            this.lockFile = lockFile;
            this.lock = lock;
        }

        void close() {
            try { lock.release(); } catch (IOException ignore) {}
            try { lockFile.close(); } catch (IOException ignore) {}
        }
    }

    private static final class Run {
        final String id = uuid(), ecuId, sourceKind;
        final Lease lease;
        final File file;
        long sequence = 0;
        String segmentId, profileId;
        String[] segmentKey;
        final Set<String> omitted = new HashSet<String>();
        long emptySamples = 0;
        /** 書込スレッド専用: fsync 済みの長さ */
        long committed = 0;
        volatile long syncedSequence = -1;
        /** 原本が外から消された・短くされた。この run へは二度と書かない */
        volatile boolean lost;

        Run(Lease lease, String ecuId, String sourceKind) {
            this.lease = lease;
            this.ecuId = ecuId;
            this.sourceKind = sourceKind;
            this.file = new File(new File(lease.dir, "journal"), id + ".rlp");
        }
    }

    private static final class Row {
        final Run run;
        final String line;
        final long sequence;
        Row(Run run, String line, long sequence) { this.run = run; this.line = line; this.sequence = sequence; }
    }

    /** 計画適用後の最初の観測 */
    static final class First {
        final String segmentId, profileId, capturedAt;
        private final Run run;
        private final long sequence;
        First(Run run, long sequence, String capturedAt) {
            this.run = run;
            this.sequence = sequence;
            this.capturedAt = capturedAt;
            segmentId = run.segmentId;
            profileId = run.profileId;
        }
        boolean durable() { return run.syncedSequence >= sequence; }
    }

    private final File data;
    private final String agentVersion, liveSource;
    private final Gui gui;
    private final ConcurrentLinkedQueue<Row> queue = new ConcurrentLinkedQueue<Row>();
    private final AtomicInteger queued = new AtomicInteger();
    private final Object ioLock = new Object();
    private final List<Row> pending = new ArrayList<Row>();

    // 管理スレッド専用
    private final List<Lease> retiring = new ArrayList<Lease>();
    private int unreadable;

    // 以下 this で保護
    private Lease lease;
    private String leaseProblem = "no_binding";
    private Run run;
    private boolean closed;
    private long stoppedAt;
    private String[] lastKey;
    private long lastEpoch;
    private boolean transition = true, settled, polled;
    private int barrier, extra;
    private long settledAt, polledAt, skipped;
    /** 観測にできなかった応答の数（gap の種類→件数）。次の観測の直前か run の終わりに gap として残す */
    private final Map<String, Long> missed = new LinkedHashMap<String, Long>();
    private final ArrayDeque<Long> badFrames = new ArrayDeque<Long>();
    private String mismatch;
    /** 今の計測（開始から停止まで）で最初に応答を受けた割当の車両。途中で別の車両に変わったら、計測を始め直すまで記録しない */
    private String loggingVehicle;
    private String fingerprint = "unknown";
    private Map<String, String> expected;
    private First first;
    private final long[] ring = new long[RING];
    private long observations, ringFrom;

    private volatile long dropCount;
    private volatile String lastObservedAt, lastFsyncAt, lastError;
    private volatile boolean writeFailed;

    ProductRecorder(File data, String agentVersion, String liveSource, Gui gui) {
        this.data = data;
        this.agentVersion = agentVersion;
        this.liveSource = liveSource;
        this.gui = gui;
    }

    void startWriter() {
        Thread t = new Thread(new Runnable() { public void run() {
            while (true) {
                try { Stream.sleep(flush() ? 100 : 20); }
                catch (Throwable e) { Stream.sleep(500); }
            }
        } }, "RomLogger-journal");
        t.setDaemon(true);
        t.start();
    }

    // ---------- 割当と単一Writer（管理スレッド） ----------
    void tick() {
        Properties p = Util.loadProps(new File(data, "binding.properties"));
        String device = p.getProperty("device_id", "").trim(), vehicle = p.getProperty("vehicle_id", "").trim();
        boolean valid = isUuid(device) && isUuid(vehicle);
        Set<String> ecus = new HashSet<String>();
        for (String s : p.getProperty("ecu_ids", "").split(",")) if (!s.trim().isEmpty()) ecus.add(s.trim().toUpperCase(Locale.ROOT));

        Lease current;
        synchronized (this) { current = lease; }
        // アプリの置換と重なった一瞬の読取失敗で run を切らない
        unreadable = valid ? 0 : unreadable + 1;
        if (current != null && unreadable == 1) return;
        if (current != null && valid && current.deviceId.equals(device) && current.vehicleId.equals(vehicle)) {
            current.ecuIds = ecus;
        } else {
            if (current != null) {
                synchronized (this) { endRun("binding_changed"); lease = null; leaseProblem = "no_binding"; }
                retiring.add(current);
            }
            if (valid) {
                Lease next = null;
                String problem = null;
                for (Lease r : retiring) if (r.deviceId.equals(device) && r.vehicleId.equals(vehicle)) next = r;
                if (next != null) retiring.remove(next);
                else try {
                    next = acquire(device, vehicle);
                    if (next == null) problem = "writer_locked";
                } catch (IOException e) {
                    problem = "write_error";
                    lastError = "writer.lock: " + e;
                }
                if (next != null) next.ecuIds = ecus;
                synchronized (this) {
                    if (closed) { if (next != null) next.close(); return; }
                    if (problem != null && !problem.equals(leaseProblem)) Agent.log("recording blocked: " + problem);
                    missed.clear(); // 前の割当で数えた件数
                    badFrames.clear();
                    lease = next;
                    leaseProblem = problem;
                    // 前の割当（別の車両かもしれない）の値を新しい割当の状態として見せない
                    lastObservedAt = null;
                    dropCount = 0;
                    ringFrom = observations;
                }
            } else synchronized (this) { leaseProblem = "no_binding"; }
        }
        // 旧割当の未書込みが残っている間はロックを離さない
        for (int i = retiring.size() - 1; i >= 0; i--)
            if (retiring.get(i).unwritten.get() == 0) retiring.remove(i).close();
    }

    private Lease acquire(String device, String vehicle) throws IOException {
        File dir = new File(new File(data, "bindings"), device);
        new File(dir, "journal").mkdirs();
        RandomAccessFile raf = new RandomAccessFile(new File(dir, "writer.lock"), "rw");
        FileLock lock = null;
        try { lock = raf.getChannel().tryLock(); }
        catch (OverlappingFileLockException sameJvm) { lock = null; }
        finally { if (lock == null) raf.close(); }
        return lock == null ? null : new Lease(device, vehicle, dir, raf, lock);
    }

    synchronized void setFingerprint(String f) { if (f != null) fingerprint = f; }

    // ---------- 観測 ----------
    /**
     * 応答1件。values の NaN は「値なし」。epoch は単位・登録の変更通知の回数（組と単位が同じに見える変化を見逃さないため）。
     * now は処理時刻、at は応答が作られた時刻。
     */
    synchronized void sample(long at, long now, String ecuId, String[] ids, String[] names, String[] units, double[] values, long epoch, List<String> externalIds) {
        if (closed || lease == null) return;
        // 停止時刻より前に作られて遅れて届いた応答は次のrunへ入れない（時計が戻ったときは無視）
        if (stoppedAt > now) stoppedAt = now;
        if (at <= stoppedAt) return;
        if (run != null && run.ecuId == null) endRun("logging_start");
        if (loggingVehicle == null) loggingVehicle = lease.vehicleId;
        if (vehicleChanged()) return;
        // 壊れた応答の直後に作られた Response の中身は前回の値。新しい測定として残さない
        boolean stale = false;
        while (!badFrames.isEmpty() && badFrames.peek() <= at) { badFrames.poll(); stale = true; }
        if (stale) { missed("bad_frame"); return; }
        String ecu = ecuId == null ? "-" : field(ecuId);
        Set<String> allowed = lease.ecuIds;
        if (!allowed.isEmpty() && !allowed.contains(ecu.toUpperCase(Locale.ROOT))) {
            endRun("ecu_mismatch");
            mismatch = ecu;
            return;
        }
        mismatch = null;
        if (run != null && !run.ecuId.equals(ecu)) endRun("ecu_changed");

        String[] key = key(ids, names, units);
        if (epoch != lastEpoch || !Arrays.equals(key, lastKey)) {
            lastKey = key;
            lastEpoch = epoch;
            beginTransition();
        }
        if (transition) {
            // 高速ポーリング中の RomRaider は、項目が変わった直後の周期に「前の項目の応答」を新しい項目へ割り当てる
            // （同じ長さだとチェックサムでも見つからない）。画面処理が終わってから要求し直させ、その時点までの応答と次の2件を捨てる。
            if (settledAt > now) settledAt = now;
            if (polledAt > now) polledAt = now;
            if (!settled || at <= settledAt) { skipped++; return; }
            if (!polled) { polled = true; polledAt = now; gui.requestFreshPoll(); skipped++; return; }
            if (at <= polledAt || extra > 0) { if (at > polledAt) extra--; skipped++; return; }
            // 再初期化の途中は新旧の同じIDが並ぶことがある（ids は整列済み）
            boolean duplicate = false;
            for (int i = 1; i < ids.length; i++) if (ids[i].equals(ids[i - 1])) duplicate = true;
            if (ids.length == 0 || duplicate || expected != null && !expected.equals(units(ids, units))) { skipped++; return; }
            transition = false;
        }
        if (run == null) {
            run = new Run(lease, ecu, liveSource);
            startRun(now, Json.obj("skipped_samples", skipped, "external_ids_not_recorded", new ArrayList<String>(externalIds)));
            skipped = 0;
        } else if (skipped > 0) emitSkipped(now);
        observe(at, now, ids, names, units, values);
    }

    /** 通信スレッドから、その周期の Response が作られる前に呼ばれる */
    synchronized void badFrame(long at) {
        if (badFrames.size() < 1000) badFrames.add(at);
    }

    /** 観測にできなかった応答を1件数える */
    synchronized void missed(String gap) { missed(gap, 1); }

    private void missed(String gap, long n) {
        Long old = missed.get(gap);
        missed.put(gap, (old == null ? 0 : old) + n);
    }

    private void beginTransition() {
        transition = true;
        settled = false;
        polled = false;
        extra = 2;
        final int n = ++barrier;
        gui.afterCurrentEvent(new Runnable() { public void run() {
            synchronized (ProductRecorder.this) {
                if (n != barrier) return;
                settled = true;
                settledAt = System.currentTimeMillis();
            }
        } });
    }

    private void emitSkipped(long now) {
        event(now, "gap", "profile_transition", Json.obj("skipped_samples", skipped));
        skipped = 0;
    }

    private void startRun(long now, Map<String, Object> startData) {
        put("H\t1\t" + run.id + "\t" + run.lease.deviceId + "\t" + run.lease.vehicleId + "\t" + time(now) + "\t" + field(agentVersion)
                + "\t" + run.sourceKind + "\t" + (run.ecuId == null ? "-" : run.ecuId), -1);
        event(now, "event", "logging_start", startData);
    }

    /** run が開いている状態で1観測を積む */
    private void observe(long at, long now, String[] ids, String[] names, String[] units, double[] values) {
        String[] segmentKey = Arrays.copyOf(key(ids, names, units), ids.length * 3 + 1);
        segmentKey[ids.length * 3] = fingerprint;
        if (!Arrays.equals(segmentKey, run.segmentKey)) {
            emitEmpty(now);
            run.segmentKey = segmentKey;
            run.segmentId = uuid();
            run.profileId = uuid();
            run.omitted.clear();
            List<Object> ps = new ArrayList<Object>();
            for (int i = 0; i < ids.length; i++) ps.add(Json.obj("parameter_id", ids[i], "name", names[i], "unit", units[i]));
            put("P\t" + run.profileId + "\t" + Json.write(Json.obj("protocol_version", 1, "device_id", run.lease.deviceId, "vehicle_id", run.lease.vehicleId,
                    "profile_revision_id", run.profileId, "logger_definition_fingerprint", fingerprint, "parameters", ps)), -1);
        }
        List<Object> vs = new ArrayList<Object>();
        List<String> missing = new ArrayList<String>();
        for (int i = 0; i < ids.length; i++) {
            if (Double.isNaN(values[i]) || Double.isInfinite(values[i])) { if (run.omitted.add(ids[i])) missing.add(ids[i]); }
            else vs.add(Json.obj("parameter_id", ids[i], "value", values[i]));
        }
        if (!missing.isEmpty()) event(now, "event", "value_unavailable", Json.obj("parameter_ids", missing));
        if (vs.isEmpty()) { run.emptySamples++; return; }
        if (queued.get() >= SAMPLE_LIMIT) { missed("queue_overflow"); dropCount++; return; }
        emitEmpty(now);
        emitMissed(now);
        String id = uuid(), captured = time(at);
        long seq = run.sequence++;
        put("R\t" + id + "\tobservation\t" + run.segmentId + "\t" + seq + "\t" + run.profileId + "\t" + captured + "\t" + run.sourceKind + "\t"
                + Json.write(Json.obj("kind", "observation", "record_id", id, "segment_id", run.segmentId, "sequence", seq, "captured_at", captured,
                "source_kind", run.sourceKind, "profile_revision_id", run.profileId, "values", vs)), seq);
        lastObservedAt = captured;
        ring[(int) (observations++ % RING)] = System.nanoTime();
        if (expected != null && first == null) first = new First(run, seq, captured);
    }

    private void emitEmpty(long now) {
        if (run.emptySamples > 0) event(now, "gap", "no_finite_value", Json.obj("skipped_samples", run.emptySamples));
        run.emptySamples = 0;
    }

    private void emitMissed(long now) {
        for (Map.Entry<String, Long> e : missed.entrySet()) event(now, "gap", e.getKey(), Json.obj("dropped_samples", e.getValue()));
        missed.clear();
    }

    private void event(long now, String kind, String type, Map<String, Object> eventData) {
        String id = uuid(), at = time(now), source = "synthetic".equals(run.sourceKind) ? "synthetic" : "agent";
        Map<String, Object> r = Json.obj("kind", kind, "record_id", id, "captured_at", at, "source_kind", source);
        if (run.segmentId != null) r.put("segment_id", run.segmentId);
        r.put("event_type", type);
        r.put("data", eventData);
        put("R\t" + id + "\t" + kind + "\t" + (run.segmentId == null ? "-" : run.segmentId) + "\t-\t-\t" + at + "\t" + source + "\t" + Json.write(r), -1);
    }

    private void put(String line, long sequence) {
        run.lease.unwritten.incrementAndGet();
        queued.incrementAndGet();
        queue.add(new Row(run, line, sequence));
    }

    /** 実行中の run に付帯イベントを残す（run が無ければ捨てる） */
    synchronized void note(String type, Map<String, Object> eventData) {
        if (run != null && run.ecuId != null) event(System.currentTimeMillis(), "event", type, eventData);
    }

    private void endRun(String reason) {
        if (run != null) {
            long now = System.currentTimeMillis();
            if (skipped > 0) emitSkipped(now);
            emitEmpty(now);
            if (!run.lost) emitMissed(now); // 書けない run に書くと件数が消える。次の run に残す
            event(now, "event", "logging_stop", Json.obj("reason", reason));
            run = null;
        }
        skipped = 0;
        lastKey = null; // 次の run は先頭の応答から境目の規則を適用する
    }

    private boolean vehicleChanged() { return lease != null && loggingVehicle != null && !loggingVehicle.equals(lease.vehicleId); }

    synchronized void loggingStopped() {
        loggingVehicle = null;
        if (run != null && run.ecuId == null) return; // 自己試験
        endRun("logging_stopped");
        mismatch = null;
        badFrames.clear();
        stoppedAt = System.currentTimeMillis();
    }

    // ---------- 計画適用 ----------
    /** 期待する組（ID→単位）を設定する。その組になるまで記録しない。null で解除 */
    synchronized void expect(Map<String, String> set) {
        expected = set;
        first = null;
        if (set != null) beginTransition();
    }

    synchronized First firstExpected() { return first; }
    /** first と同じ run で、その後の観測も保存できているか */
    synchronized boolean savedAfter(First f) { return run == f.run && !writeFailed && f.run.syncedSequence > f.sequence; }
    synchronized long observations() { return observations; }
    synchronized boolean recordingLive() { return run != null && run.ecuId != null; }
    synchronized boolean hasLease() { return lease != null; }

    // ---------- 自己試験 ----------
    /** @return run_id。始められなければ null */
    String selftest(final int count, final int hz) {
        final Run mine;
        synchronized (this) {
            if (closed || lease == null || run != null) return null;
            run = mine = new Run(lease, null, "synthetic");
            startRun(System.currentTimeMillis(), Json.obj("selftest", true, "count", count, "hz", hz));
        }
        final String[] ids = {"TEST_MRP", "TEST_RPM", "TEST_TPS"}, names = {"Selftest Manifold Rel Pressure", "Selftest Engine Speed", "Selftest Throttle"}, units = {"kPa", "rpm", "%"};
        Thread t = new Thread(new Runnable() { public void run() {
            for (int i = 0; i < count; i++) {
                double w = (1 + Math.sin(i / 10.0)) / 2;
                synchronized (ProductRecorder.this) {
                    if (ProductRecorder.this.run != mine) return;
                    long now = System.currentTimeMillis();
                    observe(now, now, ids, names, units, new double[]{Math.round(-60 + 120 * w), Math.round(800 + 2500 * w), Math.round(500 + 4000 * w) / 100.0});
                }
                Stream.sleep(1000 / hz);
            }
            synchronized (ProductRecorder.this) { if (ProductRecorder.this.run == mine) endRun("selftest_finished"); }
        } }, "RomLogger-selftest");
        t.setDaemon(true);
        t.start();
        return mine.id;
    }

    // ---------- 書込 ----------
    /** 1回分を追記して fsync する。失敗した行は pending に残り、次回そのまま再試行する。@return 書いたら true */
    boolean flush() throws IOException {
        synchronized (ioLock) {
            if (pending.isEmpty()) {
                Row r;
                while (pending.size() < BATCH && (r = queue.peek()) != null && (pending.isEmpty() || r.run == pending.get(0).run)) pending.add(queue.poll());
                if (pending.isEmpty()) return false;
            }
            Run r = pending.get(0).run;
            List<String> lines = new ArrayList<String>(pending.size());
            long seq = -1;
            for (Row row : pending) { lines.add(row.line); seq = Math.max(seq, row.sequence); }
            if (r.lost) { discardPending(r); return true; }
            try {
                append(r.file, r, lines);
            } catch (JournalLost e) {
                // 待っても戻らない。この run だけ諦め、以後の計測を止めない
                Agent.log("journal of run " + r.id + " was deleted or shortened outside the agent; continuing in a new run");
                lastError = "journal: " + e.getMessage();
                writeFailed = false;
                r.lost = true;
                synchronized (this) { if (run == r) endRun("journal_lost"); }
                discardPending(r);
                return true;
            } catch (IOException e) {
                if (!writeFailed) Agent.log("journal write failed (retrying, nothing discarded): " + e);
                writeFailed = true;
                lastError = "journal: " + e;
                throw e;
            }
            if (writeFailed) Agent.log("journal write recovered");
            writeFailed = false;
            lastFsyncAt = time(System.currentTimeMillis());
            if (seq >= 0) r.syncedSequence = seq;
            r.lease.unwritten.addAndGet(-pending.size());
            queued.addAndGet(-pending.size());
            pending.clear();
            return true;
        }
    }

    private static final class JournalLost extends IOException { JournalLost() { super("deleted or shortened outside the agent"); } }

    /** lost の run の行を捨て、観測の件数を次の run の gap に残す */
    private void discardPending(Run r) {
        long samples = 0;
        for (Row row : pending) if (row.sequence >= 0) samples++;
        synchronized (this) { if (samples > 0) missed("journal_lost", samples); dropCount += samples; }
        r.lease.unwritten.addAndGet(-pending.size());
        queued.addAndGet(-pending.size());
        pending.clear();
    }

    private static void append(File file, Run r, List<String> lines) throws IOException {
        // フォルダーごと見えないとき（ドライブの切断など）は戻り得るので、下の通常の失敗として再試行する
        if (r.committed > 0 && file.getParentFile().isDirectory() && file.length() < r.committed) throw new JournalLost();
        RandomAccessFile raf = new RandomAccessFile(file, "rw");
        try {
            // 前回の失敗で切り戻しきれなかった書きかけを、fsync 済みの長さまで戻す
            if (raf.length() < r.committed) throw new JournalLost();
            if (raf.length() > r.committed) raf.setLength(r.committed);
            Stream.appendDurably(raf, lines);
            r.committed = raf.length();
        } finally {
            raf.close();
        }
    }

    /** JVM終了時。書ける分だけ書いてロックを離す */
    void close() {
        synchronized (this) {
            if (closed) return;
            endRun("agent_exit");
            closed = true;
        }
        long end = System.nanoTime() + 3000000000L;
        try { while (System.nanoTime() < end && flush()) { } } catch (Throwable ignore) {}
    }

    // ---------- 状態 ----------
    /** 直近10秒の観測の取得速度。取れていなければ 0 */
    synchronized double recentHz() {
        long now = System.nanoTime(), oldest = now;
        int n = 0;
        for (long i = observations - 1; i >= ringFrom && n < RING; i--, n++) {
            long t = ring[(int) (i % RING)];
            if (now - t > 10000000000L) break;
            oldest = t;
        }
        return n < 2 ? 0 : (n - 1) * 1e9 / Math.max(1, now - oldest);
    }

    synchronized String sourceKind() { return run == null ? liveSource : run.sourceKind; }

    synchronized Map<String, Object> status() {
        String reason = lease == null ? leaseProblem : writeFailed ? "write_error" : vehicleChanged() ? "vehicle_changed" : mismatch != null ? "ecu_mismatch" : null;
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("state", reason != null ? "blocked" : run != null ? "recording" : "idle");
        m.put("reason", reason);
        m.put("device_id", lease == null ? null : lease.deviceId);
        m.put("run_id", run == null ? null : run.id);
        m.put("segment_id", run == null ? null : run.segmentId);
        m.put("profile_revision_id", run == null ? null : run.profileId);
        m.put("last_observed_at", lastObservedAt);
        m.put("recent_hz", Math.round(recentHz() * 100) / 100.0);
        m.put("drop_count", dropCount);
        m.put("queue", queued.get());
        m.put("last_fsync_at", lastFsyncAt);
        m.put("last_error", lastError);
        return m;
    }

    // ---------- 補助 ----------
    static boolean isUuid(String s) { return s != null && s.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"); }
    static String time(long ms) { return TIME.format(Instant.ofEpochMilli(ms)); }
    private static String uuid() { return UUID.randomUUID().toString(); }
    private static String field(String s) { return Stream.cleanField(s); }

    private static String[] key(String[] ids, String[] names, String[] units) {
        String[] k = new String[ids.length * 3];
        for (int i = 0; i < ids.length; i++) { k[i * 3] = ids[i]; k[i * 3 + 1] = names[i]; k[i * 3 + 2] = units[i]; }
        return k;
    }

    private static Map<String, String> units(String[] ids, String[] units) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        for (int i = 0; i < ids.length; i++) m.put(ids[i], units[i]);
        return m;
    }
}
