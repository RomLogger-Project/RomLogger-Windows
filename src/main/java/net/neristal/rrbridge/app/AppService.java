package net.neristal.rrbridge.app;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 画面と run コマンドの共通部分。割当1つにつき Session を1つ動かし、取込・送信・報告・遠隔計画を別スレッドで回す。 */
final class AppService implements AutoCloseable {
    /** 画面表示用の1時点の状態 */
    static final class View {
        Binding binding;
        AgentView agent = AgentView.NONE;
        Outbox.Totals totals = new Outbox.Totals();
        boolean connected, halted, linkError, remoteEnabled;
        String ecuToAllow; // 許可待ちのECU ID
        Map<String, Object> remote;
        List<String> errors = new ArrayList<String>();
    }

    static final String STOP_LOGGING_FIRST = "計測中は登録し直せません。別の車両のデータが混ざるのを防ぐため、RomRaiderを閉じてからもう一度登録してください（コードは未使用です）";

    private interface Tick { long run() throws Exception; }

    final AppPaths paths;
    final AppConfig config;
    final BindingStore bindings;
    final Launcher launcher;
    private final AppLog log;
    private final Enrollment enrollment;
    private final RemoteRunner.Factory remoteFactory;
    private volatile Session session;
    private volatile String startError;
    /** 登録前の表示用。登録後は Session が取得する */
    private volatile AgentView unpairedAgent = AgentView.NONE;
    private volatile boolean closed;
    private Thread watcher;

    AppService(AppPaths paths, SecretStore secrets, RemoteRunner.Factory remoteFactory) throws IOException {
        this.paths = paths;
        AppPaths.mkdirs(paths.data);
        config = new AppConfig(paths);
        config.saveFoundRomRaider();
        config.controlToken();
        bindings = new BindingStore(paths, secrets);
        launcher = new Launcher(paths, config, Launcher.defaultBridge());
        log = new AppLog(paths);
        enrollment = new Enrollment(bindings, 20000);
        this.remoteFactory = remoteFactory;
    }

    private void watchAgent() {
        while (!closed) {
            try {
                unpairedAgent = session == null ? AgentView.fetch(AgentView.client(config)) : AgentView.NONE;
            } catch (Exception e) { unpairedAgent = AgentView.NONE; }
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
        }
    }

    synchronized void start() {
        if (watcher == null) {
            watcher = new Thread(this::watchAgent, "romlogger-agent-view");
            watcher.setDaemon(true);
            watcher.start();
        }
        try {
            startError = null;
            Binding b = bindings.load();
            if (b != null) session = new Session(b);
        } catch (Exception e) {
            startError = "登録情報または送信台帳を開けません（" + e.getClass().getSimpleName() + "）";
            log.write("start failed " + e.getClass().getSimpleName());
        }
    }

    /** 登録。成功したときだけ新しい割当の Session に切り替える（それまで旧割当は動き続ける）。 */
    synchronized String pair(String url, String code) throws IOException {
        if (session != null && AgentView.fetch(AgentView.client(config)).logging()) return STOP_LOGGING_FIRST;
        return enroll(url, code).message();
    }

    synchronized Enrollment.Outcome enroll(String url, String code) {
        Enrollment.Outcome o = enrollment.enroll(url, code);
        log.write("pair " + o.status);
        if (o.ok()) {
            if (session != null) session.close();
            session = null;
            start();
        }
        return o;
    }

    void allowEcu(String ecuId) throws IOException {
        Binding b = bindings.load();
        if (b != null) bindings.allowEcu(b, ecuId);
        log.write("ecu allowed by user");
    }

    void acknowledgeUnknown(String commandId) throws Exception {
        Session s = session;
        RemoteRunner r = s == null ? null : s.remote;
        if (r != null) r.acknowledgeUnknown(commandId);
    }

    /** 画面から頻繁に呼ばれる。通信もDB処理もしない */
    View view() {
        Session s = session;
        View v = s == null ? new View() : s.view();
        if (s == null) v.agent = unpairedAgent;
        v.remoteEnabled = config.remoteEnabled();
        if (startError != null) v.errors.add(startError);
        return v;
    }

    @Override public synchronized void close() {
        closed = true;
        if (watcher != null) watcher.interrupt();
        if (session != null) session.close();
        session = null;
    }

    private final class Session implements RemoteRunner.Gate {
        final Binding binding;
        final Outbox box;
        final JournalImporter importer;
        final ServerLink link = new ServerLink();
        final List<Thread> threads = new ArrayList<Thread>();
        final Map<String, String> faults = new java.util.concurrent.ConcurrentSkipListMap<String, String>();
        volatile boolean stopped;
        volatile WireClient server;
        volatile AgentView agent = AgentView.NONE;
        volatile Outbox.Totals totals = new Outbox.Totals();
        volatile String ecuToAllow, capabilityError;
        volatile RemoteRunner remote;
        private Delivery delivery;
        private StatusReporter reporter;
        private CapabilityPublisher capability;
        private long nextReport, nextCapability;
        private String savedError;
        private long tokenFailedAt;

        Session(Binding b) throws Exception {
            binding = b;
            box = new Outbox(new File(b.dir, "outbox.db"));
            importer = new JournalImporter(b, box);
            loop("import", this::importTick);
            loop("delivery", this::deliveryTick);
            loop("report", this::reportTick);
            if (remoteFactory != null) loop("remote", this::remoteTick);
        }

        private void loop(final String name, final Tick tick) {
            Thread t = new Thread("romlogger-" + name) {
                @Override public void run() {
                    while (!stopped) {
                        long wait;
                        try { wait = tick.run(); faults.remove(name); }
                        catch (Exception | LinkageError e) {
                            if (stopped) return;
                            faults.put(name, e instanceof CredentialUnreadable ? "このPCに保存した登録情報を読めないため送信できません。記録は続きます。直らないときは再登録してください" : label(name) + "で問題が起きました（" + e.getClass().getSimpleName() + "）");
                            log.write(name + " failed " + e.getClass().getSimpleName());
                            wait = 5000;
                        }
                        synchronized (Session.this) {
                            if (!stopped && wait > 0) try { Session.this.wait(wait); } catch (InterruptedException e) { return; }
                        }
                    }
                }
            };
            t.setDaemon(true);
            threads.add(t);
            t.start();
        }

        /** 端末トークンを読めるまで送信系は動かさない（取込は続く） */
        private WireClient server() throws IOException {
            if (server == null) synchronized (threads) {
                if (server == null) {
                    // 読めないと毎回 PowerShell を起動することになるので、失敗したら5分は試さない
                    if (tokenFailedAt != 0 && System.nanoTime() - tokenFailedAt < 300000000000L) throw new CredentialUnreadable();
                    try { server = new WireClient(binding.server, bindings.token(binding), 30000); }
                    catch (IOException e) { tokenFailedAt = System.nanoTime(); throw new CredentialUnreadable(); }
                }
            }
            return server;
        }

        private long importTick() throws Exception {
            agent = AgentView.fetch(AgentView.client(config));
            Exception unpinned = null;
            try { ecu(); } catch (Exception e) { unpinned = e; } // 固定してから取り込む（違う車両の run を取り込まない）
            importer.holdEcu(unpinned != null);
            Object run = agent.recording("run_id");
            boolean more = importer.pass(agent.status != null, run instanceof String ? (String) run : null);
            totals = box.totals();
            capabilityError = box.meta("capability_error");
            List<String> errors = view().errors;
            String last = errors.isEmpty() ? null : errors.get(0);
            if (last != null && !last.equals(savedError)) { // status コマンド用
                savedError = last;
                box.meta("last_error", AppPaths.time(System.currentTimeMillis()) + " " + last);
                log.write(last);
            }
            if (unpinned != null) throw unpinned;
            return more ? 10 : 1000;
        }

        /** 最初の実ECUのrunでIDを固定する。以後、違うIDは利用者が許可するまで記録されない（エージェント側で判定） */
        private void ecu() throws Exception {
            List<String> ids = bindings.ecuIds();
            if (ids.isEmpty()) {
                String first = importer.earliestEcu();
                if (first == null) first = box.text("SELECT ecu_id FROM journals WHERE source_kind='ecu' AND ecu_id IS NOT NULL ORDER BY started_at,rowid LIMIT 1");
                if (first != null) { bindings.allowEcu(binding, first); ids = bindings.ecuIds(); }
            }
            importer.allowedEcus(ids);
            Object id = agent.status == null ? null : agent.status.get("ecu_id");
            ecuToAllow = "ecu_mismatch".equals(agent.recording("reason")) && id instanceof String && !ids.contains(id) ? (String) id : null;
        }

        private long deliveryTick() throws Exception {
            if (delivery == null) {
                delivery = new Delivery(binding, box, server(), link);
                delivery.gzipAllowed = config.gzipEnabled();
            }
            return delivery.step();
        }

        private long reportTick() throws Exception {
            if (reporter == null) {
                reporter = new StatusReporter(binding, box, server(), link);
                capability = new CapabilityPublisher(binding, box, server(), AgentView.client(config), link);
            }
            long now = System.nanoTime() / 1000000;
            if (now >= nextReport) nextReport = now + reporter.step(agent);
            now = System.nanoTime() / 1000000;
            if (now >= nextCapability) nextCapability = now + (agent.status == null ? 2000 : capability.step(agent));
            return 500;
        }

        private long remoteTick() throws Exception {
            if (remote == null) remote = remoteFactory.create(binding, server(), AgentView.client(config), this, new File(binding.dir, "commands.db"));
            return remote.pollOnce();
        }

        // ---- RemoteRunner.Gate ----
        @Override public boolean remoteEnabled() { return !stopped && config.remoteEnabled(); }
        @Override public boolean suspendRemote() {
            // 保存に失敗しても、このプロセスでは無効になる（AppConfig.set）
            boolean saved = true;
            try { config.setRemoteEnabled(false); } catch (IOException e) { saved = false; faults.put("suspend", "遠隔計測変更の停止を保存できません。画面で無効のままか確認してください"); }
            log.write("remote suspended by server");
            return saved;
        }
        @Override public boolean profileRegistered(String id) {
            try { return id != null && box.profileRegistered(id); } catch (Exception e) { return false; }
        }

        View view() {
            View v = new View();
            v.binding = binding;
            v.agent = agent;
            v.totals = totals;
            v.connected = link.connected();
            v.halted = link.halted();
            v.linkError = !link.errors().isEmpty();
            v.ecuToAllow = ecuToAllow;
            RemoteRunner r = remote;
            v.remote = r == null ? null : r.status();
            v.errors.addAll(link.errors());
            for (Map.Entry<String, String> e : importer.errors().entrySet()) v.errors.add(e.getValue() + "（run " + e.getKey().substring(0, 8) + "）");
            v.errors.addAll(new java.util.LinkedHashSet<String>(faults.values()));
            if (capabilityError != null) v.errors.add("能力情報がServerに受け付けられませんでした（" + capabilityError + "）");
            return v;
        }

        void close() {
            synchronized (this) { stopped = true; notifyAll(); }
            for (Thread t : threads) try { if (t != Thread.currentThread()) t.join(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            // 通信中のまま閉じても、ACK前の記録は未送信として残り、次回に同じIDで送る
            if (remote != null) remote.close();
            try { box.close(); } catch (Exception e) { log.write("outbox close failed " + e.getClass().getSimpleName()); }
        }
    }

    private static final class CredentialUnreadable extends IOException {}

    private static String label(String name) {
        return name.equals("import") ? "計測原本の取込" : name.equals("delivery") ? "送信" : name.equals("report") ? "状態報告" : "遠隔計画の確認";
    }
}
