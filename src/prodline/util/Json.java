package prodline.util;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 JSON（纯 JDK，零第三方依赖）。
 * 解析：对象→LinkedHashMap，数组→ArrayList，字符串/Long/Double/Boolean/null。
 * 序列化：Map/Iterable/String/Number/Boolean/null。规范用例见 SelfTest。
 */
public final class Json {
    private Json() {}

    public static Object parse(String s) {
        if (!s.isEmpty() && s.charAt(0) == '\uFEFF') s = s.substring(1);  // BOM（V1 复检意见）
        P p = new P(s);
        p.ws();
        Object v = p.value();
        p.ws();
        if (p.i < p.n()) throw p.err("有多余尾部内容");
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObj(String s) {
        Object v = parse(s);
        if (!(v instanceof Map)) throw new IllegalArgumentException("JSON 根不是对象");
        return (Map<String, Object>) v;
    }

    public static String write(Object v) {
        StringBuilder b = new StringBuilder();
        w(v, b);
        return b.toString();
    }

    private static void w(Object v, StringBuilder b) {
        if (v == null) { b.append("null"); }
        else if (v instanceof String s) { str(s, b); }
        else if (v instanceof Boolean || v instanceof Long) { b.append(v); }
        else if (v instanceof Number n) { b.append(n); }
        else if (v instanceof Map<?, ?> m) {
            b.append('{');
            boolean f = true;
            for (var e : m.entrySet()) {
                if (!f) b.append(',');
                f = false;
                str(String.valueOf(e.getKey()), b);
                b.append(':');
                w(e.getValue(), b);
            }
            b.append('}');
        } else if (v instanceof Iterable<?> it) {
            b.append('[');
            boolean f = true;
            for (Object o : it) {
                if (!f) b.append(',');
                f = false;
                w(o, b);
            }
            b.append(']');
        } else { str(v.toString(), b); }
    }

    private static void str(String s, StringBuilder b) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        b.append('"');
    }

    private static final class P {
        final String s;
        int i;
        int depth = 0;
        static final int MAX_DEPTH = 64;
        P(String s) { this.s = s; }
        int n() { return s.length(); }
        void ws() { while (i < n() && Character.isWhitespace(s.charAt(i))) i++; }
        IllegalArgumentException err(String m) {
            int a = Math.max(0, i - 10), b = Math.min(n(), i + 10);
            return new IllegalArgumentException("JSON " + m + " @" + i + " near '" + s.substring(a, b) + "'");
        }
        char peek() { if (i >= n()) throw err("意外结束"); return s.charAt(i); }
        Object value() {
            char c = peek();
            return switch (c) {
                case '{' -> obj();
                case '[' -> arr();
                case '"' -> str();
                case 't' -> { lit("true"); yield Boolean.TRUE; }
                case 'f' -> { lit("false"); yield Boolean.FALSE; }
                case 'n' -> { lit("null"); yield null; }
                default -> num();
            };
        }
        Map<String, Object> obj() {
            if (++depth > MAX_DEPTH) throw err("嵌套过深(>" + MAX_DEPTH + ")");
            try {
                expect('{');
            Map<String, Object> m = new LinkedHashMap<>();
            ws();
            if (peek() == '}') { i++; return m; }
            while (true) {
                ws();
                if (peek() != '"') throw err("对象键必须是字符串");
                String k = str();
                ws();
                expect(':');
                ws();
                Object v = value();
                m.put(k, v);
                ws();
                char c = s.charAt(i++);
                if (c == '}') return m;
                if (c != ',') throw err("期待 ',' 或 '}'");
            }
            } finally { depth--; }
        }
        List<Object> arr() {
            if (++depth > MAX_DEPTH) throw err("嵌套过深(>" + MAX_DEPTH + ")");
            try {
                expect('[');
            List<Object> l = new ArrayList<>();
            ws();
            if (peek() == ']') { i++; return l; }
            while (true) {
                ws();
                l.add(value());
                ws();
                char c = s.charAt(i++);
                if (c == ']') return l;
                if (c != ',') throw err("期待 ',' 或 ']'");
            }
            } finally { depth--; }
        }
        void expect(char c) { if (i >= n() || s.charAt(i) != c) throw err("期待 '" + c + "'"); i++; }
        void lit(String w) { if (!s.startsWith(w, i)) throw err("字面量"); i += w.length(); }
        String str() {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (true) {
                if (i >= n()) throw err("字符串未闭合");
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c == '\\') {
                    if (i >= n()) throw err("转义未闭合");
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"' -> b.append('"');
                        case '\\' -> b.append('\\');
                        case '/' -> b.append('/');
                        case 'b' -> b.append('\b');
                        case 'f' -> b.append('\f');
                        case 'n' -> b.append('\n');
                        case 'r' -> b.append('\r');
                        case 't' -> b.append('\t');
                        case 'u' -> {
                            if (i + 4 > n()) throw err("\\u 转义不完整");
                            b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                        }
                        default -> throw err("非法转义 \\" + e);
                    }
                } else b.append(c);
            }
        }
        Object num() {
            int st = i;
            while (i < n() && "0123456789+-.eE".indexOf(s.charAt(i)) >= 0) i++;
            String t = s.substring(st, i);
            if (t.isEmpty()) throw err("非法值");
            if (t.indexOf('.') < 0 && t.indexOf('e') < 0 && t.indexOf('E') < 0) {
                try { return Long.parseLong(t); } catch (Exception ignore) { /* 落到 double */ }
            }
            double d;
            try {
                d = Double.parseDouble(t);
            } catch (NumberFormatException e) {
                // B8：裸 NFE 没有 JSON 定位信息；回退到数值起点再报错，上下文才对得上
                i = st;
                throw err("非法数值: " + t);
            }
            if (Double.isInfinite(d) || Double.isNaN(d)) throw err("数值溢出: " + t);
            return d;
        }
    }

    // ── 访问助手（缺字段 = 显式报错，不静默给默认） ─────────────────────────
    @SuppressWarnings("unchecked")
    public static Map<String, Object> obj(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (!(v instanceof Map)) throw new IllegalArgumentException("缺对象字段: " + k);
        return (Map<String, Object>) v;
    }
    @SuppressWarnings("unchecked")
    public static List<Object> arr(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (!(v instanceof List)) throw new IllegalArgumentException("缺数组字段: " + k);
        return (List<Object>) v;
    }
    public static List<Object> arrOr(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v instanceof List) return (List<Object>) v;
        if (v == null) return new ArrayList<>();
        throw new IllegalArgumentException("字段不是数组: " + k);
    }
    public static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (!(v instanceof String)) throw new IllegalArgumentException("缺字符串字段: " + k);
        return (String) v;
    }
    public static String strOr(Map<String, Object> m, String k, String d) {
        Object v = m.get(k);
        return v instanceof String ? (String) v : d;
    }
    public static long longOr(Map<String, Object> m, String k, long d) {
        Object v = m.get(k);
        return v instanceof Number ? ((Number) v).longValue() : d;
    }
    public static boolean boolOr(Map<String, Object> m, String k, boolean d) {
        Object v = m.get(k);
        return v instanceof Boolean ? (Boolean) v : d;
    }
}
