package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;

import java.util.List;
import java.util.Map;

/**
 * 装机：外部依赖的声明式装配与验收（回答"换台电脑能不能装回来"）。
 *
 * <p>四个动词（2026-10-04 全量搬迁）：
 * <ul>
 *   <li>{@code probe} —— 对照清单体检本机现状：就位 / 缺失 / 判不定 / 服务未起
 *   <li>{@code plan} —— 生成分层装配计划：哪些能脚本自动、哪些必须人工
 *   <li>{@code verify} —— 硬判据验收：required 项缺失即非零退出（不"基本通过"）
 *   <li>{@code collect} —— 反向采集本机实测版本，与清单 pin 对比
 * </ul>
 *
 * <p><b>"判不定"是一等状态</b>：装机体检最容易骗自己的是把"没查出来"当"没问题"。
 * 这里明确区分"缺失"与"判不定"，后者同样不通过验收。
 *
 * <p><b>配置外置原则</b>：依赖清单（含来源/版本/路径/许可/补丁）由项目侧提供，系统侧零内嵌。
 */
public final class BootstrapPlugin implements Capability {

    @Override public String name() { return "bootstrap"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("bootstrap.probe", BootstrapPlugin::probe);
        ctx.registerAction("bootstrap.plan", BootstrapPlugin::plan);
        ctx.registerAction("bootstrap.verify", BootstrapPlugin::verify);
        ctx.registerAction("bootstrap.collect", BootstrapPlugin::collect);
    }

    // 四个动词共用脚本、靠互斥开关区分；这里各自固定一个开关，避免调用方拼错。
    // args: { python, pluginsDir, projectRoot?, json?, verbose?, write?, timeoutSec? }
    public static Capability.ActionResult probe(Map<String, Object> args) {
        return ScriptBridge.run(args, "probe.py", common("--probe"), 900, "本机依赖体检失败（有缺失项）");
    }

    public static Capability.ActionResult plan(Map<String, Object> args) {
        return ScriptBridge.run(args, "probe.py", common("--plan"), 900, "装配计划生成失败");
    }

    public static Capability.ActionResult verify(Map<String, Object> args) {
        return ScriptBridge.run(args, "probe.py", common("--verify"), 900,
                "装配验收不通过（required 项缺失；缺失与判不定都算不过）");
    }

    public static Capability.ActionResult collect(Map<String, Object> args) {
        return ScriptBridge.run(args, "probe.py", common("--collect"), 1800, "反向采集失败");
    }

    /** 构造命令行（自检用：验证四个动词各自只挂自己的开关，不串台）。 */
    public static List<String> command(Map<String, Object> args, String verb) {
        return ScriptBridge.cmd(args, "probe.py", common(verb));
    }

    private static String[][] common(String verb) {
        return new String[][]{
                {"", verb, "B"},   // 动词恒挂：跑哪个动词由 action 名决定，不开放给 args
                {"json", "--json", "b"},
                {"verbose", "--verbose", "b"},
                {"write", "--write", "b"},
        };
    }
}
