package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * tomato 插件 —— 番茄平台小说门禁（把"番茄爆款小说"方法论里**可机判**的部分内化为引擎层能力）。
 *
 * 平台口径（2026-10-02 调研定案，fanqienovel.com + 作者实测）：
 *   · 字数 = 含符：扣除空格/回车/换行，其余（汉字+标点+数字+字母）都算字；
 *   · 单章下限 1000（不够无法发布）、上限 50000；本项目标准 ≥2200；
 *   · 每日发布额度按等级（Lv.0/1 <1万字）→ 切片保守 ≤9500/份。
 *
 * 四个 action：
 *   tomato.wordCount   字数口径门禁（FAIL：任一章 <minChars 或越 [hardMin,hardMax]）
 *   tomato.pollution   污染门禁（FAIL：叙述层术语泄漏/对读者喊话/叙述者口呼禁名；半角引号仅警告；引号内台词对术语合法）
 *   tomato.chapterHook 章末钩子（软指标：疑似无钩子章列表；requireHook=true 升级为 FAIL）
 *   tomato.dailyQuota  上传切片日额度（FAIL：任一份 >dailyLimit，默认 9500）
 *
 * 全程零正则（本机 JDK 正则引擎不可信，见 README）；引号判定用全/半角引号字符。
 */
public final class TomatoPlugin implements Capability {

    /** 叙述层写作术语黑名单（17 章事故实证 + scan_pollution I 类口径）。 */
    private static final String[] BANNED_TERMS = {
            "陈述句", "伏笔", "爽点", "钩子", "人设", "剧情", "大纲", "细纲",
            "主角", "配角", "本章", "上一章", "下一章", "前文", "后文", "待补", "TODO"
    };

    @Override public String name() { return "tomato"; }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("tomato.wordCount", TomatoPlugin::wordCount);
        ctx.registerAction("tomato.pollution", TomatoPlugin::pollution);
        ctx.registerAction("tomato.chapterHook", TomatoPlugin::chapterHook);
        ctx.registerAction("tomato.dailyQuota", TomatoPlugin::dailyQuota);
        ctx.registerAction("tomato.uat", TomatoPlugin::uat);
        ctx.registerAction("tomato.knowledge", TomatoKnowledge::knowledge);
        ctx.registerAction("tomato.tool", TomatoKnowledge::tool);
    }

    // ── 共用：章节解析（# 第X章 …；支持中文数字与阿拉伯数字） ────────────────
    record Chapter(int no, String title, String header, List<String> body, Path file) { }

    static List<Chapter> parseChapters(Path textDir) throws IOException {
        List<Chapter> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(textDir)) {
            List<Path> mds = walk.filter(p -> p.toString().endsWith(".md")).sorted().toList();
            for (Path f : mds) {
                List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
                int curNo = -1;
                String curTitle = null;
                String curHeader = "";
                List<String> body = null;
                for (String raw : lines) {
                    String t = raw.trim();
                    if (t.startsWith("# ") && t.startsWith("# 第") && t.contains("章")) {
                        if (curNo >= 0) out.add(new Chapter(curNo, curTitle, curHeader, body, f));
                        int a = t.indexOf('第') + 1;
                        int b = t.indexOf('章');
                        curNo = cnToInt(b > a ? t.substring(a, b).trim() : "");
                        curTitle = b >= 0 && t.length() > b + 1 ? t.substring(b + 1).trim() : "";
                        curHeader = t;  // 章标题行计字（番茄口径：标题也算字）
                        body = new ArrayList<>();
                        continue;
                    }
                    if (curNo >= 0 && !t.isEmpty()) body.add(t);
                }
                if (curNo >= 0) out.add(new Chapter(curNo, curTitle, curHeader, body, f));
            }
        }
        return out;
    }

    /** 含符口径：剔除所有空白字符后的长度。 */
    static int symbolCount(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) continue;
            // 零宽/软连字符注水（V2 复检 GLM）：对平台口径不可见，不计入
            if (c == '\u200B' || c == '\u200C' || c == '\u200D' || c == '\uFEFF' || c == '\u00AD') continue;
            n++;
        }
        return n;
    }

    /** 「钩子」上下文判据：前字∈埋/留/收/伏/设/下 或后接"埋" → 写作术语；否则是物理挂钩（"挂在钩子上的布"）。 */
    static boolean hookTerm(String t) {
        int i = t.indexOf("钩子");
        while (i >= 0) {
            char prev = i > 0 ? t.charAt(i - 1) : 0;
            char next = i + 2 < t.length() ? t.charAt(i + 2) : 0;
            if ("埋留收伏设下".indexOf(prev) >= 0 || next == '埋') return true;
            i = t.indexOf("钩子", i + 1);
        }
        return false;
    }

    private static boolean quoted(String s) {
        return s.contains("“") || s.contains("”") || s.contains("\"");
    }

    /**
     * 引号剥离器：把台词（引号内）剥掉，只留叙述层再送检。
     *
     * B3 复检实证：旧实现"行内任一引号 → 整行豁免"，于是 `他挂好了钩子，说"这是钩子"`
     * 这种"引号外有叙述层术语/对读者喊话"的行整行被跳过 → 漏检。剥段后叙述层照检。
     *
     * 跨行引号：引号状态跨行延续（台词跨段落时，续行行首即在引号内），
     * 既不把续行台词误判成叙述层（误报），也不把引号外的叙述层吞掉（漏报）。
     */
    private static final class QuoteStripper {
        private boolean inFull;  // 全角 “…”
        private boolean inHalf;  // 半角 "…"（半角引号兼作开/闭）

        String narrative(String s) {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '“') { inFull = true; continue; }
                if (c == '”') { inFull = false; continue; }   // 续行台词的闭合：此前已在引号内
                if (c == '"') { inHalf = !inHalf; continue; }
                if (!inFull && !inHalf) b.append(c);
            }
            return b.toString();
        }
    }

    // ── tomato.wordCount ────────────────────────────────────────────────────
    // args: { textDir, minChars=2200, hardMin=1000, hardMax=50000 }
    public static Capability.ActionResult wordCount(Map<String, Object> args) {
        String dir = Json.str(args, "textDir");
        int min = (int) Json.longOr(args, "minChars", 2200);
        int hardMin = (int) Json.longOr(args, "hardMin", 1000);
        int hardMax = (int) Json.longOr(args, "hardMax", 50000);
        Path d = Path.of(dir);
        if (!Files.isDirectory(d)) return Capability.ActionResult.fail(Map.of("why", "textDir 不存在: " + dir));
        try {
            List<Chapter> cs = parseChapters(d);
            if (cs.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "textDir 下没解析到任何章节"));
            List<String> bad = new ArrayList<>();
            long total = 0;
            Map<Integer, Integer> seen = new LinkedHashMap<>();
            for (Chapter c : cs) {
                int n = 0;
                n += symbolCount(c.header());  // 章标题计字
                for (String l : c.body()) n += symbolCount(l);
                total += n;
                if (c.no() < 0) bad.add("章号解析失败: " + c.file().getFileName() + "「" + c.title() + "」");
                Integer prev = seen.put(c.no(), n);
                if (prev != null) bad.add("重章 第" + c.no() + " 章（" + c.file().getFileName() + "）");
                if (n < hardMin) bad.add("第" + c.no() + " 章 " + n + " 字 < 平台下限 " + hardMin + "（无法发布）");
                else if (n < min) bad.add("第" + c.no() + " 章 " + n + " 字 < 标准 " + min);
                if (n > hardMax) bad.add("第" + c.no() + " 章 " + n + " 字 > 平台上限 " + hardMax);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("chapters", cs.size());
            out.put("totalSymbols", total);
            out.put("minChars", min);
            if (!bad.isEmpty()) {
                out.put("violations", bad);
                out.put("why", "字数口径未过（" + bad.size() + " 项）");
                return Capability.ActionResult.fail(out);
            }
            return Capability.ActionResult.pass(out);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "解析失败: " + e));
        }
    }

    // ── tomato.pollution ────────────────────────────────────────────────────
    // args: { textDir, spokenForbidden=[...], sayMarkers=[...] }
    //   spokenForbidden：叙述者（第一人称"我"）不得出口的名字清单（63 号复检 P0-1 实证：
    //   台账禁呼名被口呼 ×4，术语黑名单管不到人名约束）。命中即 FAIL。
    //   sayMarkers：口呼引语标记（默认 我说：全角引 / 我说：半角引 两种形态）。
    //   其余 FAIL：叙述层术语泄漏/对读者喊话/半角引号（引号内台词对术语豁免）
    public static Capability.ActionResult pollution(Map<String, Object> args) {
        String dir = Json.str(args, "textDir");
        Path d = Path.of(dir);
        if (!Files.isDirectory(d)) return Capability.ActionResult.fail(Map.of("why", "textDir 不存在: " + dir));
        List<String> exempt = new ArrayList<>();
        for (Object o : Json.arrOr(args, "exemptFiles")) exempt.add(String.valueOf(o));
        List<String> spokenBan = new ArrayList<>();
        for (Object o : Json.arrOr(args, "spokenForbidden")) spokenBan.add(String.valueOf(o));
        List<String> sayMarkers = new ArrayList<>();
        for (Object o : Json.arrOr(args, "sayMarkers")) sayMarkers.add(String.valueOf(o));
        if (sayMarkers.isEmpty()) {
            sayMarkers.add("我说：“");   // 全角冒号+全角引号
            sayMarkers.add("我说：\"");  // 全角冒号+半角引号（全书历史排版主流）
            sayMarkers.add("我说:" + '"');   // 半角冒号+半角引号（卷二 49-60 章污染带实证；字符拼接规避 T20 盘符误判）
        }
        try {
            List<Chapter> cs = parseChapters(d);
            List<String> bad = new ArrayList<>();
            int warnHalfQuote = 0;
            for (Chapter c : cs) {
                boolean skip = false;
                for (String ex : exempt) if (c.file().getFileName().toString().contains(ex)) { skip = true; break; }
                if (skip) continue;  // 已发布章节豁免（不可改，历史遗留不拦新增）
                QuoteStripper qs = new QuoteStripper();  // 引号状态按章延续（跨行台词）
                for (String t : c.body()) {
                    // 半角引号 = 排版卫生问题 → 只警告不拦（批量改已发布章节违反发布额度纪律）
                    if (t.contains("\"")) warnHalfQuote++;
                    // 叙述者口呼禁名：只看叙述者自己的引语（"我说："），他人说/文书引用合法
                    if (!spokenBan.isEmpty()) {
                        int say = -1;
                        for (String m : sayMarkers) {
                            int i = t.indexOf(m);
                            if (i >= 0 && (say < 0 || i < say)) say = i;
                        }
                        if (say >= 0) {
                            String rest = t.substring(say);
                            for (String nm : spokenBan) {
                                if (rest.contains(nm)) {
                                    bad.add("第" + c.no() + " 章 叙述者口呼禁名[" + nm + "]: " + clip(t));
                                    break;
                                }
                            }
                        }
                    }
                    // 引号内台词对术语合法 → 剥掉引号段，只把叙述层送检
                    // （B3：旧实现"行内任一引号→整行豁免"，引号外的术语/喊话全漏检）
                    String narr = qs.narrative(t);
                    if (narr.isBlank()) continue;
                    for (String term : BANNED_TERMS) {
                        if (term.equals("钩子")) {
                            if (hookTerm(narr)) {
                                bad.add("第" + c.no() + " 章 术语泄漏[钩子]: " + clip(t));
                                break;
                            }
                            continue;
                        }
                        if (narr.contains(term)) {
                            bad.add("第" + c.no() + " 章 术语泄漏[" + term + "]: " + clip(t));
                            break;
                        }
                    }
                    if (narr.contains("读者") || narr.contains("看官")) {
                        bad.add("第" + c.no() + " 章 叙述层对读者喊话: " + clip(t));
                    }
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("chapters", cs.size());
            out.put("halfQuoteWarn", warnHalfQuote);
            if (!bad.isEmpty()) {
                out.put("violations", bad);
                out.put("why", "污染门禁未过（" + bad.size() + " 项）");
                return Capability.ActionResult.fail(out);
            }
            out.put("note", "叙述层零术语泄漏/零喊话（半角引号 " + warnHalfQuote + " 处为历史排版卫生，仅警告）");
            return Capability.ActionResult.pass(out);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "解析失败: " + e));
        }
    }

    // ── tomato.chapterHook（软指标） ─────────────────────────────────────────
    // args: { textDir, requireHook=false, maxLen=40 }
    public static Capability.ActionResult chapterHook(Map<String, Object> args) {
        String dir = Json.str(args, "textDir");
        boolean require = Json.boolOr(args, "requireHook", false);
        int maxLen = (int) Json.longOr(args, "maxLen", 40);
        Path d = Path.of(dir);
        if (!Files.isDirectory(d)) return Capability.ActionResult.fail(Map.of("why", "textDir 不存在: " + dir));
        try {
            List<Chapter> cs = parseChapters(d);
            List<String> noHook = new ArrayList<>();
            for (Chapter c : cs) {
                if (c.body().isEmpty()) continue;
                String last = c.body().get(c.body().size() - 1);
                boolean hookish = symbolCount(last) <= maxLen || quoted(last)
                        || last.contains("？") || last.contains("！") || last.contains("……") || last.contains("——");
                if (!hookish) noHook.add(String.valueOf(c.no()));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("chapters", cs.size());
            out.put("noHookChapters", noHook);
            out.put("note", "钩子存在性是启发式软指标——是否真钩子由作者/验收定");
            if (require && !noHook.isEmpty()) {
                out.put("why", "章末疑似无钩子 " + noHook.size() + " 章（requireHook=true）");
                return Capability.ActionResult.fail(out);
            }
            return Capability.ActionResult.pass(out);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "解析失败: " + e));
        }
    }

    // ── tomato.uat（UAT 必检门禁：无在位且不过期的复检报告 → 不许交付） ──────
    // args: { uatDir, textDir, reportKeywords=["复检"], verdictTerm="放行" }
    //   三道判据（fail-closed）：
    //   ① 报告在位：uatDir 下文件名含任一 keyword 的最新 .md；
    //   ② 报告不过期：正文 textDir 任一 .md 的修改时间晚于报告 → FAIL
    //      （UAT 铁律：只要有修改就全量复测——修完必须出新报告才放行）；
    //   ③ 结论为放行：报告含 verdictTerm，且最后一次出现不是"不放行"。
    public static Capability.ActionResult uat(Map<String, Object> args) {
        String uatDir = Json.str(args, "uatDir");
        String textDir = Json.str(args, "textDir");
        Path ud = Path.of(uatDir);
        Path td = Path.of(textDir);
        if (!Files.isDirectory(ud)) return Capability.ActionResult.fail(Map.of("why", "uatDir 不存在: " + uatDir));
        if (!Files.isDirectory(td)) return Capability.ActionResult.fail(Map.of("why", "textDir 不存在: " + textDir));
        List<String> kws = new ArrayList<>();
        for (Object o : Json.arrOr(args, "reportKeywords")) kws.add(String.valueOf(o));
        if (kws.isEmpty()) kws.add("复检");
        String verdict = Json.strOr(args, "verdictTerm", "放行");
        try {
            // ① 最新匹配报告
            Path report = null;
            java.nio.file.attribute.FileTime reportT = null;
            try (DirectoryStream<Path> ls = Files.newDirectoryStream(ud, "*.md")) {
                for (Path p : ls) {
                    String name = p.getFileName().toString();
                    boolean hit = false;
                    for (String k : kws) if (name.contains(k)) { hit = true; break; }
                    if (!hit) continue;
                    java.nio.file.attribute.FileTime t = Files.getLastModifiedTime(p);
                    if (reportT == null || t.compareTo(reportT) > 0) { report = p; reportT = t; }
                }
            }
            if (report == null) {
                return Capability.ActionResult.fail(Map.of("why",
                        "UAT 必检未过：uatDir 没有复检报告（keywords=" + kws + "）——交付前必须先做专家复检"));
            }
            // ② 正文最新修改时间
            java.nio.file.attribute.FileTime textT = null;
            String textNewest = "";
            try (Stream<Path> walk = Files.walk(td)) {
                List<Path> mds = walk.filter(x -> x.toString().endsWith(".md")).toList();
                for (Path p : mds) {
                    java.nio.file.attribute.FileTime t = Files.getLastModifiedTime(p);
                    if (textT == null || t.compareTo(textT) > 0) { textT = t; textNewest = p.getFileName().toString(); }
                }
            }
            if (textT == null) return Capability.ActionResult.fail(Map.of("why", "textDir 下没有 .md 正文"));
            if (textT.compareTo(reportT) > 0) {
                return Capability.ActionResult.fail(Map.of("why",
                        "UAT 必检未过：报告过期——正文「" + textNewest + "」在报告之后有过修改，按'有修改必全量复测'铁律须重新复检"));
            }
            // ③ 结论必须为放行
            String content = Files.readString(report, StandardCharsets.UTF_8);
            int last = content.lastIndexOf(verdict);
            if (last < 0) {
                return Capability.ActionResult.fail(Map.of("why",
                        "UAT 必检未过：报告无" + verdict + "结论: " + report.getFileName()));
            }
            if (last >= 1 && content.charAt(last - 1) == '不') {
                return Capability.ActionResult.fail(Map.of("why",
                        "UAT 必检未过：报告最终结论为" + verdict + "（前缀'不'）: " + report.getFileName()));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("report", report.getFileName().toString());
            out.put("reportTime", reportT.toString());
            out.put("textTime", textT.toString());
            out.put("verdict", verdict);
            return Capability.ActionResult.pass(out);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "解析失败: " + e));
        }
    }

    // ── tomato.dailyQuota ───────────────────────────────────────────────────
    // args: { uploadDir, dailyLimit=9500 } —— 每日发布额度（Lv.0/1 保守 9500）
    public static Capability.ActionResult dailyQuota(Map<String, Object> args) {
        String dir = Json.str(args, "uploadDir");
        int limit = (int) Json.longOr(args, "dailyLimit", 9500);
        Path d = Path.of(dir);
        if (!Files.isDirectory(d)) return Capability.ActionResult.fail(Map.of("why", "uploadDir 不存在: " + dir));
        try {
            List<String> over = new ArrayList<>();
            int files = 0;
            try (DirectoryStream<Path> ls = Files.newDirectoryStream(d, "*.md")) {
                for (Path p : ls) {
                    files++;
                    int n = symbolCount(Files.readString(p, StandardCharsets.UTF_8));
                    if (n > limit) over.add(p.getFileName() + " " + n + " > " + limit);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("files", files);
            out.put("dailyLimit", limit);
            if (!over.isEmpty()) {
                out.put("violations", over);
                out.put("why", "切片超日额度（" + over.size() + " 份）");
                return Capability.ActionResult.fail(out);
            }
            return Capability.ActionResult.pass(out);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "解析失败: " + e));
        }
    }

    // ── 中文数字 → int（一~一百九十九足够；零正则） ──────────────────────────
    public static int cnToInt(String t) {
        if (t == null || t.isEmpty()) return -1;
        boolean allDigit = true;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c < '0' || c > '9') { allDigit = false; break; }
        }
        if (allDigit) return Integer.parseInt(t);
        int qian = t.indexOf('千');
        if (qian >= 0) {
            int head = qian == 0 ? 1 : digitOf(t.charAt(0));
            int rest = 0;
            String tail = t.substring(qian + 1);
            if (tail.startsWith("零")) tail = tail.substring(1);
            if (!tail.isEmpty()) rest = cnToInt(tail);
            return head * 1000 + rest;
        }
        int bai = t.indexOf('百');
        if (bai >= 0) {
            int head = bai == 0 ? 1 : digitOf(t.charAt(0));
            int rest = 0;
            String tail = t.substring(bai + 1);
            if (tail.startsWith("零")) tail = tail.substring(1);
            if (!tail.isEmpty()) rest = cnToInt(tail);
            return head * 100 + rest;
        }
        int shi = t.indexOf('十');
        if (shi >= 0) {
            int head = shi == 0 ? 1 : digitOf(t.charAt(0));
            int tail = shi + 1 < t.length() ? digitOf(t.charAt(shi + 1)) : 0;
            return head * 10 + tail;
        }
        int d = digitOf(t.charAt(0));
        return d < 0 ? -1 : d;
    }

    private static int digitOf(char c) {
        // '〇' 显式为 0：不能靠 indexOf 排位（"零〇一二…" 里 '〇' 会落在索引 1 → 被读成 1，
        // 于是「第〇五章」解析成 1）。B4 复检实证。
        if (c == '〇' || c == '零') return 0;
        int i = "一二三四五六七八九".indexOf(c);
        return i < 0 ? -1 : i + 1;
    }

    private static String clip(String s) {
        return s.length() > 50 ? s.substring(0, 50) + "…" : s;
    }

    @SuppressWarnings("unused")
    private static IOException unusedRef() { return null; }
}
