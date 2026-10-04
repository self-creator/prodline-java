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
 * 口型（LatentSync）能力插件。
 *
 * <p>设计要点（2026-10-04；起因：成片出现"每个角色口型与语音对不上"）：
 * <ol>
 *   <li><b>口型是重绘，不是对轴</b>：素材里人物何时张嘴由生成时决定，挪动配音位置
 *       只能让"声音落在对的角色画面里"，嘴要真对上必须按音频重画嘴部区域。
 *   <li><b>plan 从时间轴取数</b>：驱动音频由 {@code timeline.json}（实测人声）切出，
 *       与字幕/音轨同源，避免第二套估算时间轴。
 *   <li><b>只驱动画面里最大的一张脸</b>：双人同框镜头一次只能救一个角色，
 *       plan 会在清单里标注 {@code multiFace} 提示，由编排决定是否拆镜。
 * </ol>
 *
 * <p><b>配置外置原则</b>：本插件不含任何角色名/口音/方言/项目命名约定——
 * 镜号、视频路径模板、镜→句映射一律由项目侧 profile 提供，系统只做占位符替换与通用处理。
 */
public final class LipsyncPlugin implements Capability {

    @Override public String name() { return "lipsync"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("lipsync.plan", LipsyncPlugin::plan);
        ctx.registerAction("lipsync.shot", LipsyncPlugin::shot);
        ctx.registerAction("lipsync.batch", LipsyncPlugin::batch);
        ctx.registerAction("lipsync.merge", LipsyncPlugin::merge);
    }

    // ── lipsync.plan：按「镜→句」映射从时间轴切出每镜驱动音频，产出口型清单 ──────
    // args: { timeline, lineAudioDir, outDir, listOut, shotMap:{镜:[句...]},
    //         videoPattern?, leadSec?, gapSec?, ffmpeg? }
    public static Capability.ActionResult plan(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String tlPath = Json.strOr(args, "timeline", null);
        String audioDir = Json.strOr(args, "lineAudioDir", null);
        if (tlPath == null || !Files.isRegularFile(Path.of(tlPath))) {
            d.put("why", "缺少 timeline（口型驱动音频必须与音轨同源，不能另算一套时间）");
            return Capability.ActionResult.fail(d);
        }
        if (audioDir == null || !Files.isDirectory(Path.of(audioDir))) {
            d.put("why", "缺少 lineAudioDir（句音频目录）");
            return Capability.ActionResult.fail(d);
        }
        String outDirS = Json.strOr(args, "outDir", null);
        String listOutS = Json.strOr(args, "listOut", null);
        if (outDirS == null || listOutS == null) {
            d.put("why", "缺少 outDir / listOut（驱动音频与清单的输出位置）");
            return Capability.ActionResult.fail(d);
        }
        // Json.obj 缺字段会抛（fail-fast），这里要的是"缺了就 FAIL"而非崩，故先做存在性检查
        Object rawShotMap = args.get("shotMap");
        if (!(rawShotMap instanceof Map<?, ?>)) {
            d.put("why", "缺少 shotMap（镜→句映射，形如 {\"2\":[1],\"4\":[3,4]}）——由项目侧提供");
            return Capability.ActionResult.fail(d);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> shotMap = (Map<String, Object>) rawShotMap;
        if (shotMap.isEmpty()) {
            d.put("why", "shotMap 为空（镜→句映射由项目侧提供，系统不替项目猜）");
            return Capability.ActionResult.fail(d);
        }

        String ffmpeg = Json.strOr(args, "ffmpeg", "ffmpeg");
        double leadSec = VoicePlugin.num(args.get("leadSec"), 0.30);
        double gapSec = VoicePlugin.num(args.get("gapSec"), 0.35);
        String videoPattern = Json.strOr(args, "videoPattern", null);

        try {
            // 时间轴两种形态都收：{"lines":[...]} 或裸 [...]
            Object rootDoc = Json.parse(Files.readString(Path.of(tlPath), StandardCharsets.UTF_8));
            List<Object> tlLines;
            if (rootDoc instanceof List<?> l) {
                tlLines = new ArrayList<Object>(l);
            } else {
                @SuppressWarnings("unchecked")
                Map<String, Object> tlObj = (Map<String, Object>) rootDoc;
                tlLines = Json.arrOr(tlObj, "lines");
            }
            Map<Integer, Map<String, Object>> byIndex = new LinkedHashMap<>();
            for (Object o : tlLines) {
                if (o instanceof Map<?, ?> mm) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> line = (Map<String, Object>) mm;
                    byIndex.put((int) VoicePlugin.num(line.get("index"), -1), line);
                }
            }
            Path outDir = Path.of(outDirS);
            Files.createDirectories(outDir);

            List<Object> shots = new ArrayList<>();
            List<Integer> ids = new ArrayList<>();
            for (String k : shotMap.keySet()) ids.add(Integer.parseInt(k.trim()));
            ids.sort(null);

            for (int sid : ids) {
                Object raw = shotMap.get(String.valueOf(sid));
                List<Object> idxs = raw instanceof List<?> l ? new ArrayList<Object>(l) : new ArrayList<>();
                if (idxs.isEmpty()) continue;
                List<Path> ins = new ArrayList<>();
                for (Object o : idxs) {
                    int i = (int) VoicePlugin.num(o, -1);
                    Map<String, Object> line = byIndex.get(i);
                    if (line == null) {
                        d.put("why", "镜 " + sid + " 引用了第 " + i + " 句，但时间轴里没有这一句");
                        return Capability.ActionResult.fail(d);
                    }
                    // 优先用时间轴自带的 file 字段（免疫命名规则变化），没有才按 line_NN.wav 回退
                    Path w = null;
                    Object f = line.get("file");
                    if (f != null && !String.valueOf(f).isEmpty()) w = Path.of(String.valueOf(f));
                    if (w == null || !Files.isRegularFile(w)) w = Path.of(audioDir, String.format("line_%02d.wav", i));
                    if (!Files.isRegularFile(w)) w = Path.of(audioDir, "line_" + i + ".wav");
                    if (!Files.isRegularFile(w)) {
                        d.put("why", "镜 " + sid + " 第 " + i + " 句音频不存在：" + w);
                        return Capability.ActionResult.fail(d);
                    }
                    ins.add(w);
                }
                Path audio = outDir.resolve(String.format("s%02d.wav", sid));
                Proc.Out o = buildShotAudio(ffmpeg, ins, gapSec, audio);
                if (o.code() != 0) {
                    d.put("why", "镜 " + sid + " 驱动音频拼接失败（exit " + o.code() + "）");
                    d.put("stderrTail", o.errTail(8));
                    return Capability.ActionResult.fail(d);
                }
                double dur = Proc.durationSec(ffmpeg, audio);
                // ★ 2026-10-04：旧写法把"读不到(-1)"和"真空音频(0)"并成一句 warn 塞进 warns，
                //   动作仍 PASS、该镜仍进清单交给 batch ⇒ 喂一条没内容的驱动音频 = 白跑一轮 GPU。
                //   现在：两者分开报，且一律 FAIL（时长是口型对齐的唯一依据，测不出就不许往下走）。
                if (dur < 0) {
                    d.put("why", "镜 " + sid + " 驱动音频时长**测不出**（ffmpeg 读不到 Duration，返回 -1）：" + audio
                            + " —— 时长是口型对齐的唯一依据，测不出不许放行（检查 ffmpeg 是否可用/文件是否损坏）");
                    d.put("stderrTail", o.errTail(8));
                    return Capability.ActionResult.fail(d);
                }
                if (dur <= 0.01) {
                    d.put("why", "镜 " + sid + " 驱动音频时长为 " + VoicePlugin.r2(dur)
                            + "s（**空音频**）：" + audio + " —— 喂空音频只会白跑一轮 GPU，先修配音");
                    return Capability.ActionResult.fail(d);
                }
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("shot", sid);
                one.put("audio", audio.toString());
                one.put("audioSec", VoicePlugin.r2(dur));
                one.put("leadSec", VoicePlugin.r2(leadSec));
                one.put("lineIndexes", idxs);
                if (idxs.size() > 1) one.put("multiLine", true);
                if (videoPattern != null && !videoPattern.isEmpty()) {
                    one.put("video", videoPattern.replace("{shot}", String.format("%02d", sid))
                            .replace("{shotInt}", String.valueOf(sid)));
                }
                shots.add(one);
            }

            // 顶层必须是数组：下游 lipsync_batch.py 直接 for item in lst
            Files.writeString(Path.of(listOutS), Json.write(shots), StandardCharsets.UTF_8);

            d.put("shotCount", shots.size());
            d.put("listOut", listOutS);
            d.put("leadSec", VoicePlugin.r2(leadSec));
            return Capability.ActionResult.pass(d);
        } catch (IOException e) {
            d.put("why", "plan IO 失败：" + e.getMessage());
            return Capability.ActionResult.fail(d);
        }
    }

    /** 把一镜的多句音频按 gapSec 间隔拼成一条驱动音频（统一 16k 单声道，LatentSync 侧要求）。 */
    static Proc.Out buildShotAudio(String ffmpeg, List<Path> ins, double gapSec, Path out) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpeg);
        cmd.add("-y");
        cmd.add("-hide_banner");
        for (Path p : ins) {
            cmd.add("-i");
            cmd.add(p.toString());
        }
        cmd.add("-f");
        cmd.add("lavfi");
        cmd.add("-i");
        cmd.add("anullsrc=r=16000:cl=mono");
        StringBuilder fc = new StringBuilder();
        int gapIdx = ins.size();
        // ★ 2026-10-04：旧写法只建**一个** [g] 标签、多句时把它重复写进 concat 输入序列 ——
        //   ffmpeg 不允许一个输出标签接多个输入，实测 3 句即报
        //   `Stream specifier 'g' ... matches no streams` / exit -22 且无产物（2 句侥幸能过）。
        //   现在每个 gap 段建**独立标签** [g0][g1]…，实测 n=5 正常出片。
        for (int i = 0; ins.size() > 1 && i < ins.size() - 1; i++) {
            fc.append("[").append(gapIdx).append(":a]atrim=0:").append(fmt(gapSec))
              .append("[g").append(i).append("];");
        }
        for (int i = 0; i < ins.size(); i++) {
            fc.append("[").append(i).append(":a]aresample=16000,aformat=channel_layouts=mono[s").append(i).append("];");
        }
        for (int i = 0; i < ins.size(); i++) {
            fc.append("[s").append(i).append("]");
            if (i < ins.size() - 1) fc.append("[g").append(i).append("]");
        }
        fc.append("concat=n=").append(ins.size() * 2 - 1).append(":v=0:a=1[out]");
        cmd.add("-filter_complex");
        cmd.add(fc.toString());
        cmd.add("-map");
        cmd.add("[out]");
        cmd.add("-ar");
        cmd.add("16000");
        cmd.add("-ac");
        cmd.add("1");
        cmd.add(out.toString());
        return Proc.run(cmd, null, null, 300);
    }

    static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.3f", v);
    }

    // ── lipsync.shot：给单个镜头上口型（调既有的 lipsync_shot.py）────────────────
    // args: { video, audio, out, python, pluginsDir, projectRoot?, model?(1.6),
    //         steps?(20), guidanceScale?(1.5), deepcache?(true), fpsOut?(0),
    //         leadSec?(0), padAudio?(true), trimToVideo?(true), seed?(1247), timeoutSec? }
    public static Capability.ActionResult shot(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String video = Json.strOr(args, "video", null);
        String audio = Json.strOr(args, "audio", null);
        String out = Json.strOr(args, "out", null);
        if (video == null || audio == null || out == null) {
            d.put("why", "lipsync.shot 需要 video / audio / out 三个参数");
            return Capability.ActionResult.fail(d);
        }
        if (!Files.isRegularFile(Path.of(video))) {
            d.put("why", "找不到镜头视频：" + video);
            return Capability.ActionResult.fail(d);
        }
        if (!Files.isRegularFile(Path.of(audio))) {
            d.put("why", "找不到驱动音频：" + audio + "（先跑 lipsync.plan 生成）");
            return Capability.ActionResult.fail(d);
        }
        String pluginsDir = Json.strOr(args, "pluginsDir", null);
        if (pluginsDir == null) {
            d.put("why", "缺少 pluginsDir（能力仓库 plugins/lipsync 目录）");
            return Capability.ActionResult.fail(d);
        }
        List<String> cmd = shotCommand(args);
        Path cwd = Path.of(pluginsDir);
        Map<String, String> env = new LinkedHashMap<>();
        String projectRoot = Json.strOr(args, "projectRoot", null);
        if (projectRoot != null && !projectRoot.isEmpty()) env.put("PRODLINE_PROJECT", projectRoot);
        // ★ 2026-10-04：中文 Windows 下脚本 print 非 GBK 字符会 UnicodeEncodeError（输出乱码/脚本自己挂）
        env.put("PYTHONUTF8", "1");
        env.put("PYTHONIOENCODING", "utf-8");
        // 停滞判据：口型单镜 5~10 分钟是常态，绝对超时不该是唯一的失败信号（见 Proc.StallWatch）
        Proc.StallWatch watch = stallWatch(Json.longOr(args, "stallSec", 1800), "lipsync.shot " + out,
                Path.of(out).getParent(), Path.of(out));
        Proc.Out o = Proc.run(cmd, cwd, env, Json.longOr(args, "timeoutSec", 3600), watch);
        d.put("cmd", cmd.toString());
        d.put("exit", o.code());
        d.put("stallSec", Json.longOr(args, "stallSec", 1800));
        d.put("stderrTail", o.errTail(12));
        d.put("stdoutTail", o.outTail(15));
        if (o.code() != 0) {
            d.put("why", "口型失败（exit " + o.code() + "）；若报 Face not detected，" +
                    "说明该镜是远景/侧脸/小脸，LatentSync 驱动不了，应跳过或改用别的方案");
            return Capability.ActionResult.fail(d);
        }
        if (!Files.isRegularFile(Path.of(out))) {
            d.put("why", "脚本返回 0 但没有产出文件：" + out);
            return Capability.ActionResult.fail(d);
        }
        d.put("out", out);
        return Capability.ActionResult.pass(d);
    }

    /** 构造 lipsync_shot.py 命令行（独立出来便于自检校验参数透传，不必真跑推理）。 */
    public static List<String> shotCommand(Map<String, Object> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(Json.str(args, "python"));
        cmd.add(Path.of(Json.str(args, "pluginsDir"), "lipsync_shot.py").toString());
        cmd.add("--video");
        cmd.add(Json.str(args, "video"));
        cmd.add("--audio");
        cmd.add(Json.str(args, "audio"));
        cmd.add("--out");
        cmd.add(Json.str(args, "out"));
        cmd.add("--model");
        cmd.add(Json.strOr(args, "model", "1.6"));
        cmd.add("--steps");
        cmd.add(String.valueOf(Json.longOr(args, "steps", 20)));
        cmd.add("--guidance-scale");
        cmd.add(fmt(VoicePlugin.num(args.get("guidanceScale"), 1.5)));
        if (!Json.boolOr(args, "deepcache", true)) cmd.add("--no-deepcache");
        double fpsOut = VoicePlugin.num(args.get("fpsOut"), 0.0);
        if (fpsOut > 0) {
            cmd.add("--fps-out");
            cmd.add(fmt(fpsOut));
        }
        double lead = VoicePlugin.num(args.get("leadSec"), 0.0);
        if (lead > 0) {
            cmd.add("--lead-sec");
            cmd.add(fmt(lead));
        }
        if (!Json.boolOr(args, "padAudio", true)) cmd.add("--no-pad-audio");
        if (!Json.boolOr(args, "trimToVideo", true)) cmd.add("--no-trim-to-video");
        cmd.add("--seed");
        cmd.add(String.valueOf(Json.longOr(args, "seed", 1247)));
        return cmd;
    }

    // ── lipsync.merge：把口型产物与未处理镜头合并成完整镜头集（供拼接直接消费）──
    // args: { lipsyncOut, sourcePattern, outDir, shots:[1..N], lipPattern?, ffmpeg? }
    // 逐镜：优先取口型产物（lipsyncOut/{shot}_lip.mp4），没有则原样复制源素材，
    // 输出统一叫源素材的文件名——这样拼接侧只需把 shotsDir 指到 outDir，别的一行不改。
    public static Capability.ActionResult merge(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String lip = Json.strOr(args, "lipsyncOut", null);
        String srcPat = Json.strOr(args, "sourcePattern", null);
        String outDirS = Json.strOr(args, "outDir", null);
        if (lip == null || srcPat == null || outDirS == null) {
            d.put("why", "lipsync.merge 需要 lipsyncOut / sourcePattern / outDir");
            return Capability.ActionResult.fail(d);
        }
        List<Object> shots = Json.arrOr(args, "shots");
        if (shots.isEmpty()) {
            d.put("why", "缺少 shots（要合并的镜号全集——含无台词镜，它们原样复制）");
            return Capability.ActionResult.fail(d);
        }
        String lipPattern = Json.strOr(args, "lipPattern", "{shot}_lip.mp4");
        try {
            Path outDir = Path.of(outDirS);
            Files.createDirectories(outDir);
            int used = 0, copied = 0;
            List<String> missing = new ArrayList<>();
            // ★ 兜底（口型产物不在就原样拷贝源片）本身要留着——无台词镜确实要拷源片；
            //   但不能让它把"该有口型却没过"的镜头也一起洗白。谁被兜底了必须写进台账。
            List<String> fallback = new ArrayList<>();
            for (Object o : shots) {
                int sid = (int) VoicePlugin.num(o, -1);
                if (sid < 0) continue;
                String s2 = String.format("%02d", sid);
                Path src = Path.of(srcPat.replace("{shot}", s2).replace("{shotInt}", String.valueOf(sid)));
                Path dst = outDir.resolve(src.getFileName().toString());
                Path lipF = Path.of(lip, lipPattern.replace("{shot}", s2).replace("{shotInt}", String.valueOf(sid)));
                if (Files.isRegularFile(lipF)) {
                    Files.copy(lipF, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    used++;
                } else if (Files.isRegularFile(src)) {
                    Files.copy(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    copied++;
                    fallback.add(String.valueOf(sid));
                } else {
                    missing.add(String.valueOf(sid));
                }
            }
            d.put("lipUsed", used);
            d.put("sourceCopied", copied);
            d.put("outDir", outDirS);
            if (!fallback.isEmpty()) d.put("fallbackShots", fallback);   // 这些镜头**没有**口型，成片里嘴不会动
            if (!missing.isEmpty()) {
                d.put("why", "这些镜号既无口型产物也无源素材：" + String.join(",", missing));
                return Capability.ActionResult.fail(d);
            }
            return Capability.ActionResult.pass(d);
        } catch (IOException e) {
            d.put("why", "merge IO 失败：" + e.getMessage());
            return Capability.ActionResult.fail(d);
        }
    }

    // ── lipsync.batch：按清单批量上口型（调既有的 lipsync_batch.py）──────────────
    // args: { list, python, pluginsDir, projectRoot?, outdir?, lipPattern?, model?, steps?,
    //         guidanceScale?, fpsOut?, stallSec?, timeoutSec? }
    public static Capability.ActionResult batch(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String list = Json.strOr(args, "list", null);
        if (list == null || !Files.isRegularFile(Path.of(list))) {
            d.put("why", "缺少口型清单 list（先跑 lipsync.plan 生成）");
            return Capability.ActionResult.fail(d);
        }
        String pluginsDir = Json.strOr(args, "pluginsDir", null);
        if (pluginsDir == null) {
            d.put("why", "缺少 pluginsDir（能力仓库 plugins/lipsync 目录）");
            return Capability.ActionResult.fail(d);
        }
        // ★ 2026-10-04：Java 侧唯一判据原来是 o.code() != 0，而 lipsync_batch.py 既无 return
        //   也无 sys.exit ⇒ 退出码恒 0 ⇒ 全镜失败（"成功 0/9"）也记 PASS；再叠加 lipsync.merge
        //   的兜底（口型产物不在就原样拷贝源片）⇒ 成片没有任何镜头对上口型而台账每关 PASS。
        //   现在三道判据：① 脚本退出码（已修：有失败即 2）② 机读 SUMMARY 计数 ③ 产物实到数。
        String outdir = Json.strOr(args, "outdir", null);
        if (outdir == null || outdir.isEmpty()) {
            d.put("why", "缺少 outdir（口型产物目录）—— 不核对产物数就没法发现'脚本说成功但一个产物都没有'，不许静默 PASS");
            return Capability.ActionResult.fail(d);
        }
        List<String> cmd = batchCommand(args);
        Map<String, String> env = new LinkedHashMap<>();
        String projectRoot = Json.strOr(args, "projectRoot", null);
        if (projectRoot != null && !projectRoot.isEmpty()) env.put("PRODLINE_PROJECT", projectRoot);
        env.put("PYTHONUTF8", "1");
        env.put("PYTHONIOENCODING", "utf-8");
        long stallSec = Json.longOr(args, "stallSec", 1800);
        Proc.Out o = Proc.run(cmd, Path.of(pluginsDir), env, Json.longOr(args, "timeoutSec", 7200),
                stallWatch(stallSec, "lipsync.batch " + outdir, Path.of(outdir)));
        d.put("cmd", cmd.toString());
        d.put("exit", o.code());
        d.put("stallSec", stallSec);
        d.put("stderrTail", o.errTail(12));
        d.put("stdoutTail", o.outTail(20));
        if (o.code() != 0) {
            d.put("why", o.code() == -997
                    ? "批量口型停滞（" + stallSec + "s 内产物目录没有任何推进）——已杀进程树"
                    : "批量口型退出码 " + o.code() + (o.code() == 2 ? "（脚本内有镜头失败）" : ""));
            return Capability.ActionResult.fail(d);
        }
        d.put("list", list);
        // ② 机读计数：脚本最后一行打 [lipsync_batch] SUMMARY {...}
        Map<String, Object> sum = ScriptBridge.summary(o.out(), "lipsync_batch");
        if (sum != null) {
            d.put("total", sum.get("total"));
            d.put("produced", sum.get("produced"));
            d.put("skipped", sum.get("skipped"));
            d.put("failed", sum.get("failed"));
        }
        // ③ 产物实到数：清单长度 vs outdir 里真实存在的产物数（退出码为 0 时的第二道独立判据）
        int expected;
        try {
            Object root = Json.parse(Files.readString(Path.of(list), StandardCharsets.UTF_8));
            expected = root instanceof List<?> l ? l.size() : -1;
        } catch (Exception e) {
            d.put("why", "口型清单读取失败（无法核对产物数）：" + e);
            return Capability.ActionResult.fail(d);
        }
        String lipPattern = Json.strOr(args, "lipPattern", "{shot}_lip.mp4");
        int produced = countProducts(Path.of(outdir), lipPattern);
        d.put("expectedFromList", expected);
        d.put("producedOnDisk", produced);
        if (expected < 0) {
            d.put("why", "口型清单不是数组（下游 batch 直接 for item in lst，包一层对象会 TypeError）");
            return Capability.ActionResult.fail(d);
        }
        if (produced < expected) {
            d.put("why", "口型产物不足：清单 " + expected + " 镜，但 " + outdir + " 里只有 " + produced
                    + " 个（模式 " + lipPattern + "）—— 退出码 0 不等于每个镜头都有口型产物，"
                    + "merge 会把缺的镜头原样拷贝下去（成片没对上口型而台账 PASS）");
            return Capability.ActionResult.fail(d);
        }
        if (produced == 0) {
            d.put("why", "口型产物数为 0（清单 " + expected + " 镜却一个产物都没有）");
            return Capability.ActionResult.fail(d);
        }
        return Capability.ActionResult.pass(d);
    }

    /** 数 outdir 里符合 lipPattern 的产物数（{shot} 用 * 通配；手工匹配，零正则）。 */
    static int countProducts(Path dir, String lipPattern) {
        if (!Files.isDirectory(dir)) return 0;
        String pat = lipPattern.replace("{shot}", "\u0000").replace("{shotInt}", "\u0000");
        int star = pat.indexOf('\u0000');
        String pre = star < 0 ? pat : pat.substring(0, star);
        String suf = star < 0 ? "" : pat.substring(star + 1);
        int n = 0;
        try (var ls = Files.list(dir)) {
            for (Path f : (Iterable<Path>) ls::iterator) {
                if (!Files.isRegularFile(f)) continue;
                String name = f.getFileName().toString();
                if (!name.startsWith(pre) || !name.endsWith(suf)) continue;
                if (name.length() <= pre.length() + suf.length()) continue;   // {shot} 必须非空
                n++;
            }
        } catch (Exception e) {
            return n;
        }
        return n;
    }

    /** 停滞观测（stallSec<=0 返回 null = 关闭，与旧行为一致）。 */
    static Proc.StallWatch stallWatch(long stallSec, String label, Path... paths) {
        if (stallSec <= 0) return null;
        List<Path> ps = new ArrayList<>();
        for (Path p : paths) if (p != null) ps.add(p);
        if (ps.isEmpty()) return null;
        return new Proc.StallWatch(ps, stallSec, label);
    }

    /** 构造 lipsync_batch.py 命令行。 */
    public static List<String> batchCommand(Map<String, Object> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(Json.str(args, "python"));
        cmd.add(Path.of(Json.str(args, "pluginsDir"), "lipsync_batch.py").toString());
        cmd.add("--list");
        cmd.add(Json.str(args, "list"));
        cmd.add("--model");
        cmd.add(Json.strOr(args, "model", "1.6"));
        cmd.add("--steps");
        cmd.add(String.valueOf(Json.longOr(args, "steps", 20)));
        cmd.add("--guidance-scale");
        cmd.add(fmt(VoicePlugin.num(args.get("guidanceScale"), 1.5)));
        double fpsOut = VoicePlugin.num(args.get("fpsOut"), 0.0);
        if (fpsOut > 0) {
            cmd.add("--fps-out");
            cmd.add(fmt(fpsOut));
        }
        String outdir = Json.strOr(args, "outdir", null);
        if (outdir != null && !outdir.isEmpty()) {
            cmd.add("--outdir");
            cmd.add(outdir);
        }
        return cmd;
    }
}
