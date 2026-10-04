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
 * 漫剧 / 动画形态适配扩展：显存守卫 · 运动量 · 无脸豁免 · 文字保护 · 画风态 · 视差层。
 *
 * <p>为什么需要这一层（2026-10-04 全量搬迁时的判断）：一条为真人短剧建的产线，
 * 直接拿来产动画/漫剧会处处误判——
 * <ul>
 *   <li><b>运动量</b>：真人镜头几乎总有微动，动画常是"一张图播 3 秒"；
 *       不设运动量判据，产线会交出图片轮播还自评合格（反 PPT）。
 *   <li><b>无脸角色</b>：拟人小兽/面具角色没有人脸真值，身份门只会报 UNVERIFIED 噪声；
 *       需要显式声明 + 改判 SKIP，而不是偷偷放宽阈值。
 *   <li><b>剧情文字</b>：擦字流水线会无差别抹掉画面里所有"看起来像字"的东西，
 *       必须先把必须存在的字（匾额/书信/招牌）登记成保护区。
 *   <li><b>画风态</b>：画风是跨集承诺，靠人记必漂移，要进台账。
 * </ul>
 *
 * <p><b>配置外置原则</b>：集号、角色、保护区、阈值一律项目侧数据驱动；
 * 缺省值守恒——项目侧不配的项，沿用脚本自带缺省，系统侧不覆盖、不发明。
 */
public final class DramaExtPlugin implements Capability {

    @Override public String name() { return "drama"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("drama.gpuMem", DramaExtPlugin::gpuMem);
        ctx.registerAction("drama.motionScan", DramaExtPlugin::motionScan);
        ctx.registerAction("drama.faceless", DramaExtPlugin::faceless);
        ctx.registerAction("drama.textShield", DramaExtPlugin::textShield);
        ctx.registerAction("drama.styleState", DramaExtPlugin::styleState);
        ctx.registerAction("drama.parallax", DramaExtPlugin::parallax);
    }

    // ── drama.gpuMem：全局显存守卫（只读，判"能不能投队列"）───────────────────
    // 只读是硬要求：这一动作会被高频调用，绝不能有副作用，也绝不能自己动手清显存。
    // args: { python, pluginsDir, projectRoot?, thresholdMib?, json?, timeoutSec? }
    public static Capability.ActionResult gpuMem(Map<String, Object> args) {
        return ScriptBridge.run(args, "gpumem.py", new String[][]{
                {"thresholdMib", "--threshold-mib", "i"},
                {"json", "--json", "b"},
        }, 300, "显存不满足投放条件（不自行清理显存——本机多项目共用，清理是人的决定）");
    }

    // ── drama.motionScan：运动量判据（反图片轮播）───────────────────────────
    // args: { python, pluginsDir, projectRoot?, video?, dir?, json?, timeoutSec? }
    public static Capability.ActionResult motionScan(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String video = Json.strOr(args, "video", null);
        String dir = Json.strOr(args, "dir", null);
        if (video == null && dir == null) {
            d.put("why", "drama.motionScan 需要 video 或 dir");
            return Capability.ActionResult.fail(d);
        }
        if (video != null && !Files.isRegularFile(Path.of(video))) {
            d.put("why", "找不到视频：" + video);
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "motion_scan.py", new String[][]{
                {"video", "--video", "s"},
                {"dir", "--dir", "s"},
                {"json", "--json", "b"},
        }, 1800, "运动量不足（疑似图片轮播 / 单层推拉）");
    }

    // ── drama.faceless：无脸角色豁免（声明 → 在 L3 报告上改判 SKIP）────────────
    // 关键：豁免必须是"先声明、后改判"两步，不允许直接放宽阈值——
    // 否则无法区分"这角色本来就没脸"与"这角色的脸崩了"。
    // args: { python, pluginsDir, projectRoot?, ep, declare?, apply?, timeoutSec? }
    public static Capability.ActionResult faceless(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (Json.strOr(args, "ep", null) == null) {
            d.put("why", "drama.faceless 需要 ep（集号）");
            return Capability.ActionResult.fail(d);
        }
        if (!Json.boolOr(args, "declare", false) && Json.strOr(args, "apply", null) == null) {
            d.put("why", "drama.faceless 需要 declare（生成声明）或 apply（在报告上改判）");
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "faceless_rule.py", new String[][]{
                {"ep", "--ep", "s"},
                {"declare", "--declare", "b"},
                {"apply", "--apply", "s"},
        }, 900, "无脸豁免处理失败");
    }

    // ── drama.textShield：剧情文字保护（擦字流水线的反向清单）─────────────────
    // args: { python, pluginsDir, projectRoot?, ep?, list?, check?, l5?, timeoutSec? }
    public static Capability.ActionResult textShield(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (!Json.boolOr(args, "list", false) && !Json.boolOr(args, "check", false)) {
            d.put("why", "drama.textShield 需要 list（列出保护区）或 check（核对）");
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "textshield.py", new String[][]{
                {"ep", "--ep", "S", "1"},
                {"list", "--list", "b"},
                {"check", "--check", "b"},
                {"l5", "--l5", "s"},
        }, 900, "剧情文字保护核对失败");
    }

    // ── drama.styleState：画风态注册与台账校验 ─────────────────────────────
    public static Capability.ActionResult styleState(Map<String, Object> args) {
        return ScriptBridge.run(args, "stylestate.py", new String[][]{
                {"list", "--list", "b"},
                {"ep", "--ep", "s"},
        }, 900, "画风态校验失败");
    }

    // ── drama.parallax：多层视差合成（让静态图层动起来，反 PPT 的治本手段）──────
    // args: { python, pluginsDir, projectRoot?, layers, out, dur?, move?, parallax?,
    //         fps?, threads?, dryRun?, allowSingle?, selfcheck?, timeoutSec? }
    public static Capability.ActionResult parallax(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (Json.strOr(args, "layers", null) == null || Json.strOr(args, "out", null) == null) {
            d.put("why", "drama.parallax 需要 layers（图层清单）与 out（输出）");
            return Capability.ActionResult.fail(d);
        }
        if (!Json.boolOr(args, "dryRun", false) && !Json.boolOr(args, "selfcheck", false)
                && !Files.isRegularFile(Path.of(Json.str(args, "layers")))) {
            d.put("why", "找不到图层清单：" + Json.str(args, "layers"));
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "parallax.py", PARALLAX_SPEC, 3600, "视差合成失败");
    }

    static final String[][] PARALLAX_SPEC = {
            {"layers", "--layers", "s"},
            {"out", "--out", "s"},
            {"dur", "--dur", "F", "4.0"},
            {"move", "--move", "S", "pan_right"},
            {"parallax", "--parallax", "s"},
            {"fps", "--fps", "i"},
            {"threads", "--threads", "I", "4"},
            {"dryRun", "--dry-run", "b"},
            {"allowSingle", "--allow-single", "b"},
            {"selfcheck", "--selfcheck", "b"},
    };

    /** 构造命令行（自检用）。 */
    public static List<String> parallaxCommand(Map<String, Object> args) {
        return ScriptBridge.cmd(args, "parallax.py", PARALLAX_SPEC);
    }
}
