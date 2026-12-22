package net.neristal.rrbridge.app;

import net.neristal.rrbridge.app.remote.RemotePlanClient;
import net.neristal.rrbridge.common.Json;

import java.awt.GraphicsEnvironment;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** 入口。引数なし=画面、pair / status / run / selftest = コマンド。秘密は引数で受け取らない。 */
public final class Main {
    private static final PrintStream OUT = System.out;
    /** 参照を手放すと、新しい Java では GC がロックを閉じてしまう */
    private static AppLock held;

    /** RemotePlanClient（app.remote）を RemoteRunner として渡す。Gate の判断は AppService.Session が持つ */
    static final RemoteRunner.Factory REMOTE = (b, server, agent, gate, commandsDb) -> {
        final RemotePlanClient client = new RemotePlanClient(b, server, agent, new RemotePlanClient.Gate() {
            @Override public boolean remoteEnabled() { return gate.remoteEnabled(); }
            @Override public boolean suspendRemote() { return gate.suspendRemote(); }
            @Override public boolean profileRegistered(String id) { return gate.profileRegistered(id); }
        }, commandsDb);
        return new RemoteRunner() {
            @Override public long pollOnce() throws Exception { return client.pollOnce(); }
            @Override public Map<String, Object> status() { return client.status(); }
            @Override public void acknowledgeUnknown(String id) throws Exception { client.acknowledgeUnknown(id); }
            @Override public void close() { client.close(); }
        };
    };

    /** 同じデータディレクトリでの多重起動を防ぐ。取れなければ null。プロセス終了で必ず外れる */
    static final class AppLock implements AutoCloseable {
        private final RandomAccessFile file;
        private AppLock(RandomAccessFile f) { file = f; }
        static AppLock acquire(AppPaths p) throws IOException {
            AppPaths.mkdirs(p.data);
            RandomAccessFile f = new RandomAccessFile(p.lock, "rw");
            FileLock l = null;
            try { l = f.getChannel().tryLock(); } catch (OverlappingFileLockException same) { /* 同じJVMで取得済み */ }
            finally { if (l == null) f.close(); }
            return l == null ? null : new AppLock(f);
        }
        @Override public void close() throws IOException { file.close(); }
    }

    public static void main(String[] args) {
        int code;
        try { code = run(args); }
        catch (Exception e) {
            // 例外文には入力値が入り得るので出さない
            String text = "RomLoggerを開始できません（" + e.getClass().getSimpleName() + "）";
            System.err.println(text);
            if (args.length == 0 && !GraphicsEnvironment.isHeadless()) MainWindow.alert(text);
            code = 1;
        }
        if (code >= 0) System.exit(code);
    }

    /** 終了コード。-1 は画面が動き続けることを示す */
    private static int run(String[] args) throws Exception {
        AppPaths paths = AppPaths.fromSystem();
        String command = args.length == 0 ? "" : args[0];
        if (args.length > 1) return usage();
        switch (command) {
            case "status": return status(paths);
            case "selftest": return selfTest(paths);
            case "testdata": return testData(paths);
            case "": case "run": case "pair": case "requeue": break;
            default: return usage();
        }
        AppLock lock = AppLock.acquire(paths);
        if (lock == null) {
            String text = "RomLoggerは既に起動しています";
            System.err.println(text);
            if (command.isEmpty() && !GraphicsEnvironment.isHeadless()) MainWindow.alert(text);
            return 3;
        }
        held = lock;
        if (command.equals("pair")) return pair(paths);
        if (command.equals("requeue")) return requeue(paths);
        AppService service = new AppService(paths, new SecretStore(), REMOTE);
        service.start();
        if (command.isEmpty()) { MainWindow.open(service); return -1; }
        Runtime.getRuntime().addShutdownHook(new Thread(service::close));
        OUT.println("実行中です。終了は Ctrl+C");
        while (true) Thread.sleep(60000);
    }

    private static int usage() {
        System.err.println("使い方: java -jar romlogger-app.jar [pair|status|run|selftest|testdata|requeue]\n  pair は標準入力の1行目に Server URL、2行目にペアリングコードを読みます\n  testdata は合成の計測を100件作り、今の登録先へ送ります（試験用の車両で使います）\n  requeue は隔離した記録を未送信へ戻します（Server側の不具合が直った後に使います）");
        return 2;
    }

    private static int pair(AppPaths paths) throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String url = in.readLine(), code = in.readLine();
        if (new BindingStore(paths, new SecretStore()).load() != null && AgentView.fetch(AgentView.client(new AppConfig(paths))).logging()) {
            System.err.println(AppService.STOP_LOGGING_FIRST);
            return 1;
        }
        Enrollment.Outcome o = new Enrollment(new BindingStore(paths, new SecretStore()), 20000).enroll(url, code);
        (o.ok() ? OUT : System.err).println(o.message());
        return o.ok() ? 0 : 1;
    }

    /** 車両なしで記録から送信までを確かめる。記録には synthetic と付く。RomRaider が起動していて、計測していないときだけ */
    private static int testData(AppPaths paths) throws Exception {
        if (!paths.token.isFile()) { System.err.println("先に RomLogger の画面から RomRaider を起動してください"); return 1; }
        WireClient.Result r;
        try { r = AgentView.client(new AppConfig(paths)).post("/v1/selftest", "{\"count\":100,\"hz\":10}"); }
        catch (IOException e) { System.err.println("先に RomLogger の画面から RomRaider を起動してください"); return 1; }
        if (r.status == 202) { OUT.println("合成の計測を作っています（約10秒、100件、run " + Json.str(r.body, "run_id") + "）"); return 0; }
        System.err.println("no_binding".equals(Json.str(r.body, "reason")) ? "未登録です" : r.status == 409 ? "計測中は使えません。RomRaiderの計測を止めてください" : "作れませんでした（" + r.status + "）");
        return 1;
    }

    private static int requeue(AppPaths paths) throws Exception {
        Binding b = new BindingStore(paths, new SecretStore()).load();
        if (b == null) { System.err.println("未登録です"); return 1; }
        Outbox box = new Outbox(new File(b.dir, "outbox.db"));
        try { OUT.println("隔離から未送信へ戻した記録: " + box.requeue() + " 件"); } finally { box.close(); }
        return 0;
    }

    /** 動作中のアプリを邪魔しない読み取りだけ */
    private static int status(AppPaths paths) throws Exception {
        Binding b = new BindingStore(paths, new SecretStore()).load();
        OUT.println("登録: " + (b == null ? "未登録" : b.vehicleName + "（端末 " + b.deviceId + "、" + b.server + "）"));
        AgentView a = paths.token.isFile() ? AgentView.fetch(AgentView.client(new AppConfig(paths))) : AgentView.NONE;
        OUT.println("記録: " + Labels.recording(a));
        File db = b == null ? null : new File(b.dir, "outbox.db");
        if (db != null && db.isFile()) {
            Outbox box = new Outbox(db);
            try {
                Outbox.Totals t = box.totals();
                OUT.println("最終同期: " + (t.lastSync == null ? "なし" : t.lastSync));
                OUT.println("未送信: " + t.unsent + " 件" + (JournalImporter.behind(b, box) == 0 ? "" : "（ほかに取込待ちの記録があります）") + "、送信済み: " + t.acked + " 件、隔離: " + t.quarantined + " 件");
                String error = box.meta("last_error");
                if (error != null) OUT.println("直近のエラー: " + error);
            } finally { box.close(); }
        }
        return 0;
    }

    /** このPCで保存・台帳・起動設定が使えるかの確認。Serverへは何も送らない */
    private static int selfTest(AppPaths paths) throws Exception {
        AppPaths.mkdirs(paths.data);
        boolean ok = true;
        try { new SecretStore().check(paths.data); OUT.println("OK 資格情報の保護と読み戻し"); }
        catch (IOException e) { ok = false; OUT.println("NG 資格情報の保護: " + e.getMessage()); }
        File dir = java.nio.file.Files.createTempDirectory(paths.data.toPath(), "selftest").toFile();
        try {
            Outbox box = new Outbox(new File(dir, "outbox.db"));
            try { box.meta("probe", "1"); if (!"1".equals(box.meta("probe"))) throw new IOException(); } finally { box.close(); }
            OUT.println("OK 送信台帳（SQLite）");
        } catch (Exception | LinkageError e) { ok = false; OUT.println("NG 送信台帳（SQLite）: " + e.getClass().getSimpleName()); }
        finally {
            File[] left = dir.listFiles();
            if (left != null) for (File f : left) f.delete();
            dir.delete();
        }
        String bad = Launcher.problem(new File(new AppConfig(paths).romRaiderDir()));
        OUT.println(bad == null ? "OK RomRaiderの場所" : "注意 " + bad);
        OUT.println((Launcher.defaultBridge().isFile() ? "OK" : "注意 見つかりません:") + " rrbridge.jar");
        return ok ? 0 : 1;
    }

    private Main() {}
}
