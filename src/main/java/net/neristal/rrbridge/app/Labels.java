package net.neristal.rrbridge.app;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/** 状態を利用者向けの日本語にする。 */
final class Labels {
    private Labels() {}

    static String recording(AgentView a) {
        if (a.status == null) return a.running ? "RomRaiderの記録機能から応答を得られません" : "RomRaiderは起動していません";
        Object state = a.recording("state"), reason = a.recording("reason"), hz = a.recording("recent_hz"), drops = a.recording("drop_count");
        String source = "synthetic".equals(a.status.get("source_kind")) ? "（試験用の合成データ）" : "";
        if ("recording".equals(state)) return "記録中" + source + (hz instanceof Number ? String.format("（毎秒 %.1f 回）", ((Number) hz).doubleValue()) : "")
                + (drops instanceof Number && ((Number) drops).longValue() > 0 ? "、保存できなかった計測 " + drops + " 件" : "");
        if ("no_binding".equals(reason)) return "未登録のため記録していません";
        if ("vehicle_changed".equals(reason)) return "計測中に別の車両で登録されたため記録していません。RomRaiderの計測を止めて、始め直してください";
        if ("ecu_mismatch".equals(reason)) return "登録時と違うECUのため記録していません";
        if ("writer_locked".equals(reason)) return "別のRomRaiderが記録中のため記録していません";
        if ("write_error".equals(reason)) return "記録を保存できません。空き容量を確認してください";
        if (Boolean.FALSE.equals(a.status.get("ready"))) return "RomRaiderの準備中です（続くときは、この版のRomRaiderに対応していない可能性があります）";
        Object broken = a.status.get("handler_error_count");
        if (a.logging()) return broken instanceof Number && ((Number) broken).longValue() > 0 ? "計測値を処理できず、記録できていません（logs の agent.log を管理者へ送ってください）"
                : "計測値を待っています（ECUの応答と、RomRaiderで選んだ項目を確かめてください）";
        return "待機中（RomRaiderでロギングを開始すると記録します）";
    }

    static String server(AppService.View v) {
        return v.binding == null ? "未登録" : v.halted ? "再登録が必要です" : v.connected ? v.linkError ? "応答あり（送信に失敗しています）" : "正常" : "未接続";
    }

    static String unsent(Outbox.Totals t) {
        return t.unsent + " 件" + (t.waitingBytes < 0 ? "（確認中）" : t.waitingBytes > 0 ? "（ほかに取込待ちの記録があります）" : t.blockedBytes > 0 ? "（ほかに取り込めない記録があります。エラーを確かめてください）" : "");
    }

    static String local(String utc) {
        if (utc == null) return "まだありません";
        try { return OffsetDateTime.parse(utc).atZoneSameInstant(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")); }
        catch (RuntimeException e) { return "不明"; }
    }

    static String remote(AppService.View v) {
        if (v.remote == null) return v.remoteEnabled ? "有効（確認の開始待ち）" : "無効";
        StringBuilder b = new StringBuilder(v.remoteEnabled ? "有効" : "無効");
        Object last = v.remote.get("last_command");
        if (last instanceof Map && ((Map<?, ?>) last).get("state") != null) {
            Map<?, ?> m = (Map<?, ?>) last;
            b.append("、前回: ").append(command(String.valueOf(m.get("state")))).append(m.get("reason") == null ? "" : "（" + m.get("reason") + "）");
        }
        String now = v.remoteEnabled ? trouble(v.remote.get("last_result")) : "";
        if (unknown(v) != null) b.append("、結果不明の変更があります");
        else if (!now.isEmpty()) b.append("、").append(now);
        return b.toString();
    }

    /** 計画を受け取れない状態のときだけ文を返す */
    private static String trouble(Object lastResult) {
        String r = String.valueOf(lastResult);
        if (r.equals("action_required")) return "前の変更の結果がServerで未確定のため、次の計画を受け取れません。Serverの管理者に確定を依頼してください";
        if (r.contains("STALE_CLIENT_STATE")) return "PCの時計が過去へ戻ったため、計画を確認できません。PCの時刻を確かめてください";
        if (r.equals("server_state_unknown")) return "Serverにこの端末の変更履歴がありません。Serverの管理者に確認してください";
        return r.matches("(reconcile|claim|report):.*") ? "計画の確認に失敗しています（" + r + "）" : "";
    }

    /** 利用者の確認を待っている、結果不明の command_id。無ければ null */
    static String unknown(AppService.View v) {
        Object l = v.remote == null ? null : v.remote.get("unknown");
        if (!(l instanceof List) || ((List<?>) l).isEmpty()) return null;
        Object first = ((List<?>) l).get(0);
        if (first instanceof Map) first = ((Map<?, ?>) first).get("command_id") != null ? ((Map<?, ?>) first).get("command_id") : ((Map<?, ?>) first).get("id");
        return first instanceof String ? (String) first : null;
    }

    private static String command(String s) {
        switch (s) {
            case "received": return "受信";
            case "applying": return "適用中";
            case "applied_unverified": return "適用済み（確認中）";
            case "verified": return "適用済み";
            case "rejected": return "拒否";
            case "failed": return "失敗";
            case "expired": return "期限切れ";
            case "cancelled": return "取消";
            case "unknown": return "結果不明";
            default: return s;
        }
    }
}
