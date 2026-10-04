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
 * 成片质检门禁（旧协议 qc-gate，L1–L5：规格 / 完整性 / 空槽占位 / 身份 / 口型 / 文字）。
 *
 * <p>设计要点（2026-10-04 全量搬迁）：
 * <ol>
 *   <li><b>质检是可验收的数字，不是"看着还行"</b>：L1 规格、L2 完整性、L3 身份一致性、
 *       L4 口型、L5 文字各有硬判据；跑不出数字的能力不配叫门禁。
 *   <li><b>身份门按角色通道分治</b>：人脸走人脸通道（ArcFace），非人形态走外观通道
 *       （DINOv2，只报 WARN——拟人小兽本就没有"同一张脸"的真值，硬判只会制造噪声）。
 *   <li><b>口型门默认 CPU</b>：质检不该抢出片的 GPU；device 由项目侧按需改。
 * </ol>
 *
 * <p><b>配置外置原则</b>：目录、后缀、集号、角色键、阈值一律由项目侧 profile 传参；
 * 系统侧不含任何角色名/集号/路径字面量。
 */
public final class QcGatePlugin implements Capability {

    @Override public String name() { return "qc"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("qc.run", QcGatePlugin::run);
        ctx.registerAction("qc.identity", QcGatePlugin::identity);
        ctx.registerAction("qc.beast", QcGatePlugin::beast);
        ctx.registerAction("qc.appearance", QcGatePlugin::appearance);
        ctx.registerAction("qc.lipsync", QcGatePlugin::lipsync);
    }

    // ── qc.run：跑成片质检（L1–L5 全量或指定段）─────────────────────────────
    // args: { python, pluginsDir, projectRoot?, shot?, shots?, all?, manifest?, dir?,
    //         suffix?, jsonDir?, erase?, strictUnverified?, timeoutSec? }
    public static Capability.ActionResult run(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (!Json.boolOr(args, "all", false)
                && Json.strOr(args, "shot", null) == null
                && Json.strOr(args, "shots", null) == null) {
            d.put("why", "qc.run 需要指定范围：all 或 shot/shots（不指定范围的全量质检毫无意义）");
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "qc_gate.py", new String[][]{
                {"shot", "--shot", "s"},
                {"shots", "--shots", "s"},
                {"all", "--all", "b"},
                {"manifest", "--manifest", "s"},
                {"dir", "--dir", "s"},
                {"suffix", "--suffix", "s"},
                {"jsonDir", "--json-dir", "s"},
                {"erase", "--erase", "b"},
                {"strictUnverified", "--strict-unverified", "b"},
        }, 1800, "成片质检不通过");
    }

    /** 构造 qc_gate.py 命令行（自检用，不必真跑）。 */
    public static List<String> runCommand(Map<String, Object> args) {
        return ScriptBridge.cmd(args, "qc_gate.py", new String[][]{
                {"shot", "--shot", "s"},
                {"shots", "--shots", "s"},
                {"all", "--all", "b"},
                {"manifest", "--manifest", "s"},
                {"dir", "--dir", "s"},
                {"suffix", "--suffix", "s"},
                {"jsonDir", "--json-dir", "s"},
                {"erase", "--erase", "b"},
                {"strictUnverified", "--strict-unverified", "b"},
        });
    }

    // ── qc.identity：L3 身份一致性门（人脸通道）─────────────────────────────
    // args: { python, pluginsDir, projectRoot?, video?, shots?, dir?, char?, n?,
    //         passT?, impostorT?, intraT?, json?, calib?, timeoutSec? }
    public static Capability.ActionResult identity(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (Json.strOr(args, "video", null) == null && Json.strOr(args, "shots", null) == null
                && !Json.boolOr(args, "calib", false)) {
            d.put("why", "qc.identity 需要 video 或 shots（或 calib 只出分布用于标定阈值）");
            return Capability.ActionResult.fail(d);
        }
        if (Json.strOr(args, "video", null) != null && ScriptBridge.requireFile(args, "video", d) == null) {
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "gate_identity.py", IDENTITY_SPEC, 1800,
                "身份一致性不通过（同一角色跨段换了张脸）");
    }

    static final String[][] IDENTITY_SPEC = {
            {"calib", "--calib", "b"},
            {"video", "--video", "s"},
            {"shots", "--shots", "s"},
            {"dir", "--dir", "s"},
            {"char", "--char", "s"},
            {"n", "--n", "i"},
            {"passT", "--pass-t", "f"},
            {"impostorT", "--impostor-t", "f"},
            {"intraT", "--intra-t", "f"},
            {"json", "--json", "s"},
    };

    /** 构造 gate_identity.py 命令行（自检用）。 */
    public static List<String> identityCommand(Map<String, Object> args) {
        return ScriptBridge.cmd(args, "gate_identity.py", IDENTITY_SPEC);
    }

    // ── qc.beast：拟人小兽身份门（外观通道，只报 WARN）───────────────────────
    // 非人形态没有"同一张脸"的真值，硬判 = 制造噪声；故本门只留痕不拦。
    public static Capability.ActionResult beast(Map<String, Object> args) {
        return ScriptBridge.run(args, "gate_beast.py", new String[][]{
                {"calib", "--calib", "b"},
                {"video", "--video", "s"},
                {"shots", "--shots", "s"},
                {"dir", "--dir", "s"},
                {"char", "--char", "s"},
                {"n", "--n", "i"},
                {"view", "--view", "s"},
                {"passT", "--pass-t", "f"},
                {"intraT", "--intra-t", "f"},
                {"json", "--json", "s"},
        }, 1800, "外观通道体检失败");
    }

    // ── qc.appearance：外观门（服饰/配色/道具等形态一致性）────────────────────
    public static Capability.ActionResult appearance(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (Json.strOr(args, "shot", null) == null && Json.strOr(args, "shots", null) == null) {
            d.put("why", "qc.appearance 需要 shot 或 shots（逐段体检，不支持隐式全量）");
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "gate_appearance.py", new String[][]{
                {"shot", "--shot", "s"},
                {"shots", "--shots", "s"},
                {"ep", "--ep", "I", "1"},
                {"jsonDir", "--json-dir", "s"},
                {"strict", "--strict", "b"},
                {"debug", "--debug", "b"},
        }, 1800, "外观一致性不通过");
    }

    // ── qc.lipsync：L4 口型门（默认 CPU，不抢出片 GPU）──────────────────────
    // 口型做完后正好用它验收：音画是否真的对上，而不是"看着差不多"。
    public static Capability.ActionResult lipsync(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (Json.strOr(args, "video", null) == null && Json.strOr(args, "shots", null) == null) {
            d.put("why", "qc.lipsync 需要 video 或 shots");
            return Capability.ActionResult.fail(d);
        }
        if (Json.strOr(args, "video", null) != null && ScriptBridge.requireFile(args, "video", d) == null) {
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "gate_lipsync.py", new String[][]{
                {"video", "--video", "s"},
                {"shots", "--shots", "s"},
                {"dir", "--dir", "s"},
                {"suffix", "--suffix", "s"},
                {"json", "--json", "s"},
                {"device", "--device", "S", "cpu"},
                {"vshift", "--vshift", "i"},
                {"batch", "--batch", "i"},
                {"work", "--work", "s"},
        }, 1800, "口型质检不通过（嘴没对上音）");
    }

    /** 构造 gate_lipsync.py 命令行（自检用）。 */
    public static List<String> lipsyncCommand(Map<String, Object> args) {
        return ScriptBridge.cmd(args, "gate_lipsync.py", new String[][]{
                {"video", "--video", "s"},
                {"shots", "--shots", "s"},
                {"dir", "--dir", "s"},
                {"suffix", "--suffix", "s"},
                {"json", "--json", "s"},
                {"device", "--device", "S", "cpu"},
                {"vshift", "--vshift", "i"},
                {"batch", "--batch", "i"},
                {"work", "--work", "s"},
        });
    }

    /** 校验产物存在（自检用：脚本说过了，但报告没落盘 = 白跑）。 */
    static boolean exists(String p) {
        return p != null && Files.isRegularFile(Path.of(p));
    }
}
