package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;
import prodline.backend.BackendContracts;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * h3native 插件 —— H3 原生 ComfyUI 线（2026-10-03 基准验证后接入引擎）。
 *
 * 背景（63 号报告）：本机 ONNX 分片流式管线 11.1 分钟/秒视频；H3 原生 ComfyUI
 * （int8_convrot + Turbo LoRA + EasyCache + --lowvram --disable-mmap）实测
 * 992s/124f@1344x768（10 步）/ 4 步阶梯更快 —— 单段 3~6 倍。
 *
 * action:
 *   h3native.generate      —— 单镜：给定 vars，替换模板 $TOKEN 后 POST /prompt。
 *   h3native.generateBatch —— ★ 2026-10-04 新增：**按 storyboard 逐镜批量出片**。
 *     动机：旧写法把"一镜一个 stage"硬写进 flow（ep1-native.v1 有 16 个 gen_NN stage），
 *     镜数一变 flow 就得改，而且它只覆盖出片、接不进全链。改成批量 action 后：
 *       · flow 里 gen 永久只占一个 stage，镜数由台本决定
 *       · 参考图（角色卡/场景库）由**项目侧** refMap 驱动，系统侧不含任何角色
 *       · 与 v41.gen 的关键差别：**真的把定妆照喂进 MiniMaxH3ReferenceToVideo**
 *         （v41.gen 不建 LoadImage，是纯文生视频，角色一致性只靠文字描述）
 *
 * args（generate）: { comfyUrl, templatePath, vars{...}, timeoutSec, pollSec }
 *
 * args（generateBatch）: {
 *   comfyUrl, templatePath, storyboard,
 *   charRefMap   { "<chars key>": "ref_jiangzhu.png", ... }   按出场角色选参考图
 *   sceneRefMap  { "<sceneId>": "ref_scene_s1.png", ... }     纯空镜时用场景图
 *   defaultRef   都没有时的兜底参考图（不填则 REF_IMAGE 留空，fail-closed 由模板决定）
 *   refMap       { "<shot_id>": "xxx.png" }                   逐镜硬指定（优先级最高）
 *   propTemplatePath3 / propRefMap2   第三路参考图（2026-10-04 加）：
 *     `MiniMaxH3ReferenceToVideo.ref_images` 是 COMFY_AUTOGROW_V3，实测 max=9 ⇒
 *     "只能挂两张"是**模板**的上限，不是节点的上限。第三路走 $REF_IMAGE3 + ref_image_2 槽位。
 *     模板按本轮实际挂几张自动选：3 张→propTemplatePath3 / 2 张→propTemplatePath / 1 张→templatePath。
 *   width, height  覆盖 storyboard 的宽高（默认取 storyboard）
 *   prefix       产物前缀，默认取 storyboard.run_tag；每镜拼两位镜号：{prefix}{NN}
 *   start        从第几镜开始（默认 1）
 *   only         只出这些镜号 [1,5,9]（调试用）
 *   seedBase     种子基数（默认 20261004）；每镜 seed = seedBase * 100 + 镜号
 *   extraVars    { "STEPS": 4, ... }  透传给模板的其它占位符
 *   skipExisting true = 产物已存在就跳过该镜（默认 false）—— **断电续传的地基**：
 *     重跑同一份 profile 只补缺失镜，已出片的不再烧一遍卡。判据=产物目录里已存在
 *     `{PREFIX 目录}/{PREFIX 文件名基}{NN}*.mp4`（排除 -audio 轨，可选 skipMinBytes）。
 *     ⚠ fail-closed：目录读不动 / 判不出来 ⇒ **不跳过**（宁可重算，不可静默当已完成）；
 *     被跳过的镜进 skipped 计数（账目仍与 shots.size() 对账），并单列 skippedExisting 留痕。
 *   skipMinBytes  配合 skipExisting：产物小于该字节数不算"已存在"（默认 0 = 不校验大小）
 *   timeoutSec   单镜总超时（默认 3600）
 *   pollSec      轮询间隔（默认 20，最小 1）
 * }
 * fail-closed：任一步失败即整体 FAIL 并列出失败镜号与原因；缺 storyboard/模板 → FAIL。
 * 全程零正则（本机 JDK 正则引擎不可信，见 README）。
 */
public final class H3NativePlugin implements Capability {

    @Override public String name() { return "h3native"; }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("h3native.generate", H3NativePlugin::generate);
        ctx.registerAction("h3native.generateBatch", H3NativePlugin::generateBatch);
        // ★ 阶段 0（B1）：把 H3 包为首个 VideoBackend Provider，注册进 BackendContracts 注册表。
        //   不动 generate/generateBatch 的既有行为；仅多一个可插拔后端入口，供 profile 按名选后端。
        BackendContracts.Registry.registerVideo(new H3VideoBackend());
    }

    // ── h3native.generate（单镜，原样保留） ─────────────────────────────────
    public static Capability.ActionResult generate(Map<String, Object> args) {
        String url = Json.str(args, "comfyUrl");
        String tpl = Json.str(args, "templatePath");
        if (url.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "comfyUrl 缺失"));
        if (tpl.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "templatePath 缺失"));
        Path t = Path.of(tpl);
        if (!Files.isRegularFile(t)) return Capability.ActionResult.fail(Map.of("why", "工作流模板不存在: " + tpl));
        long timeout = Json.longOr(args, "timeoutSec", 3600);
        long poll = Math.max(1, Json.longOr(args, "pollSec", 20));

        Map<String, Object> vars = new LinkedHashMap<>();
        if (args.get("vars") instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) vars.put(String.valueOf(e.getKey()), e.getValue());
        }
        // 单镜：有意使用的占位符 = 核心四项 + 调用方显式声明的 requireVars
        // （extraVars 那种"透传给模板的其它占位符"不算硬要求——模板没用到是合法的）
        List<String> need = new ArrayList<>(List.of("PROMPT", "SEED", "REF_IMAGE", "PREFIX"));
        for (Object o : Json.arrOr(args, "requireVars")) {
            String rv = String.valueOf(o);
            if (!need.contains(rv)) need.add(rv);
        }
        RunOpts opts = new RunOpts(timeout, poll,
                Json.strOr(args, "outputDir", Json.strOr(args, "comfyuiOutputDir", "")),
                need, Json.strOr(args, "mainProduct", ""),
                Json.longOr(args, "zombieSec", 0));
        Map<String, Object> out = new LinkedHashMap<>();
        String err = runOne(url, t, vars, opts, out);
        if (err != null) {
            out.put("why", err);
            return Capability.ActionResult.fail(out);
        }
        return Capability.ActionResult.pass(out);
    }

    // ── h3native.generateBatch（按 storyboard 逐镜） ────────────────────────
    public static Capability.ActionResult generateBatch(Map<String, Object> args) {
        String url = Json.str(args, "comfyUrl");
        String tpl = Json.str(args, "templatePath");
        String sbs = Json.str(args, "storyboard");
        if (url.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "comfyUrl 缺失"));
        if (tpl.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "templatePath 缺失"));
        if (sbs.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "storyboard 缺失"));
        Path t = Path.of(tpl);
        if (!Files.isRegularFile(t)) return Capability.ActionResult.fail(Map.of("why", "工作流模板不存在: " + tpl));
        Path sb = Path.of(sbs);
        if (!Files.isRegularFile(sb)) return Capability.ActionResult.fail(Map.of("why", "分镜表不存在: " + sbs));

        Map<String, Object> sbj;
        try {
            sbj = Json.parseObj(Files.readString(sb, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "分镜表解析失败: " + e));
        }
        Map<String, Object> chars = sbj.get("chars") instanceof Map<?, ?> m ? cast(m) : Map.of();
        long W = Json.longOr(args, "width", Json.longOr(sbj, "width", 768));
        long H = Json.longOr(args, "height", Json.longOr(sbj, "height", 1344));
        String style = Json.strOr(sbj, "style", "");
        String prefix = Json.strOr(args, "prefix", Json.strOr(sbj, "run_tag", "shot_"));
        long seedBase = Json.longOr(args, "seedBase", 20261004);
        long timeout = Json.longOr(args, "timeoutSec", 3600);
        long poll = Math.max(1, Json.longOr(args, "pollSec", 20));
        long start = Json.longOr(args, "start", 1);
        String defaultRef = Json.strOr(args, "defaultRef", "");
        Map<String, Object> refMap = args.get("refMap") instanceof Map<?, ?> m ? cast(m) : Map.of();
        Map<String, Object> charRefMap = args.get("charRefMap") instanceof Map<?, ?> m ? cast(m) : Map.of();
        Map<String, Object> sceneRefMap = args.get("sceneRefMap") instanceof Map<?, ?> m ? cast(m) : Map.of();
        Map<String, Object> propRefMap = args.get("propRefMap") instanceof Map<?, ?> m ? cast(m) : Map.of();
        String propTplPath = Json.strOr(args, "propTemplatePath", "");
        // 第三路参考图（可选）：给了 propTemplatePath3 + propRefMap2 才启用
        Map<String, Object> propRefMap2 = args.get("propRefMap2") instanceof Map<?, ?> m ? cast(m) : Map.of();
        String propTplPath3 = Json.strOr(args, "propTemplatePath3", "");
        // ★ 音色参考（2026-10-08 加）：`MiniMaxH3ReferenceToVideo` 原生支持 ref_audios（max=3，
        //   prompt 标签 <Audio j>）。此前三份模板 ref_audio 引用数 = 0，等于每镜语音由模型即兴
        //   生成 → 跨镜音色漂移。挂上即锚定主说话人音色，仍由 H3 自己发声（不是 TTS/配音）。
        //   ⚠ H3 声音条件是**单说话人**：同一镜两个角色都开口时，只能锚其中一个。
        Map<String, Object> audioRefMap = args.get("audioRefMap") instanceof Map<?, ?> m ? cast(m) : Map.of();
        String audioRefDefault = Json.strOr(args, "audioRefDefault", "");
        List<Object> propKeys = Json.arrOr(args, "propMatchKeys");
        Map<String, Object> extra = args.get("extraVars") instanceof Map<?, ?> m ? cast(m) : Map.of();
        List<Object> only = Json.arrOr(args, "only");
        // ★ comfyuiOutputDir：ComfyUI 的 output 目录（绝对路径）。
        //   核心 SaveVideo/SaveWEBM 的 ui 里**没有 fullpath**，只有 VHS_VideoCombine 有 ⇒
        //   不靠它就没法拼出产物绝对路径，也就没法判"产物到底是这次算的还是缓存里的旧文件"。
        String outputDir = Json.strOr(args, "outputDir", Json.strOr(args, "comfyuiOutputDir", ""));
        // 显式声明"本轮有意使用的占位符"（缺一即 FAIL 并点名），核心四项由插件自己兜底
        List<String> requireVars = new ArrayList<>();
        for (Object o : Json.arrOr(args, "requireVars")) requireVars.add(String.valueOf(o));
        String mainProduct = Json.strOr(args, "mainProduct", "");

        List<Object> shots = Json.arrOr(sbj, "shots");
        if (shots.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "分镜表 shots 为空"));

        // 只做一次变量替换的模板正文（$KEY 是纯文本替换）
        String tplText;
        try {
            tplText = Files.readString(t, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "模板读取失败: " + e));
        }
        // ★ 双参考模板（角色 + 道具）：只有画面里真的出现该道具时才用
        //   起因（用户 2026-10-04）：「剑不是定稿了吗，出图的时候附上现在的剑」
        //   —— 角色卡里那把剑是错的（西式/日式带装饰护手），单靠提示词与 NEG 改不过来（实测两次）。
        //   而 MiniMaxH3ReferenceToVideo 的 ref_images 是 COMFY_AUTOGROW_V3，能挂多张。
        String propTplText = null;
        if (!propTplPath.isEmpty() && !propRefMap.isEmpty()) {
            Path pt = Path.of(propTplPath);
            if (!Files.isRegularFile(pt)) {
                return Capability.ActionResult.fail(Map.of("why", "道具参考模板不存在: " + propTplPath));
            }
            try {
                propTplText = Files.readString(pt, StandardCharsets.UTF_8);
            } catch (Exception e) {
                return Capability.ActionResult.fail(Map.of("why", "道具参考模板读取失败: " + e));
            }
        }
        String propTplText3 = null;
        if (!propTplPath3.isEmpty() && !propRefMap2.isEmpty()) {
            Path pt = Path.of(propTplPath3);
            if (!Files.isRegularFile(pt)) {
                return Capability.ActionResult.fail(Map.of("why", "第三参考模板不存在: " + propTplPath3));
            }
            try {
                propTplText3 = Files.readString(pt, StandardCharsets.UTF_8);
            } catch (Exception e) {
                return Capability.ActionResult.fail(Map.of("why", "第三参考模板读取失败: " + e));
            }
        }

        boolean skipExisting = Boolean.parseBoolean(String.valueOf(args.getOrDefault("skipExisting", "false")));
        long skipMinBytes = Json.longOr(args, "skipMinBytes", 0);
        // skipExisting 的扫描目录/前缀：PREFIX 允许带子目录（VHS 的 filename_prefix）
        String pdir = prefix.contains("/") ? prefix.substring(0, prefix.lastIndexOf('/')) : "";
        String pbase = prefix.substring(prefix.lastIndexOf('/') + 1);
        Path scanDir = pdir.isEmpty() ? Path.of(outputDir) : Path.of(outputDir).resolve(pdir);

        if (skipExisting && outputDir.isEmpty()) {
            return Capability.ActionResult.fail(Map.of("why",
                    "skipExisting=true 但没给 outputDir/comfyuiOutputDir：没有产物目录就无从判断『该镜是否已出片』，"
                            + "判不出来又不报错 = 假绿（既没跳过也没人说得清）。"));
        }

        List<Object> done = new ArrayList<>();
        List<Object> failed = new ArrayList<>();
        List<Object> skipped = new ArrayList<>();
        List<Object> skippedExisting = new ArrayList<>();
        // ★ A3（阶段 0）：导演知识模块化 —— 防漂移锁 + 中文电影词汇（opt-in，默认不注入）。
        //   保持 EP01 现有输出不变；项目侧在 profile 显式开启（useStyleLock/injectVocab）后才注入。
        boolean useStyleLock = Boolean.parseBoolean(String.valueOf(args.getOrDefault("useStyleLock", "false")));
        boolean injectVocab = Boolean.parseBoolean(String.valueOf(args.getOrDefault("injectVocab", "false")));
        // ★ 台词进 prompt（2026-10-09 用户拍板）：分镜 lines 同时是 shotAccept 验收的预期
        //   台词（ASR 对账真值），生成期却不让模型知道 → H3 即兴发声，验收必挂
        //   （15s 验证片三镜 ASR 全幻觉乱码，相似度 0.067/0.00）。默认开；
        //   injectLines=false 显式关（无 lines 字段的存量分镜零影响）。
        boolean injectLines = !"false".equalsIgnoreCase(String.valueOf(args.getOrDefault("injectLines", "true")));
        String styleLockText = useStyleLock ? loadStyleLock(Json.strOr(args, "styleLockPath", "")) : "";
        String vocabText = injectVocab ? loadVocab(Json.strOr(args, "vocabPath", ""),
                Json.strOr(args, "vocabCats", "")) : "";
        // ★ malformed：既不是对象、又没有合法 id 的镜。旧写法 `continue` 一扔了之——
        //   generated/failed/skipped 三个数都不统计它，也不与 shots.size() 对账：
        //   20 镜里混进一个非对象 ⇒ generated=19 failed=0 skipped=0 照样 PASS，成片少一镜无红。
        List<Object> malformed = new ArrayList<>();
        int si = 0;
        for (Object so : shots) {
            si++;
            if (!(so instanceof Map<?, ?> sm)) {
                malformed.add("第 " + si + " 项不是对象（" + clip(String.valueOf(so)) + "）");
                continue;
            }
            Map<String, Object> shot = cast(sm);
            long id = Json.longOr(shot, "id", 0);
            if (id <= 0) {
                malformed.add("第 " + si + " 项 id 非法（id=" + shot.get("id") + "）——镜号是产物命名与台账对账的锚，不能缺");
                continue;
            }
            if (id < start) { skipped.add(id); continue; }
            if (!only.isEmpty() && !only.contains(id) && !only.contains(String.valueOf(id))) { skipped.add(id); continue; }

            // ②' 断电续传：产物已在位 ⇒ 跳过该镜（不重算）。判不出来就**不跳过**（fail-closed）
            if (skipExisting) {
                String exist = findExisting(scanDir, pbase, id, skipMinBytes);
                if (exist != null) {
                    skipped.add(id);
                    skippedExisting.add(Map.of("shot", id, "file", exist));
                    System.out.println("[h3native] 镜 " + id + " 产物已在位 → 跳过（断电续传）：" + exist);
                    continue;
                }
            }

            // ① 先看原始 visual 里出现了哪些 {key}（替换前判，最干净）
            String rawVisual = Json.strOr(shot, "visual", "");
            String visual = rawVisual;
            for (Map.Entry<String, Object> e : chars.entrySet()) {
                String ph = "{" + e.getKey() + "}";
                if (visual.contains(ph)) visual = visual.replace(ph, String.valueOf(e.getValue()));
            }
            String prompt = style.isEmpty() ? visual : style + "。" + visual;
            if (!styleLockText.isEmpty()) prompt = prompt + "，" + styleLockText;
            if (!vocabText.isEmpty()) prompt = prompt + "，" + vocabText;
            // ★ 台词注入（见循环外 injectLines 注释）：格式「台词（须逐字说出）：“…”“…”」。
            //   中文引号“…”避开模板 JSON 的 ASCII 双引号转义纠缠；多行台词依序拼接，
            //   音色分配仍由 H3 按画面自行决定（声音条件单说话人，audioRef 只锚一人）。
            if (injectLines) {
                List<Object> shotLines = Json.arrOr(shot, "lines");
                if (!shotLines.isEmpty()) {
                    StringBuilder withLines = new StringBuilder(prompt).append("。台词（须逐字说出）：");
                    for (Object l : shotLines) {
                        String line = String.valueOf(l).trim();
                        if (!line.isEmpty()) withLines.append('“').append(line).append('”');
                    }
                    prompt = withLines.toString();
                } else {
                    // ★ 无台词镜必须显式说"无对白"（2026-10-09 实锤）：H3 是音画联合生成，
                    //   prompt 没有台词约束时会即兴编对白。注意措辞只禁"对白"，不禁动作声——
                    //   憋笑/惊呼这类画面动作要求的发声是表演的一部分（verify15 镜 2 何五
                    //   憋笑镜的"含糊人声"实为分镜要求的憋笑声，属正常）。
                    prompt = prompt + "。本镜无台词：角色不说话，不要任何对白；随画面的动作声（如笑声、惊呼、喘息）正常保留";
                }
            }

            // ② 参考图：逐镜硬指定 > 出场角色（按 {key} 判）> 场景 > 兜底
            String shotKey = Json.strOr(shot, "shot_id", String.valueOf(id));
            String ref = str(refMap.get(shotKey));
            if (ref.isEmpty()) ref = str(refMap.get(String.valueOf(id)));
            if (ref.isEmpty()) {
                for (Map.Entry<String, Object> e : charRefMap.entrySet()) {
                    if (rawVisual.contains("{" + e.getKey() + "}")) {
                        ref = str(e.getValue());
                        break;
                    }
                }
            }
            if (ref.isEmpty()) {
                // 场景参考图：优先用 sceneId（S1/S13 这种场景库 ID），没有才退回场名
                String sid = Json.strOr(shot, "sceneId", "");
                ref = sid.isEmpty() ? "" : str(sceneRefMap.get(sid));
                if (ref.isEmpty()) ref = str(sceneRefMap.get(Json.strOr(shot, "scene", "")));
            }
            if (ref.isEmpty()) ref = defaultRef;

            // ③ 道具参考图：画面里出现该道具才挂第二张
            //    匹配面 = 原始 visual（替换前）+ 保护区文字 + 生成备注，避免只靠替换后的文本误判
            String propRef = "";
            String hay = rawVisual + " " + Json.strOr(shot, "shield", "") + " " + Json.strOr(shot, "note", "");
            if (propTplText != null) {
                for (Map.Entry<String, Object> e : propRefMap.entrySet()) {
                    String key = e.getKey();
                    boolean hit = propKeys.isEmpty() ? hay.contains(key) : propKeys.contains(key) && hay.contains(key);
                    if (hit) { propRef = str(e.getValue()); break; }
                }
            }
            // 第二路之上再挂第三路（ref_images 是 autogrow，实测 max=9，节点侧没有 2 张上限）
            String propRef2 = "";
            if (propTplText3 != null) {
                for (Map.Entry<String, Object> e : propRefMap2.entrySet()) {
                    String key = e.getKey();
                    boolean hit = propKeys.isEmpty() ? hay.contains(key) : propKeys.contains(key) && hay.contains(key);
                    if (hit) { propRef2 = str(e.getValue()); break; }
                }
            }

            // ③之二 音色参考：逐镜硬指定 > 兜底（audioRefDefault）
            String audioRef = str(audioRefMap.get(shotKey));
            if (audioRef.isEmpty()) audioRef = str(audioRefMap.get(String.valueOf(id)));
            if (audioRef.isEmpty()) audioRef = audioRefDefault;

            // ④ vars
            Map<String, Object> vars = new LinkedHashMap<>();
            vars.put("PROMPT", prompt);
            vars.put("SEED", seedBase * 100 + id);
            vars.put("REF_IMAGE", ref);
            // ★ 本轮**有意使用**的占位符（缺一即 FAIL，且点名是哪一个）：
            //   起因 2026-10-04 事故 —— propRef="我打算挂第二张"（varsApplied 少一项）
            //   与"模板里压根没有 $REF_IMAGE2 这个槽位"是两件事，台账里长得几乎一样。
            List<String> need = new ArrayList<>(List.of("PROMPT", "SEED", "REF_IMAGE", "PREFIX"));
            if (!propRef.isEmpty()) { vars.put("REF_IMAGE2", propRef); need.add("REF_IMAGE2"); }
            if (!propRef2.isEmpty()) { vars.put("REF_IMAGE3", propRef2); need.add("REF_IMAGE3"); }
            if (!audioRef.isEmpty()) { vars.put("REF_AUDIO", audioRef); need.add("REF_AUDIO"); }
            vars.put("WIDTH", W);
            vars.put("HEIGHT", H);
            vars.put("LENGTH", Json.longOr(shot, "frames", 124));
            vars.put("PREFIX", prefix + String.format("%02d", id));
            vars.putAll(extra);
            for (String rv : requireVars) if (!need.contains(rv)) need.add(rv);

            Map<String, Object> one = new LinkedHashMap<>();
            one.put("shot", id);
            one.put("ref", ref);
            if (!propRef.isEmpty()) one.put("propRef", propRef);
            if (!propRef2.isEmpty()) one.put("propRef2", propRef2);
            if (!audioRef.isEmpty()) one.put("audioRef", audioRef);
            // 模板按本轮实际挂几张选：3 张 → 三参考模板；2 张 → 双参考；1 张 → 单参考
            String useText = !propRef2.isEmpty() ? propTplText3
                    : (!propRef.isEmpty() ? propTplText : tplText);
            RunOpts opts = new RunOpts(timeout, poll, outputDir, need, mainProduct,
                    Json.longOr(args, "zombieSec", 0));
            String err = runOne(url, useText, t, vars, opts, one);
            if (err != null) {
                one.put("why", err);
                failed.add(one);
                System.out.println("[h3native] 镜 " + id + " 失败：" + err);
            } else {
                done.add(one);
                System.out.println("[h3native] 镜 " + id + " 完成 → " + one.get("files"));
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generated", done.size());
        out.put("failed", failed.size());
        out.put("skipped", skipped.size());
        if (!skippedExisting.isEmpty()) out.put("skippedExisting", skippedExisting);
        out.put("malformed", malformed.size());
        out.put("shotsTotal", shots.size());
        out.put("shots", done);
        if (!failed.isEmpty()) out.put("failures", failed);
        if (!malformed.isEmpty()) out.put("malformedItems", malformed);
        if (skipped.size() <= 40) out.put("skippedIds", skipped);
        // ★ 三态（+畸形）之和必须等于分镜总数：对不上说明有镜被某条 continue 悄悄吃掉
        int accounted = done.size() + failed.size() + skipped.size() + malformed.size();
        if (accounted != shots.size()) {
            out.put("why", "分镜账目不平：generated+failed+skipped+malformed = " + accounted
                    + " ≠ shots.size() = " + shots.size() + "（有镜被静默丢弃）");
            return Capability.ActionResult.fail(out);
        }
        if (!malformed.isEmpty()) {
            out.put("why", "分镜表里有 " + malformed.size() + " 个畸形镜（已列出）："
                    + "畸形镜会被静默丢出成片，既不出片也不报错 —— 必须先把分镜表修好再跑");
            return Capability.ActionResult.fail(out);
        }
        if (!failed.isEmpty()) {
            out.put("why", "批量出片有 " + failed.size() + " 镜失败（已成功 " + done.size() + " 镜）");
            return Capability.ActionResult.fail(out);
        }
        // ★ done 为空有两种完全不同的含义，必须分开：
        //   ① 镜都被 skipExisting 跳过了 ⇒ 全部已就位，**这是 PASS**（续跑跑完了）；
        //   ② 谁都没跑成、也没跳过 ⇒ 过滤过严或台账异常 ⇒ FAIL。
        //   不分开的后果：断电续传跑到最后一镜时会被判 FAIL，守护据此反复重跑（假红）。
        if (done.isEmpty() && skippedExisting.isEmpty()) {
            out.put("why", "没有任何镜被生成（start/only 过滤过严？）");
            return Capability.ActionResult.fail(out);
        }
        if (done.isEmpty()) {
            out.put("resumed", true);
            out.put("note", "本轮无新增出片：全部镜产物已在位（skipExisting 命中）——续传已跑完，不是没干活");
        }
        return Capability.ActionResult.pass(out);
    }

    /**
     * 找"该镜产物是否已存在"（skipExisting 用）。返回相对产物名；null = 没找到。
     *
     * ⚠ fail-closed：目录不存在 / 读不动 **一律返回 null**（= 不跳过、照常重算）。
     *   "扫不到" 与 "扫过、确实没有" 在此刻意合并成"不跳过"——因为代价只是多算一镜，
     *   反过来（判不出却当成已完成）会让缺镜静默留在成片里。
     */
    private static String findExisting(Path dir, String base, long id, long minBytes) {
        if (dir == null || base.isEmpty()) return null;
        String namePrefix = base + String.format("%02d", id);
        if (!Files.isDirectory(dir)) return null;
        try (java.util.stream.Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> {
                String n = p.getFileName().toString();
                if (!n.startsWith(namePrefix) || !n.endsWith(".mp4")) return false;
                if (n.contains("-audio")) return false;
                if (minBytes > 0) {
                    try { return Files.size(p) >= minBytes; } catch (Exception e) { return false; }
                }
                return true;
            }).map(p -> p.getFileName().toString()).findFirst().orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    // ── 单镜执行：模板替换 → POST /prompt → 轮询 /history → 收产物 ──────────
    /**
     * 单镜执行的观测/校验参数（都是"判据"参数，不参与模板替换）。
     *
     * @param outputDir     ComfyUI 的 output 目录（拼产物绝对路径用；空 = 未配置 → 拼不出就 FAIL）
     * @param requiredVars  本轮**有意使用**的占位符（模板里缺一个即 FAIL 并点名）
     * @param mainProduct   主产物标识（文件名 / 相对名）；空 = 用 PREFIX 前缀或第一个产物兜底
     */
    private record RunOpts(long timeout, long poll, String outputDir, List<String> requiredVars,
                           String mainProduct, long zombieSec) { }

    /** 成功返回 null；失败返回原因串。产物写进 out（prompt_id/varsApplied/files）。 */
    private static String runOne(String url, Path tplPath, Map<String, Object> vars,
                                 RunOpts opts, Map<String, Object> out) {
        String text;
        try {
            text = Files.readString(tplPath, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "模板读取失败: " + e;
        }
        return runOne(url, text, tplPath, vars, opts, out);
    }

    /**
     * 把字符串转义成「可安全放进 JSON 双引号里」的形式。
     *
     * ★ 2026-10-04 打样实锤的 bug：模板替换是**纯文本替换**，提示词直接塞进
     *   `"prompt": "$PROMPT"`，而中文文案里**经常出现 ASCII 直双引号**
     *   （如「情绪只从"手的动作"泄漏」）—— 引号不转义就把 JSON 截断，
     *   报 `JSON 期待 ',' 或 '}'`，**整镜失败**。这会打中生产：任何一镜的
     *   visual/note/角色描述里出现 " 或 \ 都会翻车。
     *   （本机 skill `win-env-pitfalls` 早写明「中文文案里嵌 ASCII 双引号会截断字符串」。）
     *
     * 只对 String 值调用；数字/布尔原样（转义对它们是恒等）。
     */
    static String jsonEsc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 32);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"'  -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.toString();
    }

    /** text 版：批量场景下模板正文只读一次，避免每镜重复 IO。 */
    private static String runOne(String url, String tplText, Path tplPath, Map<String, Object> vars,
                                 RunOpts opts, Map<String, Object> out) {
        long timeout = opts.timeout(), poll = opts.poll();
        // 变量替换（$KEY → 字符串值；纯文本替换，零正则）
        // ★ String 值必须 JSON 转义，否则提示词里的 " 会截断模板 JSON（见 jsonEsc 注释）
        // ★★ 必须**长键优先**：`$REF_IMAGE` 是 `$REF_IMAGE2` 的前缀，先替换短的会把长的
        //    打成 `ref_jiangzhu.png2`（不存在的文件）。2026-10-04 打样实锤：
        //    LoadImage 拿到坏文件名，而 ComfyUI **照样返回 success** ⇒ 剑参考图静默失效，
        //    台账里只表现为 varsApplied 少了 `$REF_IMAGE2`。属「命令成功但那件事没发生」。
        String text = tplText;
        List<String> applied = new ArrayList<>();
        List<String> keys = new ArrayList<>(vars.keySet());
        keys.sort((x, y) -> Integer.compare(y.length(), x.length()));
        for (String key : keys) {
            Object v = vars.get(key);
            String k = "$" + key;
            if (text.contains(k)) applied.add(k);
            text = text.replace(k, v instanceof String sv ? jsonEsc(sv) : String.valueOf(v));
        }
        // ★ 占位符交叉校验：本轮**有意使用**的 vars 必须在模板里真的存在。
        //   起因 2026-10-04：propRef="我打算挂第二张"（台账里 propRef=xxx）与
        //   "模板里压根没有 $REF_IMAGE2 这个槽位"这两件事，台账里长得几乎一样 ——
        //   唯一线索是 varsApplied 少一项，比前缀重叠那次更难发现。缺一即 FAIL 并点名。
        out.put("varsApplied", applied);
        out.put("varsRequired", opts.requiredVars());
        List<String> missingVars = new ArrayList<>();
        for (String rv : opts.requiredVars()) if (!applied.contains("$" + rv)) missingVars.add("$" + rv);
        if (!missingVars.isEmpty()) {
            return "模板缺少本轮有意使用的占位符 " + String.join(", ", missingVars)
                    + "（模板里没有这个槽位 ⇒ 该变量不会生效，PASS 会是假绿）。"
                    + "模板实际命中的占位符：" + applied;
        }
        Map<String, Object> workflow;
        try {
            workflow = Json.parseObj(text);
        } catch (Exception e) {
            return "替换后模板不是合法 JSON 对象: " + e;
        }
        if (workflow.isEmpty()) return "工作流模板为空";
        // ★★ autogrow 打包字典 → 展平成顶层点号键（多参考图的唯一可行接法）
        //   起因 2026-10-04 实锤：`MiniMaxH3ReferenceToVideo.ref_images` 是 COMFY_AUTOGROW_V3，
        //   而 ComfyUI `execution.py:178` 的 `is_link()` **只判顶层值** ⇒
        //   `"ref_images": {"ref_image_0": ["10",0], "ref_image_1": ["22",0]}` 里的链接
        //   **不会进入依赖遍历**：LoadImage 节点既不执行也不校验（打样时 node 22 指向不存在的
        //   文件，日志里没有任何校验失败，任务照跑 19 分 36 秒）。
        //   实测（用 ComfyUI 自己的 comfy_api/latest/_io.py 跑 get_finalized_class_inputs）：
        //     · 打包字典形式 ⇒ dynamic_paths={'ref_images': 'ref_images'} +
        //       默认值 EMPTY_DICT ⇒ 节点**收到的是空 dict**，一张参考图都没进去；
        //     · 展平成 `"ref_images.ref_image_0": ["10",0]` ⇒ 每个槽位都是顶层链接，
        //       is_link 判真、进依赖遍历、LoadImage 被真正执行与校验，
        //       调用前再由 build_nested_inputs 还原成 {"ref_images": {...}}。
        //   即：节点 schema 声明的合法输入名本来就是点号形式，打包字典是"看起来在工作"的写法。
        List<String> flattened = new ArrayList<>();
        try {
            flattenAutogrow(workflow, flattened);
        } catch (RuntimeException e) {
            return "autogrow 输入展平失败：" + e.getMessage();
        }
        if (!flattened.isEmpty()) {
            out.put("autogrowFlattened", flattened);
            System.out.println("[h3native] autogrow 槽位已展平为顶层链接（否则字典里的链路不会被遍历）: " + flattened);
        }
        // ISS-4：模板里的 `_` 前缀元数据键若混进 /prompt，ComfyUI validate_prompt 会 500 且不指向真因
        List<String> meta = new ArrayList<>();
        for (String k : new ArrayList<>(workflow.keySet())) {
            if (k.startsWith("_")) { meta.add(k); workflow.remove(k); }
        }
        for (Map.Entry<String, Object> e : workflow.entrySet()) {
            if (!(e.getValue() instanceof Map)) {
                return "模板节点 \"" + e.getKey() + "\" 不是对象（缺 class_type/inputs 结构）";
            }
        }
        if (!meta.isEmpty()) System.out.println("[h3native] 模板元数据键已剥离（不进 /prompt）: " + meta);

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        try {
            // ★ 记提交时刻：用它当"产物是否真的更新过"的参照物（见下方旧产物守卫）
            final long tSubmit = System.currentTimeMillis();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("prompt", workflow);
            body.put("client_id", "prodline");
            // ★ 2026-10-04：只设了 connectTimeout(15s) —— 连接建好后服务端卡住，
            //   client.send 会一直阻塞，timeoutSec 完全不起作用（它只在下面的轮询条件里计时）。
            //   同项目 V41PipelinePlugin:49、VoicePlugin:204 都设了请求级 .timeout(...)。
            //   超时按"重试 N 次再 FAIL"处理。
            HttpResponse<String> r1 = null;
            String lastSendErr = null;
            for (int attempt = 1; attempt <= 3 && r1 == null; attempt++) {
                try {
                    r1 = client.send(
                            HttpRequest.newBuilder(URI.create(url + "/prompt"))
                                    .timeout(HTTP_TIMEOUT)
                                    .header("Content-Type", "application/json")
                                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                } catch (Exception ex) {
                    lastSendErr = String.valueOf(ex);
                    Thread.sleep(1000L * attempt);
                }
            }
            if (r1 == null) return "ComfyUI /prompt 请求失败（重试 3 次，每次 " + HTTP_TIMEOUT.toSeconds()
                    + "s 超时）：" + lastSendErr;
            if (r1.statusCode() != 200) {
                return "ComfyUI /prompt 返回 " + r1.statusCode() + ": " + clip(r1.body());
            }
            String pid = String.valueOf(Json.parseObj(r1.body()).get("prompt_id"));
            if (pid == null || pid.isEmpty() || "null".equals(pid)) {
                return "ComfyUI 未返回 prompt_id: " + clip(r1.body());
            }
            long t0 = System.currentTimeMillis();
            Map<String, Object> entry = null;
            // ★ 2026-10-04：旧写法 `statusCode != 200 continue` 一律当"还没好"——
            //   ComfyUI 重启后该 prompt_id 会一直 404，于是死等到 timeout，
            //   最后只报"超时未完成"，真实原因一个字节没留。现在：404 立即 FAIL，
            //   其它非 200 / 请求失败连续 N 次即 FAIL，并把状态码与 body 摘要记进 why。
            int badStreak = 0;
            String lastBad = "";
            long firstPendingTs = 0; // A2 僵尸检测：pid 首次进入 pending（卡等）的时刻
            while (System.currentTimeMillis() - t0 < timeout * 1000) {
                Thread.sleep(poll * 1000);
                // ★ A2（阶段 0）：单镜僵尸检测（opt-in，zombieSec>0 才启用，默认 0=关闭）。
                //   卡在队列 pending 长时间不执行（前序镜卡死占 GPU / ComfyUI 队列堵塞）⇒
                //   不再死等 timeoutSec，快速失败并点名 prompt_id，便于守护/人工介入。
                //   巡检粒度 = 轮询间隔 poll（默认 20s，细于规划的 60s），更安全。
                if (opts.zombieSec() > 0) {
                    String qs = queueState(url, pid);
                    if ("pending".equals(qs)) {
                        if (firstPendingTs == 0) firstPendingTs = System.currentTimeMillis();
                        if (System.currentTimeMillis() - firstPendingTs > opts.zombieSec() * 1000) {
                            return "单镜僵尸检测：prompt_id=" + pid + " 已卡在队列等待执行超过 "
                                    + opts.zombieSec() + "s（疑似前序镜卡死占住 GPU 或 ComfyUI 队列堵塞），"
                                    + "不再死等 timeoutSec；请排查 ComfyUI 队列与前序卡死任务。";
                        }
                    } else {
                        firstPendingTs = 0; // 进入执行 / 离开队列 ⇒ 不算"卡等"，重置计时
                    }
                }
                HttpResponse<String> r2;
                try {
                    r2 = client.send(
                            HttpRequest.newBuilder(URI.create(url + "/history/" + pid))
                                    .timeout(HTTP_TIMEOUT).GET().build(),
                            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                } catch (Exception ex) {
                    if (++badStreak >= 3) {
                        return "轮询 /history 连续 " + badStreak + " 次请求失败（最后一次：" + ex
                                + "）→ 不当作'还没好'继续死等；prompt_id=" + pid;
                    }
                    continue;
                }
                if (r2.statusCode() != 200) {
                    lastBad = r2.statusCode() + " " + clip(r2.body());
                    if (r2.statusCode() == 404) {
                        return "ComfyUI /history/" + pid + " 返回 404 —— 该任务已不在历史里"
                                + "（服务重启过 / 队列被清 / prompt_id 失效），不是'还没好'：" + lastBad;
                    }
                    if (++badStreak >= 3) {
                        return "轮询 /history 连续 " + badStreak + " 次非 200（最后一次 " + lastBad
                                + "）→ 真实原因不明，不当作'还没好'继续死等；prompt_id=" + pid;
                    }
                    continue;
                }
                badStreak = 0;
                Map<String, Object> h;
                try {
                    h = Json.parseObj(r2.body());
                } catch (Exception ex) {
                    lastBad = "body 不是 JSON: " + clip(r2.body());
                    continue;
                }
                if (!(h.get(pid) instanceof Map)) continue;
                Map<String, Object> e = cast((Map<?, ?>) h.get(pid));
                Map<String, Object> st = e.get("status") instanceof Map<?, ?> m ? cast(m) : Map.of();
                boolean completed = Boolean.TRUE.equals(st.get("completed"));
                String str = String.valueOf(st.getOrDefault("status_str", ""));
                if (completed || "error".equals(str)) { entry = e; break; }
            }
            if (entry == null) {
                return "超时（" + timeout + "s，绝对上限兜底）未完成：prompt_id=" + pid
                        + (lastBad.isEmpty() ? "" : "；轮询最后一次异常响应=" + lastBad);
            }
            Map<String, Object> st = entry.get("status") instanceof Map<?, ?> m ? cast(m) : Map.of();
            String str = String.valueOf(st.getOrDefault("status_str", ""));
            if (!Boolean.TRUE.equals(st.get("completed")) || "error".equals(str)) {
                return "ComfyUI 执行失败（status=" + str + "）prompt_id=" + pid;
            }
            List<String> files = new ArrayList<>();
            List<String> fullPaths = new ArrayList<>();
            List<String> unresolved = new ArrayList<>();  // 拼不出绝对路径的产物
            if (entry.get("outputs") instanceof Map<?, ?> outs) {
                for (Object ov : outs.values()) {
                    if (!(ov instanceof Map)) continue;
                    Map<?, ?> o = (Map<?, ?>) ov;
                    for (String key : new String[]{"gifs", "images", "video", "audio"}) {
                        if (!(o.get(key) instanceof List)) continue;
                        for (Object fv : (List<?>) o.get(key)) {
                            if (fv instanceof Map) {
                                Map<?, ?> fm = (Map<?, ?>) fv;
                                Object fn = fm.get("filename");
                                Object sub = fm.get("subfolder");
                                if (fn == null) continue;
                                String rel = (sub == null || String.valueOf(sub).isEmpty())
                                        ? String.valueOf(fn) : sub + "/" + fn;
                                Object fp = fm.get("fullpath");
                                String abs = (fp != null && !String.valueOf(fp).isEmpty())
                                        ? String.valueOf(fp) : joinOutput(opts.outputDir(), sub, fn);
                                files.add(rel);
                                if (abs != null) fullPaths.add(abs);
                                else unresolved.add(rel);
                            }
                        }
                    }
                }
            }
            out.put("prompt_id", pid);
            out.put("files", files);
            // ★ 权威产物绝对路径：下游别再用"配置的输出目录 + 相对名"拼了 ——
            //   项目已实测过配置写 output/h3native、ComfyUI 实际写 output/ 的不一致。
            //   fullPaths 与 files 同序、一一对应；拼不出的相对名进 unresolvedFiles。
            out.put("fullPaths", fullPaths);
            if (!unresolved.isEmpty()) out.put("unresolvedFiles", unresolved);
            out.put("elapsedSec", (System.currentTimeMillis() - tSubmit) / 1000.0);
            if (files.isEmpty()) return "执行成功但未收集到产物文件";

            // ★★ 旧产物守卫（2026-10-04 打样实锤的假绿）
            //   输入没变时 ComfyUI 会**整个走缓存**：0.0 秒完成、产物不重写，但 status 仍是 success。
            //   实测：`640efaf7 提交=15:08:50 止=15:08:50 用时=0.0s`，而文件 mtime 还是上一轮的 15:07:42
            //   ⇒ 台账记 PASS，实际什么都没生成。属「命令成功但那件事没发生」。
            //   判据：产物 mtime 比**本次提交时刻**还旧 ⇒ 它不可能是这次算出来的。
            //
            //   ★ 旧实现有两道门都能绕，现已堵上：
            //     ① `if (!fullPaths.isEmpty())` —— 服务端不回 fullpath 就整段跳过
            //        （核心 SaveVideo/SaveWEBM 的 ui 就没有 fullpath，只有 VHS_VideoCombine 有）；
            //     ② `catch (Exception ignore)` —— 所有路径都读不到时 newest 仍是 Long.MIN_VALUE，
            //        同样静默放过。现在：拼不出绝对路径 → FAIL 并要求补配置；主产物读不到 mtime → FAIL。
            //   ★ 只对**主产物**取 mtime（旧实现对所有产物取 max：模板一加第二个 save 节点，
            //     陈旧的主产物就会被别的新文件掩盖，守卫失效）。
            if (!unresolved.isEmpty()) {
                return "有产物给不出绝对路径（ComfyUI 未回 fullpath，且没配 outputDir/comfyuiOutputDir）："
                        + String.join(", ", unresolved)
                        + " —— 拼不出路径就没法核对'产物是否真的重算过'，PASS 可能是缓存假绿。"
                        + "对策：给 h3native 传 outputDir=<ComfyUI 的 output 目录绝对路径>（profile 的 paths 里加一个键即可）。";
            }
            int mainIdx = pickMainProduct(files, vars, opts.mainProduct());
            if (mainIdx < 0) {
                return "mainProduct 指定的产物不在本次产物里：" + opts.mainProduct()
                        + "（实际产物：" + String.join(", ", files) + "）";
            }
            String mainRel = files.get(mainIdx);
            String mainAbs = fullPaths.get(mainIdx);
            out.put("mainProduct", mainRel);
            out.put("mainProductPath", mainAbs);
            long mt;
            try {
                mt = Files.getLastModifiedTime(Path.of(mainAbs)).toMillis();
            } catch (Exception e) {
                return "主产物读不到 mtime：" + mainAbs + "（" + e
                        + "）—— 路径对不上或产物没落盘；不许静默放过，PASS 会是假绿。"
                        + "对策：核对 outputDir 是否就是 ComfyUI 的 output 目录。";
            }
            out.put("mainProductMtime", mt);
            if (mt < tSubmit - 2000) {
                return "主产物未更新（疑似 ComfyUI 缓存命中，未重算）：" + mainRel
                        + "（mtime=" + mt + " 早于本次提交 " + tSubmit + "）"
                        + " —— PASS 会是假绿。对策：换 seed（extraVars.SEED）或让输入真正变化后重跑。";
            }
            return null;
        } catch (Exception e) {
            return "h3native 执行异常: " + e;
        }
    }

    /**
     * 供同包其它后端适配器（SD 文生图等）复用本插件已验证的单镜执行内核（阶段 0 延伸 · ImageBackend）。
     *
     * <p>直接复用 {@link #runOne} 的全部健壮性：JSON 转义、autogrow 展平、旧产物 mtime 守卫、
     * 单镜僵尸检测、/history 轮询与产物收集（images/video）。SDXL 的 SaveImage 产物走
     * "images" 收集分支，无 fullpath 时由 outputDir 拼绝对路径，与 H3 的 VHS 分支互补。
     *
     * @return runOne 的 out（含 prompt_id / files / fullPaths / mainProductPath / mainProductMtime）
     * @throws IllegalStateException 执行失败时抛出，原因串与 runOne 一致（便于后端适配器直接 fail）
     */
    static Map<String, Object> runWorkflow(String url, String tplText, Path tplPath,
                                           Map<String, Object> vars, long timeout, long poll,
                                           String outputDir, List<String> requiredVars,
                                           String mainProduct, long zombieSec) throws Exception {
        RunOpts opts = new RunOpts(timeout, poll, outputDir, requiredVars, mainProduct, zombieSec);
        Map<String, Object> out = new LinkedHashMap<>();
        String err = runOne(url, tplText, tplPath, vars, opts, out);
        if (err != null) throw new IllegalStateException(err);
        return out;
    }

    /** 请求级超时（连接建好之后也要有上限，否则服务端卡住会一直阻塞）。 */
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(30);

    /** 用 ComfyUI 的 output 目录 + subfolder + filename 自己拼绝对路径（不依赖可选的 fullpath 字段）。 */
    private static String joinOutput(String outputDir, Object sub, Object fn) {
        if (outputDir == null || outputDir.isEmpty() || fn == null) return null;
        Path p = Path.of(outputDir);
        if (sub != null && !String.valueOf(sub).isEmpty()) p = p.resolve(String.valueOf(sub));
        return p.resolve(String.valueOf(fn)).toString();
    }

    /**
     * A2（阶段 0）：查询 ComfyUI /queue，判断某 prompt_id 当前状态：running / pending / gone。
     * 用于单镜僵尸检测 —— 卡在 pending 长时间不执行 ⇒ 快速失败（不再死等 timeoutSec）。
     *
     * <p>fail-closed：任何异常 / 非 200 / 解析失败一律返回 "gone"，交给原有 /history + 404 逻辑裁决，
     * 绝不在僵尸检测这条支路上"假绿"放行。
     */
    private static String queueState(String url, String pid) {
        try {
            HttpClient c = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
            HttpResponse<String> r = c.send(
                    HttpRequest.newBuilder(URI.create(url + "/queue"))
                            .timeout(HTTP_TIMEOUT).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r.statusCode() != 200) return "gone";
            Map<String, Object> q = Json.parseObj(r.body());
            for (String bucket : new String[]{"queue_running", "queue_pending"}) {
                Object arr = q.get(bucket);
                if (!(arr instanceof List)) continue;
                for (Object item : (List<?>) arr) {
                    String id = queueItemId(item);
                    if (pid.equals(id)) return bucket.equals("queue_running") ? "running" : "pending";
                }
            }
            return "gone";
        } catch (Exception e) {
            return "gone";
        }
    }

    /** 从 /queue 列表项里取出 prompt_id（项形如 [[prompt_id, index], extra]）。 */
    private static String queueItemId(Object item) {
        if (item instanceof List<?> l && !l.isEmpty()) {
            Object first = l.get(0);
            if (first instanceof List<?> l2 && !l2.isEmpty()) return String.valueOf(l2.get(0));
            return String.valueOf(first);
        }
        return String.valueOf(item);
    }

    /**
     * 挑出**主产物**（只对它取 mtime）。
     * 优先级：mainProduct 显式指定 → 文件名前缀等于 PREFIX 的 basename（VHS 的 filename_prefix）
     * → 第一个产物。返回下标；-1 = 显式指定的产物不在列表里（调用方按 FAIL 处理）。
     */
    private static int pickMainProduct(List<String> files, Map<String, Object> vars, String mainProduct) {
        if (mainProduct != null && !mainProduct.isEmpty()) {
            for (int i = 0; i < files.size(); i++) {
                String f = files.get(i);
                if (f.equals(mainProduct) || f.endsWith("/" + mainProduct)
                        || f.substring(f.lastIndexOf('/') + 1).equals(mainProduct)) return i;
            }
            return -1;
        }
        Object pv = vars.get("PREFIX");
        if (pv instanceof String ps && !ps.isEmpty()) {
            String base = ps.substring(ps.lastIndexOf('/') + 1);
            for (int i = 0; i < files.size(); i++) {
                String name = files.get(i);
                if (name.substring(name.lastIndexOf('/') + 1).startsWith(base)) return i;
            }
        }
        return 0;
    }

    /**
     * 把 autogrow 的「打包字典」展平成顶层点号键（ComfyUI 唯一能被依赖遍历看见的形式）。
     *
     * <p>只动**形状明确**的字典：非空，且每个值要么是 null、要么是 {@code ["<节点id>", <下标>]}
     * 这种链接元组（这正是 autogrow 打包后的样子）。形状不符的字典一概不动——
     * 免得把别家节点的普通字典参数也改了。
     *
     * @param flattened 出参：被展平的键（供台账留痕，证明"接法真的被改了"）
     */
    static void flattenAutogrow(Map<String, Object> workflow, List<String> flattened) {
        for (Map.Entry<String, Object> node : workflow.entrySet()) {
            if (!(node.getValue() instanceof Map<?, ?> nm)) continue;
            Object insObj = nm.get("inputs");
            if (!(insObj instanceof Map<?, ?> rawIns)) continue;
            Map<String, Object> ins = cast(rawIns);
            for (String name : new ArrayList<>(ins.keySet())) {
                Object v = ins.get(name);
                if (!(v instanceof Map<?, ?> dict) || dict.isEmpty()) continue;
                boolean looksAutogrow = true;
                for (Object dv : dict.values()) {
                    if (dv == null) continue;
                    if (!(dv instanceof List<?> l) || l.size() != 2
                            || !(l.get(0) instanceof String) || !(l.get(1) instanceof Number)) {
                        looksAutogrow = false;
                        break;
                    }
                }
                if (!looksAutogrow) continue;
                ins.remove(name);
                for (Map.Entry<?, ?> e : dict.entrySet()) {
                    String flat = name + "." + e.getKey();
                    if (ins.containsKey(flat)) {
                        throw new IllegalArgumentException("展平后与已有输入重名：" + flat + "（节点 " + node.getKey() + "）");
                    }
                    ins.put(flat, e.getValue());
                    flattened.add(flat);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> m) { return (Map<String, Object>) m; }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    private static String clip(String s) {
        return s == null ? "" : (s.length() > 300 ? s.substring(0, 300) + "…" : s);
    }

    /**
     * A3（阶段 0）：读取防漂移锁文件（style_lock_zh.txt），返回待注入正向 prompt 的护栏串。
     * 规则：跳过空行与 `#` 注释行，其余非空行以 "，" 拼接。path 为空或读不到 ⇒ 返回空（不注入、不报错）。
     * fail-soft：知识文件缺失不影响出片，只是少一道护栏。
     */
    private static String loadStyleLock(String path) {
        if (path == null || path.isEmpty()) return "";
        Path p = Path.of(path);
        if (!Files.isRegularFile(p)) return "";
        try {
            StringBuilder b = new StringBuilder();
            for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) continue;
                if (b.length() > 0) b.append("，");
                b.append(t);
            }
            return b.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * A3（阶段 0）：读取中文电影词汇库（cinema_vocab_zh.txt），按逗号分隔的类别名抽取术语注入。
     * 文件格式：`# 类别` 标题行 + `术语|说明` 条目行；只抽 cats 指定类别下的"术语"部分。
     * cats 为空 ⇒ 不抽任何类别（返回空）；path 读不到 ⇒ 返回空（fail-soft）。
     */
    private static String loadVocab(String path, String cats) {
        if (path == null || path.isEmpty() || cats == null || cats.isEmpty()) return "";
        Path p = Path.of(path);
        if (!Files.isRegularFile(p)) return "";
        java.util.LinkedHashSet<String> want = new java.util.LinkedHashSet<>();
        for (String c : cats.split("[,，]")) {
            String t = c.trim();
            if (!t.isEmpty()) want.add(t);
        }
        if (want.isEmpty()) return "";
        try {
            StringBuilder b = new StringBuilder();
            String cur = null;
            for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (t.startsWith("#")) { cur = t.substring(1).trim(); continue; }
                if (t.isEmpty()) continue;
                if (cur == null || !want.contains(cur)) continue;
                int bar = t.indexOf('|');
                String term = (bar >= 0 ? t.substring(0, bar) : t).trim();
                if (term.isEmpty()) continue;
                if (b.length() > 0) b.append("，");
                b.append(term);
            }
            return b.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
