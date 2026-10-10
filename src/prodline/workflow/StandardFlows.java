package prodline.workflow;

import prodline.kernel.Capability;
import prodline.util.Json;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 标准编排资产库（Standard Flows）——**编排结构回归系统资产**。
 *
 * <p>背景（2026-10-03 实锤）：早期 profile 把 <code>workflow.stages</code> 整份 DAG 写在项目侧，
 * 于是「标准工作流」退化成人人可改的配置——每个项目抄一份、顺序随便调、门禁随便拿掉，
 * 与手工拼装没有区别。本类确立新契约：
 *
 * <pre>
 *   编排结构（stage DAG：id/action/waits/必经环节）  →  系统资产， flows/&lt;name&gt;.v&lt;n&gt;.json，受仓库管控
 *   项目 profile                                    →  只能声明「用哪条流」＋填 paths 数据＋ stage 参数微调
 * </pre>
 *
 * <p>lint 六条硬规则（任一命中即 FAIL 并列出原因，fail-closed）：
 * <ol>
 *   <li>R1 缺必经阶段（required ⊆ 实际阶段）</li>
 *   <li>R2 非白名单阶段（实际阶段不得凭空新增）</li>
 *   <li>R3 action 被改写（同一 id 的 action 必须与标准流一致）</li>
 *   <li>R4 依赖被削弱（标准 waits ⊆ 实际 waits，门禁不可绕过）</li>
 *   <li>R5 顺序漂移（公共阶段相对次序必须与标准流一致）</li>
 *   <li>R6 未注册 action（给了 knownActions 就必须命中）</li>
 * </ol>
 */
public final class StandardFlows {

    private StandardFlows() {}

    /** 标准流模板（一份文件 = 一条标准编排）。 */
    public record Template(String name, String version, String title, Path file,
                           List<String> required, List<String> extendAllow,
                           Map<String, List<String>> waits, List<Object> stages) {}

    /**
     * 标准流目录定位：环境变量 {@code PRODLINE_FLOWS} 优先；否则按 classpath 代码位置同级的 flows/。
     * 不做层级反推 guessing——环境变量与 classpath 解析都是显式真相源。
     */
    public static Path dir() {
        String env = System.getenv("PRODLINE_FLOWS");
        if (env != null && !env.isBlank() && Files.isDirectory(Path.of(env))) return Path.of(env);
        try {
            Path code = Path.of(StandardFlows.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path base = Files.isDirectory(code) ? code : code.getParent();
            Path d = base.resolve("flows");
            warnIfStaleCopy(d, base.getParent() == null ? null : base.getParent().resolve("flows"));
            return d;
        } catch (Exception e) {
            return Path.of("flows");
        }
    }

    /**
     * 副本漂移哨兵：构建会把 flows/ 拷进 out/flows，改了源编排却忘了重建 → 静默读到旧编排。
     * 2026-10-03 实测就因此拿错过标准流版本（结论错误），故加显式提示。
     */
    private static void warnIfStaleCopy(Path copyDir, Path srcDir) {
        try {
            if (srcDir == null || !Files.isDirectory(srcDir) || Files.isSameFile(srcDir, copyDir)) return;
            List<String> stale = new ArrayList<>();
            try (Stream<Path> ls = Files.list(srcDir)) {
                for (Path f : ls.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                    Path c = copyDir.resolve(f.getFileName());
                    if (!Files.exists(c)
                            || Files.getLastModifiedTime(c).compareTo(Files.getLastModifiedTime(f)) < 0) {
                        stale.add(f.getFileName().toString());
                    }
                }
            }
            if (!stale.isEmpty()) {
                System.err.println("[standard-flows] ⚠ 标准编排副本过期（读到的是旧编排，改了源不生效）：" + String.join(", ", stale));
                System.err.println("[standard-flows]   修法：重新构建把 flows/ 拷进运行目录（bash build.sh）。");
            }
        } catch (Exception ignore) { }
    }

    public static List<Template> all(Path dir) {
        List<Template> out = new ArrayList<>();
        if (dir == null || !Files.isDirectory(dir)) return out;
        try (Stream<Path> ls = Files.list(dir)) {
            ls.filter(f -> f.getFileName().toString().endsWith(".json"))
              .sorted()
              .forEach(f -> load(f).ifPresent(out::add));
        } catch (Exception ignore) { }
        return out;
    }

    @SuppressWarnings("unchecked")
    public static Optional<Template> load(Path f) {
        try {
            Map<String, Object> m = Json.parseObj(Files.readString(f, StandardCharsets.UTF_8));
            String name = Json.strOr(m, "name", "");
            if (name.isEmpty()) {
                String fn = f.getFileName().toString();
                name = fn.contains(".") ? fn.substring(0, fn.indexOf('.')) : fn;
            }
            String version = Json.strOr(m, "version", "v1");
            String title = Json.strOr(m, "title", "");
            List<String> required = new ArrayList<>();
            for (Object o : Json.arrOr(m, "required")) required.add(String.valueOf(o));
            List<String> extendAllow = new ArrayList<>();
            for (Object o : Json.arrOr(m, "extendAllow")) extendAllow.add(String.valueOf(o));
            List<Object> stages = new ArrayList<>(Json.arrOr(m, "stages"));
            Map<String, List<String>> waits = new LinkedHashMap<>();
            for (Object o : stages) {
                Map<String, Object> s = (Map<String, Object>) o;
                String id = Json.str(s, "id");
                List<String> w = new ArrayList<>();
                for (Object x : Json.arrOr(s, "waits")) w.add(String.valueOf(x));
                waits.put(id, w);
            }
            return Optional.of(new Template(name, version, title, f, required, extendAllow, waits, stages));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public static Optional<Template> find(Path dir, String name, String version) {
        for (Template t : all(dir)) {
            if (!t.name().equals(name)) continue;
            if (version == null || version.isBlank() || version.equals(t.version())) return Optional.of(t);
        }
        return Optional.empty();
    }

    /** flow.list：列出可用标准编排（含每条流要求项目提供的 paths 键，供 profile 填写）。 */
    public static Capability.ActionResult listFlows(Path dir) {
        List<Template> ts = all(dir);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("flowsDir", dir == null ? "" : dir.toString());
        List<Object> items = new ArrayList<>();
        for (Template t : ts) {
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("flow", t.name() + "/" + t.version());
            it.put("title", t.title());
            it.put("stages", t.stages().size());
            it.put("required", t.required());
            it.put("requiredPaths", referencedPathKeys(t.stages()));
            items.add(it);
        }
        d.put("flows", items);
        if (ts.isEmpty()) {
            d.put("why", "标准流目录为空或不可读: " + dir);
            return Capability.ActionResult.fail(d);
        }
        return Capability.ActionResult.pass(d);
    }

    /** flow.resolve：按标准流检查项目 paths 是否齐备（缺即 FAIL——不许带病开工）。 */
    public static Capability.ActionResult resolve(Template t, Map<String, Object> paths) {
        List<String> keys = referencedPathKeys(t.stages());
        List<String> missing = new ArrayList<>();
        for (String k : keys) {
            Object v = paths == null ? null : paths.get(k);
            if (v == null || String.valueOf(v).isBlank()) missing.add(k);
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("flow", t.name() + "/" + t.version());
        d.put("requiredPaths", keys);
        d.put("missingPaths", missing);
        if (!missing.isEmpty()) return Capability.ActionResult.fail(d);
        return Capability.ActionResult.pass(d);
    }

    /**
     * flow.lint：实际编排 vs 标准流的结构合规校验（R1–R6）。
     *
     * @param stages       实际 stage 列表（profile.workflow.stages）；为空表示完全采用标准结构
     * @param knownActions 引擎已注册 action 集合；传 null 或空则跳过 R6（记为 UNVERIFIED，不假装通过）
     * @param allowExtra   额外允许存在的 stage id（命令行临时豁免，需显式给出）
     */
    public static Capability.ActionResult lint(Template t, List<Object> stages,
                                               Set<String> knownActions, Set<String> allowExtra) {
        Map<String, Object> d = new LinkedHashMap<>();
        List<String> issues = new ArrayList<>();
        d.put("flow", t.name() + "/" + t.version());

        List<Object> actual = (stages == null || stages.isEmpty()) ? t.stages() : stages;
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        List<String> seq = new ArrayList<>();
        for (Object o : actual) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) o;
            String id = Json.str(m, "id");
            if (id.isEmpty()) { issues.add("存在无 id 的 stage"); continue; }
            if (byId.putIfAbsent(id, m) != null) issues.add("stage id 重复: " + id);
            seq.add(id);
        }

        // R1 缺必经阶段
        for (String r : t.required()) if (!byId.containsKey(r)) issues.add("R1 缺必经阶段 " + r);

        // 标准序位：以模板 stages 顺序为基准
        List<String> stdSeq = new ArrayList<>();
        for (Object o : t.stages()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) o;
            stdSeq.add(Json.str(m, "id"));
        }
        Map<String, String> stdAction = new LinkedHashMap<>();
        for (Object o : t.stages()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) o;
            stdAction.put(Json.str(m, "id"), Json.str(m, "action"));
        }
        Set<String> extraAllow = new LinkedHashSet<>(t.extendAllow());
        if (allowExtra != null) extraAllow.addAll(allowExtra);

        for (String id : seq) {
            Map<String, Object> m = byId.get(id);
            String act = Json.str(m, "action");
            if (act.isEmpty()) issues.add("R3 阶段 " + id + " 缺 action");
            String expect = stdAction.get(id);
            if (expect == null) {
                if (!extraAllow.contains(id)) issues.add("R2 非白名单阶段 " + id + "（标准流未定义）");
            } else if (!expect.equals(act)) {
                issues.add("R3 阶段 " + id + " action 被改写：标准 " + expect + " → 实际 " + act);
            }
            if (knownActions != null && !knownActions.isEmpty() && !act.isEmpty() && !knownActions.contains(act)) {
                issues.add("R6 阶段 " + id + " 用了未注册 action: " + act);
            }
            // R4 依赖被削弱（新增等待允许，删标准等待不行）
            List<String> need = t.waits().get(id);
            if (need != null && !need.isEmpty()) {
                Set<String> have = new LinkedHashSet<>();
                for (Object w : Json.arrOr(m, "waits")) have.add(String.valueOf(w));
                for (String n : need) if (!have.contains(n)) issues.add("R4 阶段 " + id + " 未 waits " + n + "（门禁可绕过）");
            }
        }

        // R5 顺序漂移：公共 id 的相对次序必须与标准一致
        int prev = -1;
        for (String id : stdSeq) {
            int idx = seq.indexOf(id);
            if (idx < 0) continue;              // 缺失已由 R1 报
            if (idx < prev) issues.add("R5 阶段顺序漂移：" + id + " 早于标准序位（依轮廓应为 " + prev + " 之后）");
            else prev = idx;
        }

        d.put("checked", seq.size());
        d.put("issues", issues);
        if (knownActions == null || knownActions.isEmpty()) d.put("warn", "knownActions 未提供：R6 action 注册校验 UNVERIFIED");
        if (!issues.isEmpty()) return Capability.ActionResult.fail(d);
        return Capability.ActionResult.pass(d);
    }

    /**
     * 把标准流的 stage DAG 注入 profile（深拷贝，避免改到模板对象）。
     *
     * @param overrides profile.flow.args：{stageId:{key:value}} 形式的**参数级**覆盖（不允许改结构）
     */
    @SuppressWarnings("unchecked")
    public static List<Object> inject(Template t, Map<String, Object> overrides) {
        return inject(t, overrides, null);
    }

    /**
     * 按需挂载注入（2026-10-09 补，15 秒验证片 dry-run 实锤的引擎漏洞）：
     * extendAllow 的扩展阶段（review/g4/archive 等）此前**无条件全量注入**，其 args 里的
     * @paths 引用（reviewFile/finalOutDir…）即使项目根本不挂载该阶段也被强制解析——
     * 没绑定就当场炸，「可选挂载」只有注释没有机制。novel-adapt/v1 与 novel-writing/v1
     * 是最先带非空 extendAllow 的标准流，第一次实跑就打中。
     *
     * 语义：mount=null ⇒ 全注入（旧行为，T44 lint 与既有 profile 不变）；
     *       mount 非 null ⇒ 只注入 required ∪ mount（挂载声明 = profile.flow.mount 数组，阶段 id）。
     * required 恒注入（R1 兜底）；mount 里写错 id 无害（查无此阶段=没挂）；
     * 扩展阶段 waits 只引 required/彼此（现三条流均满足），删除未挂载阶段不会产生悬空等待。
     */
    @SuppressWarnings("unchecked")
    public static List<Object> inject(Template t, Map<String, Object> overrides, java.util.Collection<String> mount) {
        java.util.Set<String> keep = null;
        if (mount != null) {
            keep = new LinkedHashSet<>(t.required());
            keep.addAll(mount);
        }
        List<Object> out = new ArrayList<>();
        for (Object o : t.stages()) {
            Map<String, Object> src = (Map<String, Object>) o;
            if (keep != null && !keep.contains(Json.str(src, "id"))) continue;
            Map<String, Object> c = new LinkedHashMap<>(copyDeep(src));
            Map<String, Object> patch = null;
            if (overrides != null && overrides.get(Json.str(src, "id")) instanceof Map<?, ?> pm) patch = (Map<String, Object>) pm;
            if (patch != null) {
                Map<String, Object> args = new LinkedHashMap<>(
                        c.get("args") instanceof Map<?, ?> a ? (Map<String, Object>) a : Map.of());
                args.putAll(patch);
                c.put("args", args);
            }
            out.add(c);
        }
        return out;
    }

    /** 标准流引用到的 paths 键（扫描 @paths.xxx，含嵌套 list/map）。 */
    public static List<String> referencedPathKeys(List<Object> stages) {
        Set<String> keys = new LinkedHashSet<>();
        collectPathKeys(stages, keys);
        return new ArrayList<>(keys);
    }

    /**
     * 收集所有被引用的 @paths 键名 —— **必须与 WorkflowEngine.substString 同构**。
     *
     * ⚠ 为什么要共用同一套扫描与键名规则（B7 / 2026-10-03）：
     * 原先这里只认「整整以 "@paths." 开头」的字符串，外加一份自定义的终止符集；
     * 而替换器是**子串扫描 + 键名白名单**。两条规则不一致的后果是：
     * 形如 "PROJ=@paths.capProject" 的引用 —— **收集器扫不到**（报告"绑定齐全"），
     * 而**替换器会替换并在缺键时抛"未绑定"** ⇒ 本该在开工前拦住的问题，
     * 被推迟到实跑的第一秒才炸。这与本轮事故里的 dry-run 假绿是同一种机制。
     *
     * ⇒ 现在两边共用 WorkflowEngine.PREFIX 与 WorkflowEngine.isKeyChar，不再各写一份。
     */
    private static void collectPathKeys(Object v, Set<String> keys) {
        if (v instanceof String s) {
            int i = 0;
            while (true) {
                int at = s.indexOf(WorkflowEngine.PREFIX, i);
                if (at < 0) break;
                // 转义段（@@前缀.）＝字面量文本，**不计入待绑定引用**——否则 dry-run
                // 的"缺绑定"预检会把模板里合法的字面占位文本误报成缺键（GLM-V3 复核）。
                // 收集器必须与 substString 的转义语义同构，这是第三处也是最后一处规则点。
                if (at > 0 && s.charAt(at - 1) == '@') { i = at + 1; continue; }
                int start = at + WorkflowEngine.PREFIX.length();
                int end = start;
                while (end < s.length() && WorkflowEngine.isKeyChar(s.charAt(end))) end++;
                if (end > start) keys.add(s.substring(start, end));
                i = end > start ? end : start + 1;   // 空键名时也要推进，避免死循环
            }
        } else if (v instanceof Map<?, ?> m) {
            for (var e : m.entrySet()) collectPathKeys(e.getValue(), keys);
        } else if (v instanceof List<?> l) {
            for (Object o : l) collectPathKeys(o, keys);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyDeep(Map<String, Object> src) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (var e : src.entrySet()) {
            Object v = e.getValue();
            if (v instanceof Map<?, ?> m) v = copyDeep((Map<String, Object>) m);
            else if (v instanceof List<?> l) v = copyList(l);
            out.put(e.getKey(), v);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> copyList(List<?> src) {
        List<Object> out = new ArrayList<>();
        for (Object v : src) {
            if (v instanceof Map<?, ?> m) v = copyDeep((Map<String, Object>) m);
            else if (v instanceof List<?> l) v = copyList(l);
            out.add(v);
        }
        return out;
    }
}
