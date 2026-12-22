package net.neristal.rrbridge.w1test;

import com.romraider.logger.ecu.EcuLogger;
import com.romraider.logger.ecu.definition.EcuDataConvertor;
import com.romraider.logger.ecu.definition.LoggerData;
import com.romraider.logger.ecu.ui.paramlist.ParameterListTableModel;
import com.romraider.logger.ecu.ui.paramlist.ParameterRow;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import javax.swing.JToggleButton;
import javax.swing.SwingUtilities;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.security.ProtectionDomain;
import java.util.HashMap;
import java.util.Map;

/**
 * 試験専用の -javaagent（fake-ecu.jar=&lt;port&gt;）。RomRaider.jar を変えずに合成ECUへつなぎ、
 * 127.0.0.1:&lt;port&gt; で合成ECUの状態と「利用者の画面操作」を指示できるようにする。
 * 通常の起動コマンドのまま使えるよう、環境変数 JAVA_TOOL_OPTIONS からも渡せる。
 *
 *   /ecu?mode=normal|silent&amp;delay=40&amp;id=2F04785006&amp;bad=3
 *   /raw?address=14&amp;value=200
 *   /logging?on=true        /csv?on=true
 *   /select?id=P2&amp;on=true[&amp;tab=graphTab]
 *   /unit?id=P2&amp;unit=F
 *   /profile?path=...       利用者がプロファイルを開く
 *   /exit                   画面を閉じる
 */
public final class FakeEcuAgent {
    private static final String TARGET = "com/romraider/io/connection/ConnectionManagerFactory";

    public static void premain(String args, Instrumentation inst) throws Exception {
        inst.addTransformer(new ClassFileTransformer() {
            public byte[] transform(ClassLoader l, String name, Class<?> c, ProtectionDomain d, byte[] b) {
                if (!TARGET.equals(name)) return null;
                try { return read(FakeEcuAgent.class.getResourceAsStream("/override/" + TARGET + ".class")); }
                catch (Throwable e) { e.printStackTrace(); System.exit(3); return null; }
            }
        });
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(args.trim())), 0);
        s.createContext("/", new HttpHandler() { public void handle(HttpExchange ex) throws IOException {
            int code = 200;
            String reply;
            try { reply = command(ex.getRequestURI().getPath(), query(ex.getRequestURI().getRawQuery())); }
            catch (Throwable e) { code = 500; reply = String.valueOf(e); }
            byte[] b = reply.getBytes("UTF-8");
            ex.sendResponseHeaders(code, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        } });
        Thread t = new Thread("fake-ecu-control") { public void run() { s.start(); try { Thread.sleep(Long.MAX_VALUE); } catch (InterruptedException ignore) {} } };
        t.setDaemon(true);
        t.start(); // HttpServer の受付スレッドは起動元の daemon 属性を引き継ぐ
    }

    /** 同じPCで2つ目を起動したときの試験用（通常の ECUExec は起動済みの方へ引き渡して終わる） */
    public static void main(String[] args) {
        com.romraider.util.LogManager.initDebugLogging();
        EcuLogger.startLogger(javax.swing.WindowConstants.DISPOSE_ON_CLOSE, null, args);
    }

    private static String command(String path, final Map<String, String> q) throws Exception {
        if (path.equals("/ecu")) {
            if (q.containsKey("mode")) FakeEcu.mode = q.get("mode");
            if (q.containsKey("delay")) FakeEcu.delayMs = Long.parseLong(q.get("delay"));
            if (q.containsKey("bad")) FakeEcu.BAD.set(Integer.parseInt(q.get("bad")));
            if (q.containsKey("id")) FakeEcu.ecuId = q.get("id");
            return "ok";
        }
        if (path.equals("/raw")) { FakeEcu.MEMORY.put(Integer.parseInt(q.get("address")), Integer.parseInt(q.get("value"))); return "ok"; }
        final EcuLogger lg = EcuLogger.getEcuLoggerWithoutCreation();
        if (lg == null) throw new IllegalStateException("logger not ready");
        final boolean on = "true".equals(q.get("on"));
        if (path.equals("/logging")) return edt(new Action() { public String run() { if (on) lg.startLogging(); else lg.stopLogging(); return "ok"; } });
        if (path.equals("/csv")) return edt(new Action() { public String run() throws Exception {
            JToggleButton b = (JToggleButton) field(lg, "logToFileButton");
            if (b.isSelected() != on) b.doClick();
            return String.valueOf(b.isSelected());
        } });
        if (path.equals("/profile")) return edt(new Action() { public String run() { return String.valueOf(lg.loadUserProfile(q.get("path"))); } });
        if (path.equals("/select")) return edt(new Action() { public String run() throws Exception {
            for (String kind : new String[]{"Param", "Switch"}) {
                ParameterListTableModel m = (ParameterListTableModel) field(lg, (q.containsKey("tab") ? q.get("tab") : "dataTab") + kind + "ListTableModel");
                int i = 0;
                for (ParameterRow row : m.getParameterRows()) {
                    if (row.getLoggerData().getId().equals(q.get("id"))) { m.setValueAt(on, i, 0); return "ok"; }
                    i++;
                }
            }
            throw new IllegalArgumentException("no such item");
        } });
        if (path.equals("/unit")) return edt(new Action() { public String run() throws Exception {
            for (ParameterRow row : ((ParameterListTableModel) field(lg, "dataTabParamListTableModel")).getParameterRows()) {
                LoggerData d = row.getLoggerData();
                if (d.getId().equals(q.get("id")))
                    for (EcuDataConvertor c : d.getConvertors()) if (c.getUnits().equals(q.get("unit"))) { d.selectConvertor(c); return "ok"; }
            }
            throw new IllegalArgumentException("no such item or unit");
        } });
        if (path.equals("/exit")) { SwingUtilities.invokeLater(new Runnable() { public void run() { lg.handleExit(); } }); return "ok"; }
        throw new IllegalArgumentException("unknown command");
    }

    private interface Action { String run() throws Exception; }

    private static String edt(final Action a) throws Exception {
        final Object[] r = new Object[1];
        SwingUtilities.invokeAndWait(new Runnable() { public void run() { try { r[0] = a.run(); } catch (Exception e) { r[0] = e; } } });
        if (r[0] instanceof Exception) throw (Exception) r[0];
        return (String) r[0];
    }

    private static Object field(Object o, String name) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    private static Map<String, String> query(String raw) throws IOException {
        Map<String, String> m = new HashMap<String, String>();
        if (raw != null) for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            m.put(kv.substring(0, i), URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
        }
        return m;
    }

    private static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return b.toByteArray();
    }
}
