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
        ctx.registerAction("drama.comfyBootCheck", DramaExtPlugin::comfyBootCheck);
        ctx.registerAction("drama.genPreflight", DramaExtPlugin::genPreflight);
        ctx.registerAction("drama.shotAccept", DramaExtPlugin::shotAccept);
        ctx.registerAction("drama.motionScan", DramaExtPlugin::motionScan);
        ctx.registerAction("drama.faceless", DramaExtPlugin::faceless);
        ctx.registerAction("drama.textShield", DramaExtPlugin::textShield);
        ctx.registerAction("drama.styleState", DramaExtPlugin::styleState);
        ctx.registerAction("drama.parallax", DramaExtPlugin::parallax);
    }

    // ── drama.comfyBootCheck：ComfyUI 启动参数必选项门禁（2026-10-09，用户指令落地）───
    // 背景：15 秒验证片实跑发现 H3 出片实例用 --lowvram 启动（过时保守参数）——64GB 内存机的
    // 正解是不带 --lowvram（NORMAL_VRAM + async weight offloading + pinned memory，
    // 实测基准日志 _comfy_boot_64g.log 存于 ComfyUI 安装目录），lowvram 强制分块流式换载、
    // H3 单镜慢数倍。「内存最大化利用」不靠启动者自觉 → 标准流 gen 前必过：
    // 查监听进程命令行（按参数列表精确元素匹配，"--cpu" 不误命中 "--cuda-device"），
    // 禁用/必选 flag 逐 token 判，fail-closed（端口没人监听/进程不可读都拦）。
    // ★ 2026-10-09 晚二修（用户实锤「配置参数错了」+「这几个参数要在系统里做成必填校验」）：
    //   README §大内存杠杆的三件套必须齐给——缺 --disable-fast-disk --high-ram 时
    //   comfy/ops.py handle_pin 跳过 pin_memory 分支（本机 NVMe 被自动判 fast_disk=True），
    //   权重退回 disk-backed offload：实测 25.45GB（缺参）vs 42.9GB（三件套齐，≈80% RAM），
    //   天师预告片 4 个 H3 模型 fast_disk=False 全常驻。requireFlags 缺省补齐为三件套；
    //   32GB 低配机确需降级时经 flow.args.boot.requireFlags 显式留痕（显式降级优于静默违规）。
    // args: { python, pluginsDir?, port?, forbidFlags?, requireFlags?, timeoutSec? }
    // pluginsDir 缺省 = 能力仓库 drama-ext 目录（脚本属系统资产，不让每个 profile 重复绑；
    // 定位走 codeSource 向上探测，cwd 无关、源码零盘符——T20 洁净机判）。
    public static Capability.ActionResult comfyBootCheck(Map<String, Object> args) {
        if (Json.strOr(args, "pluginsDir", "").isEmpty()) {
            String dir = defaultDramaPluginsDir();
            if (!dir.isEmpty()) {
                Map<String, Object> withDefault = new LinkedHashMap<>(args);
                withDefault.put("pluginsDir", dir);
                args = withDefault;
            }
        }
        return ScriptBridge.run(args, "comfy_boot_check.py", new String[][]{
                {"port", "--port", "I", "8188"},
                {"forbidFlags", "--forbid-flags", "S", "--lowvram,--novram,--cpu"},
                {"requireFlags", "--require-flags", "S", "--disable-mmap,--disable-fast-disk,--high-ram"},
        }, 120, "ComfyUI 启动参数不满足内存最大化配置（必选项）");
    }

    /**
     * pluginsDir 缺省定位：从引擎自身 codeSource（classes/jar 落盘位置）向上逐级找
     * 「兄弟能力仓库的 drama-ext 目录」——与进程 cwd 解耦（run 的 cwd 常在项目侧，
     * 纯 cwd 相对路径在那种 cwd 下必然落空）。探测不到再退两级 cwd 相对候选；
     * 都没有就返回空串，由 ScriptBridge fail-closed 报「缺少 pluginsDir」，
     * 项目侧可经 flow.args.boot.pluginsDir 显式供给。源码零盘符（T20 洁净）。
     */
    private static String defaultDramaPluginsDir() {
        try {
            Path here = Path.of(DramaExtPlugin.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            Path p = Files.isRegularFile(here) ? here.getParent() : here;
            for (int i = 0; i < 8 && p != null; i++, p = p.getParent()) {
                Path cand = p.resolve("prodline-capability").resolve("plugins").resolve("drama-ext");
                if (Files.isDirectory(cand)) return cand.toString();
            }
        } catch (Exception ignore) { }
        for (String cand : new String[]{"../prodline-capability/plugins/drama-ext",
                                        "prodline-capability/plugins/drama-ext"}) {
            if (Files.isDirectory(Path.of(cand))) return cand;
        }
        return "";
    }

    /**
     * pluginsDir 缺省补齐（两个新动作与 comfyBootCheck 同源）：
     * codeSource 向上探测兄弟能力仓库的 drama-ext 目录，探测不到留空由 ScriptBridge fail-closed。
     */
    private static Map<String, Object> withDramaPluginsDir(Map<String, Object> args) {
        if (Json.strOr(args, "pluginsDir", "").isEmpty()) {
            String dir = defaultDramaPluginsDir();
            if (!dir.isEmpty()) {
                Map<String, Object> withDefault = new LinkedHashMap<>(args);
                withDefault.put("pluginsDir", dir);
                return withDefault;
            }
        }
        return args;
    }

    // ── drama.genPreflight：分镜制作前配置预检（2026-10-09 用户指令落地）───────
    // 「分镜开始制作之前一定要验证配置是否正确」——gen 烧卡前把配置层的坑拦住：
    // 模板占位替换后可解析 + 必需变量在位 + H3 音频真实生成并接入视频容器
    // （无声母版/带音轨版双版本约定真实生效，防"只出哑片"）+ 双版本后缀非空不同名。
    // 内存最大化的启动参数由 drama.comfyBootCheck（boot 阶段）负责，此处不重复检。
    // args: { python, pluginsDir?, template, videoSuffix?, audioSuffix?, requireVars?,
    //         out?, timeoutSec? }
    public static Capability.ActionResult genPreflight(Map<String, Object> args) {
        return ScriptBridge.run(withDramaPluginsDir(args), "gen_preflight.py", new String[][]{
                {"template", "--template", "R"},
                {"videoSuffix", "--video-suffix", "S", "_00001.mp4"},
                {"audioSuffix", "--audio-suffix", "S", "_00001-audio.mp4"},
                {"requireVars", "--require-vars", "S",
                        "PROMPT,REF_IMAGE,WIDTH,HEIGHT,LENGTH,SEED,PREFIX"},
                {"out", "--out", "s"},
        }, 120, "分镜制作前配置预检不通过（模板/双版本约定不成立，不带病烧卡）");
    }

    // ── drama.shotAccept：分镜验收单（2026-10-09 用户指令落地）────────────────
    // 两道硬检查：①台词一致性=whisper ASR 转写镜音轨 vs 分镜 lines 归一化相似度
    //（无台词镜查 ASR 出字数≤maxNonspeechChars）；②口型匹配=qc-gate/gate_lipsync
    //（SyncNet 系 |offset|≤1 帧 + 脸帧占比），解释器 gatePython——insightface 装在
    // LatentSync venv，ComfyUI venv 没有。副产物=字幕时间轴（ASR 分段+镜起始偏移），
    // 供下游 subtitle.build。验收不过 exit 1 → 阶段 FAIL，字幕阶段在验收之后，
    // 不合格的片自然烧不出字幕（fail-closed）。
    // 注意：clipsDir 是目录、prefix 不是文件——kind R 的存在性校验会误炸，
    // 故 clipsDir 在此显式校验目录后走 kind r（缺失由 argparse required 兜底）。
    // args: { python, pluginsDir?, storyboard, clipsDir, prefix, audioSuffix?,
    //         gateScript, gatePython?, whisperModel?, minTextSim?, maxNonspeechChars?,
    //         fps?, work?, outJson?, outMd?, outTimeline?, timeoutSec? }
    public static Capability.ActionResult shotAccept(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String clipsDir = Json.strOr(args, "clipsDir", "");
        if (clipsDir.isEmpty() || !Files.isDirectory(Path.of(clipsDir))) {
            d.put("why", "clipsDir 不是已存在的目录：" + clipsDir);
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(withDramaPluginsDir(args), "shot_accept.py", new String[][]{
                {"storyboard", "--storyboard", "R"},
                {"clipsDir", "--clips-dir", "r"},
                {"prefix", "--prefix", "r"},
                {"audioSuffix", "--audio-suffix", "S", "_00001-audio.mp4"},
                {"gateScript", "--gate-script", "R"},
                {"gatePython", "--gate-python", "s"},
                {"whisperModel", "--whisper-model", "S", "base"},
                {"minTextSim", "--min-text-sim", "F", "0.4"},
                {"maxNonspeechChars", "--max-nonspeech-chars", "I", "6"},
                {"fps", "--fps", "F", "24.0"},
                {"work", "--work", "s"},
                {"outJson", "--out-json", "s"},
                {"outMd", "--out-md", "s"},
                {"outTimeline", "--out-timeline", "s"},
        }, 2400, "分镜验收不通过（台词与配音不符 / 口型不匹配）");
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
