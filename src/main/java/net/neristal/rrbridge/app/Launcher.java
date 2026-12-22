package net.neristal.rrbridge.app;

import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 既存のRomRaiderを、エージェント付きで起動する。RomRaider側のファイルは変更しない。 */
final class Launcher {
    /** RomRaider自身が二重起動の判定に使うポート（EditorLoggerCommunication.PORT） */
    static final int ROMRAIDER_PORT = 23272;

    static final class Refused extends Exception { Refused(String message) { super(message); } }

    private final AppPaths paths;
    private final AppConfig config;
    private final File bridgeJar;
    private final int romRaiderPort;
    private Process started;

    Launcher(AppPaths paths, AppConfig config, File bridgeJar) { this(paths, config, bridgeJar, ROMRAIDER_PORT); }
    Launcher(AppPaths paths, AppConfig config, File bridgeJar, int romRaiderPort) {
        this.paths = paths;
        this.config = config;
        this.bridgeJar = bridgeJar;
        this.romRaiderPort = romRaiderPort;
    }

    /** romlogger-app.jar と同じ場所の rrbridge.jar */
    static File defaultBridge() {
        try { return new File(new File(Launcher.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParentFile(), "rrbridge.jar"); }
        catch (Exception e) { return new File("rrbridge.jar").getAbsoluteFile(); }
    }

    static String problem(File dir) {
        if (!dir.isAbsolute() || !dir.isDirectory()) return "RomRaiderのフォルダーが見つかりません";
        if (!new File(dir, "RomRaider.jar").isFile()) return "選んだフォルダーに RomRaider.jar がありません";
        if (!new File(dir, "runtime/bin/javaw.exe").isFile()) return "選んだフォルダーに runtime\\bin\\javaw.exe がありません（RomRaider同梱のJavaが必要です）";
        return null;
    }

    static List<String> command(File dir, String bridgeJar, String data) {
        return new ArrayList<String>(Arrays.asList(new File(dir, "runtime/bin/javaw.exe").getPath(),
                "-javaagent:" + bridgeJar, "-Dromlogger.data=" + data,
                "-Djava.library.path=lib/windows/32", "-Dawt.useSystemAAFontSettings=lcd", "-Dswing.aatext=true",
                "-Xms64M", "-Xmx512M", "-jar", "RomRaider.jar", "-logger"));
    }

    synchronized void launch() throws Refused, IOException {
        File dir = new File(config.romRaiderDir());
        String bad = problem(dir);
        if (bad != null) throw new Refused(bad);
        if (!bridgeJar.isFile()) throw new Refused("rrbridge.jar がアプリと同じ場所にありません。配布物を展開し直してください");
        if (started != null && started.isAlive() || AgentView.fetch(AgentView.client(config)).running || portInUse())
            throw new Refused("RomRaiderは既に起動しています。記録されていない場合は、RomRaiderを終了してからこのボタンで起動してください");
        config.controlToken(); // 起動前に必ず作る
        String bridge, data;
        try {
            bridge = WindowsPath.forCommandLine(bridgeJar, bridgeJar.getAbsoluteFile().getParentFile(), System.getenv("ROMLOGGER_HOME_SHORT"));
            data = WindowsPath.forCommandLine(paths.data, paths.data.getAbsoluteFile().getParentFile(), System.getenv("ROMLOGGER_LOCALAPPDATA_SHORT"));
        } catch (IOException e) { throw new Refused(e.getMessage()); }
        started = new ProcessBuilder(command(dir, bridge, data)).directory(dir).redirectErrorStream(true)
                .redirectOutput(new File(AppPaths.WINDOWS ? "NUL" : "/dev/null")).start();
        started.getOutputStream().close();
        try {
            if (started.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) && started.exitValue() != 0)
                throw new Refused("RomRaiderがすぐに終了しました（終了コード " + started.exitValue() + "）。いつもの方法でRomRaiderを起動できるか確かめてください");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private boolean portInUse() {
        try { new ServerSocket(romRaiderPort, 1, java.net.InetAddress.getByName("127.0.0.1")).close(); return false; } catch (IOException e) { return true; }
    }
}
