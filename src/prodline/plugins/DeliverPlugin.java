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
 * 交付与合规标识：把成片变成可发布的交付包，并打上 AI 生成内容标识。
 *
 * <p>要点（2026-10-04 全量搬迁）：
 * <ol>
 *   <li><b>AI 标识是合规硬要求，不是可选项</b>：缺标识的交付包不应进入发布环节。
 *       因此 {@code aiLabel} 单独成 action —— 它可以被门禁单独调用与校验，
 *       不必混在打包里被顺带跳过。
 *   <li><b>打包要能重跑</b>：{@code forceMaterial} 决定是否覆盖已存在的发布物料，
 *       默认不覆盖——人改过的物料被脚本无声覆盖是最糟的一类事故。
 * </ol>
 *
 * <p><b>配置外置原则</b>：集号、输出目录、标识文案与角标样式一律项目侧传参；
 * 系统侧不含任何默认文案字面量（缺省文案由脚本自带）。
 */
public final class DeliverPlugin implements Capability {

    @Override public String name() { return "deliver"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("deliver.pack", DeliverPlugin::pack);
        ctx.registerAction("deliver.aiLabel", DeliverPlugin::aiLabel);
    }

    // ── deliver.pack：生成交付包 ─────────────────────────────────────────
    // args: { python, pluginsDir, projectRoot?, film, dialogue?, ep, out?, forceMaterial? }
    public static Capability.ActionResult pack(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (ScriptBridge.requireFile(args, "film", d) == null) {
            d.put("why", "deliver.pack 需要 film（已装配成片）");
            return Capability.ActionResult.fail(d);
        }
        if (Json.strOr(args, "ep", null) == null) {
            d.put("why", "deliver.pack 需要 ep（集号）");
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "deliver.py", PACK_SPEC, 1800, "交付包生成失败");
    }

    static final String[][] PACK_SPEC = {
            {"film", "--film", "s"},
            {"dialogue", "--dialogue", "s"},
            {"ep", "--ep", "s"},
            {"out", "--out", "s"},
            {"forceMaterial", "--force-material", "b"},
    };

    // ── deliver.aiLabel：生成/校验 AI 生成内容标识 ──────────────────────────
    // args: { python, pluginsDir, projectRoot?, in?, out?, batchDir?, suffix?, headSec?,
    //         headline?, corner?, noCorner?, title?, timeoutSec? }
    // in 与 batchDir 二选一：单片打标 / 整目录批量打标。
    public static Capability.ActionResult aiLabel(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String in = Json.strOr(args, "in", null);
        String batchDir = Json.strOr(args, "batchDir", null);
        if (in == null && batchDir == null) {
            d.put("why", "deliver.aiLabel 需要 in（单片）或 batchDir（批量目录）");
            return Capability.ActionResult.fail(d);
        }
        if (in != null && !Files.isRegularFile(Path.of(in))) {
            d.put("why", "找不到待打标成片：" + in);
            return Capability.ActionResult.fail(d);
        }
        if (batchDir != null && !Files.isDirectory(Path.of(batchDir))) {
            d.put("why", "批量打标目录不存在：" + batchDir);
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "ai_label.py", LABEL_SPEC, 1800,
                "AI 生成标识处理失败（合规硬要求，缺标识不得进入发布）");
    }

    static final String[][] LABEL_SPEC = {
            {"in", "--in", "s"},
            {"out", "--out", "s"},
            {"batchDir", "--batch-dir", "s"},
            {"suffix", "--suffix", "s"},
            {"headSec", "--head-sec", "f"},
            {"headline", "--headline", "s"},
            {"corner", "--corner", "s"},
            {"noCorner", "--no-corner", "b"},
            {"title", "--title", "s"},
    };

    /** 构造命令行（自检用）。 */
    public static List<String> labelCommand(Map<String, Object> args) {
        return ScriptBridge.cmd(args, "ai_label.py", LABEL_SPEC);
    }
}
