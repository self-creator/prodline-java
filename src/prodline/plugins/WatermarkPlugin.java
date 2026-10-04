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
 * 水印自查与去除（平台硬规范：交付片不得带水印/平台标识/黑边）。
 *
 * <p>要点（2026-10-04 全量搬迁）：
 * <ol>
 *   <li><b>自查在前、去除在后</b>：先 {@code wm.check} 判有没有，有才跑 {@code wm.remove}——
 *       无脑去水印会损伤画质。
 *   <li><b>去除默认就地覆盖</b>：要留原图必须显式 {@code keep}；这是破坏性动作，
 *       默认值的取向应该是"让破坏显式化"还是"让破坏不发生"？这里选后者：
 *       给 {@code dryRun} 与 {@code keep} 两个开关，未开时脚本按自身约定执行，
 *       系统侧不代项目决定。
 * </ol>
 *
 * <p><b>配置外置原则</b>：图片/输出目录/模式开关全由项目侧传参。
 */
public final class WatermarkPlugin implements Capability {

    @Override public String name() { return "wm"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("wm.check", WatermarkPlugin::check);
        ctx.registerAction("wm.remove", WatermarkPlugin::remove);
    }

    // ── wm.check：水印自查（脚本无入参，路径由项目侧配置驱动）──────────────────
    public static Capability.ActionResult check(Map<String, Object> args) {
        return ScriptBridge.run(args, "wm_check.py", new String[][]{}, 900,
                "水印自查不通过（画面带水印或平台标识）");
    }

    // ── wm.remove：去除水印 ───────────────────────────────────────────────
    // args: { python, pluginsDir, projectRoot?, image?:[...], glob?:[...], outdir?,
    //         keep?, dryRun?, timeoutSec? }
    public static Capability.ActionResult remove(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        boolean hasImage = !Json.arrOr(args, "image").isEmpty();
        boolean hasGlob = !Json.arrOr(args, "glob").isEmpty();
        if (!hasImage && !hasGlob) {
            d.put("why", "wm.remove 需要 image（图片路径列表）或 glob（通配模式）——"
                    + "不给输入范围就去水印，等于让脚本自己猜要改哪些文件");
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "dewatermark.py", REMOVE_SPEC, 1800, "去水印失败");
    }

    static final String[][] REMOVE_SPEC = {
            {"image", "--image", "L"},
            {"glob", "--glob", "L"},
            {"outdir", "--outdir", "s"},
            {"keep", "--keep", "b"},
            {"dryRun", "--dry-run", "b"},
    };

    /** 构造命令行（自检用）。 */
    public static List<String> removeCommand(Map<String, Object> args) {
        return ScriptBridge.cmd(args, "dewatermark.py", REMOVE_SPEC);
    }

    /** 供自检：给出输入范围才允许跑（防"无输入范围的全量改写"）。 */
    static boolean hasInputRange(Map<String, Object> args) {
        return !Json.arrOr(args, "image").isEmpty() || !Json.arrOr(args, "glob").isEmpty();
    }

    /** 供自检：文件存在性判定。 */
    static boolean exists(String p) {
        return p != null && Files.isRegularFile(Path.of(p));
    }
}
