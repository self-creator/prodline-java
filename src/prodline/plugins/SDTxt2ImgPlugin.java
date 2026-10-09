package prodline.plugins;

import prodline.backend.BackendContracts;
import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * sd.txt2img 插件 —— 阶段 0 延伸：把「SDXL / FLUX 文生图（角色定妆 / 场景 / 道具）」落为
 * 可插拔 ImageBackend，闭合协议第 ① 环（prodline 此前无独立 txt2img 动作，refs.* 只引用外部图）。
 *
 * 复用 H3NativePlugin.runWorkflow（已验证的 ComfyUI 单镜内核），自身不重复实现 HTTP/轮询/守卫。
 * 默认驱动 ComfyUI 里的 RealVisXL_V5.0_fp16.safetensors（SDXL 架构 finetune，已在本机 checkpoints）。
 *
 * action:
 *   sd.txt2img  —— 单张：给定 prompt / 类别 / 尺寸 / seed，替换 SDXL 模板 $KEY 后提交 ComfyUI。
 *
 * args: { comfyUrl, templatePath, outputDir, prompt, category(role|scene|prop),
 *         width(默认768), height(默认1344), seed, steps(默认30), cfg(默认6.5),
 *         ckpt(默认 RealVisXL_V5.0_fp16.safetensors), negative(默认内置), prefix,
 *         timeoutSec(默认600), pollSec(默认20), zombieSec(默认0) }
 *
 * ★ 部署纪律（与阶段 0 一致）：本插件只改源码，不碰在跑 out、不重启。SDXL 与 H3 共享同一块 12GB GPU，
 *   必须**串行**——H3 视频批次跑完后再用单独的 profile/stage 调用 sd.txt2img，否则会 OOM 抢显存。
 *   profile 通过 imageBackend: "sdxl" 选择本后端（见 SDImageBackend）。
 */
public final class SDTxt2ImgPlugin implements Capability {

    /** 默认 SDXL 模板（**相对仓库根**；profile 可覆盖 templatePath）。
     *  刻意不写盘符：协议面零盘符是机判纪律（T20），且换了安装根不必改源码。
     *  代价是依赖进程工作目录——从仓库根调用时可直接用；工作目录不同请在 profile 显式给 templatePath。 */
    public static final String DEFAULT_TEMPLATE = "workflows/sdxl_txt2img.json";

    /** 默认负向提示词（角色定妆/概念图通用护栏；可在 args.negative 覆盖）。 */
    public static final String DEFAULT_NEGATIVE =
            "低质量，模糊，畸变，多余的手臂与肢体，第三只手，肢体残缺，解剖错误，"
            + "多张脸，面部扭曲，水印，文字，签名，变形，过曝，欠曝";

    @Override public String name() { return "sd"; }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("sd.txt2img", SDTxt2ImgPlugin::generate);
        // ★ 阶段 0 延伸：把 SD 包为首个 ImageBackend Provider，注册进 BackendContracts 注册表。
        //   不动 generate 的既有行为；仅多一个可插拔后端入口，供 profile 按名选后端（imageBackend）。
        BackendContracts.Registry.registerImage(new SDImageBackend());
    }

    public static Capability.ActionResult generate(Map<String, Object> args) {
        String url = Json.str(args, "comfyUrl");
        String tpl = Json.strOr(args, "templatePath", DEFAULT_TEMPLATE);
        String outDir = Json.strOr(args, "outputDir", "");
        if (url.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "comfyUrl 缺失"));
        Path tp = Path.of(tpl);
        if (!Files.isRegularFile(tp)) return Capability.ActionResult.fail(Map.of("why", "SDXL 模板不存在: " + tpl));
        String prompt = Json.strOr(args, "prompt", "");
        if (prompt.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "prompt 缺失"));
        long width = Json.longOr(args, "width", 768);
        long height = Json.longOr(args, "height", 1344);
        long seed = Json.longOr(args, "seed", 0);
        long steps = Json.longOr(args, "steps", 30);
        double cfg;
        try {
            cfg = Double.parseDouble(Json.strOr(args, "cfg", "6.5"));
        } catch (Exception e) {
            cfg = 6.5;
        }
        String ckpt = Json.strOr(args, "ckpt", "RealVisXL_V5.0_fp16.safetensors");
        String negative = Json.strOr(args, "negative", DEFAULT_NEGATIVE);
        String prefix = Json.strOr(args, "prefix", "sd_");
        long timeout = Json.longOr(args, "timeoutSec", 600);
        long poll = Math.max(1, Json.longOr(args, "pollSec", 20));
        long zombie = Json.longOr(args, "zombieSec", 0);

        // ★ 图生图（保身份）：srcImage = 参考图（如角色定妆基准照），comfyInputDir = ComfyUI 的 input 目录。
        //   起因 2026-10-07 实锤：模板 LoadImage 硬编码 img2img_src.png，profile 给的 srcImage 键无人消费
        //   —— 出的"颜良起始帧"实为上次试验残留的藤原凛（身份完全错误，7 分钟白烧）。
        //   修法：把 srcImage 拷进 ComfyUI input 目录、以 $SRCIMAGE 注入模板 LoadImage。
        //   fail-closed：模板有 $SRCIMAGE 槽位但 srcImage/comfyInputDir 缺失 ⇒ 拒跑，绝不回落到
        //   input 目录里的旧文件（那正是这次身份串图的成因）。
        String comfyInputDir = Json.strOr(args, "comfyInputDir", "");
        List<String> need = new ArrayList<>(List.of("PROMPT", "SEED", "PREFIX"));

        String tplText;
        try {
            tplText = Files.readString(tp, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "SDXL 模板读取失败: " + e));
        }
        Map<String, Object> vars = new LinkedHashMap<>();

        // 图生图接线（在模板变量替换前完成拷贝与注入）
        // ★ 三档参考图共用同一份 fail-closed 口径（wireRefImage 单一真源）：
        //   SRCIMAGE←args.srcImage、SRCIMAGE2←args.srcImage2、SRCIMAGE3←args.srcImage3。
        //   多角色镜（2ref/3ref）由此走 TextEncodeQwenImageEditPlus 模板保多人身份。
        for (String[] pair : new String[][]{{"SRCIMAGE", "srcImage"}, {"SRCIMAGE2", "srcImage2"}, {"SRCIMAGE3", "srcImage3"}}) {
            String err = wireRefImage(Json.strOr(args, pair[1], ""), comfyInputDir, pair[0], pair[1], tplText, vars, need);
            if (err != null) return Capability.ActionResult.fail(Map.of("why", err));
        }

        vars.put("PROMPT", prompt);
        vars.put("NEGATIVE", negative);
        vars.put("CKPT", ckpt);
        vars.put("SEED", seed);
        vars.put("WIDTH", width);
        vars.put("HEIGHT", height);
        vars.put("STEPS", steps);
        // ★ CFG 作为数字注入（模板里 "cfg": $CFG 是裸数字，不带引号）
        vars.put("CFG", cfg);
        vars.put("PREFIX", prefix);

        // ★ 核心三项必须有槽位（need 在 srcImage 接线处声明，便于按需追加 SRCIMAGE）；
        //   其余（CKPT/NEGATIVE/WIDTH/HEIGHT/STEPS/CFG）属"模板可能用到"，
        //   即便模板没用到也不算错（与 H3 的 extraVars 口径一致）。

        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Map<String, Object> r = H3NativePlugin.runWorkflow(url, tplText, tp, vars,
                    timeout, poll, outDir, need, "", zombie);
            out.putAll(r);
            return Capability.ActionResult.pass(out);
        } catch (IllegalStateException ex) {
            out.put("why", ex.getMessage());
            return Capability.ActionResult.fail(out);
        } catch (Exception ex) {
            out.put("why", "SDXL 执行异常: " + ex);
            return Capability.ActionResult.fail(out);
        }
    }

    /**
     * 单个参考图的 fail-closed 接线（SRCIMAGE/SRCIMAGE2/SRCIMAGE3 共用，单一真源）。
     *
     * <p>双向校验：模板有槽位而 args 未给 ⇒ 拒跑（绝不回落到 input 目录的旧文件——
     * 2026-10-07 串图事故成因）；args 给了而模板无槽位 ⇒ 同样拒跑（PASS 会是假绿）。
     * 拷贝做**内容比对**：同名同内容跳过（省 IO、留 mtime 给排查）。
     *
     * @return null = 接线成功或不适用；非 null = 人类可读的拒跑理由
     */
    private static String wireRefImage(String srcPath, String comfyInputDir, String varName, String argName,
                                       String tplText, Map<String, Object> vars, List<String> need) {
        boolean hasSlot = tplText.contains("$" + varName);
        boolean hasArg = srcPath != null && !srcPath.isEmpty();
        if (hasSlot && !hasArg)
            return "模板含 $" + varName + " 槽位但 args." + argName + " 未给 —— 图生图缺参考图，拒跑"
                    + "（宁可 FAIL 也不许回落到 input 目录的旧文件：那会把别人的脸画进来）";
        if (!hasSlot && hasArg)
            return "args." + argName + " 已给但模板无 $" + varName + " 槽位 —— 参考图不会生效，PASS 会是假绿，拒跑";
        if (!hasSlot) return null;
        if (comfyInputDir == null || comfyInputDir.isEmpty())
            return "模板含 $" + varName + " 槽位但 args.comfyInputDir 未给 —— 无法把参考图送进 ComfyUI input 目录";
        Path src = Path.of(srcPath);
        if (!Files.isRegularFile(src))
            return "参考图不存在: " + srcPath;
        String base = src.getFileName().toString();
        try {
            Path dst = Path.of(comfyInputDir, base);
            if (!Files.isRegularFile(dst)
                    || Files.size(dst) != Files.size(src)
                    || !java.util.Arrays.equals(Files.readAllBytes(dst), Files.readAllBytes(src))) {
                Files.createDirectories(dst.getParent());
                Files.copy(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            return "参考图拷入 ComfyUI input 失败: " + e;
        }
        vars.put(varName, base);
        need.add(varName);
        return null;
    }
}
