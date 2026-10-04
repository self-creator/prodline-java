package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;
import prodline.util.Proc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 三道门禁（58 号文档 §4）：
 *  G1 gates.shotDurations —— 逐镜实测时长落台账（不拦，供 G3/音轨对齐用；缺文件才 FAIL）
 *  G2 gates.audioSegments —— 音段核验（数量/新旧/命名，拦）
 *  G3 gates.final        —— 成片硬门禁（时长差/分辨率/字幕/素材版本戳/whisper，任一失败不出片）
 * 判据参数随插件走（"怎么做"），内容（路径/阈值覆盖）走项目 profile（"做什么"）。
 */
public final class GatesPlugin implements Capability {

    @Override public String name() { return "gates"; }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("gates.shotDurations", GatesPlugin::shotDurations);
        ctx.registerAction("gates.audioSegments", GatesPlugin::audioSegments);
        ctx.registerAction("gates.final", GatesPlugin::finalCheck);
        ctx.registerAction("gates.referenceGraph", ReferenceGraph::check);
        ctx.registerAction("gates.storyboard", StoryboardGate::check);
        ctx.registerAction("gates.requires", GatesPlugin::requires);
        ctx.registerAction("gates.novelConsistency", GatesPlugin::novelConsistency);
        // 2026-10-04 全量搬迁补齐：七阶段工作流门禁（旧协议 stage-gates 的 11 条规则型门禁）
        // 判据全在脚本侧，系统侧只做「参数透传 + 退出码判 PASS/FAIL + 留痕」。
        ctx.registerAction("gates.aiFlavor", a -> gateByName("aiFlavor", a));
        ctx.registerAction("gates.delivery", a -> gateByName("delivery", a));
        ctx.registerAction("gates.editing", a -> gateByName("editing", a));
        ctx.registerAction("gates.film", a -> gateByName("film", a));
        ctx.registerAction("gates.originality", a -> gateByName("originality", a));
        ctx.registerAction("gates.prompt", a -> gateByName("prompt", a));
        ctx.registerAction("gates.refset", a -> gateByName("refset", a));
        ctx.registerAction("gates.scene", a -> gateByName("scene", a));
        ctx.registerAction("gates.seam", a -> gateByName("seam", a));
        ctx.registerAction("gates.style", a -> gateByName("style", a));
        ctx.registerAction("gates.text", a -> gateByName("text", a));
        ctx.registerAction("gates.styleSheet", a -> gateByName("styleSheet", a));
    }

    /** 按名派发（自检也可直接调用，保证"注册了什么"与"验了什么"是同一条路径）。 */
    public static Capability.ActionResult gateByName(String gate, Map<String, Object> args) {
        return switch (gate) {
            case "aiFlavor" -> gate(args, "gate_ai_flavor.py", SPEC_AI_FLAVOR, "AI 味体检不通过");
            case "delivery" -> gate(args, "gate_delivery.py", SPEC_DELIVERY, "交付校验不通过");
            case "editing" -> gate(args, "gate_editing.py", SPEC_EDITING, "剪辑/剧本对账不通过");
            case "film" -> gate(args, "gate_film.py", SPEC_FILM, "成片门禁不通过");
            case "originality" -> gate(args, "gate_originality.py", SPEC_ORIGINALITY, "原创性校验不通过");
            case "prompt" -> gate(args, "gate_prompt.py", SPEC_PROMPT, "提示词体检不通过");
            case "refset" -> gate(args, "gate_refset.py", SPEC_REFSET, "参考集体检不通过");
            case "scene" -> gate(args, "gate_scene.py", SPEC_SCENE, "场景一致性不通过");
            case "seam" -> gate(args, "gate_seam.py", SPEC_SEAM, "接缝体检不通过");
            case "style" -> gate(args, "gate_style.py", SPEC_STYLE, "画风台账校验不通过");
            case "text" -> gate(args, "gate_text.py", SPEC_TEXT, "文本结构门禁不通过");
            case "styleSheet" -> gate(args, "_style_sheet.py", SPEC_STYLE_SHEET, "画风基线台账重算失败");
            default -> Capability.ActionResult.fail(Map.of("why", "未知门禁: " + gate));
        };
    }

    /** 按名取命令行（自检用）。 */
    public static List<String> gateCommandByName(String gate, Map<String, Object> args) {
        return switch (gate) {
            case "aiFlavor" -> ScriptBridge.cmd(args, "gate_ai_flavor.py", SPEC_AI_FLAVOR);
            case "delivery" -> ScriptBridge.cmd(args, "gate_delivery.py", SPEC_DELIVERY);
            case "editing" -> ScriptBridge.cmd(args, "gate_editing.py", SPEC_EDITING);
            case "film" -> ScriptBridge.cmd(args, "gate_film.py", SPEC_FILM);
            case "originality" -> ScriptBridge.cmd(args, "gate_originality.py", SPEC_ORIGINALITY);
            case "prompt" -> ScriptBridge.cmd(args, "gate_prompt.py", SPEC_PROMPT);
            case "refset" -> ScriptBridge.cmd(args, "gate_refset.py", SPEC_REFSET);
            case "scene" -> ScriptBridge.cmd(args, "gate_scene.py", SPEC_SCENE);
            case "seam" -> ScriptBridge.cmd(args, "gate_seam.py", SPEC_SEAM);
            case "style" -> ScriptBridge.cmd(args, "gate_style.py", SPEC_STYLE);
            case "text" -> ScriptBridge.cmd(args, "gate_text.py", SPEC_TEXT);
            case "styleSheet" -> ScriptBridge.cmd(args, "_style_sheet.py", SPEC_STYLE_SHEET);
            default -> List.of();
        };
    }

    // ── 七阶段门禁（规则型，判据在脚本侧）────────────────────────────────────
    // 统一入口：缺必填入参即 FAIL（不带着空值跑出个假 PASS），非零退出即 FAIL。
    private static Capability.ActionResult gate(Map<String, Object> args, String script,
                                                String[][] spec, String why) {
        Map<String, Object> d = new LinkedHashMap<>();
        for (String[] row : spec) {
            boolean reqFile = "R".equals(row[2]);       // R = 必填且必须是已存在的文件
            boolean reqVal = "r".equals(row[2]);        // r = 必填字符串（未必是文件）
            if (!reqFile && !reqVal) continue;
            String v = Json.strOr(args, row[0], null);
            if (v == null || v.isEmpty()) {
                d.put("why", script + " 缺少必填参数 " + row[0]);
                return Capability.ActionResult.fail(d);
            }
            if (reqFile && !Files.isRegularFile(Path.of(v))) {
                d.put("why", script + " 的 " + row[0] + " 不存在：" + v);
                return Capability.ActionResult.fail(d);
            }
        }
        return ScriptBridge.run(args, script, spec, 1800, why);
    }

    /** 构造门禁命令行（自检用：验证参数原样透传；命令拼装不得有隐式改写）。 */
    public static List<String> gateCommand(Map<String, Object> args, String script, String[][] spec) {
        return ScriptBridge.cmd(args, script, spec);
    }

    // kind "R" = 必填字符串（有值才传，且上面已校验存在）
    static final String[][] SPEC_AI_FLAVOR = {
            {"script", "--script", "R"}, {"boards", "--boards", "s"}, {"dialogue", "--dialogue", "s"},
            {"ep", "--ep", "I", "1"}, {"outdir", "--outdir", "s"}, {"strict", "--strict", "b"},
    };
    static final String[][] SPEC_DELIVERY = {
            {"pack", "--pack", "R"}, {"ep", "--ep", "r"}, {"filmGate", "--film-gate", "s"}, {"json", "--json", "b"},
    };
    static final String[][] SPEC_EDITING = {
            {"script", "--script", "R"}, {"boards", "--boards", "s"}, {"ep", "--ep", "I", "1"},
            {"outdir", "--outdir", "s"}, {"boardOnly", "--board-only", "b"},
    };
    static final String[][] SPEC_FILM = {
            {"film", "--film", "R"}, {"subs", "--subs", "s"}, {"dialogue", "--dialogue", "s"},
            {"expectDur", "--expect-dur", "f"}, {"ep", "--ep", "I", "1"},
            {"declaredStills", "--declared-stills", "s"}, {"stillsFile", "--stills-file", "s"},
            {"script", "--script", "s"}, {"outdir", "--outdir", "s"},
    };
    static final String[][] SPEC_ORIGINALITY = {
            {"provenance", "--provenance", "s"}, {"root", "--root", "s"}, {"outdir", "--outdir", "s"},
    };
    static final String[][] SPEC_PROMPT = {
            {"queue", "--queue", "R"}, {"script", "--script", "s"}, {"styleHint", "--style-hint", "s"},
            {"json", "--json", "b"},
    };
    static final String[][] SPEC_REFSET = {
            {"calib", "--calib", "b"}, {"char", "--char", "s"}, {"json", "--json", "s"},
    };
    static final String[][] SPEC_SCENE = {
            {"boards", "--boards", "R"}, {"shotsDir", "--shots-dir", "s"}, {"segList", "--seg-list", "s"},
            {"ep", "--ep", "i"}, {"json", "--json", "s"},
    };
    static final String[][] SPEC_SEAM = {
            {"ep", "--ep", "r"}, {"shotsDir", "--shots-dir", "s"}, {"jsonDir", "--json-dir", "s"},
            {"strict", "--strict", "b"}, {"types", "--types", "s"}, {"queue", "--queue", "s"},
    };
    static final String[][] SPEC_STYLE = {
            {"ep", "--ep", "I", "1"}, {"ledger", "--ledger", "s"}, {"jsonDir", "--json-dir", "s"},
            {"strict", "--strict", "b"}, {"sheet", "--sheet", "b"}, {"confirm", "--confirm", "P"},
            {"slots", "--slots", "s"}, {"noStats", "--no-stats", "b"},
    };
    static final String[][] SPEC_TEXT = {
            {"script", "--script", "R"}, {"boards", "--boards", "s"}, {"dialogue", "--dialogue", "s"},
            {"ep", "--ep", "I", "1"}, {"maxChars", "--max-chars", "i"}, {"maxOnscreen", "--max-onscreen", "i"},
            {"outdir", "--outdir", "s"},
    };
    static final String[][] SPEC_STYLE_SHEET = {
            {"ep", "--ep", "S", "1"}, {"shots", "--shots", "L"}, {"out", "--out", "s"},
            {"at", "--at", "F", "0.5"}, {"cols", "--cols", "I", "2"},
    };

    // ── gates.novelConsistency 小说↔分镜内容一致性门禁（2026-10-03 用户令：分镜写完必须复检） ──
    // args: {
    //   textDir      小说正文目录；novelFiles: [文件名,...] 本集依据的章节文件（支持 @paths）
    //   storyboard   分镜 JSON 路径（v1: shots[]{visual,narration} + chars{key:形态描述}）
    //   charNames    {charKey: 小说用名}——分镜角色键到小说人名的映射（缺省用 key 原样）
    //   anchors      [关键设定锚点词,...]——双向核对：须在小说与分镜(visual+narration)中同时出现
    //   narrationMinRatio    逐镜 narration 逐字命中小说的最低比例，低于 → WARN（默认 0.5；改写合法，留痕）
    //   requireNarrationMatch true → 命中率不足升 FAIL
    // }
    // FAIL：角色用名未在小说出现 / 锚点在小说无分镜（漏出镜）/ 锚点在分镜无小说（凭空发明）/ 文件缺失。
    // WARN：narration 逐字命中率不足（写进 PASS 数据，不拦——分镜台词允许改写）。
    public static Capability.ActionResult novelConsistency(Map<String, Object> args) {
        String textDir = Json.str(args, "textDir");
        String sbPath = Json.str(args, "storyboard");
        Path td = Path.of(textDir);
        if (!Files.isDirectory(td)) return Capability.ActionResult.fail(Map.of("why", "textDir 不存在: " + textDir));
        List<String> novelFiles = new ArrayList<>();
        for (Object o : Json.arrOr(args, "novelFiles")) novelFiles.add(String.valueOf(o));
        if (novelFiles.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "novelFiles 未配置——必须显式声明本集依据的章节文件"));
        List<Path> nf = new ArrayList<>();
        for (String f : novelFiles) {
            Path p = Path.of(f);
            if (!p.isAbsolute()) p = td.resolve(f);
            if (!Files.isRegularFile(p)) return Capability.ActionResult.fail(Map.of("why", "小说章节文件不存在: " + p));
            nf.add(p);
        }
        Path sb = Path.of(sbPath);
        if (!Files.isRegularFile(sb)) return Capability.ActionResult.fail(Map.of("why", "storyboard 不存在: " + sbPath));
        try {
            StringBuilder novel = new StringBuilder();
            for (Path p : nf) novel.append(Files.readString(p, StandardCharsets.UTF_8));
            String nt = novel.toString();
            Map<String, Object> sj = Json.parseObj(Files.readString(sb, StandardCharsets.UTF_8));
            StringBuilder sbText = new StringBuilder();
            int shots = 0;
            if (sj.get("shots") instanceof List<?> sl) {
                shots = sl.size();
                for (Object o : sl) {
                    if (!(o instanceof Map)) continue;
                    Map<?, ?> m = (Map<?, ?>) o;
                    for (String k : new String[]{"visual", "narration"})
                        if (m.get(k) != null) sbText.append(m.get(k)).append('\n');
                }
            }
            if (shots == 0) return Capability.ActionResult.fail(Map.of("why", "分镜 shots 为空"));
            String sbt = sbText.toString();

            List<String> bad = new ArrayList<>();
            List<String> warns = new ArrayList<>();
            // ① 角色用名必须在小说出现
            int charsChecked = 0;
            Map<String, Object> names = args.get("charNames") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            if (sj.get("chars") instanceof Map<?, ?> cm) {
                for (Object ok : cm.keySet()) {
                    String key = String.valueOf(ok);
                    String nm = names.containsKey(key) ? String.valueOf(names.get(key)) : key;
                    charsChecked++;
                    if (!nt.contains(nm)) bad.add("分镜角色「" + key + "」（小说用名 " + nm + "）未在小说文本出现");
                }
            }
            // ② 锚点双向核对
            int anchorsOk = 0;
            List<String> anchors = new ArrayList<>();
            for (Object o : Json.arrOr(args, "anchors")) anchors.add(String.valueOf(o));
            for (String a : anchors) {
                boolean inNovel = nt.contains(a);
                boolean inSb = sbt.contains(a);
                if (inNovel && inSb) { anchorsOk++; continue; }
                if (inNovel) bad.add("小说锚点未被分镜覆盖: " + a);
                else bad.add("分镜锚点无小说出处: " + a);
            }
            // ③ narration 逐字命中率（≥8 字才算有效句）
            int total = 0, hit = 0;
            List<String> misses = new ArrayList<>();
            if (sj.get("shots") instanceof List<?> sl) {
                for (Object o : sl) {
                    if (!(o instanceof Map)) continue;
                    Object nv = ((Map<?, ?>) o).get("narration");
                    if (nv == null) continue;
                    String s = String.valueOf(nv).trim();
                    if (s.length() < 8) continue;
                    total++;
                    if (nt.contains(s)) hit++;
                    else misses.add(clipN(s));
                }
            }
            double ratio = total == 0 ? 1.0 : (double) hit / total;
            boolean requireMatch = Json.boolOr(args, "requireNarrationMatch", false);
            double minR = narrationMinRatio(args);
            if (total > 0 && ratio < minR) {
                String msg = "narration 逐字命中率 " + String.format(java.util.Locale.ROOT, "%.0f%%", ratio * 100)
                        + " < " + String.format(java.util.Locale.ROOT, "%.0f%%", minR * 100) + "，未命中例: " + String.join(" / ", misses);
                if (requireMatch) bad.add(msg); else warns.add(msg);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("shots", shots);
            out.put("charsChecked", charsChecked);
            out.put("anchorsChecked", anchors.size());
            out.put("anchorsOk", anchorsOk);
            out.put("narrationTotal", total);
            out.put("narrationHit", hit);
            out.put("novelFiles", novelFiles);
            if (!bad.isEmpty()) {
                out.put("violations", bad);
                out.put("why", "小说↔分镜一致性未过（" + bad.size() + " 项）");
                return Capability.ActionResult.fail(out);
            }
            if (!warns.isEmpty()) out.put("warns", warns);
            out.put("note", "小说↔分镜一致性通过（角色 " + charsChecked + " / 锚点 " + anchorsOk + "/" + anchors.size()
                    + " / narration 命中 " + hit + "/" + total + "）");
            return Capability.ActionResult.pass(out);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "解析失败: " + e));
        }
    }

    private static double narrationMinRatio(Map<String, Object> args) {
        if (args.get("narrationMinRatio") instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(String.valueOf(args.get("narrationMinRatio"))); }
        catch (Exception e) { return 0.5; }
    }

    private static String clipN(String s) {
        return s.length() > 30 ? s.substring(0, 30) + "…" : s;
    }


    // ── gates.requires 内容包存在性检查（源自 prodline-capability flow-run "check" 阶段契约，取优移植） ──
    // args: { requires: [path, ...] }（支持 @paths.xxx 引用，引擎深替换）
    // fail-closed：任一缺失 → FAIL 并**列出全部缺失项**——创意/素材没就绪，后续环节不启动，
    // 绝不"跳过继续"（把"素材没就绪"静默变成"糊片交付"是 2026-10-03 首发出片事故的根因）。
    // 定位：这是**最便宜的检查**（纯 exists），按"风险前移"放工作流最前段。
    public static Capability.ActionResult requires(Map<String, Object> args) {
        List<String> missing = new ArrayList<>();
        int n = 0;
        for (Object o : Json.arrOr(args, "requires")) {
            String p = String.valueOf(o);
            n++;
            if (!Files.exists(Path.of(p))) missing.add(p);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checked", n);
        if (!missing.isEmpty()) {
            out.put("missing", missing);
            out.put("why", "内容包缺失（fail-closed——创意/素材没就绪，后续环节不启动）: " + missing);
            return Capability.ActionResult.fail(out);
        }
        return Capability.ActionResult.pass(out);
    }

    // ── G1 逐镜时长对账 ─────────────────────────────────────────────────────
    // args: { shotsDir, shotsPrefix="sr", shotsSuffix=".mp4", fps, storyboard?, framesDefault, ffmpeg? }
    // ⚠ 本机 JDK 含捕获组的正则一律匹配失败（环境魔改，见 README）→ 镜号用前缀/后缀手工解析，零正则。
    public static Capability.ActionResult shotDurations(Map<String, Object> args) {
        String dir = Json.str(args, "shotsDir");
        String prefix = Json.strOr(args, "shotsPrefix", "sr");
        String suffix = Json.strOr(args, "shotsSuffix", ".mp4");
        long fps = Json.longOr(args, "fps", 16);
        long framesDefault = Json.longOr(args, "framesDefault", 96);
        String ffmpeg = Json.strOr(args, "ffmpeg", "ffmpeg");
        Path d = Path.of(dir);
        if (!Files.isDirectory(d)) return Capability.ActionResult.fail(Map.of("why", "shotsDir 不存在: " + dir));
        // B13：fps<=0 时 frames/fps = Infinity/NaN，偏差判定会静默失效（实测"全 PASS"的假绿）→ 配置错误显式 FAIL
        if (fps <= 0) return Capability.ActionResult.fail(Map.of("why",
                "fps 配置非法(= " + fps + ")：必须为正数，否则计划时长 frames/fps 为 Infinity/NaN、偏差判定失效"));

        Map<Integer, Long> framesByShot = new LinkedHashMap<>();
        String storyboard = Json.strOr(args, "storyboard", null);
        if (storyboard != null) {
            try {
                Map<String, Object> sb = Json.parseObj(Files.readString(Path.of(storyboard)));
                int i = 1;
                for (Object o : Json.arr(sb, "shots")) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> shot = (Map<String, Object>) o;
                    framesByShot.put(i++, Json.longOr(shot, "frames", framesDefault));
                }
            } catch (Exception e) {
                return Capability.ActionResult.fail(Map.of("why", "分镜表解析失败: " + e));
            }
        }

        Map<Integer, Double> actualByShot = new LinkedHashMap<>();
        Map<Integer, String> fileByShot = new LinkedHashMap<>();
        // B5：sr1_extra.mp4 与 sr1.mp4 的数字中缀都解析成 1 —— 旧实现后写覆盖先写，
        // 结果时长取错文件、缺镜检测被掩盖。命中同一镜号的多个文件 = 直接 FAIL 并点名。
        List<String> conflicts = new ArrayList<>();
        try (Stream<Path> ls = Files.list(d)) {
            ls.forEach(f -> {
                String n = f.getFileName().toString();
                if (!n.startsWith(prefix) || !n.endsWith(suffix)) return;
                String mid = n.substring(prefix.length(), n.length() - suffix.length());
                int us = mid.indexOf('_');
                String num = us >= 0 ? mid.substring(0, us) : mid;
                if (num.isEmpty() || !num.chars().allMatch(Character::isDigit)) return;
                int shotNo = Integer.parseInt(num);
                String prev = fileByShot.put(shotNo, n);
                if (prev != null && !prev.equals(n)) {
                    conflicts.add("shot" + shotNo + " ← [" + prev + " , " + n + "]");
                    return;  // 绝不静默覆盖（镜号判据已不可信）
                }
                actualByShot.put(shotNo, Proc.durationSec(ffmpeg, f));
            });
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "shotsDir 读取失败: " + e));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        if (!conflicts.isEmpty()) {
            out.put("conflicts", conflicts);
            out.put("why", "镜号解析冲突（同一镜号命中多个文件，时长判据不可信）: " + conflicts
                    + " —— 请清理/改名多余文件（如 sr1_extra 与 sr1 同时存在）");
            return Capability.ActionResult.fail(out);
        }
        List<String> missing = new ArrayList<>();
        List<String> deviations = new ArrayList<>();
        int found = 0;
        int maxShot = framesByShot.isEmpty() ? 0 : framesByShot.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
        for (int i = 1; i <= maxShot; i++) {
            Double actual = actualByShot.get(i);
            if (actual == null || actual < 0) { missing.add("shot" + i); continue; }
            found++;
            out.put("shot" + i + ".sec", round2(actual));
            if (framesByShot.containsKey(i)) {
                double plan = framesByShot.get(i) / (double) fps;
                if (Math.abs(actual - plan) / plan > 0.15) {
                    deviations.add("shot" + i + ": 计划" + round2(plan) + "s 实测" + round2(actual) + "s");
                }
            }
        }
        out.put("found", found);
        out.put("deviations", deviations);
        if (!missing.isEmpty()) {
            out.put("why", "缺镜文件: " + missing);
            return Capability.ActionResult.fail(out);
        }
        return Capability.ActionResult.pass(out);
    }

    // ── G2 音段核验 ─────────────────────────────────────────────────────────
    // args: { audioDir, pattern, expectedCount, requireTag?, runTag?, freshMinutes? }
    public static Capability.ActionResult audioSegments(Map<String, Object> args) {
        String dir = Json.str(args, "audioDir");
        long expected = Json.longOr(args, "expectedCount", -1);
        boolean requireTag = Json.boolOr(args, "requireTag", false);
        String runTag = Json.strOr(args, "runTag", "");
        long freshMin = Json.longOr(args, "freshMinutes", 720);
        Path d = Path.of(dir);
        if (!Files.isDirectory(d)) return Capability.ActionResult.fail(Map.of("why", "audioDir 不存在: " + dir));

        // ⚠ 本机 JDK 正则引擎不可信（特定 pattern/输入组合静默 no-match，见 README）
        //   ——音段识别改用 前缀+数字中缀+后缀 手工解析，零正则
        // args: segments: [{"prefix":"nar","suffix":".mp3"}, ...]
        record Seg(String prefix, String suffix) {}
        List<Seg> segs = new ArrayList<>();
        for (Object o : Json.arrOr(args, "segments")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) o;
            segs.add(new Seg(Json.str(m, "prefix"), Json.str(m, "suffix")));
        }
        if (segs.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "audioSegments 缺 segments"));
        List<String> matched = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        List<String> untagged = new ArrayList<>();
        List<String> foreign = new ArrayList<>();
        long now = System.currentTimeMillis();
        try (Stream<Path> ls = Files.list(d)) {
            ls.filter(Files::isRegularFile).forEach(f -> {
                String n = f.getFileName().toString();
                try {
                    boolean isSeg = false;
                    for (Seg sg : segs) {
                        if (n.length() > sg.prefix().length() + sg.suffix().length()
                                && n.startsWith(sg.prefix()) && n.endsWith(sg.suffix())) {
                            String mid = n.substring(sg.prefix().length(), n.length() - sg.suffix().length());
                            if (!mid.chars().allMatch(Character::isDigit)) continue;
                            isSeg = true;
                            break;
                        }
                    }
                    if (isSeg) {
                        matched.add(n);
                        if (requireTag && !n.startsWith(runTag)) untagged.add(n);
                        long ageMin = (now - Files.getLastModifiedTime(f).toMillis()) / 60000;
                        if (ageMin > freshMin) stale.add(n + "(" + ageMin + "min)");
                    } else {
                        long ageMin = (now - Files.getLastModifiedTime(f).toMillis()) / 60000;
                        if (ageMin > freshMin) foreign.add(n + "(" + ageMin + "min)"); // 旧残留=本次事故来源，必须可见
                    }
                } catch (Exception ignored) { }
            });
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "audioDir 读取失败: " + e));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("matched", matched.size());
        out.put("foreignOld", foreign);
        out.put("stale", stale);
        out.put("untagged", untagged);
        if (expected >= 0 && matched.size() != expected) {
            out.put("why", "音段数量不符: 期望 " + expected + " 实测 " + matched.size()
                    + (foreign.isEmpty() ? "" : "；旧残留: " + foreign));
            return Capability.ActionResult.fail(out);
        }
        if (!stale.isEmpty()) { out.put("why", "音段过旧(非本次产物?): " + stale); return Capability.ActionResult.fail(out); }
        if (!untagged.isEmpty()) { out.put("why", "音段缺 runTag 前缀: " + untagged); return Capability.ActionResult.fail(out); }
        if (!foreign.isEmpty()) out.put("warn", "发现旧残留文件（未拦，但必须人工清理）: " + foreign);
        return Capability.ActionResult.pass(out);
    }

    // ── G3 成片硬门禁 ───────────────────────────────────────────────────────
    // args: { video, audio, ffmpeg, toleranceSec, expectResolution?, subtitle?,
    //         storyboard?, charRefsDir?, expectedAssetStamp?, transcript?, requireWhisper? }
    public static Capability.ActionResult finalCheck(Map<String, Object> args) {
        String ffmpeg = Json.strOr(args, "ffmpeg", "ffmpeg");
        Map<String, Object> out = new LinkedHashMap<>();
        Path video = Path.of(Json.str(args, "video"));
        Path audio = Path.of(Json.str(args, "audio"));
        if (!Files.exists(video)) return Capability.ActionResult.fail(Map.of("why", "成片不存在: " + video));
        if (!Files.exists(audio)) return Capability.ActionResult.fail(Map.of("why", "音轨不存在: " + audio));

        // ① 时长差
        double vdur = Proc.durationSec(ffmpeg, video);
        double adur = Proc.durationSec(ffmpeg, audio);
        out.put("videoSec", round2(vdur));
        out.put("audioSec", round2(adur));
        double tol = args.get("toleranceSec") instanceof Number n ? n.doubleValue() : 0.5;
        if (vdur < 0 || adur < 0) return Capability.ActionResult.fail(Map.of("why", "时长实测失败（ffmpeg 读不出）"));
        if (!withinTolerance(vdur, adur, tol)) {
            out.put("why", String.format("音画错位: 视频 %.2fs vs 音轨 %.2fs（容差 %.2fs）", vdur, adur, tol));
            return Capability.ActionResult.fail(out);
        }

        // ② 分辨率
        String expectRes = Json.strOr(args, "expectResolution", null);
        if (expectRes != null) {
            String res = Proc.videoResolution(ffmpeg, video);
            out.put("resolution", res);
            if (!expectRes.equals(res)) {
                out.put("why", "分辨率不符: 期望 " + expectRes + " 实测 " + res);
                return Capability.ActionResult.fail(out);
            }
        }

        // ③ 字幕
        String sub = Json.strOr(args, "subtitle", null);
        if (sub != null && !Files.exists(Path.of(sub))) {
            out.put("why", "字幕文件不存在: " + sub);
            return Capability.ActionResult.fail(out);
        }

        // ④ 素材版本戳（分镜表 + 角色参考图 —— 防"旧脸进成片"复发）
        String sbPath = Json.strOr(args, "storyboard", null);
        String stamp = null;
        if (sbPath != null) {
            stamp = assetStamp(Path.of(sbPath),
                    Json.strOr(args, "charRefsDir", null) == null ? null : Path.of(Json.strOr(args, "charRefsDir", null)));
            if (stamp == null) return Capability.ActionResult.fail(Map.of("why",
                    "素材版本戳计算失败（不可读素材的具体文件名见上一行 [gates] 日志）"));
            out.put("assetStamp", stamp);
            String expected = Json.strOr(args, "expectedAssetStamp", null);
            if (expected != null && !expected.equals(stamp)) {
                out.put("why", "素材版本漂移：成片所用素材与已验收版本不一致（防旧定妆照复发）。"
                        + " 期望 " + expected + " 实测 " + stamp);
                return Capability.ActionResult.fail(out);
            }
        }

        // ⑤ 台词转写核验（whisper 走外部流程，产物落 txt 后传入比对）
        String transcript = Json.strOr(args, "transcript", null);
        String sbPath2 = Json.strOr(args, "storyboard", null);
        if (transcript != null && sbPath2 != null) {
            try {
                String txt = Files.readString(Path.of(transcript));
                List<String> missing = missingDialogues(Json.parseObj(Files.readString(Path.of(sbPath2))), txt);
                out.put("missingDialogues", missing);
                if (!missing.isEmpty()) {
                    out.put("why", "音轨里听不到这些台词: " + missing);
                    return Capability.ActionResult.fail(out);
                }
            } catch (Exception e) {
                return Capability.ActionResult.fail(Map.of("why", "台词比对失败: " + e));
            }
        } else if (Json.boolOr(args, "requireWhisper", false)) {
            out.put("why", "UNVERIFIED：requireWhisper=true 但未提供 transcript（不许读成通过）");
            return Capability.ActionResult.fail(out);
        } else {
            out.put("whisper", "UNVERIFIED（未提供转写文件，且未要求强制）");
        }

        return Capability.ActionResult.pass(out);
    }

    /** 手工数正则里的捕获组：'(' 且非转义且非 '(?' —— 本机 JDK 没有 Pattern.groupCount()。 */
    static boolean hasCaptureGroup(String regex) {
        for (int i = 0; i < regex.length(); i++) {
            char c = regex.charAt(i);
            if (c == '\\') { i++; continue; }
            if (c == '(' && (i + 1 >= regex.length() || regex.charAt(i + 1) != '?')) return true;
        }
        return false;
    }

    // ── 纯函数（供 selftest 直接测） ────────────────────────────────────────
    public static boolean withinTolerance(double videoSec, double audioSec, double toleranceSec) {
        return Math.abs(videoSec - audioSec) <= toleranceSec;
    }

    public static String normalize(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) {
            if ((c >= 0x4E00 && c <= 0x9FA5) || Character.isLetterOrDigit(c)) b.append(c);
        }
        return b.toString();
    }

    /** 台词清单里每一句都必须能在转写文本里找到（归一化后包含）。 */
    public static List<String> missingDialogues(Map<String, Object> storyboard, String transcript) {
        List<String> missing = new ArrayList<>();
        String norm = normalize(transcript);
        int i = 0;
        for (Object o : Json.arr(storyboard, "shots")) {
            i++;
            @SuppressWarnings("unchecked")
            Map<String, Object> shot = (Map<String, Object>) o;
            if (!(shot.get("dialogue") instanceof List<?> dl)) continue;
            for (Object d : dl) {
                if (!(d instanceof Map<?, ?> dm)) continue;
                Object text = ((Map<?, ?>) dm).get("text");
                if (!(text instanceof String t)) continue;
                String n = normalize(t);
                if (!n.isEmpty() && !norm.contains(n)) missing.add("shot" + i + ": " + t);
            }
        }
        return missing;
    }

    /** 素材版本戳 = md5(分镜表) + Σ md5(角色参考图)，任一素材改动 → 戳变。 */
    public static String assetStamp(Path storyboard, Path charRefsDir) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            md.update(Files.readAllBytes(storyboard));
            if (charRefsDir != null && Files.isDirectory(charRefsDir)) {
                try (Stream<Path> ls = Files.list(charRefsDir)) {
                    List<Path> imgs = ls.filter(f -> {
                        String n = f.getFileName().toString().toLowerCase();
                        return n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg");
                    }).sorted(Comparator.comparing(f -> f.getFileName().toString())).toList();
                    for (Path f : imgs) {
                        String m = Proc.md5(f);
                        // B10：md5 失败返回 null，直接 getBytes() 会 NPE 并被 catch 成笼统的
                        // "素材版本戳计算失败"——定位不到是哪张图。判空 + 点名后再返回 null（仍 fail-closed）。
                        if (m == null) {
                            System.err.println("[gates] 素材版本戳失败：角色参考图不可读 → " + f);
                            return null;
                        }
                        md.update(m.getBytes());
                    }
                }
            }
            StringBuilder b = new StringBuilder();
            for (byte x : md.digest()) b.append(String.format("%02x", x));
            return b.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
}
