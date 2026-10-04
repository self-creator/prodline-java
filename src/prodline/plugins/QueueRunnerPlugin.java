package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 串行队列守护：出片 → 后处理 → 质检 → 不合格换种子重出（有轮次上限）→ 下一段。
 *
 * <p>要点（2026-10-04 全量搬迁）：
 * <ol>
 *   <li><b>GPU 不留空档</b>：队列串行跑完就续下一段，空档就是成本。
 *   <li><b>重出必须有轮次上限</b>：质检不过就换种子重出，但没有上限的重试会把 GPU 烧穿；
 *       轮次上限由脚本侧控制，系统侧不发明。
 *   <li><b>{@code whenIdle} 与 {@code run} 分离</b>：先探 GPU 闲不闲再投，
 *       避免把别的项目的生产挤掉——本机 GPU 多项目共用。
 * </ol>
 *
 * <p><b>配置外置原则</b>：队列 JSON、剧本、画风提示词全部项目侧传参；系统侧不含路径字面量。
 */
public final class QueueRunnerPlugin implements Capability {

    @Override public String name() { return "queue"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("queue.run", QueueRunnerPlugin::run);
        ctx.registerAction("queue.whenIdle", QueueRunnerPlugin::whenIdle);
    }

    // ── queue.run：跑一个队列 JSON（queue 必填 —— 不填就无从知道要出哪些镜）─────
    // args: { python, pluginsDir, projectRoot?, queue, finishShot?, skipFinish?, force?,
    //         thenRefProbe?, noQc?, script?, styleHint?, noPreGate?, preGateOnly?, timeoutSec? }
    public static Capability.ActionResult run(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String q = Json.strOr(args, "queue", null);
        if (q == null || q.isEmpty()) {
            d.put("why", "queue.run 需要 queue（队列 JSON 路径）——系统不替项目猜要出哪些镜");
            return Capability.ActionResult.fail(d);
        }
        if (!Files.isRegularFile(Path.of(q))) {
            d.put("why", "找不到队列 JSON：" + q);
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "run_queue.py", RUN_SPEC, 14400, "队列跑批失败");
    }

    static final String[][] RUN_SPEC = {
            {"queue", "--queue", "s"},
            {"finishShot", "--finish-shot", "s"},
            {"skipFinish", "--skip-finish", "b"},
            {"force", "--force", "b"},
            {"thenRefProbe", "--then-ref-probe", "b"},
            {"noQc", "--no-qc", "b"},
            {"script", "--script", "s"},
            {"styleHint", "--style-hint", "s"},
            {"noPreGate", "--no-pre-gate", "b"},
            {"preGateOnly", "--pre-gate-only", "b"},
    };

    // ── queue.whenIdle：等 GPU 空闲后再投队列 ─────────────────────────────
    // args: { python, pluginsDir, projectRoot?, queue, dryRun?, checkOnce?, timeoutSec? }
    public static Capability.ActionResult whenIdle(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (Json.strOr(args, "queue", null) == null) {
            d.put("why", "queue.whenIdle 需要 queue（要投的队列 JSON）");
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "_start_queue_when_idle.py", new String[][]{
                {"queue", "--queue", "s"},
                {"dryRun", "--dry-run", "b"},
                {"checkOnce", "--check-once", "b"},
        }, 14400, "等空闲投队失败");
    }

    /** 构造命令行（自检用）。 */
    public static List<String> runCommand(Map<String, Object> args) {
        return ScriptBridge.cmd(args, "run_queue.py", RUN_SPEC);
    }
}
