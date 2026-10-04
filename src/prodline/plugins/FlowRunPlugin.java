package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全流程通用编排器：按项目侧工作流清单，把既有能力命令串成端到端链路。
 *
 * <p>要点（2026-10-04 全量搬迁）：
 * <ol>
 *   <li><b>能力仓库零内容</b>：跑哪一份、按什么顺序，全部写在项目侧的 workflow 清单里；
 *       系统侧只负责"读清单 → 逐条驱动 → 断点续跑 → 演练"。
 *   <li><b>内容包存在性检查 fail-closed</b>：缺剧本/分镜/角色表就不启动后续环节——
 *       先跑起来再发现缺料，浪费的是 GPU 时间。
 *   <li><b>{@code dryRun} 是一等动词</b>：只做检查与命令回显，不执行。
 * </ol>
 *
 * <p><b>配置外置原则</b>：清单路径、起始阶段、单跑阶段全由项目侧传参。
 */
public final class FlowRunPlugin implements Capability {

    @Override public String name() { return "flowrun"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("flowrun.run", FlowRunPlugin::run);
    }

    // args: { python, pluginsDir, projectRoot?, manifest?, from?, only?, dryRun?, timeoutSec? }
    public static Capability.ActionResult run(Map<String, Object> args) {
        return ScriptBridge.run(args, "flow_run.py", SPEC, 14400, "全流程编排失败");
    }

    static final String[][] SPEC = {
            {"manifest", "--manifest", "s"},
            {"from", "--from", "s"},
            {"only", "--only", "s"},
            {"dryRun", "--dry-run", "b"},
    };

    /** 构造命令行（自检用）。 */
    public static List<String> command(Map<String, Object> args) {
        return ScriptBridge.cmd(args, "flow_run.py", SPEC);
    }
}
