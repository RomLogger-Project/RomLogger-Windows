package net.neristal.rrbridge.app;

import net.neristal.rrbridge.common.Json;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * journal/<run>.rlp（RLP1）を outbox へ取り込む。行の追加と読取位置の更新は1トランザクション。
 * おかしなファイルは読み飛ばさず、そのファイルだけ止めて errors() に出す。原本へは書かない。
 */
final class JournalImporter {
    private static final int BUFFER = 1024 * 1024, TAIL = 4096;

    private static final class Stop extends Exception {
        final boolean recheck; // true=次回も調べ直す（書込側の切り戻し等で直ることがある）
        Stop(String why, boolean recheck) { super(why); this.recheck = recheck; }
    }

    private static final class Seen { long length, since; }

    private final Binding binding;
    private final Outbox box;
    private final File dir;
    private final int maxLines;
    private final long tornGraceMs;
    private final Map<String, Seen> seen = new HashMap<String, Seen>();
    private final Map<String, String> errors = Collections.synchronizedMap(new LinkedHashMap<String, String>());
    private Set<String> allowed = Collections.emptySet();
    private long waiting;
    private boolean holdEcu;
    private final Set<String> dead = new HashSet<String>(), checked = new HashSet<String>(), verified = new HashSet<String>();

    JournalImporter(Binding binding, Outbox box) { this(binding, box, 500, 60000); }

    JournalImporter(Binding binding, Outbox box, int maxLines, long tornGraceMs) {
        this.binding = binding;
        this.box = box;
        this.dir = new File(binding.dir, "journal");
        this.maxLines = maxLines;
        this.tornGraceMs = tornGraceMs;
    }

    /** run_id → 理由。空なら正常 */
    Map<String, String> errors() { synchronized (errors) { return new LinkedHashMap<String, String>(errors); } }

    /** 許可したECU。空なら確かめない。ほかのECUの run は、許可されるまで取り込まずに表示する */
    void allowedEcus(List<String> ids) {
        allowed = new HashSet<String>();
        for (String id : ids) allowed.add(id.toUpperCase(java.util.Locale.ROOT));
    }

    /** ECUを確かめられない間、実ECUの run を取り込まない（合成の run は取り込む） */
    void holdEcu(boolean hold) { holdEcu = hold; }

    /** 台帳へ取り込んでいないバイト数。動作中のアプリの外から見るとき用 */
    static long behind(Binding b, Outbox box) throws Exception {
        File[] files = files(new File(b.dir, "journal"));
        long n = 0;
        if (files != null) for (File f : files)
            n += Math.max(0, f.length() - box.number("SELECT max(offset,coalesce(finished_length,0)) FROM journals WHERE run_id=?", f.getName().substring(0, 36)));
        return n;
    }

    /** まだ取り込んでいないものも含め、最初に始まった実ECUの run の ECU ID。無ければ null */
    String earliestEcu() {
        File[] files = files(dir);
        String at = null, ecu = null;
        if (files != null) for (File f : files) {
            byte[] b;
            try { b = read(f, 0, (int) Math.min(TAIL, f.length())); } catch (IOException unreadable) { continue; } // 取込時に表示する
            int lf = 0;
            while (lf < b.length && b[lf] != '\n') lf++;
            if (lf == b.length) continue;
            try {
                Map<String, String> h = header(f.getName().substring(0, 36), utf8(b, 0, lf));
                if (h.get("source_kind").equals("ecu") && h.get("ecu_id") != null && (at == null || h.get("started_at").compareTo(at) < 0)) { at = h.get("started_at"); ecu = h.get("ecu_id"); }
            } catch (Stop bad) { /* 取込時に表示する */ }
        }
        return ecu;
    }

    private static File[] files(File dir) { return dir.listFiles((d, n) -> n.matches(AppPaths.UUID_RE + "\\.rlp")); }

    /**
     * 全ファイルを1区切りずつ取り込む。続きがあれば true。
     * @param agentKnown エージェントの状態を取得できたか  @param activeRun 記録中の run（無ければ null）
     */
    boolean pass(boolean agentKnown, String activeRun) throws Exception {
        File[] files = files(dir);
        if (files == null) { box.waitingBytes = box.blockedBytes = 0; return false; }
        java.util.Arrays.sort(files);
        String newest = box.text("SELECT max(started_at) FROM journals");
        boolean more = false;
        waiting = 0;
        long blocked = 0;
        for (File f : files) {
            String run = f.getName().substring(0, 36);
            if (dead.contains(run)) { blocked += rest(f, run); continue; }
            try {
                more |= one(f, run, newest, agentKnown, activeRun);
                errors.remove(run);
            } catch (Stop s) {
                errors.put(run, s.getMessage());
                if (!s.recheck) dead.add(run);
                blocked += rest(f, run);
            }
        }
        box.waitingBytes = waiting;
        box.blockedBytes = blocked;
        return more;
    }

    private long rest(File f, String run) throws Exception { return Math.max(0, f.length() - box.number("SELECT offset FROM journals WHERE run_id=?", run)); }

    private boolean one(File f, String run, String newest, boolean agentKnown, String activeRun) throws Exception {
        long length = f.length(), now = System.currentTimeMillis();
        Map<String, String> j = box.row("SELECT * FROM journals WHERE run_id=?", run);
        long offset = j == null ? 0 : Long.parseLong(j.get("offset"));
        boolean finished = j != null && "1".equals(j.get("finished"));

        // 1回前の走査から残っている長さまでを読む。fsync前の行や、書込失敗で切り戻される行を取り込まないため
        Seen s = seen.get(run);
        if (s == null) seen.put(run, s = new Seen());
        long settled = Math.min(s.length, length);
        if (s.length != length || s.since == 0) { s.length = length; s.since = now; }

        if (length < offset) throw new Stop("計測原本が取込済みの位置より短くなっています（切り詰め）", true);
        if (offset > 0 && (settled > offset || length > offset && finished || checked.add(run))) verify(f, j, offset);
        if (finished) {
            if (length != Long.parseLong(j.get("finished_length"))) throw new Stop("終了済みの計測原本が変更されています", true);
            return false;
        }
        if (settled > offset) {
            byte[] chunk = read(f, offset, (int) Math.min(BUFFER, settled - offset));
            int end = lineEnd(chunk);
            if (end > 0) {
                long next = importLines(f, run, j, offset, chunk, end);
                waiting += length - next;
                return next < settled && next > offset;
            }
            if (chunk.length == BUFFER) throw new Stop("1行が長すぎます（形式不正）", false);
        }
        waiting += length - offset;
        // 残りは改行の無い書きかけだけ。runが終わったと分かり、しばらく変化が無ければ gap にする
        boolean over = agentKnown ? !run.equals(activeRun) : j != null && newest != null && newest.compareTo(j.get("started_at")) > 0;
        if (length > offset && settled == length && over && now - s.since >= tornGraceMs) tornTail(f, run, j, offset, length);
        return false;
    }

    private static int lineEnd(byte[] b) {
        for (int i = b.length - 1; i >= 0; i--) if (b[i] == '\n') return i + 1;
        return 0;
    }

    private static byte[] read(File f, long from, int n) throws IOException {
        byte[] b = new byte[n];
        RandomAccessFile r = new RandomAccessFile(f, "r");
        try { r.seek(from); r.readFully(b); } finally { r.close(); }
        return b;
    }

    /** 差し替え検出: 先頭行と、取込位置の直前4KiBが前回と同じか */
    private void verify(File f, Map<String, String> j, long offset) throws Exception {
        int tail = (int) Math.min(TAIL, offset);
        if (!hash(read(f, offset - tail, tail)).equals(j.get("tail_hash")) || !headerHash(f, j, offset).equals(j.get("header_hash")))
            throw new Stop("計測原本が取込後に差し替えられています", true);
    }

    private static String headerHash(File f, Map<String, String> j, long offset) throws Exception {
        byte[] b = read(f, 0, (int) Math.min(TAIL, offset));
        for (int i = 0; i < b.length; i++) if (b[i] == '\n') return hash(java.util.Arrays.copyOf(b, i));
        return ""; // 先頭行が無い（書きかけのまま終わったrun）
    }

    static String hash(byte[] b) throws Exception {
        StringBuilder s = new StringBuilder();
        for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) s.append(String.format("%02x", x & 255));
        return s.toString();
    }

    private static String utf8(byte[] b, int from, int to) throws Stop {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b, from, to - from)).toString();
        } catch (CharacterCodingException e) { throw new Stop("文字コードが不正です", false); }
    }

    private long importLines(File f, String run, Map<String, String> saved, long offset, byte[] chunk, int end) throws Exception {
        try { return box.tx(() -> {
            Map<String, String> j = saved;
            int at = 0, lines = 0;
            long unsent = 0, bytes = 0, held = 0;
            String captured = j == null ? null : j.get("last_captured");
            while (at < end && lines < maxLines) {
                int lf = at;
                while (chunk[lf] != '\n') lf++;
                String line = utf8(chunk, at, lf);
                try {
                    if (j == null) {
                        j = header(run, line);
                        if (holdEcu && j.get("source_kind").equals("ecu")) throw new Stop("ECUの確認ができないため、まだ取り込んでいません", true);
                        if (j.get("source_kind").equals("ecu") && j.get("ecu_id") != null && !allowed.isEmpty() && !allowed.contains(j.get("ecu_id").toUpperCase(java.util.Locale.ROOT)))
                            throw new Stop("登録した車両と違うECU（ID " + j.get("ecu_id") + "）の記録なので送っていません", true);
                        captured = j.get("started_at");
                        box.sql("INSERT INTO journals(run_id,header_hash,started_at,source_kind,ecu_id,offset,tail_hash,last_captured) VALUES(?,?,?,?,?,0,'',?)",
                                run, hash(java.util.Arrays.copyOfRange(chunk, at, lf)), captured, j.get("source_kind"), j.get("ecu_id"), captured);
                    } else if (line.startsWith("P\t")) profile(run, line);
                    else if (line.startsWith("R\t")) {
                        String[] c = record(j, line);
                        captured = c[6];
                        int size = c[8].getBytes(StandardCharsets.UTF_8).length;
                        // 保存できない値（\\u0000）や隔離済み定義の観測は、送信側を止めないよう最初から隔離する
                        String reason = c[8].contains("\\u0000") ? "LOCAL_NUL_CHARACTER"
                                : !c[5].equals("-") && box.number("SELECT count(*) FROM profiles WHERE profile_id=? AND state=2", c[5]) > 0 ? "PROFILE_QUARANTINED" : null;
                        if (box.number("SELECT count(*) FROM records WHERE record_id=?", c[1]) > 0) throw new Stop("記録IDが重複しています", false);
                        box.sql("INSERT INTO records(run_id,record_id,profile_id,state,size,body,reason) VALUES(?,?,?,?,?,?,?)",
                                run, c[1], c[5].equals("-") ? null : c[5], reason == null ? Outbox.PENDING : Outbox.QUARANTINED, size, c[8], reason);
                        if (reason == null) { unsent++; bytes += size; } else held++;
                    } else throw new Stop("行の種類が不正です", false);
                } catch (Stop bad) {
                    if (lines == 0) throw bad;
                    break; // 手前の正常な行は確定させ、次の走査で問題の行だけを報告する
                }
                at = lf + 1;
                lines++;
            }
            long next = offset + at;
            int tail = (int) Math.min(TAIL, next);
            box.sql("UPDATE journals SET offset=?,tail_hash=?,last_captured=?,unsent=unsent+?,unsent_bytes=unsent_bytes+?,quarantined=quarantined+? WHERE run_id=?",
                    next, hash(read(f, next - tail, tail)), captured, unsent, bytes, held, run);
            return next;
        }); }
        catch (Exception e) { verified.clear(); throw e; } // 書込みが取り消されたので覚えも消す
    }

    private Map<String, String> header(String run, String line) throws Stop {
        String[] c = line.split("\t", -1);
        if (c.length != 9 || !c[0].equals("H")) throw new Stop("先頭行が不正です", false);
        if (!c[1].equals("1")) throw new Stop("未対応の原本形式です", false);
        if (!c[2].equals(run)) throw new Stop("ファイル名とrun_idが一致しません", false);
        if (!c[3].equals(binding.deviceId) || !c[4].equals(binding.vehicleId)) throw new Stop("別の端末・車両の計測原本です", false);
        if (!c[7].equals("ecu") && !c[7].equals("synthetic")) throw new Stop("取得元が不正です", false);
        time(c[5]);
        Map<String, String> m = new HashMap<String, String>();
        m.put("started_at", c[5]);
        m.put("source_kind", c[7]);
        m.put("ecu_id", c[8].equals("-") ? null : c[8]);
        return m;
    }

    private static void time(String t) throws Stop {
        try { java.time.OffsetDateTime.parse(t); } catch (RuntimeException e) { throw new Stop("時刻が不正です", false); }
    }

    private static Map<String, Object> json(String s) throws Stop {
        try { return Json.parseObject(s); } catch (IllegalArgumentException e) { throw new Stop("JSONが不正です", false); }
    }

    private void profile(String run, String line) throws Exception {
        String[] c = line.split("\t", -1);
        if (c.length != 3 || !c[1].matches(AppPaths.UUID_RE)) throw new Stop("定義行が不正です", false);
        Map<String, Object> b = json(c[2]);
        if (!c[1].equals(b.get("profile_revision_id")) || !binding.deviceId.equals(b.get("device_id")) || !binding.vehicleId.equals(b.get("vehicle_id")))
            throw new Stop("定義行の割当が一致しません", false);
        String old = box.text("SELECT body FROM profiles WHERE profile_id=?", c[1]);
        if (old != null && !old.equals(c[2])) throw new Stop("同じ定義IDで内容が異なります", false);
        if (old == null) box.sql("INSERT INTO profiles(profile_id,run_id,body) VALUES(?,?,?)", c[1], run, c[2]);
    }

    /** 列: R record_id kind segment sequence profile captured_at source_kind body */
    private String[] record(Map<String, String> j, String line) throws Exception {
        String[] c = line.split("\t", -1);
        if (c.length != 9 || !c[1].matches(AppPaths.UUID_RE)) throw new Stop("記録行が不正です", false);
        Map<String, Object> b = json(c[8]);
        time(c[6]);
        if (!c[1].equals(b.get("record_id")) || !c[2].equals(b.get("kind")) || !c[6].equals(b.get("captured_at")) || !c[7].equals(b.get("source_kind")))
            throw new Stop("記録行の列と本文が一致しません", false);
        if (c[2].equals("observation")) {
            if (!c[5].equals(b.get("profile_revision_id")) || box.number("SELECT count(*) FROM profiles WHERE profile_id=?", c[5]) != 1)
                throw new Stop("観測の定義が見つかりません", false);
            if (!c[7].equals(j.get("source_kind"))) throw new Stop("観測の取得元がrunと一致しません", false);
            String ecu = j.get("ecu_id");
            List<Object> values = Json.list(b, "values");
            if (c[7].equals("ecu") && ecu != null && values != null)
                for (Object v : values) {
                    Object id = v instanceof Map ? ((Map<?, ?>) v).get("parameter_id") : null;
                    // 集合は同じ項目の書込みを省くだけ
                    if (id instanceof String && !verified.contains(ecu + "\t" + id)) {
                        box.sql("INSERT OR IGNORE INTO verified(ecu_id,parameter_id) VALUES(?,?)", ecu, id);
                        verified.add(ecu + "\t" + id);
                    }
                }
        }
        return c;
    }

    private void tornTail(File f, String run, Map<String, String> j, long offset, long length) throws Exception {
        String captured = j != null ? j.get("last_captured") : AppPaths.time(f.lastModified());
        String id = tornId(run, offset);
        String body = Json.write(Json.obj("kind", "gap", "record_id", id, "captured_at", captured, "source_kind", "agent",
                "event_type", "torn_tail", "data", Json.obj("discarded_bytes", length - offset)));
        box.tx(() -> {
            if (j == null) // 先頭行すら書ききれなかったrun
                box.sql("INSERT INTO journals(run_id,header_hash,started_at,source_kind,offset,tail_hash,last_captured) VALUES(?,'',?,'unknown',0,'',?)", run, captured, captured);
            int size = body.getBytes(StandardCharsets.UTF_8).length;
            box.sql("INSERT INTO records(run_id,record_id,size,body) VALUES(?,?,?,?)", run, id, size, body);
            box.sql("UPDATE journals SET finished=1,finished_length=?,unsent=unsent+1,unsent_bytes=unsent_bytes+? WHERE run_id=?", length, size, run);
            return null;
        });
    }

    /** run と位置から決まるID（取り直しても同じ記録になる）。UUIDv4 の形にする */
    static String tornId(String run, long offset) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(("rlp1-torn-tail:" + run + ":" + offset).getBytes(StandardCharsets.UTF_8)));
        return new UUID(b.getLong() & ~0xF000L | 0x4000L, b.getLong() & 0x3FFFFFFFFFFFFFFFL | 0x8000000000000000L).toString();
    }
}
