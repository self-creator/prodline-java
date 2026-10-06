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

    /**
     * 规范序列化：Map 键**递归排序**后输出（其余同 write）。
     * 用途：RunRegistry.profileSha 的配置指纹——同一份配置无论键序如何写，必须得到同一串，
     * 否则「同配置续跑」的判定会因手改 JSON 排版而假阴/假阳。
     */
    public static String canonical(Object v) {
        StringBuilder b = new StringBuilder();
        c(v, b);
        return b.toString();
    }

    private static void c(Object v, StringBuilder b) {
        if (v == null) { b.append("null"); }
        else if (v instanceof String s) { str(s, b); }
        else if (v instanceof Boolean || v instanceof Long) { b.append(v); }
        else if (v instanceof Double || v instanceof Float) { b.append(v); }
        else if (v instanceof Number n) { b.append(n); }
        else if (v instanceof Map<?, ?> m) {
            List<String> keys = new ArrayList<>();
            for (var k : m.keySet()) keys.add(String.valueOf(k));
            keys.sort(null);
            b.append('{');
            boolean f = true;
            for (String k : keys) {
                if (!f) b.append(',');
                f = false;
                str(k, b);
                b.append(':');
                c(m.get(k), b);
            }
            b.append('}');
        } else if (v instanceof Iterable<?> it) {
            b.append('[');
            boolean f = true;
            for (Object o : it) {
                if (!f) b.append(',');
                f = false;
                c(o, b);
            }
            b.append(']');
        } else { str(v.toString(), b); }
    }

    private static void w(Object v, StringBuilder b) {
        if (v == null) { b.append("null"); }
        else if (v instanceof String s) { str(s, b); }
        else if (v instanceof Boolean || v instanceof Long) { b.append(v); }
        else if (v instanceof Double || v instanceof Float) {
            // ★ 2026-10-04：NaN/Infinity 不是合法 JSON（实测会写出裸 `NaN` / `Infinity`，
            //   下游任何标准解析器都会炸）。写不出去就当场报错，别让非法 JSON 上线。
            double d = ((Number) v).doubleValue();
            if (!Double.isFinite(d)) throw new IllegalArgumentException("JSON 不支持 NaN/Infinity: " + v);
            b.append(v);
        }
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
                    else if (Character.isHighSurrogate(c)) {
                        // ★ 2026-10-04：孤立代理项写出去后 UTF-8 编码会变 '?'（文字被悄悄吃掉）
                        if (i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))) {
                            throw new IllegalArgumentException("字符串含孤立高位代理项（无法编码）@" + i);
                        }
                        b.append(c).append(s.charAt(++i));
                    } else if (Character.isLowSurrogate(c)) {
                        throw new IllegalArgumentException("字符串含孤立低位代理项（无法编码）@" + i);
                    } else b.append(c);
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
                // ★ 2026-10-04：重复键旧行为是**静默覆盖**（{"a":1,"a":2} → {a=2}）——
                //   配置里写重了一行，实际生效的是哪一个全靠运气，且没有任何痕迹。报错。
                if (m.containsKey(k)) throw err("重复键: " + k);
                m.put(k, v);
                ws();
                // ★ 2026-10-04：截断的 JSON（如 {"a":1）在这里 charAt 越界抛
                //   StringIndexOutOfBounds，没有位置信息；正常路径给的是带位置与邻域的 err。
                if (i >= n()) throw err("意外结束（期待 ',' 或 '}'）");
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
                if (i >= n()) throw err("意外结束（期待 ',' 或 ']'）");   // 同 obj()：截断要给位置，不要越界异常
                char c = s.charAt(i++);
                if (c == ']') return l;
                if (c != ',') throw err("期待 ',' 或 ']'");
            }
            } finally { depth--; }
        }
        void expect(char c) { if (i >= n() || s.charAt(i) != c) throw err("期待 '" + c + "'"); i++; }
        void lit(String w) { if (!s.startsWith(w, i)) throw err("字面量"); i += w.length(); }

        /**
         * 读 4 位十六进制并前移；非法就抛带位置的 {@code err}。
         * ★ 2026-10-04：旧实现直接 {@code Integer.parseInt(...,16)}，非法 {@code \\uZZZZ} 抛的是
         * 裸 NumberFormatException（没有 JSON 定位信息）——同文件 {@code num()} 早已把 NFE
         * 包成带位置的 err，这里是漏网。
         */
        char hex4() {
            if (i + 4 > n()) throw err("\\u 转义不完整");
            int v = 0;
            for (int k = 0; k < 4; k++) {
                char h = s.charAt(i + k);
                int d = Character.digit(h, 16);
                if (d < 0) { throw err("非法 \\u 转义: \\u" + s.substring(i, Math.min(n(), i + 4))); }
                v = v * 16 + d;
            }
            i += 4;
            return (char) v;
        }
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
                            char c1 = hex4();
                            // ★ 2026-10-04：孤立代理项旧行为是**静默接受**——UTF-8 编码时变 '?'
                            //   （实测 "\\ud800" → [34,63,34]），文字被悄悄吃掉。合法代理对必须留住，
                            //   孤立的当场报错。
                            if (Character.isHighSurrogate(c1)) {
                                if (i + 1 < n() && s.charAt(i) == '\\' && s.charAt(i + 1) == 'u') {
                                    i += 2;
                                    char c2 = hex4();
                                    if (!Character.isLowSurrogate(c2)) {
                                        throw err("孤立高位代理项（后面不是低位代理项）");
                                    }
                                    b.append(c1).append(c2);
                                } else {
                                    throw err("孤立高位代理项（缺配对的低位代理项）");
                                }
                            } else if (Character.isLowSurrogate(c1)) {
                                throw err("孤立低位代理项");
                            } else {
                                b.append(c1);
                            }
                        }
                        default -> throw err("非法转义 \\" + e);
                    }
                } else b.append(c);
            }
        }
        Object num() {
            // ★ 2026-10-04：旧实现是"扫到不是 [0-9+-.eE] 就停然后把整串丢给 parseDouble"——
            //   数字语法过宽（`+01` / `.5` / `5.` 全收），非法输入在解析层就被放过。
            //   现按 JSON 文法严格校验：-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?
            int st = i;
            if (i < n() && s.charAt(i) == '-') i++;
            if (i >= n() || !isDigit(s.charAt(i))) { i = st; throw err("非法数值"); }
            if (s.charAt(i) == '0') i++;
            else while (i < n() && isDigit(s.charAt(i))) i++;
            boolean isInt = true;
            if (i < n() && s.charAt(i) == '.') {
                isInt = false;
                i++;
                if (i >= n() || !isDigit(s.charAt(i))) throw err("小数点后缺数字");
                while (i < n() && isDigit(s.charAt(i))) i++;
            }
            if (i < n() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                isInt = false;
                i++;
                if (i < n() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                if (i >= n() || !isDigit(s.charAt(i))) throw err("指数缺数字");
                while (i < n() && isDigit(s.charAt(i))) i++;
            }
            String t = s.substring(st, i);
            if (isInt) {
                try {
                    return Long.parseLong(t);
                } catch (NumberFormatException e) {
                    // ★ 2026-10-04：超出 Long.MAX 的整数旧行为是**静默降级成 double**
                    //   （{"seed":18446744073709551615} → 1.8446744073709552E19，重写后字面量被改写）。
                    //   ComfyUI 的 seed 上限正是 2^64-1 ⇒ 用 BigInteger 原样保留，不丢精度、不改写。
                    try { return new java.math.BigInteger(t); }
                    catch (NumberFormatException e2) { i = st; throw err("非法数值: " + t); }
                }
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

        private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }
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
        if (v instanceof Number n) return n.longValue();
        // ★ 数字字符串也要认（2026-10-06 白狐出图事故）：@paths.xxx 引用经 WorkflowEngine.substString
        //   子串替换后**一律变 String**（flow 里 "steps": "@paths.steps" → args.steps = "20"），
        //   旧实现只认 Number → 静默回落默认值：steps 永远=30、seed 永远=0，profile 写什么都不生效。
        //   width/height 因默认值恰好等于常用 768×1344 而从未暴露。dry-run 也查不出（绑定齐全，值是错的）。
        if (v instanceof String s) {
            try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignore) { /* 非数字 → 默认 */ }
        }
        return d;
    }
    public static boolean boolOr(Map<String, Object> m, String k, boolean d) {
        Object v = m.get(k);
        return v instanceof Boolean ? (Boolean) v : d;
    }
}
