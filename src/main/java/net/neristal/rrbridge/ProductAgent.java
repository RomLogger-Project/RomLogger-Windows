package net.neristal.rrbridge;

import com.romraider.logger.ecu.EcuLogger;
import com.romraider.logger.ecu.comms.controller.LoggerController;
import com.romraider.logger.ecu.comms.manager.PollingState;
import com.romraider.logger.ecu.comms.query.Response;
import com.romraider.logger.ecu.definition.ConvertorUpdateListener;
import com.romraider.logger.ecu.definition.EcuDataConvertor;
import com.romraider.logger.ecu.definition.EcuDataType;
import com.romraider.logger.ecu.definition.LoggerData;
import com.romraider.logger.ecu.ui.StatusChangeListener;
import com.romraider.logger.ecu.ui.handler.DataUpdateHandler;
import com.romraider.logger.ecu.ui.handler.DataUpdateHandlerManager;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import net.neristal.rrbridge.common.Json;

import javax.swing.SwingUtilities;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 製品モードの入口。RomRaider のデータ配信へハンドラーを付け、127.0.0.1 の API を開く。
 * 車両へ影響する機能（ECUリセット、DTC、学習値、ROM）には触れない。
 */
final class ProductAgent implements DataUpdateHandler, StatusChangeListener, ConvertorUpdateListener, LinkMonitor.Listener, HttpHandler {
    static final String VERSION = "1.0.0-w1";
    private static final int MAX_BODY = 64 * 1024;

    private final File data;
    private final ProductRecorder recorder;
    private final ProductApply apply;
    private final AtomicLong changes = new AtomicLong();
    private volatile PollingState pollState;
    private final Map<String, Boolean> ambiguousZero = new ConcurrentHashMap<String, Boolean>();
    private volatile String loggerVersion = "unknown";
    private int port;

    private volatile EcuLogger attached;
    private volatile boolean ready, reading, everLogged;
    private volatile String fingerprint = "unknown";
    private volatile List<Object> selected = Collections.<Object>emptyList();
    /** 読み込まれている定義（項目オブジェクトの同一性で見分ける）と、そのとき計算した指紋 */
    private Object loadedDefinition;
    private String loadedStamp, loadedFingerprint = "unknown", lastProblem = "";

    private ProductAgent(File data) {
        this.data = data;
        // 逆方向（合成を ecu と名乗らせる）の指定は作らない
        String source = "synthetic".equals(System.getProperty("romlogger.source")) ? "synthetic" : "ecu";
        recorder = new ProductRecorder(data, VERSION, source, new ProductRecorder.Gui() {
            public void afterCurrentEvent(Runnable r) { SwingUtilities.invokeLater(r); }
            public void requestFreshPoll() {
                PollingState p = pollState;
                if (p != null) p.setNewQuery(true); // 利用者が項目を選び直したときと同じ合図。読取り要求だけが出し直される
            }
        });
        apply = new ProductApply(data, recorder);
    }

    static void start(File data) {
        final ProductAgent a = new ProductAgent(data.getAbsoluteFile());
        File logs = new File(a.data, "logs");
        logs.mkdirs();
        Agent.logFile = new File(logs, "agent.log");
        Agent.logMaxBytes = 1024 * 1024;
        a.port = (int) Util.longProp(Util.loadProps(new File(a.data, "config.properties")), "agent.port", 18775);
        a.recorder.startWriter();
        Thread t = new Thread(new Runnable() { public void run() { a.controlLoop(); } }, "RomLogger-control");
        t.setDaemon(true);
        t.start();
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() { public void run() { a.recorder.close(); } }, "RomLogger-exit"));
        Agent.log("product agent " + VERSION + " started, port " + a.port + ", source " + a.recorder.sourceKind());
    }

    // ---------- 管理 ----------
    private void controlLoop() {
        LinkMonitor.INSTANCE.listener = this;
        HttpServer http = null;
        long nextHttp = 0;
        for (int n = 0; ; n++) {
            try {
                recorder.tick();
                if (http == null && System.nanoTime() - nextHttp >= 0) {
                    nextHttp = System.nanoTime() + 5000000000L;
                    http = openHttp();
                }
                if (n % 2 == 0) attach();
                lastProblem = "";
            } catch (Throwable e) {
                String p = String.valueOf(e);
                if (!p.equals(lastProblem)) Agent.log("control: " + p);
                lastProblem = p;
            }
            Stream.sleep(500);
        }
    }

    /** ロガー画面が（再）作成されたら取り付け、選択状態の写しを更新する */
    private void attach() throws Exception {
        final EcuLogger lg = Agent.logger();
        if (lg == null) {
            if (attached != null) { recorder.loggingStopped(); attached = null; ready = false; }
            return;
        }
        // これが付いていないと、壊れた応答の代わりに再配信された古い値を見分けられない
        if (!LinkMonitor.INSTANCE.ensureAttached()) throw new IllegalStateException("log4j " + LinkMonitor.INSTANCE.attachResult);
        LoggerController controller = (LoggerController) Stream.field(lg, "controller");
        final Object qm = Stream.field(controller, "queryManager");
        if (attached != lg) {
            Stream.field(qm, "updateHandlers");
            Stream.field(qm, "dataUpdater");
            pollState = (PollingState) Stream.field(qm, "pollState");
            onEdt(new Callable<Void>() { public Void call() throws Exception {
                // 全部そろうのを確かめてから登録する（途中で失敗すると、次の試行で二重に付く）
                Map<DataUpdateHandlerManager, Registrations> found = new LinkedHashMap<DataUpdateHandlerManager, Registrations>();
                for (String tab : new String[]{"data", "graph", "dashboard", "maf", "injector", "dyno"})
                    found.put((DataUpdateHandlerManager) Stream.field(lg, tab + "HandlerManager"), new Registrations(qm, (String) Stream.field(Stream.field(lg, tab + "TabBroker"), "id")));
                ProductCatalog.read(lg);
                for (Map.Entry<DataUpdateHandlerManager, Registrations> e : found.entrySet()) e.getKey().addHandler(e.getValue());
                return null;
            } });
            controller.addListener(this);
            attached = lg;
            // Version の初期化は画像を読む。premain で触ると RomRaider より先に失敗させかねないので、画面ができてから読む
            loggerVersion = ProductCatalog.loggerVersion();
            // 取り付け前に読取りを始めていたら readingData() の通知は受け取れない
            reading = lg.isLogging() && ProductCatalog.ecuId(lg) != null;
            Agent.log("attached to RomRaider " + loggerVersion);
        }
        final Object[] definition = new Object[1];
        selected = onEdt(new Callable<List<Object>>() { public List<Object> call() throws Exception {
            ProductCatalog c = ProductCatalog.read(lg);
            c.listen(ProductAgent.this);
            definition[0] = c.definition();
            return c.selected();
        } });
        updateFingerprint(lg, definition[0]);
        // 必要な内部項目が1つでも見つからない版では、ここまで来ないので記録を始めない
        DataUpdateHandler[] hs = (DataUpdateHandler[]) Stream.field(qm, "updateHandlers");
        if (!Arrays.asList(hs).contains(this)) {
            hs = Arrays.copyOf(hs, hs.length + 1);
            hs[hs.length - 1] = this;
            Stream.setField(qm, "updateHandlers", hs);
        }
        Object running = Stream.field(qm, "dataUpdater");
        if (running != null && !Arrays.asList((DataUpdateHandler[]) Stream.field(running, "handlers")).contains(this)) Stream.setField(running, "handlers", hs);
        if (lg.isLogging()) everLogged = true;
        else recorder.loggingStopped();
        ready = true;
    }

    /**
     * 指紋は「RomRaider が読み込んだ定義」のもの。読込後にファイルだけ差し替わったら、読み直されるまで unknown にする
     * （古い定義で換算した値に新しい定義の指紋を付けない）。
     */
    private void updateFingerprint(EcuLogger lg, Object definition) {
        File f = new File(String.valueOf(lg.getSettings().getLoggerDefinitionFilePath()));
        String stamp = f.getPath() + "|" + f.lastModified() + "|" + f.length();
        if (definition != loadedDefinition && definition != null) {
            try {
                if (!stamp.equals(loadedStamp) || loadedFingerprint.equals("unknown")) loadedFingerprint = ProductCatalog.fingerprint(f);
                loadedStamp = stamp;
                loadedDefinition = definition;
            } catch (IOException e) {
                loadedFingerprint = "unknown";
                Agent.log("logger definition not readable: " + e.getClass().getName());
            }
        }
        String now = stamp.equals(loadedStamp) ? loadedFingerprint : "unknown";
        if (!now.equals(fingerprint)) {
            if (now.equals("unknown")) Agent.log("logger definition file changed after RomRaider loaded it; fingerprint unknown until it is reloaded");
            fingerprint = now;
            recorder.setFingerprint(now);
        }
    }

    static <T> T onEdt(final Callable<T> c) throws Exception {
        if (SwingUtilities.isEventDispatchThread()) return c.call();
        final Object[] r = new Object[2];
        SwingUtilities.invokeAndWait(new Runnable() { public void run() {
            try { r[0] = c.call(); } catch (Throwable e) { r[1] = e; }
        } });
        if (r[1] != null) throw new Exception(String.valueOf(r[1]), (Throwable) r[1]);
        @SuppressWarnings("unchecked") T v = (T) r[0];
        return v;
    }

    // ---------- RomRaider からの通知 ----------
    public void registerData(LoggerData d) {}
    public void deregisterData(LoggerData d) {}
    public void cleanUp() {}
    public void reset() {}

    /** 配信スレッドから呼ばれる。I/O をしない、例外を出さない */
    public void handleDataUpdate(Response r) {
        try {
            EcuLogger lg = Agent.logger();
            // 外部センサーのみの設定では、ECU項目に前回の値が残ったまま配信される
            if (lg == null || lg.getSettings().isLogExternalsOnly()) return;
            long epoch = changes.get(); // 単位・値より先に読む（後から変われば次の応答で気付く）
            List<LoggerData> ecu = new ArrayList<LoggerData>();
            List<String> external = new ArrayList<String>();
            for (LoggerData d : r.getData()) {
                if (d.getDataType() == EcuDataType.EXTERNAL) external.add(d.getId());
                else ecu.add(d);
            }
            Collections.sort(ecu, new Comparator<LoggerData>() { public int compare(LoggerData a, LoggerData b) { return a.getId().compareTo(b.getId()); } });
            int n = ecu.size();
            String[] ids = new String[n], names = new String[n], units = new String[n];
            double[] values = new double[n];
            for (int i = 0; i < n; i++) {
                LoggerData d = ecu.get(i);
                EcuDataConvertor c = d.getSelectedConvertor();
                ids[i] = d.getId();
                names[i] = d.getName();
                units[i] = c.getUnits();
                values[i] = r.getDataValue(d);
                if (values[i] == 0 && zeroIsAmbiguous(c.getExpression())) values[i] = Double.NaN;
            }
            recorder.sample(r.getTimestamp(), System.currentTimeMillis(), ProductCatalog.ecuId(lg), ids, names, units, values, epoch, external);
        } catch (Throwable e) {
            recorder.missed("processing_error");
            // ログへの書込みは配信スレッドを止めるが、原因を残すため最初の1回だけ行う
            if (handlerErrors.incrementAndGet() == 1) Agent.log("sample not processed: " + e);
        }
    }
    private final AtomicLong handlerErrors = new AtomicLong();

    private boolean zeroIsAmbiguous(String expression) {
        if (expression == null) return false;
        Boolean b = ambiguousZero.get(expression);
        if (b == null) ambiguousZero.put(expression, b = ProductCatalog.zeroIsAmbiguous(expression));
        return b;
    }

    /**
     * 各タブの項目登録（EDT）の通知先。変更を数えるほか、RomRaider の取りこぼしを防ぐ:
     * RomRaider は追加と削除を別々に溜めて「追加→削除」の順で処理するため、同じ項目を外してすぐ戻すと
     * （ECU初期化時の再読込、ECU無応答中の切替）画面では選択済みなのに要求されなくなる。後の操作だけが残るようにする。
     */
    private final class Registrations implements DataUpdateHandler {
        private final Object queryManager;
        private final Map<?, ?> adding;
        private final List<?> removing;
        private final String prefix;

        Registrations(Object queryManager, String callerId) throws Exception {
            this.queryManager = queryManager;
            adding = (Map<?, ?>) Stream.field(queryManager, "addList");
            removing = (List<?>) Stream.field(queryManager, "removeList");
            prefix = callerId + "_";
        }

        /** addQuery の直前に呼ばれる */
        public void registerData(LoggerData d) {
            changes.incrementAndGet();
            synchronized (queryManager) { removing.removeAll(Collections.singleton(prefix + d.getName())); }
        }

        /** removeQuery の直後に呼ばれる */
        public void deregisterData(LoggerData d) {
            changes.incrementAndGet();
            synchronized (queryManager) { adding.remove(prefix + d.getName()); }
        }

        public void handleDataUpdate(Response r) {}
        public void cleanUp() {}
        public void reset() {}
    }

    public void notifyConvertorUpdate(LoggerData d) { changes.incrementAndGet(); }

    public void connecting() { reading = false; everLogged = true; }
    public void readingData() { reading = true; }
    public void readingDataExternal() { reading = true; }
    public void loggingData() {}
    public void stopped() { reading = false; recorder.loggingStopped(); }

    public void ecuInit(String ecuId) { recorder.note("ecu_connected", Json.obj("ecu_id", ecuId)); }
    public void badFrame(long at) { recorder.badFrame(at); }
    public void linkError(long count, String message) { recorder.note("link_error", Json.obj("count", count, "message", message)); }

    // ---------- API ----------
    private HttpServer openHttp() {
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress("127.0.0.1", new byte[]{127, 0, 0, 1}), port), 0);
            s.createContext("/", this);
            s.setExecutor(Executors.newFixedThreadPool(4, new ThreadFactory() { public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "RomLogger-http");
                t.setDaemon(true);
                return t;
            } }));
            s.start();
            Agent.log("api listening on 127.0.0.1:" + port);
            return s;
        } catch (IOException e) {
            throw new IllegalStateException("api port " + port + " unavailable: " + e.getMessage());
        }
    }

    public void handle(HttpExchange ex) throws IOException {
        int code;
        Map<String, Object> body;
        String json;
        try {
            String host = ex.getRequestHeaders().getFirst("Host");
            if (host == null || !host.toLowerCase(java.util.Locale.ROOT).matches("(127\\.0\\.0\\.1|localhost|\\[::1\\])(:[0-9]{1,5})?") || ex.getRequestHeaders().containsKey("Origin")) {
                code = 403;
                body = Json.obj("error", "forbidden");
            } else if (!authorized(ex)) {
                code = 401;
                body = Json.obj("error", "unauthorized");
            } else {
                ProductApply.Reply r = route(ex);
                code = r.code;
                body = r.body;
            }
            json = Json.write(body);
        } catch (IllegalArgumentException e) {
            code = 400;
            json = "{\"error\":\"bad_request\"}";
        } catch (Throwable e) {
            Agent.log("api: " + e);
            code = 500;
            json = "{\"error\":\"internal_error\"}";
        }
        try { Util.reply(ex, code, json); }
        catch (Throwable e) { Agent.log("api reply: " + e); }
        finally { ex.close(); }
    }

    /** control.token は毎回読む（アプリが作り直しても RomRaider の再起動が要らない）。無い・短いなら全て拒否 */
    private boolean authorized(HttpExchange ex) {
        try {
            String token = new String(Files.readAllBytes(new File(data, "control.token").toPath()), StandardCharsets.US_ASCII).trim();
            String h = ex.getRequestHeaders().getFirst("Authorization");
            return token.length() >= 16 && h != null
                    && MessageDigest.isEqual(h.getBytes(StandardCharsets.UTF_8), ("Bearer " + token).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) { return false; }
    }

    private ProductApply.Reply route(HttpExchange ex) throws Exception {
        String path = ex.getRequestURI().getPath(), method = ex.getRequestMethod();
        boolean post = path.equals("/v1/apply") || path.equals("/v1/selftest");
        boolean get = path.equals("/v1/status") || path.equals("/v1/catalog") || path.startsWith("/v1/apply/");
        if (!post && !get) return new ProductApply.Reply(404, Json.obj("error", "not_found"));
        if (!method.equals(post ? "POST" : "GET")) return new ProductApply.Reply(405, Json.obj("error", "method_not_allowed"));
        if (path.equals("/v1/status")) return new ProductApply.Reply(200, status());
        if (path.equals("/v1/catalog")) return catalog();
        if (get) {
            Map<String, Object> s = apply.state(path.substring("/v1/apply/".length()));
            return s == null ? new ProductApply.Reply(404, Json.obj("error", "unknown_command")) : new ProductApply.Reply(200, s);
        }
        byte[] raw = readBody(ex.getRequestBody());
        if (raw == null) return new ProductApply.Reply(413, Json.obj("error", "body_too_large"));
        Map<String, Object> body = Json.parseObject(new String(raw, StandardCharsets.UTF_8));
        return path.equals("/v1/apply") ? apply.request(body) : selftest(body);
    }

    private static byte[] readBody(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            b.write(buf, 0, n);
            if (b.size() > MAX_BODY) return null;
        }
        return b.toByteArray();
    }

    private Map<String, Object> status() {
        EcuLogger lg = Agent.logger();
        boolean logging = lg != null && lg.isLogging();
        String state = lg == null ? "not_started"
                : !logging ? (everLogged ? "stopped" : "not_started")
                : reading ? "logging"
                : LinkMonitor.INSTANCE.recentError(10000) ? "error" : "starting";
        return Json.obj("agent_version", VERSION, "time", ProductRecorder.time(System.currentTimeMillis()), "ready", ready && lg != null,
                "logging", logging, "logger_state", state, "ecu_id", lg == null ? null : ProductCatalog.ecuId(lg), "source_kind", recorder.sourceKind(),
                "link_error_count", LinkMonitor.INSTANCE.errors.get(), "handler_error_count", handlerErrors.get(), "selected", selected,
                "recording", recorder.status(), "remote_apply_in_progress", apply.inProgress());
    }

    private ProductApply.Reply catalog() throws Exception {
        final EcuLogger lg = Agent.logger();
        if (lg == null || !ready) return new ProductApply.Reply(503, Json.obj("error", "not_ready"));
        if (fingerprint.equals("unknown")) return new ProductApply.Reply(503, Json.obj("error", "definition_unknown"));
        List<Object> parameters = onEdt(new Callable<List<Object>>() { public List<Object> call() throws Exception { return ProductCatalog.read(lg).parameters(); } });
        String ecuId = ProductCatalog.ecuId(lg);
        return new ProductApply.Reply(200, Json.obj("definition_fingerprint", fingerprint, "logger_version", loggerVersion, "ecu_id", ecuId,
                "ecu_initialized", ecuId != null, "parameters", parameters));
    }

    private ProductApply.Reply selftest(Map<String, Object> body) {
        Long count = Json.integer(body, "count"), hz = Json.integer(body, "hz");
        if (count == null || hz == null || count < 1 || count > 10000 || hz < 1 || hz > 50) throw new IllegalArgumentException("bad selftest request");
        EcuLogger lg = Agent.logger();
        if (!recorder.hasLease()) return new ProductApply.Reply(409, Json.obj("result", "rejected", "reason", "no_binding"));
        String run = lg != null && lg.isLogging() ? null : recorder.selftest(count.intValue(), hz.intValue());
        if (run == null) return new ProductApply.Reply(409, Json.obj("result", "rejected", "reason", "busy"));
        return new ProductApply.Reply(202, Json.obj("result", "accepted", "run_id", run));
    }
}
