package prodline.workflow;

import prodline.kernel.Capability;
import prodline.kernel.EventBus;
import prodline.util.Json;
import prodline.util.Proc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 通用工作流实例：事件通知驱动的阶段状态机。
 *
 * 工作方式：
 *  - 每个 stage 声明 waits（等待的事件类型集合）与 emits（通过后自己发的事件）；
 *    waits 为空 = 立即可跑；收到的事件满足 waits → 触发执行；
 *  - 引擎自动为每个 stage 发 stage.{id}.done / stage.{id}.failed，因此
 *    "after A" 就是 waits:["stage.A.done"] —— 事件通知驱动，不是硬编码顺序；
 *  - 意图先落、结果后补：开跑前写 intent，所有分支（PASS/FAIL/SKIP/ERROR）补 result；
 *  - 非可选 stage 失败 → 工作流立即 FAILED，其余 PENDING 记 SKIP(blocked)（fail-closed）；
 *    optional=true 的 stage 失败 → 记 SKIP 继续；
 *  - 自定义：新增 action 即新增能力（插件注册），或用 exec 插件直接挂外部命令，
 *    引擎本身零修改。
 *
 * 内核契约：全部状态变更只在引擎单线程上发生（事件从总线 marshal 过来）。
 */
public final class WorkflowEngine implements AutoCloseable {

    /** 占位符前缀。单点定义：替换、报错、查找都引用它，不再各处写字面量。
     *  ⚠ 包级可见是刻意的：StandardFlows 的键名收集是这里的**镜像**，必须共用同一份定义。 */
    static final String PREFIX = "@paths.";

    public record StageDef(String id, String action, Map<String, Object> args,
                           List<String> waits, List<String> emits, boolean optional) {}

    public static List<StageDef> parseStages(Map<String, Object> profile) {
        Map<String, Object> wf = Json.obj(profile, "workflow");
        List<Object> ss = Json.arr(wf, "stages");
        Map<String, Object> paths = profile.get("paths") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
        List<StageDef> out = new ArrayList<>();
        Set<String> ids = new java.util.HashSet<>();
        for (Object o : ss) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) o;
            String id = Json.str(m, "id");
            if (!ids.add(id)) throw new IllegalArgumentException("stage id 重复: " + id);
            String action = Json.str(m, "action");
            @SuppressWarnings("unchecked")
            Map<String, Object> args = m.get("args") instanceof Map<?, ?> mm ? (Map<String, Object>) mm : Map.of();
            // @paths.xxx 引用：stage args 引用 profile.paths，避免同一份路径抄两处（一份数据只有一处）
            Map<String, Object> resolved = new LinkedHashMap<>();
            for (var e : args.entrySet()) resolved.put(e.getKey(), deepResolve(e.getValue(), paths));
            List<String> waits = new ArrayList<>();
            for (Object w : Json.arrOr(m, "waits")) waits.add(String.valueOf(w));
            List<String> emits = new ArrayList<>();
            for (Object w : Json.arrOr(m, "emits")) emits.add(String.valueOf(w));
            boolean optional = Json.boolOr(m, "optional", false);
            out.add(new StageDef(id, action, resolved, waits, emits, optional));
        }
        if (out.isEmpty()) throw new IllegalArgumentException("workflow.stages 为空");
        return out;
    }

    /** @paths.xxx 深替换：递归进 List/Map（exec.run 的 cmd 是列表，元素也要替换——E2E 实测教训）。 */
    private static Object deepResolve(Object v, Map<String, Object> paths) {
        if (v instanceof String s) return substString(s, paths);
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            for (Object x : l) out.add(deepResolve(x, paths));
            return out;
        }
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()), deepResolve(e.getValue(), paths));
            return out;
        }
        return v;
    }

    /**
     * 字符串内的 @paths 替换（**子串级**，不再要求整串相等）。
     *
     * ⚠ 为什么必须有这一步（2026-10-03 事故）：旧实现要求字符串**完全等于** "@paths.xxx"，
     *   于是 env 里的 "PRODLINE_PROJECT=@paths.capProject"、glob 里的 "*@paths.clipSuffix"
     *   这类**嵌在字串中间**的引用一律替换不掉，原样当作字面量塞进子进程 ——
     *   dry-run 发现不了（它不执行命令），实跑第一秒就炸「项目根不存在：@paths.capProject」。
     *   ⇒ 教训：占位符替换必须按**子串**做；且 dry-run 通过**不足以**证明绑定正确。
     */
    private static String substString(String s, Map<String, Object> paths) {
        if (!s.contains(PREFIX)) return s;
        StringBuilder sb = new StringBuilder(s);
        int pos = 0;
        while (true) {
            int i = sb.indexOf(PREFIX, pos);
            if (i < 0) break;

            // ① 转义：`@@paths.x` 表示**字面量** "@paths.x"。
            //    没有转义机制的话，模板里任何合法的字面占位符文本（说明文字、
            //    社交句柄式的写法）都会被强制当成引用、然后在缺键时直接报错 ——
            //    原可运行的批次会因此根本起不来（三家一致要求补转义）。
            if (i > 0 && sb.charAt(i - 1) == '@') {
                sb.delete(i, i + 1);                 // 吃掉一个 '@'，保留字面文本
                pos = i + 1;                         // 定位到该字面文本之后继续扫描
                continue;
            }

            int start = i + PREFIX.length();
            int end = start;
            // ② 键名用**白名单**（只允许标识符字符），不是黑名单。
            //   黑名单版列了一串"终止符"（/ \ . 空格 , * =），漏了 "&"，
            //   于是 "A=@paths.root&B=@paths.suffix" 被扫成一个不存在的键 "root&B"
            //   ⇒ 当场被本仓库 selftest 抓包。白名单不会漏新的分隔符。
            while (end < sb.length() && isKeyChar(sb.charAt(end))) end++;
            if (end == start) {
                throw new IllegalArgumentException(
                        "占位符缺键名：紧跟 " + PREFIX + " 之后没有合法键名，无法确定它引用哪个 path；原文：" + redact(s));
            }
            String key = sb.substring(start, end);

            // ③ 截断处必须说得清：**静默截断造出坏串**比直接报错难查十倍。
            //    想把键写成 scene-name 时，白名单会把它切成 "scene"；若 "scene" 恰好
            //    已绑定，就会替换成 "<值>-name" 这种半截坏串且不吭声。
            //    ⇒ 键名后紧跟的字符必须是明确的分隔/收尾形态，其余一律报错。
            char trailing = end < sb.length() ? sb.charAt(end) : '\0';
            if (trailing != '\0' && TRAIL_OK.indexOf(trailing) < 0) {
                throw new IllegalArgumentException(
                        "占位符 " + PREFIX + key + " 的键名后紧跟了非法字符 '" + trailing + "'："
                                + "键名只允许字母/数字/下划线（要写字面量请转义为 \"@" + PREFIX + key
                                + "\"）；原文：" + redact(s));
            }

            // ④ 未绑定 → 当场说清，绝不把半替换的串往下传。
            //    初版这里写的是 `break`：一个未绑定键会让**同一个字符串后面所有合法
            //    占位符跟着不被替换**（静默半替换），且上层完全无感知。
            if (!paths.containsKey(key)) {
                throw new IllegalArgumentException(
                        "占位符 " + PREFIX + key + " 未绑定：profile 的 paths 中没有这个键"
                                + "（可用键共 " + paths.size() + " 个：" + String.join("、", paths.keySet())
                                + "）；原文：" + redact(s));
            }
            String rs = String.valueOf(paths.get(key));
            // ⑤ pos 推到替换结果末尾之后 ⇒ 替换进去的值本身若含 "@paths."，
            //    不会被再次解析（防自引用无限展开，也防「值里的内容反过来当引用」）。
            sb.replace(i, end, rs);
            pos = i + rs.length();
        }
        return sb.toString();
    }

    /** 键名之后允许紧跟的字符（用来区分「正常分隔」与「键名疑似写错」）。 */
    private static final String TRAIL_OK = " \t\r\n/\\.,*=&\"':;)]}#%!";

    /**
     * 报错信息里回显原文时要脱敏：原文可能含内网绝对路径，直接打进日志/台账
     * 等于把路径布局外泄（2026-10-03 复核提出）。
     * 识别并替换四类路径形态（V3 复核补全）：盘符段、UNC 段、POSIX 绝对段、scheme:// 段；
     * **不用正则**（本机 JDK 正则引擎有既有环境问题 T12，且规避该依赖）。
     * ⚠ 注释里不要写出盘符形状的字面样例 —— T20 协议洁净会把它当成 src/ 里的盘符直接判红。
     */
    private static String redact(String s) {
        if (s == null) return "(null)";
        StringBuilder out = new StringBuilder();
        int i = 0;
        int n = s.length();
        while (i < n) {
            boolean hit = false;
            // ① 盘符段：字母 + 冒号 + 斜杠类
            if (i + 2 < n && isAsciiLetter(s.charAt(i)) && s.charAt(i + 1) == ':'
                    && (s.charAt(i + 2) == '\\' || s.charAt(i + 2) == '/')) {
                hit = true;
            }
            // ② UNC 段：双反斜杠开头
            else if (i + 1 < n && s.charAt(i) == '\\' && s.charAt(i + 1) == '\\') {
                hit = true;
            }
            // ③ POSIX 绝对段：空白/引号/串首后的 / 开头（避免把普通斜杠词当路径）
            else if (s.charAt(i) == '/'
                    && (i == 0 || isPathSep(s.charAt(i - 1)))) {
                hit = true;
            }
            // ④ scheme 段：字母序列后跟 冒号+双斜杠（file 等协议形态）
            else if (isSchemeStart(s, i)) {
                hit = true;
            }
            if (hit) {
                int j = i;
                while (j < n) {
                    char c = s.charAt(j);
                    if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '"' || c == '\''
                            || c == ',' || c == ';') break;
                    j++;
                }
                out.append("[PATH]");
                i = j;
            } else {
                out.append(s.charAt(i));
                i++;
            }
        }
        // 截断改为"首尾保留"：只留头部会把半段路径留在尾部，反而拼出可疑段（V3 复核）
        return out.length() <= 160 ? out.toString()
                : out.substring(0, 100) + "…(中略)…" + out.substring(out.length() - 40);
    }

    /** 是否处于"可以作为路径起点"的前置语境（串首、空白、引号、括号之后）。 */
    private static boolean isPathSep(char prev) {
        return prev == ' ' || prev == '\t' || prev == '\r' || prev == '\n' || prev == '"'
                || prev == '\'' || prev == '(' || prev == '[' || prev == '{' || prev == '=';
    }

    /** scheme 段判定：从 i 起是纯字母序列，且其后紧跟 冒号+双斜杠。 */
    private static boolean isSchemeStart(String s, int i) {
        int k = i;
        while (k < s.length() && isAsciiLetter(s.charAt(k))) k++;
        return k > i && k + 2 < s.length()
                && s.charAt(k) == ':' && s.charAt(k + 1) == '/' && s.charAt(k + 2) == '/';
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    /** 键名允许出现哪些字符（白名单：字母/数字/下划线）。选型理由见 substString 内注释。
     *  ⚠ 包级可见同理：键名规则必须与 StandardFlows 的收集器是同一份。 */
    static boolean isKeyChar(char c) {
        return c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    private final EventBus bus;
    private final Ledger ledger;
    private final Map<String, Capability.Action> actions;
    private final Map<String, StageDef> stages = new LinkedHashMap<>();
    private final Map<String, String> state = new LinkedHashMap<>();
    private final Set<String> received = ConcurrentHashMap.newKeySet();
    private final String runId;
    private final CountDownLatch finished = new CountDownLatch(1);
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "prodline-engine");
        t.setDaemon(false);
        return t;
    });
    private final AutoCloseable subscription;
    private volatile String outcome = "RUNNING";
    /** 当前正在跑的 stage（异常兜底要往台账补哪一条 result 用它）。 */
    private volatile String currentStage;

    public WorkflowEngine(List<StageDef> stageDefs, Map<String, Capability.Action> actions,
                          EventBus bus, Ledger ledger, String runId, List<String> resumeSkip) {
        this.bus = bus;
        this.ledger = ledger;
        this.actions = actions;
        this.runId = runId;
        for (StageDef s : stageDefs) {
            stages.put(s.id(), s);
            setState(s.id(), "PENDING");
        }
        subscription = bus.on("*", e -> worker.execute(() -> runOnWorker("事件分发", () -> onEvent(e))));
        this.resumeSkip = List.copyOf(resumeSkip);
    }

    private final List<String> resumeSkip;

    public void start() {
        worker.execute(() -> runOnWorker("启动/断点续跑", () -> {
            // 断点续跑：跳过的 stage 记 assumed-pass（先 intent 后 result——否则成孤儿结果）
            for (String id : resumeSkip) {
                // currentStage 先于存在性检查赋值：这一步若抛异常，兜底要能把失败归到**用户点名的那个 id**上，
                // 而不是留一条没有归属的异常（探针实测：原先归不到，台账里只剩其他 stage 的 blocked 记录）
                currentStage = id;
                StageDef s = stages.get(id);
                if (s == null) throw new IllegalArgumentException("--skip/--fromStage 指定了不存在的 stage: " + id);
                setState(id, "SKIP");
                received.add(doneType(id));
                ledger.intent(runId, id);
                ledger.result(runId, id, "SKIP", Map.of("why", "assumed-pass(resume)"));
            }
            currentStage = null;
            kick();
        }));
    }

    /**
     * worker 线程上的一切执行都经这里 —— 任何逃逸异常都必须变成 FAILED + countDown。
     *
     * <p>⚠ 为什么必须有（清单第 9 条，最严重的一条）：worker 是 <code>newSingleThreadExecutor()</code>，
     * 任务抛异常时 ThreadPoolExecutor 只把线程换掉、把堆栈打到 stderr，**不会**
     * <code>finished.countDown()</code> —— 于是 await() 一路等到超时（默认 15000s ≈ 4h10m），
     * 期间 state 停在 RUNNING、退出码最后才给，人看到的是"还在跑"。
     * 「命令返回成功但那件事没发生」的反面同样致命：**没发生却显示还在发生**。
     * 这里要的是"立刻、如实地失败"。
     */
    private void runOnWorker(String what, Runnable body) {
        try {
            body.run();
        } catch (Throwable t) {
            failHard(what, t);
        } finally {
            // countDown 收进 finally（清单第 9 条 b）：正常路径由 kick()/runStage() 负责释放，
            // 这里只是最后一道"绝不允许挂住等待方"的保险（latch 计到 0 后再 count 是空操作）。
            if (!"RUNNING".equals(outcome)) finished.countDown();
        }
    }

    /** 逃逸异常的统一出口：如实记 ERROR + 封锁剩余 stage + 立刻放行等待方。 */
    private void failHard(String what, Throwable t) {
        String id = currentStage;
        outcome = "FAILED";
        System.err.println("[engine] worker 异常（" + what + (id == null ? "" : " @stage=" + id)
                + "）：工作流立即判 FAILED —— 不再等 timeout，也不静默挂住: " + t);
        t.printStackTrace();
        if (id != null) {
            try {
                setState(id, "FAIL");
                // 台账铁律「所有分支（含异常）都补 result」：异常类失败用台账既有词表 ERROR
                // （与 action 抛异常同义），不新造状态；verify/limitations 对非 PASS 一律按未通过处理。
                ledger.intent(runId, id);
                ledger.result(runId, id, Capability.ActionResult.ERROR,
                        Map.of("why", "engine worker 异常: " + t));
            } catch (Throwable w) {
                System.err.println("[engine] 异常路径补写台账也失败（台账本身不可写，如实报出）: " + w);
            }
        }
        try {
            publishBlocked();
        } catch (Throwable w) {
            System.err.println("[engine] 封锁剩余 stage 失败: " + w);
        }
        finished.countDown();
    }

    private static String doneType(String stage) { return "stage." + stage + ".done"; }
    private static String failedType(String stage) { return "stage." + stage + ".failed"; }

    private void onEvent(EventBus.Event e) {
        received.add(e.type());
        kick();
    }

    /** 检查所有 PENDING：waits 已满足的立即执行。只在引擎线程调用。 */
    private void kick() {
        if (!"RUNNING".equals(outcome)) return;
        for (StageDef s : stages.values()) {
            if (!"PENDING".equals(state.get(s.id()))) continue;
            if (received.containsAll(s.waits())) {
                runStage(s);
                if (!"RUNNING".equals(outcome)) return;
            }
        }
        boolean allResolved = state.values().stream().noneMatch("PENDING"::equals);
        if (allResolved) {
            outcome = state.containsValue("FAIL") ? "FAILED" : "DONE";
            finished.countDown();
        }
    }

    private void runStage(StageDef s) {
        currentStage = s.id();   // 台账/latch 之外的任何一步抛异常，兜底要知道该给谁补 result
        setState(s.id(), "RUNNING");
        ledger.intent(runId, s.id());
        Capability.Action a = actions.get(s.action());
        Capability.ActionResult r;
        if (a == null) {
            r = Capability.ActionResult.error("未注册的 action: " + s.action() + "（fail-closed：装配缺能力不许静默跳过）");
        } else {
            try {
                r = a.run(s.args());
            } catch (Exception ex) {
                r = new Capability.ActionResult(Capability.ActionResult.ERROR, Map.of("why", Proc.stack(ex)));
            }
        }
        Map<String, Object> data = new LinkedHashMap<>(r.data());
        data.put("status", r.status());
        switch (r.status()) {
            case Capability.ActionResult.PASS -> {
                ledger.result(runId, s.id(), "PASS", data);
                setState(s.id(), "PASS");
                publishDone(s, false);
            }
            case Capability.ActionResult.SKIP -> {
                ledger.result(runId, s.id(), "SKIP", data);
                setState(s.id(), "SKIP");
                publishDone(s, true);
            }
            default -> { // FAIL / ERROR
                if (s.optional()) {
                    data.put("why", data.getOrDefault("why", "") + "（optional=true，失败降级为 SKIP 继续）");
                    ledger.result(runId, s.id(), "SKIP", data);
                    setState(s.id(), "SKIP");
                    publishDone(s, true);
                } else {
                    ledger.result(runId, s.id(), r.status(), data);
                    setState(s.id(), "FAIL");
                    outcome = "FAILED";
                    bus.publish(EventBus.Event.of(failedType(s.id()), runId, data));
                    publishBlocked();
                    finished.countDown();
                }
            }
        }
        currentStage = null;
    }

    private void publishDone(StageDef s, boolean optionalFlag) {
        bus.publish(EventBus.Event.of(doneType(s.id()), runId, Map.of("optional", optionalFlag)));
        StageDef def = stages.get(s.id());
        for (String custom : def.emits()) {
            bus.publish(EventBus.Event.of(custom, runId, Map.of("from", s.id())));
        }
    }

    private void publishBlocked() {
        for (StageDef s : stages.values()) {
            if ("PENDING".equals(state.get(s.id()))) {
                setState(s.id(), "SKIP");
                ledger.intent(runId, s.id());
                ledger.result(runId, s.id(), "SKIP", Map.of("why", "blocked by earlier failure"));
            }
        }
    }

    /** 等待工作流结束，返回最终 outcome：DONE / FAILED / RUNNING(超时)。 */
    public String await(long timeoutSec) throws InterruptedException {
        if (!finished.await(timeoutSec, TimeUnit.SECONDS)) {
            // B16：超时 ≠ 只有一句"超时"。最常见的死因是 waits 引用了**永不发生**的
            // 事件（拼写错 / 阶段被删 / 事件名与 stage.id 不一致），链路永远 PENDING。
            // 把"还卡在哪、各自在等什么"列出来，才不用人工对着流程图猜。
            List<String> stuck = new ArrayList<>();
            synchronized (state) {
                for (var e : state.entrySet()) {
                    if (!"PENDING".equals(e.getValue())) continue;
                    StageDef sd = stages.get(e.getKey());
                    stuck.add(e.getKey() + "（等: " + (sd == null ? "?" : sd.waits()) + "）");
                }
            }
            System.err.println("[engine] await 超时(" + timeoutSec + "s) 仍未结束的 stage"
                    + (stuck.isEmpty() ? "：无 PENDING（可能是收尾线程仍在写台账）" : "："));
            for (String s : stuck) System.err.println("  - " + s);
        }
        return outcome;
    }

    /**
     * 唯一的 state 写入口 —— 读写必须同一把锁。
     *
     * ⚠ 为什么要收口（B2 / 2026-10-03）：原先 7 处写入全在引擎 worker 线程里
     * 裸写 LinkedHashMap，而 `state()` 虽加了 `synchronized (state)`，
     * **锁只拦住了读者之间，拦不住读者 × 写者** —— 既可能读到过期状态，
     * 也可能在 copyOf 途中撞上 ConcurrentModificationException。
     * 现在所有写入都经这里与 `state()` 共用同一把锁。
     * （没有改成 ConcurrentHashMap：state 要保持 stage 声明顺序给看板用。）
     */
    private void setState(String id, String status) {
        synchronized (state) { state.put(id, status); }
    }

    public Map<String, String> state() {
        synchronized (state) {
            return Map.copyOf(state);
        }
    }

    public String outcome() { return outcome; }

    @Override
    public void close() {
        try { subscription.close(); } catch (Exception ignored) { }
        worker.shutdownNow();
    }
}
