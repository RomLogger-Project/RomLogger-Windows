package net.neristal.rrbridge.app;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;

/**
 * RomRaider の起動引数へ書くパス。Windows の Java 8 は -javaagent と -D を ANSI コードページで読むため、
 * そこで表せない文字があるとエージェントが読み込まれず、RomRaider も起動しない。
 * その場合は RomLogger.cmd が環境変数で渡す短い名前（8.3形式）を使う。
 */
final class WindowsPath {
    private WindowsPath() {}

    /**
     * @param base      f を含むフォルダー（配布物の場所、または %LOCALAPPDATA%）
     * @param shortBase base の短い名前（ROMLOGGER_HOME_SHORT / ROMLOGGER_LOCALAPPDATA_SHORT）。無ければ null
     * @throws IOException 起動引数へ書けるパスが無いとき。文はそのまま利用者へ見せられる
     */
    static String forCommandLine(File f, File base, String shortBase) throws IOException {
        return forCommandLine(f, base, shortBase, Charset.forName(System.getProperty("sun.jnu.encoding", "US-ASCII")));
    }

    static String forCommandLine(File f, File base, String shortBase, Charset ansi) throws IOException {
        String path = f.getAbsolutePath(), prefix = base.getAbsolutePath();
        if (!prefix.endsWith(File.separator)) prefix += File.separator;
        if (ansi.newEncoder().canEncode(path)) return path;
        if (shortBase != null && !shortBase.isEmpty() && path.regionMatches(true, 0, prefix, 0, prefix.length())) {
            File s = new File(shortBase, path.substring(prefix.length()));
            if (ansi.newEncoder().canEncode(s.getPath()) && s.exists()) return s.getPath();
        }
        throw new IOException("フォルダー名にRomRaiderへ渡せない文字があります。RomLoggerフォルダーを C:\\RomLogger のような英数字だけの場所へ移してください: " + path);
    }
}
