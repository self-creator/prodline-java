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

        String tplText;
        try {
            tplText = Files.readString(tp, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "SDXL 模板读取失败: " + e));
        }

        Map<String, Object> vars = new LinkedHashMap<>();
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

        // ★ 核心三项必须有槽位；其余（CKPT/NEGATIVE/WIDTH/HEIGHT/STEPS/CFG）属"模板可能用到"，
        //   即便模板没用到也不算错（与 H3 的 extraVars 口径一致）。
        List<String> need = new ArrayList<>(List.of("PROMPT", "SEED", "PREFIX"));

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
}
