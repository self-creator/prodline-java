package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;
import prodline.util.Proc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 画质链路能力插件：空放大检测 / 闪烁检测 / 生成式超分 / 标准后处理串链。
 *
 * <p>设计要点（2026-10-04 从旧协议 prodline-capability/plugins/upscale 搬迁）：
 * <ol>
 *   <li><b>把"画面糊"变成数字</b>：交付片缩回原始分辨率比 PSNR，判是不是"空放大"
 *       （只改分辨率不加细节）——主观感受不可验收，数字才可验收。
 *   <li><b>超分必须带闪烁检测</b>：生成式超分容易引入帧间抖动，只看静态图会漏。
 *   <li><b>fail-closed</b>：provider 未配置或产出不达标 → FAIL，绝不静默退回插值放大。
 * </ol>
 *
 * <p><b>配置外置原则</b>：本插件不含任何项目路径/规格字面量——
 * 分辨率、码率、帧率下限等规格一律由项目侧传参（脚本自带红果缺省值，系统不硬编码）。
 */
public final class UpscalePlugin implements Capability {

    @Override public String name() { return "upscale"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("upscale.run", UpscalePlugin::run);
        ctx.registerAction("upscale.srCheck", UpscalePlugin::srCheck);
        ctx.registerAction("upscale.flicker", UpscalePlugin::flicker);
        ctx.registerAction("upscale.postprocess", UpscalePlugin::postprocess);
    }

    // ── upscale.run：生成式超分（GPU；provider 未配置即 fail-closed，不静默退回插值）──
    // args: { in, out, python, pluginsDir, projectRoot?, scale?, tile?, denoise?, fps?,
    //         temporalBlend?, keepRawBitrate?, timeoutSec? }
    public static Capability.ActionResult run(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String in = Json.strOr(args, "in", null);
        String out = Json.strOr(args, "out", null);
        if (in == null || out == null) {
            d.put("why", "upscale.run 需要 in / out");
            return Capability.ActionResult.fail(d);
        }
        if (!Files.isRegularFile(Path.of(in))) {
            d.put("why", "找不到待超分片：" + in);
            return Capability.ActionResult.fail(d);
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(Json.str(args, "python"));
        cmd.add(Path.of(Json.str(args, "pluginsDir"), "upscale.py").toString());
        cmd.add("--in");
        cmd.add(in);
        cmd.add("--out");
        cmd.add(out);
        cmd.add("--scale");
        cmd.add(String.valueOf(Json.longOr(args, "scale", 4)));
        cmd.add("--tile");
        cmd.add(String.valueOf(Json.longOr(args, "tile", 512)));
        double denoise = VoicePlugin.num(args.get("denoise"), 0.0);
        if (denoise > 0) {
            cmd.add("--denoise");
            cmd.add(fmt(denoise));
        }
        double fps = VoicePlugin.num(args.get("fps"), 0.0);
        if (fps > 0) {
            cmd.add("--fps");
            cmd.add(fmt(fps));
        }
        long blend = Json.longOr(args, "temporalBlend", 0);
        if (blend > 0) {
            cmd.add("--temporal-blend");
            cmd.add(String.valueOf(blend));
        }
        if (Json.boolOr(args, "keepRawBitrate", false)) cmd.add("--keep-raw-bitrate");

        Map<String, String> env = new LinkedHashMap<>();
        String projectRoot = Json.strOr(args, "projectRoot", null);
        if (projectRoot != null && !projectRoot.isEmpty()) env.put("PRODLINE_PROJECT", projectRoot);
        Proc.Out o = Proc.run(cmd, Path.of(Json.str(args, "pluginsDir")), env,
                Json.longOr(args, "timeoutSec", 7200));
        d.put("cmd", cmd.toString());
        d.put("exit", o.code());
        d.put("stderrTail", o.tail(12));
        if (o.code() != 0) {
            d.put("why", "超分失败（exit " + o.code() + "）——fail-closed：不静默退回插值放大，"
                    + "宁可不出片也不交" + "“假高清”");
            return Capability.ActionResult.fail(d);
        }
        if (!Files.isRegularFile(Path.of(out))) {
            d.put("why", "脚本返回 0 但没有产出文件：" + out);
            return Capability.ActionResult.fail(d);
        }
        d.put("out", out);
        return Capability.ActionResult.pass(d);
    }

    // ── upscale.srCheck：空放大检测（交付片缩回原始分辨率比 PSNR）──────────────
    // args: { raw, delivered, python, pluginsDir, projectRoot?, maxPsnr?, deltaDb?,
    //         specW?, specH?, specFpsMin?, specKbpsMin?, noSpec?, timeoutSec? }
    public static Capability.ActionResult srCheck(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String raw = Json.strOr(args, "raw", null);
        String delivered = Json.strOr(args, "delivered", null);
        if (raw == null || delivered == null) {
            d.put("why", "upscale.srCheck 需要 raw（未放大版）与 delivered（交付版）两版对照");
            return Capability.ActionResult.fail(d);
        }
        for (String[] pair : new String[][]{{"raw", raw}, {"delivered", delivered}}) {
            if (!Files.isRegularFile(Path.of(pair[1]))) {
                d.put("why", "找不到" + pair[0] + "片：" + pair[1]);
                return Capability.ActionResult.fail(d);
            }
        }
        List<String> cmd = srCheckCommand(args);
        Map<String, String> env = new LinkedHashMap<>();
        String projectRoot = Json.strOr(args, "projectRoot", null);
        if (projectRoot != null && !projectRoot.isEmpty()) env.put("PRODLINE_PROJECT", projectRoot);
        Proc.Out o = Proc.run(cmd, Path.of(Json.str(args, "pluginsDir")), env,
                Json.longOr(args, "timeoutSec", 1800));
        d.put("cmd", cmd.toString());
        d.put("exit", o.code());
        d.put("stdoutTail", o.tail(15));
        if (o.code() != 0) {
            d.put("why", "空放大检测判定不通过（exit " + o.code() + "）：放大后回缩与原片几乎无差 "
                    + "= 只是改了分辨率没加细节，属" + "“假高清”");
            return Capability.ActionResult.fail(d);
        }
        return Capability.ActionResult.pass(d);
    }

    /** 构造 sr_check.py 命令行。 */
    public static List<String> srCheckCommand(Map<String, Object> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(Json.str(args, "python"));
        cmd.add(Path.of(Json.str(args, "pluginsDir"), "sr_check.py").toString());
        cmd.add("--raw");
        cmd.add(Json.str(args, "raw"));
        cmd.add("--delivered");
        cmd.add(Json.str(args, "delivered"));
        double maxPsnr = VoicePlugin.num(args.get("maxPsnr"), -1.0);
        if (maxPsnr > 0) {
            cmd.add("--max-psnr");
            cmd.add(fmt(maxPsnr));
        }
        double deltaDb = VoicePlugin.num(args.get("deltaDb"), -1.0);
        if (deltaDb > 0) {
            cmd.add("--delta-db");
            cmd.add(fmt(deltaDb));
        }
        String baseline = Json.strOr(args, "baseline", null);
        if (baseline != null && !baseline.isEmpty()) {
            cmd.add("--baseline");
            cmd.add(baseline);
        }
        if (Json.boolOr(args, "allowWeakJudgement", false)) cmd.add("--allow-weak-judgement");
        long maxFrames = Json.longOr(args, "maxFrames", 0);
        if (maxFrames > 0) {
            cmd.add("--max-frames");
            cmd.add(String.valueOf(maxFrames));
        }
        long specW = Json.longOr(args, "specW", 0);
        if (specW > 0) {
            cmd.add("--spec-w");
            cmd.add(String.valueOf(specW));
        }
        long specH = Json.longOr(args, "specH", 0);
        if (specH > 0) {
            cmd.add("--spec-h");
            cmd.add(String.valueOf(specH));
        }
        double specFpsMin = VoicePlugin.num(args.get("specFpsMin"), 0.0);
        if (specFpsMin > 0) {
            cmd.add("--spec-fps-min");
            cmd.add(fmt(specFpsMin));
        }
        double specKbpsMin = VoicePlugin.num(args.get("specKbpsMin"), 0.0);
        if (specKbpsMin > 0) {
            cmd.add("--spec-kbps-min");
            cmd.add(fmt(specKbpsMin));
        }
        if (Json.boolOr(args, "noSpec", false)) cmd.add("--no-spec");
        return cmd;
    }

    // ── upscale.flicker：超分闪烁检测（与超分前对照看抖动增幅）────────────────
    // args: { video, ref?, python, pluginsDir, projectRoot?, maxGain?, maxFrames?, jsonOut? }
    public static Capability.ActionResult flicker(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String video = Json.strOr(args, "video", null);
        if (video == null || !Files.isRegularFile(Path.of(video))) {
            d.put("why", "upscale.flicker 需要 video（一般是超分后的片子）");
            return Capability.ActionResult.fail(d);
        }
        List<String> cmd = flickerCommand(args);
        Map<String, String> env = new LinkedHashMap<>();
        String projectRoot = Json.strOr(args, "projectRoot", null);
        if (projectRoot != null && !projectRoot.isEmpty()) env.put("PRODLINE_PROJECT", projectRoot);
        Proc.Out o = Proc.run(cmd, Path.of(Json.str(args, "pluginsDir")), env,
                Json.longOr(args, "timeoutSec", 1800));
        d.put("cmd", cmd.toString());
        d.put("exit", o.code());
        d.put("stdoutTail", o.tail(15));
        if (o.code() != 0) {
            d.put("why", "闪烁检测不通过（exit " + o.code() + "）：超分引入了帧间抖动");
            return Capability.ActionResult.fail(d);
        }
        return Capability.ActionResult.pass(d);
    }

    /** 构造 flicker.py 命令行。 */
    public static List<String> flickerCommand(Map<String, Object> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(Json.str(args, "python"));
        cmd.add(Path.of(Json.str(args, "pluginsDir"), "flicker.py").toString());
        cmd.add("--video");
        cmd.add(Json.str(args, "video"));
        String ref = Json.strOr(args, "ref", null);
        if (ref != null && !ref.isEmpty()) {
            cmd.add("--ref");
            cmd.add(ref);
        }
        double maxGain = VoicePlugin.num(args.get("maxGain"), 0.0);
        if (maxGain > 0) {
            cmd.add("--max-gain");
            cmd.add(fmt(maxGain));
        }
        long maxFrames = Json.longOr(args, "maxFrames", 0);
        if (maxFrames > 0) {
            cmd.add("--max-frames");
            cmd.add(String.valueOf(maxFrames));
        }
        String jsonOut = Json.strOr(args, "jsonOut", null);
        if (jsonOut != null && !jsonOut.isEmpty()) {
            cmd.add("--json");
            cmd.add(jsonOut);
        }
        return cmd;
    }

    // ── upscale.postprocess：标准后处理串链（超分→sr-check→擦字→规整）─────────
    // args: { rawDir, python, pluginsDir, projectRoot?, finalDir?, suffixRaw?, suffixFinal?,
    //         segments?:[...], scale?, tile?, fps?, skipErase?, keepWork?, force?, timeoutSec? }
    public static Capability.ActionResult postprocess(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String rawDir = Json.strOr(args, "rawDir", null);
        if (rawDir == null || !Files.isDirectory(Path.of(rawDir))) {
            d.put("why", "upscale.postprocess 需要 rawDir（*_raw 段所在目录）");
            return Capability.ActionResult.fail(d);
        }
        List<String> cmd = postprocessCommand(args);
        Map<String, String> env = new LinkedHashMap<>();
        String projectRoot = Json.strOr(args, "projectRoot", null);
        if (projectRoot != null && !projectRoot.isEmpty()) env.put("PRODLINE_PROJECT", projectRoot);
        Proc.Out o = Proc.run(cmd, Path.of(Json.str(args, "pluginsDir")), env,
                Json.longOr(args, "timeoutSec", 14400));
        d.put("cmd", cmd.toString());
        d.put("exit", o.code());
        d.put("stdoutTail", o.tail(15));
        if (o.code() != 0) {
            d.put("why", "后处理串链失败（exit " + o.code() + "）");
            return Capability.ActionResult.fail(d);
        }
        return Capability.ActionResult.pass(d);
    }

    /** 构造 postprocess.py 命令行。 */
    public static List<String> postprocessCommand(Map<String, Object> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(Json.str(args, "python"));
        cmd.add(Path.of(Json.str(args, "pluginsDir"), "postprocess.py").toString());
        cmd.add("--raw-dir");
        cmd.add(Json.str(args, "rawDir"));
        String finalDir = Json.strOr(args, "finalDir", null);
        if (finalDir != null && !finalDir.isEmpty()) {
            cmd.add("--final-dir");
            cmd.add(finalDir);
        }
        String suffixRaw = Json.strOr(args, "suffixRaw", null);
        if (suffixRaw != null && !suffixRaw.isEmpty()) {
            cmd.add("--suffix-raw");
            cmd.add(suffixRaw);
        }
        String suffixFinal = Json.strOr(args, "suffixFinal", null);
        if (suffixFinal != null && !suffixFinal.isEmpty()) {
            cmd.add("--suffix-final");
            cmd.add(suffixFinal);
        }
        List<Object> segs = Json.arrOr(args, "segments");
        if (!segs.isEmpty()) {
            cmd.add("--segments");
            for (Object s : segs) cmd.add(String.valueOf(s));
        }
        cmd.add("--scale");
        cmd.add(String.valueOf(Json.longOr(args, "scale", 4)));
        cmd.add("--tile");
        cmd.add(String.valueOf(Json.longOr(args, "tile", 384)));
        double fps = VoicePlugin.num(args.get("fps"), 0.0);
        if (fps > 0) {
            cmd.add("--fps");
            cmd.add(fmt(fps));
        }
        if (Json.boolOr(args, "skipErase", false)) cmd.add("--skip-erase");
        if (Json.boolOr(args, "keepWork", false)) cmd.add("--keep-work");
        if (Json.boolOr(args, "force", false)) cmd.add("--force");
        return cmd;
    }

    static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.3f", v);
    }
}
