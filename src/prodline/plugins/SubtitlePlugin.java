package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;
import prodline.util.Proc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 字幕能力：SRT 生成 + 烧录。
 *
 * <p>要点（2026-10-04；起因：成片曾出现字幕与声音错位）：
 * <ul>
 *   <li>时间轴<b>只</b>取自 {@code timeline.json}（voice.synth 由实测音频时长产出），
 *       与整轨音轨同源 —— 不再用台词表里估算的 {@code at}。</li>
 *   <li>可选对齐守卫：给 {@code audio}（整轨）+ {@code toleranceSec} 实测总长，
 *       字幕末条结束时间与音轨差超容差 → 按 {@code requireAlign} 判 FAIL/WARN，
 *       "字幕与声音错开"必须当场红，不许带病出片。</li>
 *   <li>烧录走 ffmpeg subtitles 滤镜；Windows 路径的 {@code :} {@code \\} {@code '}
 *       必须转义（滤镜参数分隔符冲突，实测踩过）。</li>
 *   <li><b>中英双语（2026-10-04）</b>：timeline/lines 的台词行带可选 {@code textEn}
 *       → SRT 输出两行式双语块（中文第一行、英文第二行，一次烧录）。无 {@code textEn}
 *       与旧行为完全一致（向后兼容）。英文行宽 {@code maxCharsEn} 默认 {@code 2×maxChars}
 *       （同字号下英文占宽约为中文两倍）。翻译文本由项目侧预置——本插件只读不翻（配置外置）。</li>
 * </ul>
 */
/** 配置外置原则：本插件不含任何角色名/口音/方言——字幕文本与时间轴全部来自 timeline.json。 */
public final class SubtitlePlugin implements Capability {

    @Override public String name() { return "subtitle"; }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("subtitle.build", SubtitlePlugin::build);
        ctx.registerAction("subtitle.burn", SubtitlePlugin::burn);
    }

    // ── subtitle.build ──
    // args: { timeline, out, maxChars?(18), maxCharsEn?(2×maxChars), minSec?(0.8), audio?, toleranceSec?(0.5), requireAlign?(false) }
    // 双语：timeline/lines 的台词行带可选 textEn → 两行式双语块（中文上/英文下）；翻译由项目侧预置，本插件只读不翻。
    // 无 timeline 时回退：{ lines, audioDir, audioPrefix("line_"), audioSuffix(".wav"), ffmpeg, gapSec, baseSec }
    public static Capability.ActionResult build(Map<String, Object> args) throws Exception {
        String outS = Json.str(args, "out");
        int maxChars = (int) Json.longOr(args, "maxChars", 18);
        double minSec = VoicePlugin.num(args.get("minSec"), 0.8);
        List<Map<String, Object>> rows = new ArrayList<>();
        String src;
        double tlTailSec = 0.0;   // 时间轴自带的混音尾巴（对齐口径要用它）

        String tl = Json.strOr(args, "timeline", null);
        // ★ 2026-10-04：头注写着"时间轴**只**取自 timeline.json（与整轨同源）"，但路径写错时
        //   旧代码**静默降级**到下面那套自己按 gap 累加的时间轴 —— 字幕与音轨错位，而
        //   source=measured 看起来一切正常。显式传了 timeline 却不存在 ⇒ 直接 FAIL。
        //   回退分支只允许"压根没传 timeline"时走。
        if (tl != null && !tl.isEmpty() && !Files.isRegularFile(Path.of(tl))) {
            return Capability.ActionResult.fail(Map.of("why",
                    "显式传了 timeline 但文件不存在：" + tl
                            + " —— 时间轴只许取自 timeline.json（与音轨同源）；"
                            + "静默改用另一套按 gap 累加的时间轴会造成字幕与声音错位"));
        }
        if (tl != null && Files.isRegularFile(Path.of(tl))) {
            Map<String, Object> doc = Json.parseObj(Files.readString(Path.of(tl), StandardCharsets.UTF_8));
            for (Object o : Json.arr(doc, "lines")) {
                if (!(o instanceof Map<?, ?> m)) continue;
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("start", VoicePlugin.num(m.get("start"), 0.0));
                r.put("end", VoicePlugin.num(m.get("end"), 0.0));
                r.put("text", String.valueOf(m.get("text")));
                putEn(r, m.get("textEn"));
                rows.add(r);
            }
            tlTailSec = VoicePlugin.num(doc.get("tailSec"), 0.0);
            src = "timeline";
        } else {
            // 回退：台词表 + 逐句音频实测时长（与 voice.synth 的 measured 规则一致）
            String ffmpeg = Json.strOr(args, "ffmpeg", "ffmpeg");
            Path dir = Path.of(Json.str(args, "audioDir"));
            String prefix = Json.strOr(args, "audioPrefix", "line_");
            String suffix = Json.strOr(args, "audioSuffix", ".wav");
            double gap = VoicePlugin.num(args.get("gapSec"), 0.35);
            List<Object> lines = VoicePlugin.loadLines(Path.of(Json.str(args, "lines")));
            double cursor = args.containsKey("baseSec") ? VoicePlugin.num(args.get("baseSec"), 0.0)
                    : (lines.isEmpty() ? 0.0 : VoicePlugin.num(((Map<?, ?>) lines.get(0)).get("at"), 0.0));
            for (int i = 0; i < lines.size(); i++) {
                if (!(lines.get(i) instanceof Map<?, ?> m)) continue;
                Path f = dir.resolve(prefix + String.format("%02d", i) + suffix);
                if (!Files.isRegularFile(f)) {
                    return Capability.ActionResult.fail(Map.of("why", "逐句音频缺失: " + f + "（先跑 voice.synth）"));
                }
                double dur = Proc.durationSec(ffmpeg, f);
                if (dur <= 0) return Capability.ActionResult.fail(Map.of("why", "时长测不出: " + f));
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("start", cursor);
                r.put("end", cursor + dur);
                r.put("text", String.valueOf(m.get("text")));
                putEn(r, m.get("textEn"));
                rows.add(r);
                cursor = cursor + dur + gap;
            }
            src = "measured";
            // ★ 2026-10-04：回退分支的尾巴必须与 voice.mix **同源**（同一常量）。
            //   旧写死 0.0，而整轨按 0.6s 尾巴混出 ⇒ deltaSec 恒 ≈0.6，
            //   requireAlign=true + 默认容差 0.5 时**必然误判 FAIL**（判据本身错了）。
            tlTailSec = prodline.plugins.VoicePlugin.DEFAULT_TAIL_SEC;
        }
        if (rows.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "无可字幕内容（timeline/lines 都为空）"));

        StringBuilder srt = new StringBuilder();
        double lastEnd = 0;
        int maxCharsEn = (int) Json.longOr(args, "maxCharsEn", maxChars * 2);
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> r = rows.get(i);
            double s = VoicePlugin.num(r.get("start"), 0.0);
            double e = Math.max(VoicePlugin.num(r.get("end"), 0.0), s + minSec);
            lastEnd = Math.max(lastEnd, e);
            String en = (String) r.get("textEn");
            srt.append(i + 1).append('\n')
               .append(ts(s)).append(" --> ").append(ts(e)).append('\n')
               .append(wrap(String.valueOf(r.get("text")), maxChars));
            if (en != null && !en.isBlank()) {
                srt.append('\n').append(wrap(en, maxCharsEn));
            }
            srt.append("\n\n");
        }
        Path out = Path.of(outS);
        if (out.getParent() != null) Files.createDirectories(out.getParent());
        Files.writeString(out, srt.toString(), StandardCharsets.UTF_8);

        Map<String, Object> d = new LinkedHashMap<>();
        d.put("out", out.toString());
        d.put("entries", rows.size());
        d.put("lastEnd", VoicePlugin.r2(lastEnd));
        d.put("source", src);

        // 对齐守卫：字幕末条 vs 整轨实测时长
        // 对齐口径：整轨 = 字幕末条 + tailSec（混音尾巴）。不把尾巴算进去会恒差 tailSec 而误判。
        double tailSec = VoicePlugin.num(args.get("tailSec"), tlTailSec);
        String audio = Json.strOr(args, "audio", null);
        if (audio != null && Files.isRegularFile(Path.of(audio))) {
            String ffmpeg = Json.strOr(args, "ffmpeg", "ffmpeg");
            double track = Proc.durationSec(ffmpeg, Path.of(audio));
            double expect = lastEnd + tailSec;
            double tol = VoicePlugin.num(args.get("toleranceSec"), 0.5);
            d.put("trackSec", VoicePlugin.r2(track));
            d.put("expectSec", VoicePlugin.r2(expect));
            d.put("deltaSec", VoicePlugin.r2(track - expect));
            if (track > 0 && Math.abs(track - expect) > tol) {
                d.put("why", "字幕末条+尾巴 " + VoicePlugin.r2(expect) + "s 与整轨 " + VoicePlugin.r2(track)
                        + "s 差 " + VoicePlugin.r2(Math.abs(track - expect)) + "s > 容差 " + tol
                        + "s（字幕会与声音错开）");
                if (Json.boolOr(args, "requireAlign", false)) return Capability.ActionResult.fail(d);
                d.put("warn", "字幕/音轨未对齐（未开 requireAlign，放行但留痕）");
            }
        }
        return Capability.ActionResult.pass(d);
    }

    // ── subtitle.burn ──
    // args: { video, srt, ffmpeg, out, fontName?, fontSize?(20), marginV?(60), outline?(2) }
    public static Capability.ActionResult burn(Map<String, Object> args) {
        String ffmpeg = Json.strOr(args, "ffmpeg", "ffmpeg");
        Path video = Path.of(Json.str(args, "video"));
        Path srt = Path.of(Json.str(args, "srt"));
        Path out = Path.of(Json.str(args, "out"));
        if (!Files.isRegularFile(video)) return Capability.ActionResult.fail(Map.of("why", "视频不存在: " + video));
        if (!Files.isRegularFile(srt)) return Capability.ActionResult.fail(Map.of("why", "字幕不存在: " + srt));

        List<String> cmd = burnCommand(ffmpeg, video, srt, out,
                Json.strOr(args, "fontName", "Microsoft YaHei"),
                (int) Json.longOr(args, "fontSize", 20),
                (int) Json.longOr(args, "marginV", 60),
                (int) Json.longOr(args, "outline", 2),
                Json.strOr(args, "preset", "veryfast"),
                Json.strOr(args, "crf", "19"));
        try { Files.createDirectories(out.getParent()); } catch (Exception ignored) { }

        Proc.Out o = Proc.run(cmd, null, null, 3600);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("cmd", cmd.toString());
        d.put("exit", o.code());
        d.put("stderrTail", o.errTail(12));
        if (o.code() != 0 || !Files.exists(out)) {
            d.put("why", "烧录失败 exit=" + o.code() + "（常见原因：字体名不存在 / 字幕文件编码非 UTF-8）");
            return Capability.ActionResult.fail(d);
        }
        d.put("out", out.toString());
        d.put("md5", Proc.md5(out));
        return Capability.ActionResult.pass(d);
    }

    /** 烧录命令（抽出供自检断言：转义是否正确）。 */
    public static List<String> burnCommand(String ffmpeg, Path video, Path srt, Path out,
                                    String fontName, int fontSize, int marginV, int outline,
                                    String preset, String crf) {
        String f = "subtitles=filename='" + escFilterPath(srt.toString())
                + "':force_style='" + escStyle("FontName=" + fontName + ",FontSize=" + fontSize
                + ",MarginV=" + marginV + ",Outline=" + outline + ",Alignment=2") + "'";
        return List.of(ffmpeg, "-y", "-i", video.toString(), "-vf", f,
                "-c:v", "libx264", "-preset", preset, "-crf", crf, "-c:a", "copy", out.toString());
    }

    /** 滤镜参数里的路径转义：\ → /，: → \:，' → \\'（滤镜用 : 与 ' 做分隔，不转会解析崩）。 */
    public static String escFilterPath(String p) {
        String s = p.replace("\\", "/");
        s = s.replace("'", "\\'");
        return s.replace(":", "\\:");
    }
    private static String escStyle(String s) { return s.replace("'", "\\'"); }

    // ── helpers ──

    /** 双语：textEn 缺失/空白时不放入行数据（旧行为完全一致）；非空白则 trim 后收录。 */
    private static void putEn(Map<String, Object> row, Object textEn) {
        if (textEn == null) return;
        String en = String.valueOf(textEn).trim();
        if (!en.isEmpty()) row.put("textEn", en);
    }

    public static String ts(double sec) {
        if (sec < 0) sec = 0;
        long ms = Math.round(sec * 1000.0);
        long h = ms / 3_600_000; ms -= h * 3_600_000;
        long m = ms / 60_000; ms -= m * 60_000;
        long s = ms / 1000; ms -= s * 1000;
        return String.format("%02d:%02d:%02d,%03d", h, m, s, ms);
    }

    /** 长句断行：先按标点断，再按 maxChars 硬切（避免一行到底出画）。 */
    public static String wrap(String text, int maxChars) {
        String t = text == null ? "" : text.trim();
        if (t.length() <= maxChars || maxChars <= 0) return t;
        StringBuilder sb = new StringBuilder();
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            line.append(c);
            boolean punct = "，。！？；：、,.!?;: ".indexOf(c) >= 0;
            if (line.length() >= maxChars || (punct && line.length() >= maxChars / 2)) {
                sb.append(line).append('\n');
                line.setLength(0);
            }
        }
        if (line.length() > 0) sb.append(line);
        return sb.toString().trim();
    }
}
