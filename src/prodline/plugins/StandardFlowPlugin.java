package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;
import prodline.workflow.StandardFlows;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * flow（StandardFlowPlugin）——**标准编排的三个 action**，让「编排合规」本身成为可被工作流调用的门禁。
 *
 * <p>为什么需要它：过去 <code>workflow.stages</code> 写在项目 profile 里，谁都能改；
 * 现在结构在系统 <code>flows/</code>，profile 只引用。配套的发现／校验／绑定检查必须也是能力，
 * 否则「不能随便改」就只是一句约定，机器无法执行。
 *
 * <ul>
 *   <li><code>flow.list</code>    —— 列出可用标准编排（名字／版本／必经阶段／要求项目填的 paths 键）</li>
 *   <li><code>flow.resolve</code> —— 检查 project paths 是否齐备（缺即 FAIL，不许带病开工）</li>
 *   <li><code>flow.lint</code>     —— 实际编排 vs 标准流结构合规（R1–R6，任一命中即 FAIL）</li>
 * </ul>
 */
public final class StandardFlowPlugin implements Capability {

    @Override public String name() { return "flow"; }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("flow.list", a -> StandardFlows.listFlows(dirOf(a)));
        ctx.registerAction("flow.resolve", a -> {
            var t = pick(dirOf(a), a);
            if (t.isEmpty()) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("why", "未知标准流: " + Json.strOr(a, "flow", "") + "（用 flow.list 查看可用清单）");
                return Capability.ActionResult.fail(d);
            }
            return StandardFlows.resolve(t.get(), ctx.profileObj("paths"));
        });
        ctx.registerAction("flow.lint", a -> {
            var t = pick(dirOf(a), a);
            if (t.isEmpty()) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("why", "未知标准流: " + Json.strOr(a, "flow", "") + "（用 flow.list 查看可用清单）");
                return Capability.ActionResult.fail(d);
            }
            Set<String> allowExtra = new LinkedHashSet<>();
            for (Object o : Json.arrOr(a, "allowExtra")) allowExtra.add(String.valueOf(o));
            List<Object> stages = new ArrayList<>(Json.arrOr(ctx.profileObj("workflow"), "stages"));
            return StandardFlows.lint(t.get(), stages, new LinkedHashSet<>(ctx.actions().keySet()), allowExtra);
        });
        // 2026-10-04 全量搬迁补齐：七阶段工作流的两个事件驱动动词
        ctx.registerAction("flow.ready", a -> flowVerb(a, "--ready", "放行总闸不通过"));
        ctx.registerAction("flow.log", a -> flowVerb(a, "--log", "事件台账读取失败"));
    }

    // ── flow.ready / flow.log（七阶段事件驱动：验证台账与放行总闸）─────────────
    // ready = 总闸：产物送到人面前之前，要求全阶段新鲜 PASS；
    //         FAIL / UNVERIFIED / STALE / MISSING 任一都不放行 —— 四态互异的意义就在这里。
    // log   = 看最近的事件与验证台账（只读，回答"到底验过没有"）。
    // args: { python, pluginsDir, projectRoot?, ep?, stage?, json?, rebuild?, ackGaps?,
    //         reason?, by?, md5?, timeoutSec? }
    private static Capability.ActionResult flowVerb(Map<String, Object> args, String verb, String why) {
        String[][] spec = {
                {"", verb, "B"},                 // 动词由 action 名固定
                {"ep", "--ep", "I", "1"},
                {"stage", "--stage", "s"},
                {"json", "--json", "b"},
                {"rebuild", "--rebuild", "b"},
                {"ackGaps", "--ack-gaps", "b"},
                {"reason", "--reason", "s"},
                {"by", "--by", "s"},
                {"md5", "--md5", "b"},
        };
        return ScriptBridge.run(args, "flow.py", spec, 1800, why);
    }

    private static Path dirOf(Map<String, Object> args) {
        String p = Json.strOr(args, "flowsDir", "");
        return p.isEmpty() ? StandardFlows.dir() : Path.of(p);
    }

    private static java.util.Optional<StandardFlows.Template> pick(Path dir, Map<String, Object> args) {
        String spec = Json.strOr(args, "flow", Json.strOr(args, "name", ""));
        if (spec.isEmpty()) return java.util.Optional.empty();
        String name = spec;
        String version = Json.strOr(args, "version", "");
        int slash = spec.indexOf('/');
        if (slash > 0) {
            name = spec.substring(0, slash);
            if (version.isEmpty()) version = spec.substring(slash + 1);
        }
        return StandardFlows.find(dir, name, version);
    }
}
