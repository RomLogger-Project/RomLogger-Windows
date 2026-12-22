package net.neristal.rrbridge;

import com.romraider.logger.ecu.EcuLogger;
import com.romraider.logger.ecu.comms.query.EcuInit;
import com.romraider.logger.ecu.definition.ConvertorUpdateListener;
import com.romraider.logger.ecu.definition.EcuDataConvertor;
import com.romraider.logger.ecu.definition.EcuParameter;
import com.romraider.logger.ecu.definition.LoggerData;
import com.romraider.logger.ecu.ui.paramlist.ParameterListTableModel;
import com.romraider.logger.ecu.ui.paramlist.ParameterRow;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

import net.neristal.rrbridge.common.Json;

/** ロガー画面の項目一覧と選択状態の写し。read() と units() は EDT 上で呼ぶ。 */
final class ProductCatalog {
    private static final String[] TABS = {"dataTab", "graphTab", "dashboardTab"};
    private static final String[] TAB_ATTRIBUTES = {"livedata", "graph", "dash"};
    private static final String[] KINDS = {"Param", "Switch", "External"};
    static final String[] TYPES = {"parameter", "switch", "external"};

    static final class Item {
        final LoggerData data;
        /** TYPES の添字 */
        final int type;
        final String unit;
        final boolean[] selected = new boolean[TABS.length];
        Item(LoggerData data, int type) {
            this.data = data;
            this.type = type;
            this.unit = data.getSelectedConvertor().getUnits();
        }
        boolean anySelected() { return selected[0] || selected[1] || selected[2]; }
    }

    final Map<String, Item> items = new LinkedHashMap<String, Item>();

    static ProductCatalog read(EcuLogger lg) throws Exception {
        ProductCatalog c = new ProductCatalog();
        for (int tab = 0; tab < TABS.length; tab++) {
            for (int type = 0; type < KINDS.length; type++) {
                ParameterListTableModel model = (ParameterListTableModel) Stream.field(lg, TABS[tab] + KINDS[type] + "ListTableModel");
                for (ParameterRow row : model.getParameterRows()) {
                    String id = row.getLoggerData().getId();
                    Item item = c.items.get(id);
                    if (item == null) c.items.put(id, item = new Item(row.getLoggerData(), type));
                    item.selected[tab] = row.isSelected();
                }
            }
        }
        return c;
    }

    /** 単位変更の通知先を付ける（Set なので重複しない。ECU初期化で項目が作り直されるため毎回呼ぶ） */
    void listen(ConvertorUpdateListener l) {
        for (Item i : items.values()) if (i.data instanceof EcuParameter) ((EcuParameter) i.data).addConvertorUpdateListener(l);
    }

    /** 定義を読み直すと項目オブジェクトが作り直される。その見分け用（空なら null） */
    Object definition() {
        for (Item i : items.values()) if (i.type != 2) return i.data;
        return null;
    }

    static List<String> units(LoggerData d) {
        List<String> u = new ArrayList<String>();
        for (EcuDataConvertor c : d.getConvertors()) if (!u.contains(c.getUnits())) u.add(c.getUnits());
        return u;
    }

    /** 取得中になっている項目（いずれかのタブで選択） */
    List<Object> selected() {
        List<Object> out = new ArrayList<Object>();
        for (Map.Entry<String, Item> e : items.entrySet())
            if (e.getValue().anySelected()) out.add(Json.obj("id", e.getKey(), "unit", e.getValue().unit));
        return out;
    }

    /** 選択と単位が同じかどうかの比較用 */
    String signature() {
        TreeSet<String> s = new TreeSet<String>();
        for (Map.Entry<String, Item> e : items.entrySet())
            for (int tab = 0; tab < TABS.length; tab++)
                if (e.getValue().selected[tab]) s.add(signaturePart(tab, e.getKey(), e.getValue().unit));
        return s.toString();
    }

    static String signature(Map<String, String> liveDataUnits) {
        TreeSet<String> s = new TreeSet<String>();
        for (Map.Entry<String, String> e : liveDataUnits.entrySet()) s.add(signaturePart(0, e.getKey(), e.getValue()));
        return s.toString();
    }

    private static String signaturePart(int tab, String id, String unit) { return Json.write(java.util.Arrays.asList(tab, id, unit)); }

    List<Object> parameters() {
        List<Object> out = new ArrayList<Object>();
        for (Map.Entry<String, Item> e : items.entrySet()) {
            Item i = e.getValue();
            if (i.type != 2) out.add(Json.obj("id", e.getKey(), "name", i.data.getName(), "unit", i.unit, "units", units(i.data), "type", TYPES[i.type]));
        }
        return out;
    }

    /** 現在の選択をそのまま復元するプロファイル（RomRaider の保存処理は記号を逃がさないので自前で書く） */
    String backupXml(String protocol) {
        return xml(protocol, null);
    }

    /** ライブデータだけに plan（ID→単位）を選ぶプロファイル。ほかの選択は解除される */
    String planXml(String protocol, Map<String, String> plan) {
        return xml(protocol, plan);
    }

    private String xml(String protocol, Map<String, String> plan) {
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"US-ASCII\"?>\n<profile protocol=\"").append(escape(protocol)).append("\">\n");
        for (int type = 0; type < TYPES.length; type++) {
            b.append(" <").append(TYPES[type]).append(type == 1 ? "es" : "s").append(">\n");
            for (Map.Entry<String, Item> e : items.entrySet()) {
                Item i = e.getValue();
                if (i.type != type || plan != null && !plan.containsKey(e.getKey())) continue;
                b.append("  <").append(TYPES[type]).append(" id=\"").append(escape(e.getKey())).append('"');
                for (int tab = 0; tab < TABS.length; tab++)
                    if (plan != null ? tab == 0 : i.selected[tab]) b.append(' ').append(TAB_ATTRIBUTES[tab]).append("=\"selected\"");
                b.append(" units=\"").append(escape(plan != null ? plan.get(e.getKey()) : i.unit)).append("\"/>\n");
            }
            b.append(" </").append(TYPES[type]).append(type == 1 ? "es" : "s").append(">\n");
        }
        return b.append("</profile>\n").toString();
    }

    static String escape(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i += Character.charCount(s.codePointAt(i))) {
            int c = s.codePointAt(i);
            if (c < 0x20 || c > 0x7e || "&<>\"'".indexOf(c) >= 0) b.append("&#").append(c).append(';');
            else b.append((char) c);
        }
        return b.toString();
    }

    // ---------- 定義とECU ----------
    static String ecuId(EcuLogger lg) {
        try {
            EcuInit init = (EcuInit) Stream.field(lg, "ecuInit");
            return init == null ? null : init.getEcuId();
        } catch (Exception e) { return null; }
    }

    static String loggerVersion() {
        // 定数はコンパイル時に埋め込まれるため、実行中の RomRaider の値を読む
        try { return String.valueOf(Class.forName("com.romraider.Version").getField("VERSION").get(null)); }
        catch (Throwable e) { Agent.log("RomRaider version: " + e + " / " + e.getCause()); return "unknown"; }
    }

    static String fingerprint(File definition) throws IOException {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            InputStream in = new FileInputStream(definition);
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) d.update(buf, 0, n);
            } finally { in.close(); }
            StringBuilder b = new StringBuilder("sha256:");
            for (byte x : d.digest()) b.append(String.format("%02x", x & 0xff));
            return b.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    // ---------- 0 の扱い ----------
    private static final Pattern NON_FINITE_FUNCTION = Pattern.compile("(?i)\\b(log|ln|sqrt|asin|acos|pow|mod)\\s*\\(|\\^\\s*\\(?\\s*-|%");

    /**
     * RomRaider の変換器は計算結果が NaN/Inf のとき 0.0 を返す。式が非有限になり得る（変数で割る、log 等）項目の
     * 0.0 は実測の0と区別できないため「値なし」として扱う。
     */
    static boolean zeroIsAmbiguous(String expression) {
        if (expression == null) return false;
        String e = expression.replaceAll("\\[[^\\]]*\\]", "v"); // 派生項目の [P8:rpm]。単位の / を除く
        if (NON_FINITE_FUNCTION.matcher(e).find()) return true;
        for (int i = e.indexOf('/'); i >= 0; i = e.indexOf('/', i + 1)) {
            int j = i + 1;
            while (j < e.length() && (e.charAt(j) == ' ' || e.charAt(j) == '-')) j++;
            if (j >= e.length()) continue;
            if (Character.isLetter(e.charAt(j)) || e.charAt(j) == '_') return true;
            if (e.charAt(j) != '(') continue;
            for (int depth = 0; j < e.length(); j++) {
                char c = e.charAt(j);
                if (c == '(') depth++;
                else if (c == ')' && --depth == 0) break;
                else if (Character.isLetter(c)) return true;
            }
        }
        return false;
    }
}
