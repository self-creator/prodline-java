package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 幻觉文字擦除（AI 生成画面里常出现伪汉字/乱码状的"字"）。
 *
 * <p>要点（2026-10-04 全量搬迁）：
 * <ol>
 *   <li><b>擦字替代重出</b>：检出乱码就重出整段是最贵的修法；CPU 侧检测+修复
 *       可与出片队列并行，不占 GPU。
 *   <li><b>{@code detectOnly} 是标配前置</b>：先只检测不改画面，确认命中范围再动手——
 *       直接全片擦会把必须存在的剧情文字一起抹掉（见 drama.textShield）。
 *   <li><b>帧区间可选</b>：命中往往集中在某几秒，全片处理是浪费。
 * </ol>
 *
 * <p><b>配置外置原则</b>：系统侧不含任何路径/帧区间字面量，全部项目侧传参。
 */
public final class EraseTextPlugin implements Capability {

    @Override public String name() { return "erase"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("erase.run", EraseTextPlugin::run);
        ctx.registerAction("erase.detect", EraseTextPlugin::detect);
    }

    // ── erase.run：擦除（--video 必填，缺即 FAIL）────────────────────────────
    // args: { python, pluginsDir, projectRoot?, video, out?, frames?, pad?, fastDet?,
    //         sample?, dilate?, workdir?, timeoutSec? }
    public static Capability.ActionResult run(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (ScriptBridge.requireFile(args, "video", d) == null) {
            d.put("why", "erase.run 需要 video（待擦除的片子）");
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "erase_text.py", SPEC, 3600, "擦字失败");
    }

    // ── erase.detect：只检测不改写画面（改画面前的必备前置）────────────────────
    public static Capability.ActionResult detect(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (ScriptBridge.requireFile(args, "video", d) == null) {
            d.put("why", "erase.detect 需要 video");
            return Capability.ActionResult.fail(d);
        }
        Map<String, Object> a = new LinkedHashMap<>(args);
        a.put("detectOnly", true);
        return ScriptBridge.run(a, "erase_text.py", SPEC, 1800, "文字检测失败");
    }

    static final String[][] SPEC = {
            {"video", "--video", "s"},
            {"out", "--out", "s"},
            {"frames", "--frames", "s"},
            {"pad", "--pad", "I", "8"},
            {"fastDet", "--fast-det", "b"},
            {"sample", "--sample", "I", "1"},
            {"dilate", "--dilate", "I", "2"},
            {"detectOnly", "--detect-only", "b"},
            {"workdir", "--workdir", "s"},
    };

    /** 构造命令行（自检用）。 */
    public static List<String> command(Map<String, Object> args) {
        return ScriptBridge.cmd(args, "erase_text.py", SPEC);
    }

    /** 供自检判定：detect 语义必须真的挂上 --detect-only。 */
    static boolean hasDetectOnly(List<String> cmd) {
        return cmd.contains("--detect-only");
    }
}
