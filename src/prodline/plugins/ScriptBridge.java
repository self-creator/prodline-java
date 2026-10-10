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
 *   <li>{@code R} 字符串：必须是已存在的文件（存在性校验在本类内做，见 {@link #cmd}）
 *   <li>{@code i} 整数：**给了就传**（0 与负数也传，"明确要求 0" ≠ "没提供"）；{@code I} 整数：带缺省、总传
 *   <li>{@code f} 浮点：**给了就传**（同上）；{@code F} 浮点：带缺省、总传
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
                    if (v != null && !v.isEmpty()) addFlagValue(c, flag, v);
                }
                case "r" -> {
                    // 必填字符串（非空即可，未必是文件路径）
                    String v = str(args, key, null);
                    if (v != null && !v.isEmpty()) addFlagValue(c, flag, v);
                }
                case "R" -> {
                    // 必填且必须是已存在的文件（缺料不跑，跑了也是假结论）
                    // ★ 2026-10-04：注释早就这么写，但校验只在 GatesPlugin.gate 外面补了一层——
                    //   任何**直接调 ScriptBridge.run** 的插件按注释用 "R" 就会静默放过缺料输入。
                    //   存在性校验下沉到本类：判据归判据，不依赖调用方记得自己再查一遍。
                    String v = str(args, key, null);
                    if (v == null || v.isEmpty()) throw new IllegalArgumentException(key + " 缺失（kind=R，必填文件）");
                    if (!Files.isRegularFile(Path.of(v))) {
                        throw new IllegalArgumentException(key + " 不是已存在的文件：" + v);
                    }
                    addFlagValue(c, flag, v);
                }
                // S = 带缺省的字符串：有传值就用传值，没传才用缺省（写反会造成"传了也不生效"）
                case "S" -> addFlagValue(c, flag, str(args, key, def));
                case "i" -> {
                    // ★ 2026-10-04：旧写法 `v > 0 才传` 把 **0 与负数静默丢弃**——
                    //   `vshift: 0`（明确要求不补偿）不传 ⇒ 脚本用自带缺省，判据被换掉而报告不留痕。
                    //   现在：键存在且是数字就传（0/负数照传）；键不存在才不传；非数字报错。
                    if (args.containsKey(key) && args.get(key) != null) {
                        c.add(flag); c.add(String.valueOf(requireLong(args, key)));
                    }
                }
                case "I" -> {
                    long v = Json.longOr(args, key, def == null ? 0 : Long.parseLong(def));
                    c.add(flag); c.add(String.valueOf(v));
                }
                case "f" -> {
                    if (args.containsKey(key) && args.get(key) != null) {
                        c.add(flag); c.add(fmt(requireNum(args, key)));
                    }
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
                    // ★ 2026-10-04：元素数 ≠2 时旧写法**静默不传** ⇒ 门禁照样 PASS，
                    //   而"人眼确认后登记"这件事实际没发生。元素数不对就报错，不许静默。
                    List<Object> p = Json.arrOr(args, key);
                    if (!p.isEmpty()) {   // 压根没给（或给了空表）＝不做这项确认，不传是对的
                        if (p.size() != 2) {
                            throw new IllegalArgumentException("--confirm 需要 2 个值（实际 " + p.size()
                                    + " 个）：" + p + "（不能静默不传，否则门禁会在没确认的情况下 PASS）");
                        }
                        c.add(flag); c.add(String.valueOf(p.get(0))); c.add(String.valueOf(p.get(1)));
                    }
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
     * 挂「旗标 + 值」。★ 2026-10-09：值以 - 开头时（如 --lowvram,--novram,--cpu 这类
     * 旗标清单作为值），两段式 argv 会被 argparse 当成另一个选项而报
     * expected one argument（exit 2）——子进程内炸，引擎侧只看到门禁莫名 FAIL。
     * 改用「旗标=值」等号形式，argparse 原生支持；不以 - 开头的值维持两段式不变
     * （存量脚本全部不受影响——此前没有任何脚本收到过 - 开头的值）。
     */
    private static void addFlagValue(List<String> c, String flag, String v) {
        if (v != null && v.startsWith("-")) { c.add(flag + "=" + v); }
        else { c.add(flag); c.add(v); }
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
        // ★ 2026-10-04：中文 Windows 下脚本 print 任何非 GBK 字符会抛 UnicodeEncodeError——
        //   轻则 stdoutTail 乱码（判据证据不可读），重则"门禁自己挂了"。一处设好，所有门禁受益。
        env.put("PYTHONUTF8", "1");
        env.put("PYTHONIOENCODING", "utf-8");
        Proc.Out o = Proc.run(c, Path.of(pluginsDir), env, Json.longOr(args, "timeoutSec", defaultTimeoutSec));
        d.put("script", script);
        d.put("cmd", c.toString());
        d.put("exit", o.code());
        // ★ 2026-10-04：out/err 分头取尾巴。旧写法两个字段都是 o.tail(...)，
        //   一旦脚本往 stderr 写一行，stdoutTail 就成了 stderr 的复制品（判据证据丢失）。
        d.put("stderrTail", o.errTail(12));
        d.put("stdoutTail", o.outTail(15));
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
        double x;
        if (v instanceof Number n) x = n.doubleValue();
        else {
            try { x = Double.parseDouble(String.valueOf(v).trim()); }
            catch (NumberFormatException e) { return d; }
        }
        // ★ 2026-10-04：字符串 "NaN"/"Infinity" **能解析成功**，直接返回真 NaN ⇒
        //   后续比较恒为 false（判据静默失效）。非有限值一律退回缺省。
        return Double.isFinite(x) ? x : d;
    }

    /**
     * kind {@code i} 的严格取整：给了就必须是能解析的整数，解析不了就报错（不静默丢弃）。
     * ★ 2026-10-04：旧写法 {@code Json.longOr(args,key,0)} 会把"给了但写成字符串/写错"的值
     * 悄悄换成默认 0，再被 {@code >0} 过滤掉 —— 参数没传到，报告里却看不出任何异常。
     */
    static long requireLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s) {
            try { return Long.parseLong(s.trim()); }
            catch (NumberFormatException e) { throw new IllegalArgumentException(key + " 不是整数：" + s); }
        }
        throw new IllegalArgumentException(key + " 不是整数：" + v);
    }

    /** kind {@code f} 的严格取浮点：NaN/Infinity 一律报错（写进台账/JSON 会变成非法值）。 */
    static double requireNum(Map<String, Object> args, String key) {
        Object v = args.get(key);
        double d;
        if (v instanceof Number n) d = n.doubleValue();
        else if (v instanceof String s) {
            try { d = Double.parseDouble(s.trim()); }
            catch (NumberFormatException e) { throw new IllegalArgumentException(key + " 不是数字：" + s); }
        } else {
            throw new IllegalArgumentException(key + " 不是数字：" + v);
        }
        if (!Double.isFinite(d)) throw new IllegalArgumentException(key + " 不是有限数：" + v);
        return d;
    }

    static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.3f", v);
    }

    static String utf8(Path p) throws java.io.IOException {
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    /**
     * 取脚本 stdout 里 {@code [tag] SUMMARY {json}} 的机读计数（取最后一次出现的那行）。
     *
     * <p>★ 2026-10-04：只判退出码时，"真做了 12 段"和"12 段全跳过、零工作量"长得一模一样，
     * 台账里连 ok/fail 计数都没有。要求脚本打一行机读摘要，插件就能断言工作量并记账。
     */
    static Map<String, Object> summary(String stdout, String tag) {
        if (stdout == null) return null;
        String marker = "[" + tag + "] SUMMARY ";
        int idx = stdout.lastIndexOf(marker);
        if (idx < 0) return null;
        int e = stdout.indexOf('\n', idx);
        String line = (e < 0 ? stdout.substring(idx) : stdout.substring(idx, e)).substring(marker.length()).trim();
        try {
            return Json.parseObj(line);
        } catch (Exception ex) {
            return null;
        }
    }
}
