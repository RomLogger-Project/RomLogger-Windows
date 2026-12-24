package net.neristal.rrbridge.common;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 依存ライブラリなしの最小JSON（エージェントjarとアプリjarの両方に入る。Java 8）。
 * parse: object=LinkedHashMap、array=ArrayList、整数=Long、小数=Double、null=null。重複キー・末尾の余分・NaN は拒否する。
 */
public final class Json {
    private static final int MAX_DEPTH = 32;

    private Json() {}

    // ---- 書き出し ----
    /** キーと値を交互に並べて順序付きオブジェクトを作る */
    public static Map<String, Object> obj(Object... kv) {
        if (kv.length % 2 != 0) throw new IllegalArgumentException("key/value pairs required");
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    public static String write(Object value) {
        StringBuilder b = new StringBuilder();
        write(b, value);
        return b.toString();
    }

    public static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2);
        quote(b, s);
        return b.toString();
    }

    private static void write(StringBuilder b, Object v) {
        if (v == null) b.append("null");
        else if (v instanceof String) quote(b, (String) v);
        else if (v instanceof Boolean || v instanceof Integer || v instanceof Long) b.append(v);
        else if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) throw new IllegalArgumentException("non-finite number");
            b.append(d);
        } else if (v instanceof Map) {
            b.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (!first) b.append(',');
                first = false;
                quote(b, (String) e.getKey());
                b.append(':');
                write(b, e.getValue());
            }
            b.append('}');
        } else if (v instanceof Iterable) {
            b.append('[');
            boolean first = true;
            for (Object o : (Iterable<?>) v) {
                if (!first) b.append(',');
                first = false;
                write(b, o);
            }
            b.append(']');
        } else throw new IllegalArgumentException("unsupported JSON type " + v.getClass().getName());
    }

    private static void quote(StringBuilder b, String s) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20 || c == 0x7f || Character.isSurrogate(c) && !validSurrogate(s, i)) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        b.append('"');
    }

    private static boolean validSurrogate(String s, int i) {
        char c = s.charAt(i);
        return Character.isHighSurrogate(c) ? i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))
                : i > 0 && Character.isHighSurrogate(s.charAt(i - 1));
    }

    // ---- 読み取り ----
    public static Object parse(String text) {
        Reader r = new Reader(text);
        r.space();
        Object v = r.value(0);
        r.space();
        if (r.i != text.length()) throw r.bad("trailing data");
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object v = parse(text);
        if (!(v instanceof Map)) throw new IllegalArgumentException("JSON object required");
        return (Map<String, Object>) v;
    }

    public static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof String ? (String) v : null;
    }

    public static Long integer(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof Long ? (Long) v : null;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof Map ? (Map<String, Object>) v : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof List ? (List<Object>) v : null;
    }

    private static final class Reader {
        final String s;
        int i;
        Reader(String s) { this.s = s; }

        IllegalArgumentException bad(String why) { return new IllegalArgumentException("invalid JSON at " + i + ": " + why); }
        void space() { while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) i++; }
        char peek() { if (i >= s.length()) throw bad("unexpected end"); return s.charAt(i); }
        void take(char c) { if (peek() != c) throw bad("expected " + c); i++; }
        Object word(String w, Object v) { if (!s.startsWith(w, i)) throw bad("unknown token"); i += w.length(); return v; }

        Object value(int depth) {
            if (depth > MAX_DEPTH) throw bad("too deep");
            char c = peek();
            if (c == '{') {
                i++;
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                space();
                if (peek() == '}') { i++; return m; }
                while (true) {
                    space();
                    String k = string();
                    space(); take(':'); space();
                    if (m.containsKey(k)) throw bad("duplicate key");
                    m.put(k, value(depth + 1));
                    space();
                    if (peek() == ',') { i++; continue; }
                    take('}');
                    return m;
                }
            }
            if (c == '[') {
                i++;
                List<Object> l = new ArrayList<Object>();
                space();
                if (peek() == ']') { i++; return l; }
                while (true) {
                    space();
                    l.add(value(depth + 1));
                    space();
                    if (peek() == ',') { i++; continue; }
                    take(']');
                    return l;
                }
            }
            if (c == '"') return string();
            if (c == 't') return word("true", Boolean.TRUE);
            if (c == 'f') return word("false", Boolean.FALSE);
            if (c == 'n') return word("null", null);
            return number();
        }

        String string() {
            take('"');
            StringBuilder b = new StringBuilder();
            while (true) {
                char c = peek();
                i++;
                if (c == '"') return b.toString();
                if (c < 0x20) throw bad("control character");
                if (c != '\\') { b.append(c); continue; }
                char e = peek();
                i++;
                int at = "\"\\/bfnrt".indexOf(e);
                if (at >= 0) { b.append("\"\\/\b\f\n\r\t".charAt(at)); continue; }
                if (e != 'u' || i + 4 > s.length() || !s.substring(i, i + 4).matches("[0-9a-fA-F]{4}")) throw bad("escape");
                b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                i += 4;
            }
        }

        Object number() {
            int from = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            String n = s.substring(from, i);
            if (!n.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")) throw bad("number");
            if (n.matches("-?[0-9]{1,18}")) return Long.valueOf(n);
            double d = new BigDecimal(n).doubleValue();
            if (Double.isInfinite(d)) throw bad("number range");
            return Double.valueOf(d);
        }
    }
}
