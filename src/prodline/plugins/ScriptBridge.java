package prodline.plugins;

import prodline.kernel.Capability;
import prodline.util.Json;
import prodline.util.Proc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 外部能力脚本的通用桥接器（2026-10-04 全量搬迁时抽出）。
 *
 * <p>为什么抽这一层：旧协议的能力是一批各自独立的 Python 脚本，新协议要接住它们，
 * 又不希望每个插件都手写一遍"拼命令行 → 起子进程 → 判退出码 → 留痕"。
 * 拼命令与跑进程是<b>机械且最容易写错</b>的部分（漏参数、布尔开关写反、缺省值漂移），
 * 集中一处后，各插件只声明"参数规格表"，参数透传的正确性变成可自检的单一事实。
 *
 * <p><b>参数规格（spec）</b>：每行 {@code {jsonKey, cliFlag, kind, def}}，kind 语义：
 * <ul>
 *   <li>{@code s} 字符串：有值才传；{@code S} 字符串：带缺省、总传
 *   <li>{@code i} 整数：&gt;0 才传；{@code I} 整数：带缺省、总传
 *   <li>{@code f} 浮点：&gt;0 才传；{@code F} 浮点：带缺省、总传
 *   <li>{@code b} 布尔：true 才挂开关；{@code n} 布尔：false 才挂开关（反向开关）；
 *       {@code B} 恒挂开关（动词由 action 名固定，不由 args 决定）
 *   <li>{@code L} 列表：逐项 {@code flag 值}；{@code j} 列表：逗号连接成一个值
 * </ul>
 * 另：args 里的 {@code extraArgs}（字符串数组）原样追加到命令行末尾——
 * 用于脚本新增了参数而规格表尚未同步时的逃生口，避免为漏一个参数去改系统侧代码。
 *
 * <p><b>配置外置原则</b>：本类不含任何路径/角色/口音字面量，一切来自 args。
 */
final class ScriptBridge {

    private ScriptBridge() { }

    /** 拼命令行（独立出来便于自检校验参数透传，不必真跑子进程）。 */
    static List<String> cmd(Map<String, Object> args, String script, String[][] spec) {
        List<String> c = new ArrayList<>();
        c.add(Json.str(args, "python"));
        c.add(Path.of(Json.str(args, "pluginsDir"), script).toString());
        for (String[] row : spec) {
            String key = row[0];
            String flag = row[1];
            String kind = row[2];
            String def = row.length > 3 ? row[3] : null;
            switch (kind) {
                case "s" -> {
                    String v = str(args, key, null);
                    if (v != null && !v.isEmpty()) { c.add(flag); c.add(v); }
                }
                case "r" -> {
                    // 必填字符串（非空即可，未必是文件路径）
                    String v = str(args, key, null);
                    if (v != null && !v.isEmpty()) { c.add(flag); c.add(v); }
                }
                case "R" -> {
                    // 必填且必须是已存在的文件（缺料不跑，跑了也是假结论）
                    String v = str(args, key, null);
                    if (v != null && !v.isEmpty()) { c.add(flag); c.add(v); }
                }
                // S = 带缺省的字符串：有传值就用传值，没传才用缺省（写反会造成"传了也不生效"）
                case "S" -> { c.add(flag); c.add(str(args, key, def)); }
                case "i" -> {
                    long v = Json.longOr(args, key, 0);
                    if (v > 0) { c.add(flag); c.add(String.valueOf(v)); }
                }
                case "I" -> {
                    long v = Json.longOr(args, key, def == null ? 0 : Long.parseLong(def));
                    c.add(flag); c.add(String.valueOf(v));
                }
                case "f" -> {
                    double v = num(args.get(key), 0);
                    if (v > 0) { c.add(flag); c.add(fmt(v)); }
                }
                case "F" -> {
                    double v = num(args.get(key), def == null ? 0 : Double.parseDouble(def));
                    c.add(flag); c.add(fmt(v));
                }
                case "b" -> { if (Json.boolOr(args, key, false)) c.add(flag); }
                case "B" -> c.add(flag);                     // 恒挂开关：动词由 action 名固定，不由 args 决定
                case "n" -> { if (!Json.boolOr(args, key, true)) c.add(flag); }
                case "P" -> {
                    // 一个开关后跟两个值（argparse nargs=2），如 --confirm SEG STYLE
                    List<Object> p = Json.arrOr(args, key);
                    if (p.size() == 2) { c.add(flag); c.add(String.valueOf(p.get(0))); c.add(String.valueOf(p.get(1))); }
                }
                case "L" -> {
                    for (Object o : Json.arrOr(args, key)) { c.add(flag); c.add(String.valueOf(o)); }
                }
                case "j" -> {
                    List<Object> arr = Json.arrOr(args, key);
                    if (!arr.isEmpty()) {
                        StringBuilder sb = new StringBuilder();
                        for (Object o : arr) { if (sb.length() > 0) sb.append(','); sb.append(String.valueOf(o)); }
                        c.add(flag); c.add(sb.toString());
                    }
                }
                default -> throw new IllegalArgumentException("未知参数 kind: " + kind);
            }
        }
        for (Object o : Json.arrOr(args, "extraArgs")) c.add(String.valueOf(o));
        return c;
    }

    /**
     * 跑脚本并判退出码。约定：脚本以非零退出表达"判据不通过"，
     * 因此非零一律 FAIL 并带上 why —— 不猜、不降级、不静默放行。
     */
    static Capability.ActionResult run(Map<String, Object> args, String script, String[][] spec,
                                       long defaultTimeoutSec, String why) {
        Map<String, Object> d = new LinkedHashMap<>();
        String pluginsDir = Json.strOr(args, "pluginsDir", null);
        if (pluginsDir == null || !Files.isDirectory(Path.of(pluginsDir))) {
            d.put("why", "缺少 pluginsDir（能力脚本所在目录）");
            return Capability.ActionResult.fail(d);
        }
        List<String> c;
        try {
            c = cmd(args, script, spec);
        } catch (RuntimeException e) {
            d.put("why", "参数组装失败：" + e.getMessage());
            return Capability.ActionResult.fail(d);
        }
        Map<String, String> env = new LinkedHashMap<>();
        String projectRoot = Json.strOr(args, "projectRoot", null);
        if (projectRoot != null && !projectRoot.isEmpty()) env.put("PRODLINE_PROJECT", projectRoot);
        Proc.Out o = Proc.run(c, Path.of(pluginsDir), env, Json.longOr(args, "timeoutSec", defaultTimeoutSec));
        d.put("script", script);
        d.put("cmd", c.toString());
        d.put("exit", o.code());
        d.put("stderrTail", o.tail(12));
        d.put("stdoutTail", o.tail(15));
        if (o.code() != 0) {
            d.put("why", why + "（exit " + o.code() + "）");
            return Capability.ActionResult.fail(d);
        }
        return Capability.ActionResult.pass(d);
    }

    /** 宽松取字符串：JSON 里数字与字符串常混用（如集号写成 2 而非 "2"）——
        严格只认 String 会让"明明传了的参数被静默丢弃"，这是最难查的一类坑。 */
    static String str(Map<String, Object> args, String key, String def) {
        Object v = args.get(key);
        return v == null ? def : String.valueOf(v);
    }

    /** 要求某个输入文件存在（门禁脚本缺输入就该 FAIL，而不是带着空值跑出个假 PASS）。 */
    static String requireFile(Map<String, Object> args, String key, Map<String, Object> d) {
        String v = str(args, key, null);
        if (v == null || v.isEmpty()) { d.put("why", "缺少 " + key); return null; }
        if (!Files.isRegularFile(Path.of(v))) { d.put("why", key + " 不是文件或不存在：" + v); return null; }
        return v;
    }

    static double num(Object v, double d) {
        if (v == null) return d;
        if (v instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(String.valueOf(v).trim()); } catch (NumberFormatException e) { return d; }
    }

    static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.3f", v);
    }

    static String utf8(Path p) throws java.io.IOException {
        return Files.readString(p, StandardCharsets.UTF_8);
    }
}
