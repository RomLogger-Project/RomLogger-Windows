package net.neristal.rrbridge.app.remote;

import net.neristal.rrbridge.app.Binding;
import net.neristal.rrbridge.common.Json;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 遠隔要求の実行台帳（commands.db）。command_id は1回しか登録できず、登録済みのものは二度と実行しない。
 * report は本文ごと保存し、再送でも report_id と全バイトが変わらない。状態と report は同じトランザクションで確定する。
 */
final class CommandJournal implements AutoCloseable {
    /** 正常系の順序。Server は飛び越しを409にするので、間を埋めて積む */
    private static final List<String> CHAIN = Arrays.asList("received", "applying", "applied_unverified", "verified");
    static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    static final class Command {
        String id, action, planRevisionId, state, reason, runId;
        Map<String, Object> lease;
        long updatedAt;
    }

    static final class Report {
        String id, commandId, state, profileRevisionId, body;
        long createdAt;
        int attempts;
    }

    private final Binding binding;
    private final Connection db;

    CommandJournal(Binding binding, File file) throws Exception {
        this.binding = binding;
        Class.forName("org.sqlite.JDBC");
        db = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
        try {
            Statement s = db.createStatement();
            try {
                s.execute("PRAGMA synchronous=FULL");
                s.execute("PRAGMA busy_timeout=5000");
                s.execute("CREATE TABLE IF NOT EXISTS commands(seq INTEGER PRIMARY KEY AUTOINCREMENT, command_id TEXT NOT NULL UNIQUE,"
                        + "action TEXT, plan_revision_id TEXT, lease TEXT NOT NULL, state TEXT NOT NULL, reason TEXT, run_id TEXT,"
                        + "acknowledged INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
                s.execute("CREATE TABLE IF NOT EXISTS reports(seq INTEGER PRIMARY KEY AUTOINCREMENT, report_id TEXT NOT NULL UNIQUE,"
                        + "command_id TEXT NOT NULL, state TEXT NOT NULL, profile_revision_id TEXT, body TEXT NOT NULL, created_at INTEGER NOT NULL,"
                        + "delivery TEXT NOT NULL DEFAULT 'pending', attempts INTEGER NOT NULL DEFAULT 0, last_error TEXT, UNIQUE(command_id,state))");
                s.execute("CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
            } finally { s.close(); }
        } catch (SQLException e) { db.close(); throw e; }
    }

    /** 新しい要求を最初の状態（received/rejected/expired）と report ごと登録する。登録済みなら何もせず false */
    synchronized boolean insert(Map<String, Object> lease, String state, String reason, long now) throws SQLException {
        begin();
        try {
            String id = Json.str(lease, "command_id");
            int n = update("INSERT OR IGNORE INTO commands(command_id,action,plan_revision_id,lease,state,reason,updated_at) VALUES(?,?,?,?,?,?,?)",
                    id, Json.str(lease, "action"), Json.str(lease, "plan_revision_id"), Json.write(lease), state, reason, now);
            if (n == 1) { queue(id, state, null, reason, now); put("last_command_id", id); }
            db.commit();
            return n == 1;
        } finally { end(); }
    }

    /** 状態を進め、途中の状態も含めて report を積む。確定するまで呼び出し側は動作しない */
    synchronized void advance(Command c, String state, String profileRevisionId, String reason, String runId, long now) throws SQLException {
        advance(c, state, profileRevisionId, reason, runId, null, now);
    }

    /** @param appliedPlan null でなければ「適用中の計画」として同時に確定する */
    synchronized void advance(Command c, String state, String profileRevisionId, String reason, String runId, Map<String, Object> appliedPlan, long now) throws SQLException {
        begin();
        try {
            for (int i = CHAIN.indexOf(c.state) + 1; i < CHAIN.indexOf(state); i++) queue(c.id, CHAIN.get(i), i >= 2 ? profileRevisionId : null, null, now);
            queue(c.id, state, profileRevisionId, reason, now);
            update("UPDATE commands SET state=?,reason=?,run_id=COALESCE(?,run_id),updated_at=? WHERE command_id=?", state, reason, runId, now, c.id);
            if (appliedPlan != null) put("applied_plan", Json.write(appliedPlan));
            db.commit();
        } finally { end(); }
    }

    /** Server が受け付けない要求を、報告なしで端末側だけ終わらせる */
    synchronized void closeLocally(Command c, String reason, long now) throws SQLException {
        update("UPDATE commands SET state='failed',reason=?,updated_at=? WHERE command_id=?", reason, now, c.id);
    }

    /** 進行中（結果が決まっていない）の要求。同時に1件まで */
    synchronized Command open() throws SQLException { return first("WHERE state IN ('received','applying','applied_unverified') ORDER BY seq"); }
    synchronized Command last() throws SQLException { return first("ORDER BY seq DESC"); }
    synchronized Command get(String id) throws SQLException { return first("WHERE command_id=?", id); }
    /** 利用者がまだ確認していない結果不明の要求 */
    synchronized List<Command> unknown() throws SQLException { return commands("WHERE state='unknown' AND acknowledged=0 ORDER BY seq"); }

    synchronized boolean acknowledge(String id) throws SQLException {
        return update("UPDATE commands SET acknowledged=1 WHERE command_id=? AND state='unknown'", id) == 1;
    }

    synchronized List<Report> pending() throws SQLException {
        PreparedStatement s = prepare("SELECT report_id,command_id,state,profile_revision_id,body,created_at,attempts FROM reports WHERE delivery='pending' ORDER BY seq");
        try {
            ResultSet r = s.executeQuery();
            List<Report> out = new ArrayList<Report>();
            while (r.next()) {
                Report p = new Report();
                p.id = r.getString(1); p.commandId = r.getString(2); p.state = r.getString(3); p.profileRevisionId = r.getString(4);
                p.body = r.getString(5); p.createdAt = r.getLong(6); p.attempts = r.getInt(7);
                out.add(p);
            }
            return out;
        } finally { s.close(); }
    }

    /** pending / sent / undeliverable */
    synchronized String delivery(String commandId, String state) throws SQLException {
        return text("SELECT delivery FROM reports WHERE command_id=? AND state=?", commandId, state);
    }

    synchronized void delivered(Report r) throws SQLException { update("UPDATE reports SET delivery='sent',last_error=NULL WHERE report_id=?", r.id); }
    synchronized void undeliverable(Report r, String error) throws SQLException { update("UPDATE reports SET delivery='undeliverable',last_error=? WHERE report_id=?", error, r.id); }
    /** 登録できない profile を証拠にした報告を取り下げ、要求を結果不明にする。証拠の要らない結果（失敗・結果不明）が控えていればそれを送る */
    synchronized void unproven(Report r, String error, String reason, long now) throws SQLException {
        begin();
        try {
            update("UPDATE reports SET delivery='undeliverable',last_error=? WHERE command_id=? AND delivery='pending' AND profile_revision_id IS NOT NULL", error, r.commandId);
            if (text("SELECT 1 FROM reports WHERE command_id=? AND delivery='pending'", r.commandId) == null) {
                queue(r.commandId, "unknown", null, reason, now);
                update("UPDATE commands SET state='unknown',reason=?,acknowledged=0,updated_at=? WHERE command_id=?", reason, now, r.commandId);
            }
            db.commit();
        } finally { end(); }
    }
    synchronized void retried(Report r, String error) throws SQLException { update("UPDATE reports SET attempts=attempts+1,last_error=? WHERE report_id=?", error, r.id); }
    /** 登録済み要求が再配送されたとき、保存済みの report をそのまま送り直す */
    synchronized void resend(String commandId) throws SQLException { update("UPDATE reports SET delivery='pending' WHERE command_id=?", commandId); }

    synchronized String meta(String key) throws SQLException { return text("SELECT value FROM meta WHERE key=?", key); }
    synchronized void put(String key, String value) throws SQLException {
        if (value == null) update("DELETE FROM meta WHERE key=?", key);
        else update("INSERT INTO meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", key, value);
    }

    @Override public synchronized void close() throws SQLException { db.close(); }

    // ---- 内部 ----
    private void queue(String commandId, String state, String profile, String reason, long now) throws SQLException {
        String id = UUID.randomUUID().toString();
        String body = Json.write(Json.obj("protocol_version", 1, "device_id", binding.deviceId, "vehicle_id", binding.vehicleId,
                "command_id", commandId, "report_id", id, "state", state, "observed_profile_revision_id", profile,
                "result_reason", reason, "reported_at", TIME.format(Instant.ofEpochMilli(now))));
        update("INSERT OR IGNORE INTO reports(report_id,command_id,state,profile_revision_id,body,created_at) VALUES(?,?,?,?,?,?)", id, commandId, state, profile, body, now);
    }

    private Command first(String where, Object... args) throws SQLException {
        List<Command> l = commands(where + " LIMIT 1", args);
        return l.isEmpty() ? null : l.get(0);
    }

    private List<Command> commands(String where, Object... args) throws SQLException {
        PreparedStatement s = prepare("SELECT command_id,action,plan_revision_id,lease,state,reason,run_id,updated_at FROM commands " + where, args);
        try {
            ResultSet r = s.executeQuery();
            List<Command> out = new ArrayList<Command>();
            while (r.next()) {
                Command c = new Command();
                c.id = r.getString(1); c.action = r.getString(2); c.planRevisionId = r.getString(3); c.lease = Json.parseObject(r.getString(4));
                c.state = r.getString(5); c.reason = r.getString(6); c.runId = r.getString(7); c.updatedAt = r.getLong(8);
                out.add(c);
            }
            return out;
        } finally { s.close(); }
    }

    private String text(String sql, Object... args) throws SQLException {
        PreparedStatement s = prepare(sql, args);
        try { ResultSet r = s.executeQuery(); return r.next() ? r.getString(1) : null; } finally { s.close(); }
    }

    private int update(String sql, Object... args) throws SQLException {
        PreparedStatement s = prepare(sql, args);
        try { return s.executeUpdate(); } finally { s.close(); }
    }

    private PreparedStatement prepare(String sql, Object... args) throws SQLException {
        PreparedStatement s = db.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
        return s;
    }

    private void begin() throws SQLException { db.setAutoCommit(false); }
    /** commit 済みなら rollback は何もしない */
    private void end() throws SQLException { try { db.rollback(); } finally { db.setAutoCommit(true); } }
}
