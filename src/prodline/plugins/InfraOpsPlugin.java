package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;

import java.util.List;
import java.util.Map;

/**
 * 托管运维：长跑 GPU 生产进程的体检与自愈。
 *
 * <p>三个动词（2026-10-04 全量搬迁）：
 * <ul>
 *   <li>{@code status} —— 只读体检：服务在不在、锁有没有、队列活着吗、启动器与计划任务一致吗
 *   <li>{@code ensure} —— 幂等自愈：活着就什么都不做，死了才恢复（"幂等"是硬要求）
 *   <li>{@code dryRun} —— 把恢复流程的判据跑一遍，但不动任何文件、不起任何进程
 * </ul>
 *
 * <p><b>安全红线</b>：本插件<b>只做项目显式请求的恢复动作</b>，且必须由调用方通过
 * profile 传参触发；系统侧绝不"顺手"杀进程或清显存——本机多项目共用 GPU，
 * 擅自停止会打断别的项目的生产。{@code dryRun} 存在的意义就是让人先看清判据再决定。
 *
 * <p><b>配置外置原则</b>：队列文件、剧本、画风前缀关键词、超时阈值全部项目侧传参。
 */
public final class InfraOpsPlugin implements Capability {

    @Override public String name() { return "infra"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("infra.status", InfraOpsPlugin::status);
        ctx.registerAction("infra.ensure", InfraOpsPlugin::ensure);
        ctx.registerAction("infra.dryRun", InfraOpsPlugin::dryRun);
    }

    // args: { python, pluginsDir, projectRoot?, queue?, script?, styleHint?,
    //         webuiTimeout?, noQueue?, noScript?, noQc?, timeoutSec? }
    public static Capability.ActionResult status(Map<String, Object> args) {
        return ScriptBridge.run(args, "_restart_service.py", common("--status"), 900, "托管体检不通过");
    }

    public static Capability.ActionResult ensure(Map<String, Object> args) {
        return ScriptBridge.run(args, "_restart_service.py", common("--ensure"), 3600, "自愈恢复失败");
    }

    public static Capability.ActionResult dryRun(Map<String, Object> args) {
        return ScriptBridge.run(args, "_restart_service.py", common("--dry-run"), 900, "演练判定不通过");
    }

    /** 构造命令行（自检用：三个动词各自只挂自己的开关）。 */
    public static List<String> command(Map<String, Object> args, String verb) {
        return ScriptBridge.cmd(args, "_restart_service.py", common(verb));
    }

    private static String[][] common(String verb) {
        return new String[][]{
                {"", verb, "B"},   // 动词恒挂：status/ensure/dry-run 由 action 名决定
                {"queue", "--queue", "s"},
                {"script", "--script", "s"},
                {"styleHint", "--style-hint", "s"},
                {"webuiTimeout", "--webui-timeout", "i"},
                {"noQueue", "--no-queue", "b"},
                {"noScript", "--no-script", "b"},
                {"noQc", "--no-qc", "b"},
        };
    }
}
