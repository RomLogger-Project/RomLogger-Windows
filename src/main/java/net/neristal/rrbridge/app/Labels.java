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
        Object state = a.recording("state"), reason = a.recording("reason"), hz = a.recording("recent_hz");
        String source = "synthetic".equals(a.status.get("source_kind")) ? "（試験用の合成データ）" : "";
        if ("recording".equals(state)) return "記録中" + source + (hz instanceof Number ? String.format("（毎秒 %.1f 回）", ((Number) hz).doubleValue()) : "");
        if ("no_binding".equals(reason)) return "未登録のため記録していません";
        if ("ecu_mismatch".equals(reason)) return "登録時と違うECUのため記録していません";
        if ("writer_locked".equals(reason)) return "別のRomRaiderが記録中のため記録していません";
        if ("write_error".equals(reason)) return "記録を保存できません。空き容量を確認してください";
        return "待機中（RomRaiderでロギングを開始すると記録します）";
    }

    static String server(AppService.View v) {
        return v.binding == null ? "未登録" : v.halted ? "再登録が必要です" : v.connected ? "正常" : "未接続";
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
        if (unknown(v) != null) b.append("、結果不明の変更があります");
        return b.toString();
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
