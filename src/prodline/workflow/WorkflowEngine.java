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
    private static Object substString(String s, Map<String, Object> paths) {
        if (!s.contains("@paths.")) return s;
        StringBuilder sb = new StringBuilder(s);
        int guard = 0;
        while (guard++ < 64) {
            int i = sb.indexOf("@paths.");
            if (i < 0) break;
            int start = i + "@paths.".length();
            int end = start;
            while (end < sb.length()) {
                char c = sb.charAt(end);
                if (c == '/' || c == '\\' || c == '.' || c == ' ' || c == ',' || c == '*' || c == '=') break;
                end++;
            }
            if (end == start) break;                       // "@paths." 后无键名：不猜，原样留
            String key = sb.substring(start, end);
            Object rep = paths.get(key);
            if (rep == null) break;                        // 未绑定：留给 flow.resolve 报错，不静默吞
            String rs = String.valueOf(rep);
            if (rs.contains("@paths.")) break;             // 防自引用无限展开
            sb.replace(i, end, rs);
        }
        return sb.toString();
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

    public WorkflowEngine(List<StageDef> stageDefs, Map<String, Capability.Action> actions,
                          EventBus bus, Ledger ledger, String runId, List<String> resumeSkip) {
        this.bus = bus;
        this.ledger = ledger;
        this.actions = actions;
        this.runId = runId;
        for (StageDef s : stageDefs) {
            stages.put(s.id(), s);
            state.put(s.id(), "PENDING");
        }
        subscription = bus.on("*", e -> worker.execute(() -> onEvent(e)));
        this.resumeSkip = List.copyOf(resumeSkip);
    }

    private final List<String> resumeSkip;

    public void start() {
        worker.execute(() -> {
            // 断点续跑：跳过的 stage 记 assumed-pass（先 intent 后 result——否则成孤儿结果）
            for (String id : resumeSkip) {
                StageDef s = stages.get(id);
                if (s == null) throw new IllegalArgumentException("--skip/--fromStage 指定了不存在的 stage: " + id);
                state.put(id, "SKIP");
                received.add(doneType(id));
                ledger.intent(runId, id);
                ledger.result(runId, id, "SKIP", Map.of("why", "assumed-pass(resume)"));
            }
            kick();
        });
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
        state.put(s.id(), "RUNNING");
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
                state.put(s.id(), "PASS");
                publishDone(s, false);
            }
            case Capability.ActionResult.SKIP -> {
                ledger.result(runId, s.id(), "SKIP", data);
                state.put(s.id(), "SKIP");
                publishDone(s, true);
            }
            default -> { // FAIL / ERROR
                if (s.optional()) {
                    data.put("why", data.getOrDefault("why", "") + "（optional=true，失败降级为 SKIP 继续）");
                    ledger.result(runId, s.id(), "SKIP", data);
                    state.put(s.id(), "SKIP");
                    publishDone(s, true);
                } else {
                    ledger.result(runId, s.id(), r.status(), data);
                    state.put(s.id(), "FAIL");
                    outcome = "FAILED";
                    bus.publish(EventBus.Event.of(failedType(s.id()), runId, data));
                    publishBlocked();
                    finished.countDown();
                }
            }
        }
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
                state.put(s.id(), "SKIP");
                ledger.intent(runId, s.id());
                ledger.result(runId, s.id(), "SKIP", Map.of("why", "blocked by earlier failure"));
            }
        }
    }

    /** 等待工作流结束，返回最终 outcome：DONE / FAILED / RUNNING(超时)。 */
    public String await(long timeoutSec) throws InterruptedException {
        finished.await(timeoutSec, TimeUnit.SECONDS);
        return outcome;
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
