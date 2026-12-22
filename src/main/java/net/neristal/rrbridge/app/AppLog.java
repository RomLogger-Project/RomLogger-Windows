package net.neristal.rrbridge.app;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** 上限付きログ（1MiB×2世代）。固定文・コード・例外クラス名だけを渡すこと。秘密と例外メッセージは渡さない。 */
final class AppLog {
    private static final long MAX = 1024 * 1024;
    private final File file;
    private String last;
    private int repeated;

    AppLog(AppPaths p) { file = new File(p.logs, "app.log"); }

    synchronized void write(String line) {
        if (line.equals(last)) { repeated++; return; } // 同じ失敗の繰り返しで溢れさせない
        String prefix = repeated > 0 ? AppPaths.time(System.currentTimeMillis()) + " (同じ内容 " + repeated + " 回)\n" : "";
        last = line;
        repeated = 0;
        try {
            AppPaths.mkdirs(file.getParentFile());
            if (file.length() > MAX) {
                File old = new File(file.getPath() + ".1");
                old.delete();
                file.renameTo(old);
            }
            FileOutputStream o = new FileOutputStream(file, true);
            try { o.write((prefix + AppPaths.time(System.currentTimeMillis()) + " " + line.replaceAll("[\\r\\n]+", " ") + "\n").getBytes(StandardCharsets.UTF_8)); }
            finally { o.close(); }
        } catch (java.io.IOException ignored) { /* ログが書けなくても本処理は続ける */ }
    }
}
