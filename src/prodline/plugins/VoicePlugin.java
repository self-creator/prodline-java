package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;
import prodline.util.Proc;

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
 * 配音能力：音色种子 / 参考音修剪 / 逐句合成 / 整轨混音。
 *
 * <p>设计要点（2026-10-04；起因：成片曾出现字幕与声音错位，根因是时间轴靠台词表估算值）：
 * <ul>
 *   <li><b>时间轴单一真相源</b>：{@code voice.synth} 产出 {@code timeline.json}
 *       （每句 start/end/duration 由<b>实测音频时长</b>累加得出），
 *       {@code voice.mix} 与 {@code subtitle.build} 都只读它 ——
 *       音轨与字幕同源，根治"字幕与声音对不上"。台词表里的 {@code at} 是估算值，
 *       仅 {@code mode=declared} 时使用（会给出 drift 告警）。</li>
 *   <li><b>零 Python 依赖</b>（synth/mix）：GSV api_v2 是 HTTP，Java 直调即可，
 *       便于 mock 自检（T26）；只有"造音色种子"要跑 Qwen3-TTS 模型，走子进程调现有
 *       audio-voice 插件脚本（不重写已有的系统能力）。</li>
 *   <li>fail-closed：服务不通 / 角色没配音色 / 参考音不存在 / 时长测不出 → 一律 FAIL。</li>
 * </ul>
 */
/** 配置外置原则：本插件不含任何角色名/口音/方言——音色全由项目侧 voiceMap（音色表）驱动。 */
public final class VoicePlugin implements Capability {

    /**
     * 整轨混音的默认"尾巴"秒数（voice.mix 在没给 tailSec、timeline 里也没有 tailSec 时用它）。
     *
     * <p>★ 2026-10-04：这个值原先只硬编码在 {@link #mix} 的缺省参数里，而 subtitle.build 的
     * <b>回退分支</b>用的是 0.0 ⇒ 对齐守卫恒差 ≈0.6s，requireAlign=true（默认容差 0.5）时
     * <b>必然误判 FAIL</b>：判据本身错了，跟片子对不对没关系。两家必须同源，故提成常量。
     */
    public static final double DEFAULT_TAIL_SEC = 0.6;

    @Override public String name() { return "voice"; }

    @Override public List<String> requires() { return List.of("exec"); }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("voice.seed", VoicePlugin::seed);
        ctx.registerAction("voice.trim", VoicePlugin::trim);
        ctx.registerAction("voice.synth", VoicePlugin::synth);
        // 2026-10-05 新增：刚性时间轴合成（按镜窗约束压窗 + 防跨镜重叠），EP01 实证逻辑抽离进 capability
        ctx.registerAction("voice.synthRigid", VoicePlugin::synthRigid);
        ctx.registerAction("voice.mix", VoicePlugin::mix);
        // 2026-10-04 全量搬迁补齐：定角 / 音轨守卫 / 种子守卫 / 配乐 / 模型拉取
        ctx.registerAction("voice.cast", VoicePlugin::cast);
        ctx.registerAction("voice.audit", VoicePlugin::audit);
        ctx.registerAction("voice.seedGuard", VoicePlugin::seedGuard);
        ctx.registerAction("voice.bgm", VoicePlugin::bgm);
        ctx.registerAction("voice.ttsModels", VoicePlugin::ttsModels);
    }

    // ── voice.cast：建立角色定角表（试音选角）──────────────────────────────
    // 定角是音色链路的上游：不定角就合成，等于让每个角色随机捡一个声音。
    // args: { python, pluginsDir, projectRoot?, force?, timeoutSec? }
    public static Capability.ActionResult cast(Map<String, Object> args) {
        return ScriptBridge.run(args, "cast_roles.py", new String[][]{
                {"force", "--force", "b"},
        }, 3600, "定角失败");
    }

    // ── voice.audit：音轨守卫（抽查角色音色是否串味）─────────────────────────
    // 串味是最难自查的一类事故：单听每句都对，连起来才发现两个角色一个声。
    public static Capability.ActionResult audit(Map<String, Object> args) {
        return ScriptBridge.run(args, "audio_guard.py", new String[][]{}, 3600, "音轨守卫不通过（疑似音色串味）");
    }

    // ── voice.seedGuard：种子音守卫（等 GPU 空闲后补造种子，轮询型）─────────────
    // args: { python, pluginsDir, projectRoot?, who?:[...], interval?, idleHits?, timeoutSec? }
    public static Capability.ActionResult seedGuard(Map<String, Object> args) {
        return ScriptBridge.run(args, "seed_voice_guard.py", new String[][]{
                {"who", "--who", "L"},
                {"interval", "--interval", "i"},
                {"idleHits", "--idle-hits", "i"},
        }, 7200, "种子音守卫失败");
    }

    // ── voice.bgm：取用配乐 ──────────────────────────────────────────────
    public static Capability.ActionResult bgm(Map<String, Object> args) {
        return ScriptBridge.run(args, "fetch_bgm.py", new String[][]{}, 3600, "配乐取用失败");
    }

    // ── voice.ttsModels：拉取语音合成模型 ─────────────────────────────────
    public static Capability.ActionResult ttsModels(Map<String, Object> args) {
        return ScriptBridge.run(args, "fetch_tts_models.py", new String[][]{}, 7200, "模型拉取失败");
    }

    // ── voice.seed：调 audio-voice/make_seed_voice.py（Qwen3-TTS VoiceDesign 造种子）──
    // args: { python, pluginsDir, projectRoot, who?:[...], writeMap?:true, timeoutSec? }
    public static Capability.ActionResult seed(Map<String, Object> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(Json.str(args, "python"));
        cmd.add(Path.of(Json.str(args, "pluginsDir"), "make_seed_voice.py").toString());
        for (Object w : Json.arrOr(args, "who")) cmd.add(String.valueOf(w));
        if (!Json.boolOr(args, "writeMap", true)) cmd.add("--no-write-map");
        return runPy(cmd, Path.of(Json.str(args, "pluginsDir")), Json.strOr(args, "projectRoot", null),
                Json.longOr(args, "timeoutSec", 3600), "voice.seed");
    }

    // ── voice.trim：参考音修到 ≤9.5s（SoVITS 参考音硬上限 10s，超了 API 判 400）──
    // args: { python, pluginsDir, projectRoot, timeoutSec? }
    public static Capability.ActionResult trim(Map<String, Object> args) {
        List<String> cmd = List.of(Json.str(args, "python"),
                Path.of(Json.str(args, "pluginsDir"), "trim_seeds.py").toString());
        return runPy(cmd, Path.of(Json.str(args, "pluginsDir")), Json.strOr(args, "projectRoot", null),
                Json.longOr(args, "timeoutSec", 1800), "voice.trim");
    }

    private static Capability.ActionResult runPy(List<String> cmd, Path cwd, String projectRoot,
                                                 long timeoutSec, String what) {
        Map<String, String> env = new LinkedHashMap<>();
        if (projectRoot != null && !projectRoot.isEmpty()) {
            env.put("PRODLINE_PROJECT", projectRoot); // 路径真相源（proj.py）：环境变量优先级最高
        }
        // ★ 2026-10-04：中文 Windows 下脚本 print 非 GBK 字符会 UnicodeEncodeError（输出乱码/脚本自己挂）
        env.put("PYTHONUTF8", "1");
        env.put("PYTHONIOENCODING", "utf-8");
        Proc.Out o = Proc.run(cmd, cwd, env, timeoutSec);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("cmd", cmd.toString());
        d.put("exit", o.code());
        d.put("stderrTail", o.errTail(12));
        d.put("stdoutTail", o.outTail(15));
        if (o.code() != 0) {
            d.put("why", what + " 退出码 " + o.code());
            return Capability.ActionResult.fail(d);
        }
        return Capability.ActionResult.pass(d);
    }

    // ── voice.synth：逐句调 GPT-SoVITS api_v2 /tts + 实测时长 → 写 timeline.json ──
    // args: {
    //   apiUrl(默认 http://127.0.0.1:9880), lines(台词表[{who,text,at}]),
    //   voiceMap({who:{ref_audio,prompt_text}}), outDir, ffmpeg,
    //   mode=measured|declared, gapSec(0.35), tailSec(0.6), baseSec(取首句 at),
    //   sampleSteps(48), seed, namePrefix("line_"), timelineOut, superSampling(true)
    // }
    public static Capability.ActionResult synth(Map<String, Object> args) throws Exception {
        String api = Json.strOr(args, "apiUrl", "http://127.0.0.1:9880");
        String linesPath = Json.str(args, "lines");
        String mapPath = Json.str(args, "voiceMap");
        String outDirS = Json.str(args, "outDir");
        String ffmpeg = Json.strOr(args, "ffmpeg", "ffmpeg");
        String mode = Json.strOr(args, "mode", "measured");
        double gapSec = num(args.get("gapSec"), 0.35);
        double tailSec = num(args.get("tailSec"), DEFAULT_TAIL_SEC);
        int steps = (int) Json.longOr(args, "sampleSteps", 48);
        long seed = Json.longOr(args, "seed", 20261004L);
        String prefix = Json.strOr(args, "namePrefix", "line_");
        boolean superSampling = Json.boolOr(args, "superSampling", true);
        boolean pushOverlap = Json.boolOr(args, "pushOverlap", false);

        Map<String, Object> d = new LinkedHashMap<>();
        List<Object> lines = loadLines(Path.of(linesPath));
        if (lines.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "台词表为空: " + linesPath));
        Map<String, Object> vmap = loadVoiceMap(Path.of(mapPath));
        Path outDir = Path.of(outDirS);
        Files.createDirectories(outDir);

        // ① 前置校验（fail-closed：角色没音色 / 参考音不在 → 别浪费一轮 GPU）
        List<String> errs = new ArrayList<>();
        for (Object o : lines) {
            if (!(o instanceof Map<?, ?> m)) continue;
            String who = String.valueOf(m.get("who"));
            Object ent = vmap.get(who);
            if (!(ent instanceof Map<?, ?> e)) { errs.add("角色未配音色: " + who); continue; }
            String ref = String.valueOf(e.get("ref_audio"));
            if (ref == null || ref.isEmpty() || !Files.isRegularFile(Path.of(ref))) {
                errs.add("参考音不存在: " + who + " → " + ref);
            }
        }
        if (!errs.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "音色表不全", "errors", errs));

        // ★ 2026-10-05：刚性模式——传了 shots 窗表即切换为「按镜窗压窗 + 防跨镜重叠」合成
        // （EP01 实证逻辑；算法抽离进能力仓库 audio-voice/synth_rigid.py，Java 侧仅透传+记账）。
        // 不传 shots 时走原全局 speed_factor 顺序合成（保持旧行为，T27 不受影响）。
        // 刚性模式需 python + pluginsDir（指向能力仓库 audio-voice 目录），缺失即 FAIL 提示补齐。
        String shotsPath = Json.strOr(args, "shots", null);
        if (shotsPath != null && !shotsPath.isEmpty()) {
            String tlOut = Json.strOr(args, "timelineOut", outDir.resolve("timeline.json").toString());
            Map<String, Object> rigidArgs = new LinkedHashMap<>(args);
            rigidArgs.put("outDir", outDirS);
            rigidArgs.put("timelineOut", tlOut);
            return rigidSynthRun(rigidArgs);
        }

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        List<Map<String, Object>> tl = new ArrayList<>();
        List<Double> durs = new ArrayList<>();
        List<String> warns = new ArrayList<>();
        double cursor = args.containsKey("baseSec") ? num(args.get("baseSec"), 0.0)
                : (lines.get(0) instanceof Map<?, ?> m0 ? num(m0.get("at"), 0.0) : 0.0);

        for (int i = 0; i < lines.size(); i++) {
            if (!(lines.get(i) instanceof Map<?, ?> m)) continue;
            String who = String.valueOf(m.get("who"));
            String text = String.valueOf(m.get("text"));
            Map<?, ?> e = (Map<?, ?>) vmap.get(who);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("text", text);
            body.put("text_lang", "zh");
            body.put("ref_audio_path", String.valueOf(e.get("ref_audio")));
            body.put("prompt_text", String.valueOf(e.get("prompt_text")));
            body.put("prompt_lang", "zh");
            body.put("speed_factor", num(args.get("speedFactor"), 1.0));
            body.put("sample_steps", steps);
            body.put("super_sampling", superSampling);
            body.put("fragment_interval", num(args.get("fragmentInterval"), 0.2));
            body.put("seed", seed);
            if (args.get("ttsParams") instanceof Map<?, ?> extra) {
                for (Map.Entry<?, ?> en : extra.entrySet()) body.put(String.valueOf(en.getKey()), en.getValue());
            }

            HttpResponse<byte[]> r;
            try {
                r = client.send(HttpRequest.newBuilder(URI.create(api + "/tts"))
                                .timeout(Duration.ofSeconds(300))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8))
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());
            } catch (Exception ex) {
                return Capability.ActionResult.fail(Map.of("why", "GSV 服务不通（" + api + "）: " + ex.getMessage(),
                        "hint", "先启动 GPT-SoVITS api_v2；未启动不白等"));
            }
            if (r.statusCode() != 200) {
                return Capability.ActionResult.fail(Map.of("why", "GSV /tts 返回 " + r.statusCode(),
                        "body", clip(new String(r.body(), StandardCharsets.UTF_8))));
            }
            byte[] wav = r.body();
            if (!isWav(wav)) {
                return Capability.ActionResult.fail(Map.of("why", "GSV 返回的不是 wav（第 " + i + " 句）",
                        "body", clip(new String(wav, StandardCharsets.UTF_8))));
            }
            Path f = outDir.resolve(prefix + String.format("%02d", i) + ".wav");
            Files.write(f, wav);
            double dur = Proc.durationSec(ffmpeg, f);
            if (dur <= 0) {
                return Capability.ActionResult.fail(Map.of("why", "音频时长测不出（ffmpeg 不可用?）: " + f,
                        "ffmpeg", ffmpeg));
            }
            double at = num(m.get("at"), -1.0);
            double start;
            if ("declared".equals(mode) && at >= 0) {
                start = at;
                // pushOverlap：起点不早于 at，但若前一句没说完就顺延——保序不重叠（画面时间轴优先，兼顾听得清）
                if (pushOverlap && !tl.isEmpty()) {
                    double prevEnd = num(tl.get(tl.size() - 1).get("end"), 0.0);
                    double minStart = prevEnd + gapSec;
                    if (start < minStart) {
                        warns.add("第" + i + "句 at=" + r2(at) + " 被顺延到 " + r2(minStart)
                                + "（前一句实测到 " + r2(prevEnd) + "，不推会叠在一起）");
                        start = minStart;
                    }
                }
                if (Math.abs(at - cursor) > num(args.get("toleranceSec"), 0.5)) {
                    warns.add("第" + i + "句 at=" + r2(at) + " 与实测累加起点 " + r2(cursor) + " 偏差 > 容差（字幕会与声音错位，建议 mode=measured）");
                }
            } else {
                start = cursor;
            }
            double end = start + dur;
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("index", i);
            rec.put("who", who);
            rec.put("text", text);
            rec.put("file", f.toString());
            rec.put("start", r3(start));
            rec.put("end", r3(end));
            rec.put("duration", r3(dur));
            tl.add(rec);
            durs.add(dur);
            cursor = end + gapSec;
        }

        // declared 模式专项：实测时长若撑破估算时间轴，相邻台词会叠在一起（声音打架 + 字幕错位）
        if ("declared".equals(mode)) {
            for (int i = 0; i + 1 < tl.size(); i++) {
                double end = num(tl.get(i).get("end"), 0.0);
                double nextStart = num(tl.get(i + 1).get("start"), 0.0);
                if (end > nextStart + 1e-6) {
                    double over = r2(end - nextStart);
                    String w = "第" + i + "句与第" + (i + 1) + "句重叠 " + over
                            + "s（实测时长撑破台词表 at 估算值——要么缩短台词，要么改用 mode=measured 重排时间轴）";
                    if (Json.boolOr(args, "requireNoOverlap", false)) {
                        return Capability.ActionResult.fail(Map.of("why", w,
                                "hint", "requireNoOverlap=true：重叠即不出片；或把该句 at 后移/拆句"));
                    }
                    warns.add(w);
                }
            }
        }

        String tlOut = Json.strOr(args, "timelineOut", outDir.resolve("timeline.json").toString());
        Map<String, Object> tlDoc = new LinkedHashMap<>();
        tlDoc.put("_note", "音轨/字幕时间轴单一真相源：由实测音频时长累加得出，voice.mix 与 subtitle.build 只消费它");
        tlDoc.put("mode", mode);
        tlDoc.put("gapSec", gapSec);
        tlDoc.put("tailSec", tailSec);
        tlDoc.put("totalSec", r3(tl.isEmpty() ? 0 : num(tl.get(tl.size() - 1).get("end"), 0) + tailSec));
        tlDoc.put("lines", tl);
        if (!warns.isEmpty()) tlDoc.put("warns", warns);
        Files.writeString(Path.of(tlOut), Json.write(tlDoc), StandardCharsets.UTF_8);

        d.put("lines", tl.size());
        d.put("outDir", outDir.toString());
        d.put("timeline", tlOut);
        d.put("totalSec", tlDoc.get("totalSec"));
        d.put("mode", mode);
        if (!warns.isEmpty()) d.put("warns", warns);
        return Capability.ActionResult.pass(d);
    }

    /**
     * 刚性时间轴合成（通用算法）：按镜窗约束压窗 + 防跨镜重叠，调能力仓库 audio-voice/synth_rigid.py。
     * 纯函数逻辑（compress_shot/build_timeline/verify）在 capability 仓已单测覆盖；Java 侧只做
     * 参数透传 + 判退出码 + 读 [synth_rigid] SUMMARY 记账，不重写已验证逻辑。
     * <p>被两个入口共用：① 独立 action voice.synthRigid；② voice.synth 的刚性模式（传了 shots 窗表即切换）。
     */
    private static final String[][] RIGID_SPEC = new String[][]{
            {"lines", "--lines", "R"},
            {"shots", "--shots", "R"},
            {"voiceMap", "--voice-map", "R"},
            {"apiUrl", "--api-url", "s"},
            {"ffmpeg", "--ffmpeg", "s"},
            {"outDir", "--out-dir", "s"},
            {"timelineOut", "--timeline-out", "s"},
            {"leadIn", "--lead-in", "f"},
            {"intraGap", "--intra-gap", "f"},
            {"shotGap", "--shot-gap", "f"},
            {"maxLineSec", "--max-line-sec", "f"},
            {"speedCap", "--speed-cap", "f"},
            {"speedHard", "--speed-hard", "f"},
            {"sampleSteps", "--sample-steps", "i"},
            {"prefix", "--prefix", "s"},
            {"leadTol", "--lead-tol", "f"},
            {"overTol", "--over-tol", "f"},
    };

    private static Capability.ActionResult rigidSynthRun(Map<String, Object> args) {
        String pluginsDir = Json.strOr(args, "pluginsDir", null);
        if (pluginsDir == null || !Files.isDirectory(Path.of(pluginsDir))) {
            return Capability.ActionResult.fail(Map.of("why", "刚性合成缺少 pluginsDir（能力脚本 synth_rigid.py 所在目录）"));
        }
        List<String> c;
        try {
            c = ScriptBridge.cmd(args, "synth_rigid.py", RIGID_SPEC);
        } catch (RuntimeException e) {
            return Capability.ActionResult.fail(Map.of("why", "刚性合成参数组装失败：" + e.getMessage()));
        }
        Map<String, String> env = new LinkedHashMap<>();
        String projectRoot = Json.strOr(args, "projectRoot", null);
        if (projectRoot != null && !projectRoot.isEmpty()) env.put("PRODLINE_PROJECT", projectRoot);
        // 中文 Windows 下脚本 print 非 GBK 字符会 UnicodeEncodeError（输出乱码/脚本自己挂）
        env.put("PYTHONUTF8", "1");
        env.put("PYTHONIOENCODING", "utf-8");
        Proc.Out o = Proc.run(c, Path.of(pluginsDir), env, Json.longOr(args, "timeoutSec", 7200));

        Map<String, Object> d = new LinkedHashMap<>();
        d.put("script", "synth_rigid.py");
        d.put("cmd", c.toString());
        d.put("exit", o.code());
        d.put("stderrTail", o.errTail(12));
        d.put("stdoutTail", o.outTail(15));
        // 机读摘要记账：脚本打 [synth_rigid] SUMMARY {json}，合成失败/跨镜重叠 = 硬伤，必须由 action FAIL
        Map<String, Object> sum = ScriptBridge.summary(o.out(), "synth_rigid");
        if (sum != null) {
            long failed = (long) ScriptBridge.num(sum.get("failed"), 0);
            long overlaps = (long) ScriptBridge.num(sum.get("overlaps"), 0);
            d.put("produced", sum.get("produced"));
            d.put("failed", failed);
            d.put("overlaps", overlaps);
            d.put("maxDrift", sum.get("maxDrift"));
            d.put("totalSec", sum.get("totalSec"));
            if (failed > 0 || overlaps > 0 || o.code() != 0) {
                d.put("why", "刚性合成未达标：failed=" + failed + " overlaps=" + overlaps
                        + "（exit " + o.code() + "）—— 台词超窗压不进或跨镜重叠，需拆句 / 调 speedHard / 核对 shots 窗长");
                return Capability.ActionResult.fail(d);
            }
        } else if (o.code() != 0) {
            d.put("why", "刚性合成失败（exit " + o.code() + "，且无 SUMMARY 摘要——脚本可能中途崩）");
            return Capability.ActionResult.fail(d);
        }
        d.put("ok", true);
        return Capability.ActionResult.pass(d);
    }

    /** voice.synthRigid 独立 action：与 voice.synth 平级的刚性合成入口（供自定义/adhoc 编排直接调用）。 */
    public static Capability.ActionResult synthRigid(Map<String, Object> args) {
        return rigidSynthRun(args);
    }

    // ── voice.mix：按 timeline 把逐句 wav 混成整轨（与字幕同源）──
    // args: { timeline, ffmpeg, out, tailSec?, sampleRate(32000) }
    public static Capability.ActionResult mix(Map<String, Object> args) throws Exception {
        String ffmpeg = Json.strOr(args, "ffmpeg", "ffmpeg");
        Path tlPath = Path.of(Json.str(args, "timeline"));
        Path out = Path.of(Json.str(args, "out"));
        Map<String, Object> tl = Json.parseObj(Files.readString(tlPath, StandardCharsets.UTF_8));
        List<Object> lines = Json.arr(tl, "lines");
        if (lines.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "timeline.lines 为空: " + tlPath));

        List<String> files = new ArrayList<>();
        List<Long> startsMs = new ArrayList<>();
        double maxEnd = 0;
        for (Object o : lines) {
            if (!(o instanceof Map<?, ?> m)) continue;
            Path f = Path.of(String.valueOf(m.get("file")));
            if (!Files.isRegularFile(f)) {
                return Capability.ActionResult.fail(Map.of("why", "音频缺失: " + f + "（先跑 voice.synth）"));
            }
            files.add(f.toString());
            startsMs.add(Math.round(num(m.get("start"), 0.0) * 1000.0));
            maxEnd = Math.max(maxEnd, num(m.get("end"), 0.0));
        }
        double total = maxEnd + num(args.get("tailSec"), num(tl.get("tailSec"), DEFAULT_TAIL_SEC));
        List<String> cmd = mixCommand(ffmpeg, files, startsMs, total, out,
                (int) Json.longOr(args, "sampleRate", 32000));

        // ★ 2026-10-04：out 传裸文件名时 getParent() 返回 null ⇒ 旧写法 NPE（SubtitlePlugin 同款写法有 try/catch）
        Path outParent = out.getParent();
        if (outParent != null) Files.createDirectories(outParent);
        Proc.Out o = Proc.run(cmd, null, null, 1800);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("cmd", cmd.toString());
        d.put("exit", o.code());
        d.put("stderrTail", o.errTail(12));
        if (o.code() != 0 || !Files.exists(out)) {
            d.put("why", "混音失败 exit=" + o.code());
            return Capability.ActionResult.fail(d);
        }
        d.put("out", out.toString());
        d.put("md5", Proc.md5(out));
        d.put("durationSec", r2(Proc.durationSec(ffmpeg, out)));
        d.put("expectSec", r2(total));
        return Capability.ActionResult.pass(d);
    }

    /** 混音命令（抽出来供自检断言——自检零子进程，只验命令结构）。 */
    public static List<String> mixCommand(String ffmpeg, List<String> files, List<Long> startsMs,
                                   double totalSec, Path out, int sampleRate) {
        List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-y"));
        for (String f : files) cmd.addAll(List.of("-i", f));
        StringBuilder fc = new StringBuilder();
        for (int i = 0; i < files.size(); i++) {
            fc.append('[').append(i).append("]adelay=").append(startsMs.get(i)).append('|').append(startsMs.get(i))
              .append("[a").append(i).append("];");
        }
        for (int i = 0; i < files.size(); i++) fc.append("[a").append(i).append(']');
        fc.append("amix=inputs=").append(files.size()).append(":normalize=0:dropout_transition=0[m];");
        fc.append("[m]apad,atrim=0:").append(String.format("%.3f", totalSec)).append("[mix]");
        cmd.addAll(List.of("-filter_complex", fc.toString(), "-map", "[mix]",
                "-c:a", "pcm_s16le", "-ar", String.valueOf(sampleRate), out.toString()));
        return cmd;
    }

    // ── helpers ────────────────────────────────────────────────────────────
    public static List<Object> loadLines(Path p) throws Exception {
        Object o = Json.parse(Files.readString(p, StandardCharsets.UTF_8));
        if (o instanceof List<?> l) return new ArrayList<>(l);
        if (o instanceof Map<?, ?> m && m.get("lines") instanceof List<?> l) return new ArrayList<>(l);
        return List.of();
    }

    /**
     * 音色表兼容两种形态（不另造第三套）：
     * ① 扁平  {who:{ref_audio,prompt_text}}             —— 项目侧小表
     * ② 嵌套  {engines:{gpt-sovits:{cast:{who:{...}}}}} —— audio-voice 脚本回写的标准表
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> loadVoiceMap(Path p) throws Exception {
        Map<String, Object> m = Json.parseObj(Files.readString(p, StandardCharsets.UTF_8));
        Object eng = m.get("engines");
        if (eng instanceof Map<?, ?> e) {
            Object g = e.get("gpt-sovits");
            if (g instanceof Map<?, ?> gs && gs.get("cast") instanceof Map<?, ?> c) {
                return (Map<String, Object>) c;
            }
            throw new IllegalArgumentException("音色表为 engines 结构但缺 engines.gpt-sovits.cast: " + p);
        }
        return m;
    }

    public static boolean isWav(byte[] b) {
        return b != null && b.length > 44 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F';
    }

    /** 最小合法 PCM16 单声道 wav（自检造料用：ffmpeg 能读且时长精确）。 */
    public static byte[] silentWav(double sec, int sampleRate) {
        int n = (int) Math.max(1, Math.round(sec * sampleRate));
        byte[] pcm = new byte[n * 2];
        byte[] h = new byte[44];
        wr(h, 0, "RIFF");
        intLe(h, 4, 36 + pcm.length);
        wr(h, 8, "WAVE");
        wr(h, 12, "fmt ");
        intLe(h, 16, 16);
        shortLe(h, 20, 1);            // PCM
        shortLe(h, 22, 1);            // mono
        intLe(h, 24, sampleRate);
        intLe(h, 28, sampleRate * 2); // byte rate
        shortLe(h, 32, 2);            // block align
        shortLe(h, 34, 16);           // bits
        wr(h, 36, "data");
        intLe(h, 40, pcm.length);
        byte[] out = new byte[44 + pcm.length];
        System.arraycopy(h, 0, out, 0, 44);
        System.arraycopy(pcm, 0, out, 44, pcm.length);
        return out;
    }

    private static void wr(byte[] b, int off, String s) {
        for (int i = 0; i < s.length(); i++) b[off + i] = (byte) s.charAt(i);
    }
    private static void intLe(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff); b[off + 1] = (byte) ((v >> 8) & 0xff);
        b[off + 2] = (byte) ((v >> 16) & 0xff); b[off + 3] = (byte) ((v >> 24) & 0xff);
    }
    private static void shortLe(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff); b[off + 1] = (byte) ((v >> 8) & 0xff);
    }

    public static double num(Object o, double dflt) {
        double v;
        if (o instanceof Number n) v = n.doubleValue();
        else if (o instanceof String s) { try { v = Double.parseDouble(s.trim()); } catch (Exception e) { return dflt; } }
        else return dflt;
        // ★ 2026-10-04：字符串 "NaN"/"Infinity" **能解析成功**，旧写法会把真 NaN 交出去 ——
        //   NaN 参与的比较恒为 false（门禁静默失效），写进 JSON 还会变成非法字面量 NaN。
        return Double.isFinite(v) ? v : dflt;
    }
    static double r2(double v) { return Math.round(v * 100.0) / 100.0; }
    static double r3(double v) { return Math.round(v * 1000.0) / 1000.0; }
    private static String clip(String s) { return s == null ? "" : s.length() > 300 ? s.substring(0, 300) : s; }
}
