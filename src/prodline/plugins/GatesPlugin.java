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
 *  G1 gates.shotDurations —— 逐镜实测时长落台账（供 G3/音轨对齐用；
 *                           无 storyboard / 一个镜头都没量到才 FAIL——空集合不得报 PASS）
 *  G2 gates.audioSegments —— 音段核验（数量/新旧/命名，拦）
 *  G3 gates.final        —— 成片硬门禁（时长差/分辨率/字幕/素材版本戳/whisper，任一失败不出片）
 *                           其中字幕只做**结构**判据（存在/非空/条数/末条不超音轨），
 *                           逐句时间对齐属 subtitle 阶段，此处不假装已检（未配置则记 UNVERIFIED）。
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
        // 参考图绑定专项门禁（2026-10-06 起始帧缺绑事故）：与 G0 第⑤判据同源（StoryboardGate.pictureErrors），
        // 但只吃 storyboard 一个必填、不引入 charsDir/scenesDir/visualBasis 依赖 —— 供 refs 出片流在
        // 「不把老项目挡在门外」的前提下把起始帧静默丢失拦在 gen 之前。详见 StoryboardGate.checkPictureRefs。
        ctx.registerAction("gates.pictureRefs", StoryboardGate::checkPictureRefs);
        ctx.registerAction("gates.requires", GatesPlugin::requires);
        ctx.registerAction("gates.novelConsistency", GatesPlugin::novelConsistency);
        // 2026-10-08 加：剧本大纲"机器自检 + 人工签核"两段式卡点。
        // 起因：本项目正文先于大纲产出（写太快），而"大纲合格"此前无任何机器判据 →
        // 大纲是"改一次省十万字"的地方，必须先用 gates.outline 锁内容，再用 gates.approval 锁人。
        ctx.registerAction("gates.outline", GatesPlugin::outline);
        ctx.registerAction("gates.approval", GatesPlugin::approval);
        // 2026-10-09 加：事件图谱门禁（借鉴 Toonflow 章节事件图谱）。模块一「创意→小说」收官
        // 产出 novel-events.json（结构校验），模块二「小说→成片」开工前核验分镜溯源
        // （每镜 events 引用必须落图内）与分集地图覆盖（悬空事件即 FAIL）。
        ctx.registerAction("gates.eventGraph", EventGraph::check);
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

    /**
     * 按名取命令行（自检用）。
     * 一概经 {@link #cliSpec}：本插件的 kind {@code D}（必填目录）只在 {@link #gate} 里校验，
     * 转到命令行拼装时必须映射成 ScriptBridge 认识的 kind——否则 {@code gateCommandByName} 会抛
     * "未知参数 kind: D"（自检与实跑走的是同一条路径，这里也必须一致）。
     */
    public static List<String> gateCommandByName(String gate, Map<String, Object> args) {
        return switch (gate) {
            case "aiFlavor" -> ScriptBridge.cmd(args, "gate_ai_flavor.py", cliSpec(SPEC_AI_FLAVOR));
            case "delivery" -> ScriptBridge.cmd(args, "gate_delivery.py", cliSpec(SPEC_DELIVERY));
            case "editing" -> ScriptBridge.cmd(args, "gate_editing.py", cliSpec(SPEC_EDITING));
            case "film" -> ScriptBridge.cmd(args, "gate_film.py", cliSpec(SPEC_FILM));
            case "originality" -> ScriptBridge.cmd(args, "gate_originality.py", cliSpec(SPEC_ORIGINALITY));
            case "prompt" -> ScriptBridge.cmd(args, "gate_prompt.py", cliSpec(SPEC_PROMPT));
            case "refset" -> ScriptBridge.cmd(args, "gate_refset.py", cliSpec(SPEC_REFSET));
            case "scene" -> ScriptBridge.cmd(args, "gate_scene.py", cliSpec(SPEC_SCENE));
            case "seam" -> ScriptBridge.cmd(args, "gate_seam.py", cliSpec(SPEC_SEAM));
            case "style" -> ScriptBridge.cmd(args, "gate_style.py", cliSpec(SPEC_STYLE));
            case "text" -> ScriptBridge.cmd(args, "gate_text.py", cliSpec(SPEC_TEXT));
            case "styleSheet" -> ScriptBridge.cmd(args, "_style_sheet.py", cliSpec(SPEC_STYLE_SHEET));
            default -> List.of();
        };
    }

    // ── 七阶段门禁（规则型，判据在脚本侧）────────────────────────────────────
    // 统一入口：缺必填入参即 FAIL（不带着空值跑出个假 PASS），非零退出即 FAIL。
    // 取值一律走 ScriptBridge.str（宽松 String.valueOf）——JSON 里集号常写成数字
    //（ScriptBridge.java 注释原文："集号写成 2 而非 \"2\""，"ep": 2 会被严格取值判成
    //  "缺少必填参数"，那是幽灵 FAIL）。
    private static Capability.ActionResult gate(Map<String, Object> args, String script,
                                                String[][] spec, String why) {
        Map<String, Object> d = new LinkedHashMap<>();
        for (String[] row : spec) {
            String kind = row[2];
            boolean reqFile = "R".equals(kind);         // R = 必填且必须是已存在的文件
            boolean reqDir = "D".equals(kind);          // D = 必填且必须是已存在的目录
            boolean reqVal = "r".equals(kind);          // r = 必填字符串（未必是文件）
            if (!reqFile && !reqVal && !reqDir) continue;
            String v = ScriptBridge.str(args, row[0], null);
            if (v == null || v.isEmpty()) {
                d.put("why", script + " 缺少必填参数 " + row[0]);
                return Capability.ActionResult.fail(d);
            }
            if (reqFile && !Files.isRegularFile(Path.of(v))) {
                d.put("why", script + " 的 " + row[0] + " 不存在：" + v);
                return Capability.ActionResult.fail(d);
            }
            if (reqDir && !Files.isDirectory(Path.of(v))) {
                d.put("why", script + " 的 " + row[0] + " 不是已存在的目录：" + v);
                return Capability.ActionResult.fail(d);
            }
        }
        return ScriptBridge.run(args, script, cliSpec(spec), 1800, why);
    }

    /**
     * 本插件自定义 kind → ScriptBridge 认识的 kind。
     * {@code D} 的取值/透传语义与 {@code r} 完全一致（脚本侧只拿到值），差别只在**入参校验**；
     * 校验放在本插件里，就不必去改 ScriptBridge 的 switch（那里加 kind 才是跨写域改动）。
     */
    private static String[][] cliSpec(String[][] spec) {
        String[][] out = new String[spec.length][];
        for (int i = 0; i < spec.length; i++) {
            String[] row = spec[i].clone();
            if ("D".equals(row[2])) row[2] = "r";
            out[i] = row;
        }
        return out;
    }

    /** 构造门禁命令行（自检用：验证参数原样透传；命令拼装不得有隐式改写）。 */
    public static List<String> gateCommand(Map<String, Object> args, String script, String[][] spec) {
        return ScriptBridge.cmd(args, script, cliSpec(spec));
    }

    // kind "R" = 必填字符串（有值才传，且上面已校验存在）
    static final String[][] SPEC_AI_FLAVOR = {
            {"script", "--script", "R"}, {"boards", "--boards", "s"}, {"dialogue", "--dialogue", "s"},
            {"ep", "--ep", "I", "1"}, {"outdir", "--outdir", "s"}, {"strict", "--strict", "b"},
    };
    // pack 是**交付包目录**（脚本侧 gate_delivery.py 写明 "--pack 交付包目录" 且用 is_dir() 判定）——
    // 旧规格写成 "R"（必须是已存在的普通文件）→ 按文档用法该门禁**永远假红**；
    // 假红会把门禁训练成"没人看/被绕过"，与假绿同害。
    static final String[][] SPEC_DELIVERY = {
            {"pack", "--pack", "D"}, {"ep", "--ep", "r"}, {"filmGate", "--film-gate", "s"}, {"json", "--json", "b"},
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
        String textDir = Json.strOr(args, "textDir", null);
        String sbPath = Json.strOr(args, "storyboard", null);
        if (textDir == null || textDir.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 textDir"));
        if (sbPath == null || sbPath.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 storyboard"));
        // 阈值解析先做：非法阈值不得静默取默认（那等于把判据换成另一个阈值，还查不出来）
        double minR = narrationMinRatio(args);
        if (Double.isNaN(minR)) {
            return Capability.ActionResult.fail(Map.of("why",
                    "narrationMinRatio 配置非法: " + args.get("narrationMinRatio") + "（需为 0~1 之间的数；不得静默取默认 0.5）"));
        }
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
            //    只在**提供了映射**时才敢判：charNames 缺键时拿 charKey 当小说用名去比对，
            //    只要角色键与小说人名写法不同就报"未在小说文本出现"——那是幽灵 FAIL。
            int charsChecked = 0;
            int charsUnmapped = 0;
            Map<String, Object> names = args.get("charNames") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            if (sj.get("chars") instanceof Map<?, ?> cm) {
                for (Object ok : cm.keySet()) {
                    String key = String.valueOf(ok);
                    if (!names.containsKey(key)) {
                        charsUnmapped++;
                        warns.add("分镜角色「" + key + "」未提供小说用名映射（charNames 缺该键）——本条未核对，需人工确认");
                        continue;
                    }
                    String nm = String.valueOf(names.get(key));
                    charsChecked++;
                    if (!nt.contains(nm)) bad.add("分镜角色「" + key + "」（小说用名 " + nm + "）未在小说文本出现");
                }
            }
            // ② 锚点双向核对（空 anchors 整块判据会消失 → FAIL：不许 0/0 报"通过"）
            int anchorsOk = 0;
            List<String> anchors = new ArrayList<>();
            for (Object o : Json.arrOr(args, "anchors")) anchors.add(String.valueOf(o));
            if (anchors.isEmpty()) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("anchorsCheck", "UNVERIFIED（未配置 anchors：双向核对一条都没做）");
                d.put("why", "anchors 未配置——锚点双向核对是本门禁的核心判据之一，"
                        + "\"没配置\"不得与\"核对通过\"同形（0/0 不是通过）");
                return Capability.ActionResult.fail(d);
            }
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
            // total==0（没有一句 ≥8 字的 narration）时旧实现 ratio=1.0 → 恒真通过。
            // 一句都没比过就不许报"命中率达标"：记 UNVERIFIED；只有显式 requireNarrationMatch 才升级为 FAIL。
            boolean requireMatch = Json.boolOr(args, "requireNarrationMatch", false);
            String narrationCheck;
            double ratio = -1;
            if (total == 0) {
                narrationCheck = "UNVERIFIED（没有 ≥8 字的 narration 可比对，命中率未计算）";
                if (requireMatch) {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("narrationCheck", narrationCheck);
                    d.put("why", "requireNarrationMatch=true 但一条 narration 都没比过（不许读成通过）");
                    return Capability.ActionResult.fail(d);
                }
            } else {
                ratio = (double) hit / total;
                narrationCheck = "checked（命中 " + hit + "/" + total + "）";
                if (ratio < minR) {
                    String msg = "narration 逐字命中率 " + String.format(java.util.Locale.ROOT, "%.0f%%", ratio * 100)
                            + " < " + String.format(java.util.Locale.ROOT, "%.0f%%", minR * 100) + "，未命中例: " + String.join(" / ", misses);
                    if (requireMatch) bad.add(msg); else warns.add(msg);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("shots", shots);
            out.put("charsChecked", charsChecked);
            out.put("charsUnmapped", charsUnmapped);
            out.put("anchorsChecked", anchors.size());
            out.put("anchorsOk", anchorsOk);
            out.put("narrationTotal", total);
            out.put("narrationHit", hit);
            out.put("narrationCheck", narrationCheck);
            out.put("novelFiles", novelFiles);
            if (!bad.isEmpty()) {
                out.put("violations", bad);
                out.put("why", "小说↔分镜一致性未过（" + bad.size() + " 项）");
                if (!warns.isEmpty()) out.put("warns", warns);
                return Capability.ActionResult.fail(out);
            }
            if (!warns.isEmpty()) out.put("warns", warns);
            out.put("note", "小说↔分镜一致性通过（角色 " + charsChecked + " 已核 / " + charsUnmapped + " 未提供映射"
                    + " / 锚点 " + anchorsOk + "/" + anchors.size()
                    + " / narration " + (total == 0 ? "UNVERIFIED" : hit + "/" + total) + "）");
            return Capability.ActionResult.pass(out);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "解析失败: " + e));
        }
    }

    /** 阈值解析：缺省 0.5；给了但非数字/越界 → NaN（调用方 FAIL）——静默取默认会把写错的配置换成另一条判据。 */
    private static double narrationMinRatio(Map<String, Object> args) {
        Object v = args.get("narrationMinRatio");
        if (v == null) return 0.5;
        double d;
        if (v instanceof Number n) d = n.doubleValue();
        else {
            try { d = Double.parseDouble(String.valueOf(v).trim()); }
            catch (Exception e) { return Double.NaN; }
        }
        if (Double.isNaN(d) || Double.isInfinite(d) || d < 0 || d > 1) return Double.NaN;
        return d;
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
        List<Object> reqs = Json.arrOr(args, "requires");
        Map<String, Object> out = new LinkedHashMap<>();
        // 空列表 = 全链最前面那道 fail-closed 关卡没配置。旧实现 checked=0 直接 PASS，
        // 于是"没配置"与"检查通过"同形（门禁消失得无影无踪）→ 必须 FAIL 点名。
        if (reqs.isEmpty()) {
            out.put("checked", 0);
            out.put("why", "requires 未配置（空列表）：内容包存在性检查是 fail-closed 关卡，"
                    + "\"没配置\"不得报成\"检查通过\"——请补 requires 清单，或删掉这个 stage");
            return Capability.ActionResult.fail(out);
        }
        List<String> missing = new ArrayList<>();
        int n = 0;
        for (Object o : reqs) {
            String p = String.valueOf(o);
            n++;
            if (!Files.exists(Path.of(p))) missing.add(p);
        }
        out.put("checked", n);
        if (!missing.isEmpty()) {
            out.put("missing", missing);
            out.put("why", "内容包缺失（fail-closed——创意/素材没就绪，后续环节不启动）: " + missing);
            return Capability.ActionResult.fail(out);
        }
        return Capability.ActionResult.pass(out);
    }

    // ── 大纲门禁（2026-10-08 加：剧本大纲先过机器自检，再进人工审核） ──────────
    // args: { outline, minChars=800, requiredSections=[...] }
    // 三判据全过才 PASS：① 大纲文件存在 ② 中文字数达标 ③ 必备小节关键词全部出现。
    // 为什么必做：此前"大纲合格"没有任何机器判据，全靠人读——人一忙，"跳过大纲"就成了默认；
    // 而大纲是全书唯一"改一次省十万字"的地方，它没锁死之前，任何下游产出都是白费。
    public static Capability.ActionResult outline(Map<String, Object> args) {
        String outlinePath = Json.strOr(args, "outline", null);
        if (outlinePath == null || outlinePath.isBlank()) {
            return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 outline（大纲文件路径）"));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        Path p = Path.of(outlinePath);
        if (!Files.isRegularFile(p)) {
            out.put("why", "大纲文件不存在: " + outlinePath);
            return Capability.ActionResult.fail(out);
        }
        String text;
        try {
            text = Files.readString(p, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "大纲读取失败: " + e));
        }
        long minChars = Json.longOr(args, "minChars", 800);
        int cjk = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= 0x4E00 && ch <= 0x9FA5) cjk++;
        }
        List<Object> sections = new ArrayList<>();
        Object rawSections = args.get("requiredSections");
        // 兼容两种写法：数组（流内字面量 / flow.args 覆盖）与分隔字符串（@paths 引用只能给字符串）。
        // 起因（2026-10-08 实测）：引擎的 @paths 深替换**只对字符串生效**（WorkflowEngine.substString），
        // 于是 profile.paths 里的数组经 "@paths.xxx" 引用进来会变成字符串 "[a, b]"，
        // 直接 Json.arrOr 抛「字段不是数组」⇒ stage ERROR。这里按分隔符剥一层，引用与字面量都能用。
        if (rawSections instanceof List<?> l) {
            sections.addAll(l);
        } else if (rawSections instanceof String s && !s.isBlank()) {
            for (String part : s.split("[,，、;；|]")) {
                if (!part.isBlank()) sections.add(part.trim());
            }
        }
        List<String> missing = new ArrayList<>();
        for (Object o : sections) {
            String s = String.valueOf(o);
            if (!s.isBlank() && !text.contains(s)) missing.add(s);
        }
        List<String> problems = new ArrayList<>();
        if (cjk < minChars) problems.add("大纲字数不足：" + cjk + " < " + minChars);
        if (!missing.isEmpty()) problems.add("大纲缺少必备小节: " + missing);
        out.put("chars", cjk);
        out.put("sectionsChecked", sections.size());
        out.put("sha256", sha256(p));
        if (!problems.isEmpty()) {
            if (!missing.isEmpty()) out.put("missingSections", missing);
            out.put("why", String.join(" | ", problems));
            return Capability.ActionResult.fail(out);
        }
        return Capability.ActionResult.pass(out);
    }

    // ── 人工审核门禁（2026-10-08 加：把"卡人工审核"从口头约定变成机器判据） ──────
    // args: { approvalFile, subject, requireItems=[...], allowStates=["APPROVED"] }
    // 五判据全过才 PASS：
    //   ① 验收单存在（缺 → 流程卡在此处，等人工签核，不自动放行）
    //   ② state 在白名单内（默认 APPROVED）
    //   ③ reviewer 非空（谁审的必须留名）
    //   ④ ★ 验收单记录的 subjectSha256 == subject 当前指纹
    //      —— 验收之后又被改过 = 原验收作废，必须重审。这是"卡住"的实质：
    //         没有它，人审完随手改一版，凭据还是绿的（假绿最贵的一种）。
    //   ⑤ requireItems 逐项必须为 true（"没勾"不得读成"通过"）
    // 分工：机器门禁拦"机器做错的"，人工门禁拦"人没看的"。二者不可互相替代。
    public static Capability.ActionResult approval(Map<String, Object> args) {
        String apPath = Json.strOr(args, "approvalFile", null);
        String subjectPath = Json.strOr(args, "subject", null);
        if (apPath == null || apPath.isBlank()) {
            return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 approvalFile（人工验收单路径）"));
        }
        if (subjectPath == null || subjectPath.isBlank()) {
            return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 subject（被审对象路径）"));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        Path ap = Path.of(apPath);
        Path subj = Path.of(subjectPath);
        if (!Files.isRegularFile(ap)) {
            out.put("why", "未提交人工验收单——流程卡在此处等人工签核: " + apPath);
            out.put("next", "按模板填验收单（state=APPROVED / reviewer / subjectSha256 / 逐项 checklist）后重跑本阶段");
            return Capability.ActionResult.fail(out);
        }
        if (!Files.isRegularFile(subj)) {
            return Capability.ActionResult.fail(Map.of("why", "被审对象不存在: " + subjectPath));
        }
        Map<String, Object> doc;
        try {
            doc = Json.parseObj(Files.readString(ap, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "验收单解析失败: " + e));
        }
        String state = Json.strOr(doc, "state", "");
        String reviewer = Json.strOr(doc, "reviewer", "");
        String recorded = Json.strOr(doc, "subjectSha256", "");
        String actual = sha256(subj);
        List<String> allow = new ArrayList<>();
        for (Object o : Json.arrOr(args, "allowStates")) allow.add(String.valueOf(o));
        if (allow.isEmpty()) allow.add("APPROVED");

        List<String> problems = new ArrayList<>();
        if (!allow.contains(state)) {
            problems.add("结论未通过: state=" + (state.isBlank() ? "(空)" : state) + "（允许: " + allow + "）");
        }
        if (reviewer.isBlank()) problems.add("reviewer 为空（谁审的必须留名）");
        if (recorded.isBlank()) problems.add("验收单缺 subjectSha256（无法证明审的是哪一版）");
        else if (actual == null) problems.add("被审对象指纹读取失败: " + subjectPath);
        else if (!recorded.equals(actual)) {
            problems.add("★ 被审对象在验收后被修改（指纹不符）——原验收作废，须重新审阅并出新验收单");
        }

        List<Object> items = new ArrayList<>();
        Object rawItems = args.get("requireItems");
        // 同 gates.outline：兼容数组与分隔字符串（@paths 引用只能给字符串）。
        if (rawItems instanceof List<?> l) {
            items.addAll(l);
        } else if (rawItems instanceof String s && !s.isBlank()) {
            for (String part : s.split("[,，、;；|]")) {
                if (!part.isBlank()) items.add(part.trim());
            }
        }
        List<String> notOk = new ArrayList<>();
        if (!items.isEmpty()) {
            Map<String, Object> checklist = Json.obj(doc, "checklist");
            for (Object o : items) {
                String k = String.valueOf(o);
                Object v = checklist.get(k);
                boolean ok = (v instanceof Boolean b) && b;
                if (!ok) notOk.add(k + "=" + (v == null ? "(未勾选)" : v));
            }
            out.put("checklistChecked", items.size());
        }
        if (!notOk.isEmpty()) {
            out.put("failedItems", notOk);
            problems.add("验收单勾选项未通过: " + notOk);
        }

        out.put("state", state);
        out.put("reviewer", reviewer);
        out.put("subjectSha256", actual == null ? "" : actual.substring(0, Math.min(12, actual.length())));
        if (!problems.isEmpty()) {
            out.put("why", String.join(" | ", problems));
            return Capability.ActionResult.fail(out);
        }
        out.put("reviewedAt", Json.strOr(doc, "reviewedAt", ""));
        out.put("notes", Json.strOr(doc, "notes", ""));
        return Capability.ActionResult.pass(out);
    }

    /** 文件 SHA-256（读不到返回 null，不返回空串——空串会让"两边都读不到"退化成"相等"的假绿）。 */
    private static String sha256(Path p) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            StringBuilder b = new StringBuilder();
            for (byte x : md.digest(Files.readAllBytes(p))) b.append(String.format("%02x", x));
            return b.toString();
        } catch (Exception e) {
            return null;
        }
    }

    // ── G1 逐镜时长对账 ─────────────────────────────────────────────────────
    // args: { shotsDir, shotsPrefix="sr", shotsSuffix=".mp4", fps, storyboard?, framesDefault, ffmpeg? }
    // ⚠ 本机 JDK 含捕获组的正则一律匹配失败（环境魔改，见 README）→ 镜号用前缀/后缀手工解析，零正则。
    public static Capability.ActionResult shotDurations(Map<String, Object> args) {
        String dir = Json.strOr(args, "shotsDir", null);
        if (dir == null || dir.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 shotsDir"));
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
        // 没有计划时长就没有"对账对象"：旧实现照旧 PASS（一个镜头都没量）——空集合恒真的典型。
        if (storyboard == null || storyboard.isBlank()) {
            return Capability.ActionResult.fail(Map.of("why",
                    "未提供 storyboard：逐镜时长没有计划值可比对，等于一个镜头都没量到，不得报 PASS"
                            + "（要单独记录时长请用别的 action，不要借 G1 的名义）"));
        }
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
        if (framesByShot.isEmpty()) {
            return Capability.ActionResult.fail(Map.of("why",
                    "storyboard 的 shots 为空：没有可对账的镜头（0 镜必 FAIL——否则就是拿空集合报通过）"));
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
        if (found == 0) {   // 双保险：任何路径下"一个镜头都没量到"都不许变成 PASS
            out.put("why", "一个镜头的时长都没量到（found=0）——空集合不得报 PASS");
            return Capability.ActionResult.fail(out);
        }
        if (!missing.isEmpty()) {
            out.put("why", "缺镜文件: " + missing);
            return Capability.ActionResult.fail(out);
        }
        return Capability.ActionResult.pass(out);
    }

    // ── G2 音段核验 ─────────────────────────────────────────────────────────
    // args: { audioDir, pattern, expectedCount, requireTag?, runTag?, freshMinutes? }
    public static Capability.ActionResult audioSegments(Map<String, Object> args) {
        String dir = Json.strOr(args, "audioDir", null);
        if (dir == null || dir.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 audioDir"));
        long expected = Json.longOr(args, "expectedCount", -1);
        boolean requireTag = Json.boolOr(args, "requireTag", false);
        String runTag = Json.strOr(args, "runTag", "");
        long freshMin = Json.longOr(args, "freshMinutes", 720);
        Path d = Path.of(dir);
        if (!Files.isDirectory(d)) return Capability.ActionResult.fail(Map.of("why", "audioDir 不存在: " + dir));
        // requireTag=true 但没给 runTag：旧实现里 `!n.startsWith("")` 恒真 →
        // 这条判据恒通过且无任何提示（配置非法必须点名，不能变成"永远通过"）。
        if (requireTag && (runTag == null || runTag.isBlank())) {
            return Capability.ActionResult.fail(Map.of("why",
                    "requireTag=true 但 runTag 为空：命名前缀判据会退化成恒真（任何文件名都以空串开头）——请补 runTag"));
        }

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
        // stat 失败的文件旧实现被空 catch 静默丢掉 → matched 少算、数量判据拿着残缺统计下结论。
        // 这里计数留痕：统计不全时不许把结论说成可信。
        List<String> unreadable = new ArrayList<>();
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
                } catch (Exception e) {
                    unreadable.add(n + "（" + e + "）");
                }
            });
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "audioDir 读取失败: " + e));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("matched", matched.size());
        out.put("foreignOld", foreign);
        out.put("stale", stale);
        out.put("untagged", untagged);
        if (!unreadable.isEmpty()) {
            out.put("unreadable", unreadable);
            out.put("why", "有 " + unreadable.size() + " 个文件读不到 stat（未统计进 matched，数量判据不可信）: " + unreadable);
            return Capability.ActionResult.fail(out);
        }
        if (expected >= 0 && matched.size() != expected) {
            out.put("why", "音段数量不符: 期望 " + expected + " 实测 " + matched.size()
                    + (foreign.isEmpty() ? "" : "；旧残留: " + foreign));
            return Capability.ActionResult.fail(out);
        }
        if (!stale.isEmpty()) { out.put("why", "音段过旧(非本次产物?): " + stale); return Capability.ActionResult.fail(out); }
        if (!untagged.isEmpty()) { out.put("why", "音段缺 runTag 前缀: " + untagged); return Capability.ActionResult.fail(out); }
        if (!foreign.isEmpty()) {
            // 旧残留（非本批命名、且超过 freshMinutes 的老文件）正是"旧产物混进本次混音"的事故来源。
            // requireTag=true 表示调用方只认本批带 tag 的产物 → 残留即 FAIL；
            // 未强制时保留 warn（存量项目音频目录里常有历史遗留，不许把门禁变成没人看得懂的红）。
            if (requireTag) {
                out.put("why", "音段目录存在非本批旧残留（requireTag=true：只认带 runTag 的本次产物）: " + foreign);
                return Capability.ActionResult.fail(out);
            }
            out.put("warn", "发现旧残留文件（未拦，但必须人工清理）: " + foreign);
        }
        return Capability.ActionResult.pass(out);
    }

    // ── G3 成片硬门禁 ───────────────────────────────────────────────────────
    // args: { video, audio, ffmpeg, toleranceSec, expectResolution?, subtitle?,
    //         storyboard?, charRefsDir?, expectedAssetStamp?, transcript?, requireWhisper? }
    public static Capability.ActionResult finalCheck(Map<String, Object> args) {
        String ffmpeg = Json.strOr(args, "ffmpeg", "ffmpeg");
        Map<String, Object> out = new LinkedHashMap<>();
        String videoArg = Json.strOr(args, "video", null);
        String audioArg = Json.strOr(args, "audio", null);
        if (videoArg == null || videoArg.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 video"));
        if (audioArg == null || audioArg.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 audio"));
        Path video = Path.of(videoArg);
        Path audio = Path.of(audioArg);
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

        // ② 分辨率（未配置 → 显式 UNVERIFIED：判据不许静默消失，否则 out 里像个"已检项"）
        String expectRes = Json.strOr(args, "expectResolution", null);
        if (expectRes == null || expectRes.isBlank()) {
            out.put("resolution", "UNVERIFIED（未配置 expectResolution：分辨率未校验）");
        } else {
            String res = Proc.videoResolution(ffmpeg, video);
            out.put("resolution", res);
            if (!expectRes.equals(res)) {
                out.put("why", "分辨率不符: 期望 " + expectRes + " 实测 " + res);
                return Capability.ActionResult.fail(out);
            }
            out.put("resolutionCheck", "checked（期望 " + expectRes + "）");
        }

        // ③ 字幕：本次只做**结构**判据（存在/非空/可解析条数/末条不超音轨）。
        //    逐句时间对齐属 subtitle 阶段（那里有 timeline 与音轨实测），此处不假装已检——
        //    旧实现只 Files.exists(sub)，空字幕、错位字幕全 PASS，而类注释声称"字幕"是硬判据。
        String sub = Json.strOr(args, "subtitle", null);
        if (sub == null || sub.isBlank()) {
            out.put("subtitle", "UNVERIFIED（未配置 subtitle：字幕存在性/结构未校验）");
        } else {
            Path sp = Path.of(sub);
            if (!Files.isRegularFile(sp)) {
                out.put("why", "字幕文件不存在: " + sub);
                return Capability.ActionResult.fail(out);
            }
            List<String> sl;
            try {
                sl = Files.readAllLines(sp, StandardCharsets.UTF_8);
            } catch (Exception e) {
                out.put("subtitle", "UNVERIFIED（字幕文件不可读，判不定，不许当作已校验）: " + e);
                return Capability.ActionResult.fail(out);
            }
            SubtitleStat st = subtitleStat(sl);
            out.put("subtitleCues", st.cues());
            if (st.cues() == 0) {
                out.put("why", "字幕文件里没有可识别的时间轴条目（空字幕/格式不符）: " + sub + "（共 " + sl.size() + " 行）");
                return Capability.ActionResult.fail(out);
            }
            if (st.lastEnd() < 0) {
                out.put("subtitle", "UNVERIFIED（有 " + st.cues() + " 条时间轴，但末条时间戳解析不出，判不定）");
            } else {
                out.put("subtitleLastEnd", round2(st.lastEnd()));
                if (st.lastEnd() > adur + tol) {
                    out.put("why", "字幕末条结束 " + round2(st.lastEnd()) + "s 超出音轨 " + round2(adur)
                            + "s（字幕错位/多余，末条不该长过音轨）");
                    return Capability.ActionResult.fail(out);
                }
                out.put("subtitleCheck", "checked（结构：" + st.cues() + " 条、末条 " + round2(st.lastEnd())
                        + "s ≤ 音轨 " + round2(adur) + "s；逐句对齐判据在 subtitle 阶段，本次未验）");
            }
        }

        // ④ 素材版本戳（分镜表 + 角色参考图 —— 防"旧脸进成片"复发）
        String sbPath = Json.strOr(args, "storyboard", null);
        if (sbPath == null || sbPath.isBlank()) {
            out.put("assetStamp", "UNVERIFIED（未配置 storyboard：素材版本戳未计算）");
        } else {
            String refArg = Json.strOr(args, "charRefsDir", null);
            String stamp = assetStamp(Path.of(sbPath), refArg == null || refArg.isBlank() ? null : Path.of(refArg));
            if (stamp == null) return Capability.ActionResult.fail(Map.of("why",
                    "素材版本戳计算失败（不可读素材的具体文件名见上一行 [gates] 日志）"));
            out.put("assetStamp", stamp);
            String expected = Json.strOr(args, "expectedAssetStamp", null);
            if (expected == null || expected.isBlank()) {
                // out 里有 assetStamp 会让人以为"比对过了"——这里说清：只算了本次戳，没和已验收版本比。
                out.put("assetStampLock", "UNVERIFIED（未配置 expectedAssetStamp：防旧脸复发未生效，本次戳仅供人工回填）");
            } else if (!expected.equals(stamp)) {
                out.put("why", "素材版本漂移：成片所用素材与已验收版本不一致（防旧定妆照复发）。"
                        + " 期望 " + expected + " 实测 " + stamp);
                return Capability.ActionResult.fail(out);
            } else {
                out.put("assetStampLock", "checked（与 expectedAssetStamp 一致）");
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
        } else if (transcript != null && !transcript.isBlank()) {
            // 给了转写却没给分镜表：比不了，但也不许当成"没要求所以没查"（那是把判不定说成无此项）
            out.put("whisper", "UNVERIFIED（提供了 transcript 但未配置 storyboard，台词无法比对）");
        } else {
            out.put("whisper", "UNVERIFIED（未提供转写文件，且未要求强制）");
        }

        return Capability.ActionResult.pass(out);
    }

    /** 字幕结构体检结果：时间轴条数 + 末条结束秒（解析不出为 -1）。 */
    record SubtitleStat(int cues, double lastEnd) { }

    /**
     * SRT/VTT 结构体检（手工扫 "-->"，零正则——本机 JDK 正则不可信）。
     * 只回答"有几条时间轴、最晚结束到哪"——逐句是否对得上音轨属 subtitle 阶段，本门禁不越权声称。
     */
    private static SubtitleStat subtitleStat(List<String> lines) {
        int cues = 0;
        double lastEnd = -1;
        for (String l : lines) {
            int a = l.indexOf("-->");
            if (a < 0) continue;
            cues++;
            double t = srtTime(l.substring(a + 3).trim());
            if (t > lastEnd) lastEnd = t;
        }
        return new SubtitleStat(cues, lastEnd);
    }

    /** "HH:MM:SS,mmm" / "MM:SS.mmm" → 秒（含毫秒）；读不出返回 -1（判不定，不许当 0 用）。 */
    static double srtTime(String s) {
        int[] v = {0, 0};
        int filled = 0;
        int n = 0;
        boolean hasDigit = false;
        int i = 0;
        for (; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') { n = n * 10 + (c - '0'); hasDigit = true; continue; }
            if (c == ':') {
                if (filled >= 2) return -1;
                v[filled++] = n;
                n = 0;
                hasDigit = false;
                continue;
            }
            if ((c == ',' || c == '.') && filled >= 1 && hasDigit) break;   // 进入小数部分
            if (c == ' ') break;                                            // SRT 设定后缀（align:… 之类）
            return -1;
        }
        if (!hasDigit) return -1;
        double base;
        if (filled == 2) base = v[0] * 3600 + v[1] * 60 + n;
        else if (filled == 1) base = v[0] * 60 + n;
        else return -1;
        // 小数部分（SRT 用 ','、VTT 用 '.'，通常 3 位毫秒）——丢掉它会少算最多 1s，
        // 而"末条是否超出音轨"正是拿这个值比的（00:00:02,500 曾算成 2.0s）。
        if (i < s.length() && (s.charAt(i) == ',' || s.charAt(i) == '.')) {
            double scale = 0.1;
            for (int j = i + 1; j < s.length(); j++) {
                char c = s.charAt(j);
                if (c < '0' || c > '9') break;
                base += (c - '0') * scale;
                scale /= 10;
            }
        }
        return base;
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
