package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 参考图 / 参考音链路（角色定妆的上游）。
 *
 * <p>要点（2026-10-04 全量搬迁）：
 * <ol>
 *   <li><b>参考素材是一致性的源头</b>：后面的身份门、画风门都是在给参考素材"擦屁股"——
 *       参考图没定稳，下游门禁只会反复报同一类问题。
 *   <li><b>probe 是前置探查，不是生产步骤</b>：它要等 GPU 空闲才跑，且耗时未知，
 *       所以只做可行性验证，不进主链路的必经阶段。
 * </ol>
 *
 * <p><b>配置外置原则</b>：角色名、参考图清单、输出目录一律项目侧数据驱动，系统侧零内嵌。
 */
public final class RefsPlugin implements Capability {

    @Override public String name() { return "refs"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("refs.build", RefsPlugin::build);
        ctx.registerAction("refs.probe", RefsPlugin::probe);
    }

    // ── refs.build：构建参考素材（--only 可只做名字含该串的单元）───────────────
    // args: { python, pluginsDir, projectRoot?, only?, timeoutSec? }
    public static Capability.ActionResult build(Map<String, Object> args) {
        return ScriptBridge.run(args, "build_refs_v2.py", new String[][]{
                {"only", "--only", "s"},
        }, 3600, "参考素材构建失败");
    }

    // ── refs.probe：参考可用性探查（脚本会等 GPU 空闲，超时给足）────────────────
    public static Capability.ActionResult probe(Map<String, Object> args) {
        return ScriptBridge.run(args, "ref_probe.py", new String[][]{}, 7200,
                "参考可用性探查失败（参考图不可用会让后续一致性全线崩）");
    }
}
