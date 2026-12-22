package net.neristal.rrbridge.app;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 割当1つ分の未送信台帳（SQLite、WAL、synchronous=FULL）。
 * records には未送信（state=0）と隔離（state=2）だけを置き、ACK確定した行は同じトランザクションで消して件数に移す。原本は journal に残る。
 */
final class Outbox implements AutoCloseable {
    static final int PENDING = 0, REGISTERED = 1, QUARANTINED = 2;

    static final class Rec {
        final long id;
        final String recordId, profileId, body;
        final int size;
        Rec(long id, String recordId, String profileId, String body, int size) { this.id = id; this.recordId = recordId; this.profileId = profileId; this.body = body; this.size = size; }
    }

    static final class Batch {
        final String runId;
        final List<Rec> records;
        Batch(String runId, List<Rec> records) { this.runId = runId; this.records = records; }
    }

    static final class Totals {
        long unsent, unsentBytes, acked, quarantined;
        /** 原本にあってまだ台帳へ取り込んでいないバイト数。-1 = まだ調べていない */
        long waitingBytes = -1;
        /** エラーのため取り込めないバイト数 */
        long blockedBytes;
        String lastSync;
    }

    interface Work<T> { T run() throws Exception; }

    private final Connection db;
    volatile long waitingBytes = -1, blockedBytes;

    Outbox(File file) throws Exception {
        AppPaths.mkdirs(file.getParentFile());
        db = DriverManager.getConnection("jdbc:sqlite:" + file.getPath());
        try {
            sql("PRAGMA busy_timeout=5000");
            if (!"wal".equalsIgnoreCase(text("PRAGMA journal_mode=WAL"))) throw new SQLException("WAL_REQUIRED");
            sql("PRAGMA synchronous=FULL");
            long version = number("PRAGMA user_version");
            if (version == 0) tx(() -> {
                sql("CREATE TABLE IF NOT EXISTS journals(run_id TEXT PRIMARY KEY, header_hash TEXT NOT NULL, started_at TEXT NOT NULL, source_kind TEXT NOT NULL, ecu_id TEXT,"
                    + " offset INTEGER NOT NULL, tail_hash TEXT NOT NULL, last_captured TEXT NOT NULL, finished INTEGER NOT NULL DEFAULT 0, finished_length INTEGER,"
                    + " unsent INTEGER NOT NULL DEFAULT 0, unsent_bytes INTEGER NOT NULL DEFAULT 0, acked INTEGER NOT NULL DEFAULT 0, quarantined INTEGER NOT NULL DEFAULT 0)");
                sql("CREATE TABLE IF NOT EXISTS profiles(profile_id TEXT PRIMARY KEY, run_id TEXT NOT NULL, state INTEGER NOT NULL DEFAULT 0, body TEXT NOT NULL, reason TEXT)");
                sql("CREATE TABLE IF NOT EXISTS records(id INTEGER PRIMARY KEY AUTOINCREMENT, run_id TEXT NOT NULL, record_id TEXT NOT NULL UNIQUE, profile_id TEXT,"
                    + " state INTEGER NOT NULL DEFAULT 0, size INTEGER NOT NULL, body TEXT NOT NULL, reason TEXT)");
                sql("CREATE INDEX IF NOT EXISTS records_pending ON records(run_id,id) WHERE state=0");
                sql("CREATE TABLE IF NOT EXISTS verified(ecu_id TEXT NOT NULL, parameter_id TEXT NOT NULL, PRIMARY KEY(ecu_id,parameter_id))");
                sql("CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT NOT NULL)");
                sql("PRAGMA user_version=1");
                return null;
            });
            else if (version != 1) throw new SQLException("UNSUPPORTED_OUTBOX_VERSION");
        } catch (Exception e) { db.close(); throw e; }
    }

    // ---- 小さなSQL補助（呼び出し側は tx か synchronized の中） ----
    synchronized <T> T tx(Work<T> w) throws Exception {
        db.setAutoCommit(false);
        boolean ok = false;
        try { T r = w.run(); db.commit(); ok = true; return r; }
        finally {
            try { if (!ok) db.rollback(); } finally { db.setAutoCommit(true); }
        }
    }

    synchronized int sql(String q, Object... args) throws SQLException {
        try (PreparedStatement s = bind(q, args)) { s.execute(); return Math.max(0, s.getUpdateCount()); }
    }

    private PreparedStatement bind(String q, Object... args) throws SQLException {
        PreparedStatement s = db.prepareStatement(q);
        try { for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]); } catch (SQLException e) { s.close(); throw e; }
        return s;
    }

    synchronized String text(String q, Object... args) throws SQLException {
        try (PreparedStatement s = bind(q, args); ResultSet r = s.executeQuery()) { return r.next() ? r.getString(1) : null; }
    }

    synchronized long number(String q, Object... args) throws SQLException {
        String t = text(q, args);
        return t == null ? 0 : Long.parseLong(t);
    }

    /** 1行を列名→値で返す。無ければ null */
    synchronized Map<String, String> row(String q, Object... args) throws SQLException {
        try (PreparedStatement s = bind(q, args); ResultSet r = s.executeQuery()) {
            if (!r.next()) return null;
            Map<String, String> m = new HashMap<String, String>();
            for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) m.put(r.getMetaData().getColumnName(i), r.getString(i));
            return m;
        }
    }

    synchronized List<String> column(String q, Object... args) throws SQLException {
        List<String> l = new ArrayList<String>();
        try (PreparedStatement s = bind(q, args); ResultSet r = s.executeQuery()) { while (r.next()) l.add(r.getString(1)); }
        return l;
    }

    String meta(String k) throws SQLException { return text("SELECT v FROM meta WHERE k=?", k); }
    void meta(String k, String v) throws SQLException {
        if (v == null) sql("DELETE FROM meta WHERE k=?", k);
        else sql("INSERT INTO meta(k,v) VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v", k, v);
    }

    // ---- 送信側 ----
    /** 未登録の定義を古い順に1件。無ければ null（profile_id, body） */
    /** @param skip 今は送らない run */
    Map<String, String> nextProfile(Collection<String> skip) throws SQLException {
        return row("SELECT profile_id,run_id,body FROM profiles WHERE state=0 AND run_id NOT IN (" + marks(skip) + ") ORDER BY rowid LIMIT 1", skip.toArray());
    }

    private static String marks(Collection<String> l) { return String.join(",", Collections.nCopies(l.size(), "?")); }

    boolean profileRegistered(String id) throws SQLException { return number("SELECT count(*) FROM profiles WHERE profile_id=? AND state=1", id) == 1; }

    void profileState(String id, int state) throws SQLException { sql("UPDATE profiles SET state=? WHERE profile_id=?", state, id); }

    /** 定義が恒久的に拒否された: その定義を使う観測ごと隔離する（本文は残す） */
    void quarantineProfile(String id, String reason) throws Exception {
        tx(() -> {
            sql("UPDATE profiles SET state=2,reason=? WHERE profile_id=?", reason, id);
            for (String run : column("SELECT DISTINCT run_id FROM records WHERE state=0 AND profile_id=?", id)) {
                long n = number("SELECT count(*) FROM records WHERE state=0 AND run_id=? AND profile_id=?", run, id);
                long bytes = number("SELECT sum(size) FROM records WHERE state=0 AND run_id=? AND profile_id=?", run, id);
                sql("UPDATE journals SET unsent=unsent-?,unsent_bytes=unsent_bytes-?,quarantined=quarantined+? WHERE run_id=?", n, bytes, n, run);
            }
            sql("UPDATE records SET state=2,reason=? WHERE state=0 AND profile_id=?", "PROFILE_" + reason, id);
            return null;
        });
    }

    /** 1run分の次のバッチ。newest なら最新run、そうでなければ最古runから、run内は記録順。無ければ null */
    synchronized Batch nextBatch(boolean newest, int maxRecords, int maxBytes, Collection<String> skip) throws SQLException {
        String run = text("SELECT run_id FROM journals WHERE unsent>0 AND run_id NOT IN (" + marks(skip) + ") ORDER BY started_at " + (newest ? "DESC" : "ASC") + ",rowid " + (newest ? "DESC" : "ASC") + " LIMIT 1", skip.toArray());
        if (run == null) return null;
        List<Rec> l = new ArrayList<Rec>();
        int bytes = 0;
        try (PreparedStatement s = bind("SELECT id,record_id,profile_id,body,size FROM records WHERE run_id=? AND state=0 ORDER BY id LIMIT ?", run, maxRecords); ResultSet r = s.executeQuery()) {
            while (r.next()) {
                bytes += r.getInt(5) + 1;
                if (!l.isEmpty() && bytes > maxBytes) break;
                l.add(new Rec(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getInt(5)));
            }
        }
        return l.isEmpty() ? null : new Batch(run, l);
    }

    void ack(String run, List<Rec> list) throws Exception {
        tx(() -> {
            long n = 0, bytes = 0;
            for (Rec r : list) if (sql("DELETE FROM records WHERE id=? AND state=0", r.id) == 1) { n++; bytes += r.size; }
            sql("UPDATE journals SET unsent=unsent-?,unsent_bytes=unsent_bytes-?,acked=acked+? WHERE run_id=?", n, bytes, n, run);
            meta("last_sync", AppPaths.time(System.currentTimeMillis()));
            return null;
        });
    }

    void quarantine(String run, Rec r, String reason) throws Exception {
        tx(() -> {
            if (sql("UPDATE records SET state=2,reason=? WHERE id=? AND state=0", reason, r.id) == 1)
                sql("UPDATE journals SET unsent=unsent-1,unsent_bytes=unsent_bytes-?,quarantined=quarantined+1 WHERE run_id=?", r.size, run);
            return null;
        });
    }

    /** 隔離した記録と定義を未送信へ戻す。送れないと分かっている記録（端末側の判定）は戻さない */
    long requeue() throws Exception {
        return tx(() -> {
            sql("UPDATE profiles SET state=0,reason=NULL WHERE state=2");
            long total = 0;
            String where = " FROM records WHERE state=2 AND reason NOT LIKE 'LOCAL_%' AND run_id=?";
            for (String run : column("SELECT run_id FROM journals WHERE quarantined>0")) {
                long n = number("SELECT count(*)" + where, run), bytes = number("SELECT sum(size)" + where, run);
                sql("UPDATE journals SET unsent=unsent+?,unsent_bytes=unsent_bytes+?,quarantined=quarantined-? WHERE run_id=?", n, bytes, n, run);
                total += n;
            }
            sql("UPDATE records SET state=0,reason=NULL WHERE state=2 AND reason NOT LIKE 'LOCAL_%'");
            return total;
        });
    }

    synchronized Totals totals() throws SQLException {
        Totals t = new Totals();
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT coalesce(sum(unsent),0),coalesce(sum(unsent_bytes),0),coalesce(sum(acked),0),coalesce(sum(quarantined),0) FROM journals")) {
            r.next();
            t.unsent = r.getLong(1); t.unsentBytes = r.getLong(2); t.acked = r.getLong(3); t.quarantined = r.getLong(4);
        }
        t.lastSync = meta("last_sync");
        t.waitingBytes = waitingBytes;
        t.blockedBytes = blockedBytes;
        return t;
    }

    @Override public synchronized void close() throws SQLException { db.close(); }
}
