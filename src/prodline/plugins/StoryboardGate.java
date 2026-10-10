package prodline.plugins;

import prodline.kernel.Capability;
import prodline.util.Json;

import java.nio.file.Files;
import java.nio.file.DirectoryStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;

/**
 * G0 gates.storyboard —— 分镜前置门禁（59 号报告 §5-②"风险前移"的落地）。
 *
 * 分工：G4 管引用合法性（id/角色/场景/越镜——结构），本门禁管"质量与素材齐备"：
 *   ① 锚点齐备：chars 非空且每个值非空（防"只有名字没有锚点"→ 旧脸/路人脸）
 *   ② 每镜 visual 非空、frames>0（空镜头进了 gen 就是白烧一张卡）
 *   ③ 协议 v2：visualBasis（视觉依据）逐镜非空（requireVisualBasis，默认 true）
 *   ④ 素材实存：每个角色 → 角色卡/<名>.png|.jpg|.jpeg|.webp **普通文件**实存；
 *      scenes 声明的每个 src → 场景库文件名含该 src（归一化后按 ID 边界比）。
 *      （素材缺失在 gen 前拦，而不是出了 16 镜才发现"路人脸"）
 *      三态：目录未配置/读不了 → FAIL（缺配置不是"已核验"；读不了更不是"缺图"）；
 *      分镜未声明 scenes → 记 N/A，不假装核过。
 *   ⑤ 参考图槽位齐备：visual 里引用的每个 `<Picture N>` 都必须有**对应的一张绑定参考图**
 *      （`refs_all` 按序对应 Picture 1..N）。缺一张即 FAIL，且点名缺的是第几张。
 *      起因：2026-10-06 天师预告片 —— 12 镜提示词全部引用 `<Picture 2>`（=起始帧构图），
 *      但每镜只绑了 1 张角色定妆照 ⇒ **「起始帧」始终没进 ref_images**，模型只能靠文字猜构图；
 *      而 ComfyUI **照样返回 success**、 produits 照样落盘、全链照样 PASS ⇒ 一张参考图静默丢失。
 *      与 H3NativePlugin 的 need-list 同源思路：**有意使用的槽位缺一即 FAIL**，
 *      不许塌缩成 WARN（WARN 会被读成"检过、有点小问题"，而真实情况是"根本没绑"）。
 * 全零正则（本机 JDK 正则不可信，见 README）；素材实存检查即 G3 素材版本戳的"前移半"。
 */
public final class StoryboardGate {

    public static Capability.ActionResult check(Map<String, Object> args) {
        String sbPath = Json.strOr(args, "storyboard", null);
        if (sbPath == null || sbPath.isBlank()) {
            return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 storyboard"));
        }
        boolean requireBasis = Json.boolOr(args, "requireVisualBasis", true);
        boolean requirePictureRefs = Json.boolOr(args, "requirePictureRefs", true);
        long framesDefault = Json.longOr(args, "framesDefault", 96);
        int[] picStat = new int[2];                // {0}=判据实际执行镜数，{1}=判据不适用镜数
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();

        Map<String, Object> sb;
        try {
            sb = Json.parseObj(Files.readString(Path.of(sbPath)));
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "分镜表读取/解析失败: " + e));
        }

        // ① 锚点齐备
        Map<String, Object> chars = sb.get("chars") instanceof Map<?, ?> m ? castMap(m) : Map.of();
        if (chars.isEmpty()) {
            errors.add("chars 为空：没有角色锚点（必然出路人脸）");
        } else {
            for (var e : chars.entrySet()) {
                if (String.valueOf(e.getValue()).isBlank()) errors.add("角色锚点为空: " + e.getKey());
            }
        }

        // ②③ 逐镜质量
        List<Object> shots = Json.arr(sb, "shots");
        if (shots.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "shots 为空"));
        // ★ only 范围过滤（可选）：与 h3native.generateBatch 的 only 同口径 —— 门禁范围=工作范围。
        //   起因 2026-10-07：只重跑 3 镜时，其余 9 镜（成片已在库、属"带病收录"的历史镜）会把 g0 整体拦红，
        //   重跑被无谓阻塞。给了 only 就只检这些镜，并在输出里显式写明检查范围（不许看起来像全量核过）。
        Set<Long> only = new LinkedHashSet<>();
        for (Object o : Json.arrOr(args, "only")) {
            try { only.add(Long.parseLong(String.valueOf(o).trim())); }
            catch (NumberFormatException e) { /* 非数字项忽略，与 generateBatch 的 only 口径一致 */ }
        }
        int i = 0;
        for (Object o : shots) {
            i++;
            // B14：非对象元素不得靠静默降级成空 Map（旧实现 → 只报 "visual 为空"，看不出表坏了）
            if (!(o instanceof Map<?, ?> mm)) {
                errors.add("shot " + i + ": 元素不是对象（分镜表结构非法）: " + clip(o));
                continue;
            }
            Map<String, Object> shot = castMap(mm);
            long id = Json.longOr(shot, "id", 0);
            if (!only.isEmpty() && !only.contains(id)) continue;
            String visual = String.valueOf(shot.getOrDefault("visual", "")).trim();
            if (visual.isEmpty()) errors.add("shot " + i + ": visual 为空");
            if (Json.longOr(shot, "frames", framesDefault) <= 0) errors.add("shot " + i + ": frames<=0");
            if (requireBasis && String.valueOf(shot.getOrDefault("visualBasis", "")).isBlank()) {
                errors.add("shot " + i + ": 缺 visualBasis（60号协议v2：视觉依据必填）");
            }
            // ⑤ 参考图槽位齐备（<Picture N> 必须逐张有绑定图；缺 = 静默丢参考图）
            errors.addAll(pictureErrors(shot, i, visual, requirePictureRefs, picStat));
        }

        // ④ 素材实存（角色卡 / 场景库）
        // 三态不许塌缩：有（核验过）/ 没有（判据不适用，显式写出）/ 查不了（缺配置或读不了 → FAIL）。
        // 旧实现把"没配目录"整块跳过仍报 PASS，读者会以为"素材实存"这条核心判据已经验过；
        // 与同文件"戳不可读 → FAIL"（见文件末尾 md5 的 B9 注释）标准也不一致。
        // 2026-10-09 加 assetCheck=false：创作前置阶段（web 小说直通）素材还没产，显式跳过
        // 并记 SKIPPED——不冒充已核验；用户确认后进入素材环节仍要过全量 G0。
        boolean assetCheck = Json.boolOr(args, "assetCheck", true);
        String charsDir = assetCheck ? Json.strOr(args, "charsDir", null) : null;
        String scenesDir = assetCheck ? Json.strOr(args, "scenesDir", null) : null;
        if (!assetCheck) {
            out.put("charsAssetCheck", "SKIPPED（创作前置阶段 assetCheck=false：素材未产，确认后进素材环节再全量核）");
            out.put("sceneCheck", "SKIPPED（同上）");
        } else if (charsDir == null || charsDir.isBlank()) {
            errors.add("charsDir 未配置：角色卡实存判据无法执行（缺配置 ≠ 已核验；这是 G0 四条核心判据之一）");
        } else if (!chars.isEmpty()) {
            Path cd = Path.of(charsDir);
            if (!Files.isDirectory(cd)) {
                errors.add("charsDir 不存在: " + charsDir);
            } else {
                List<Path> files = null;
                try {
                    files = listFiles(cd);
                } catch (Exception e) {
                    // 目录读不了 ≠ 缺图：说成"缺图"是把"判不定"当"客观缺失"，会诱发无谓重出素材
                    errors.add("charsDir 不可读，角色卡是否齐备**无法判定**（查不了，不是缺图）: " + charsDir + " — " + e);
                }
                if (files != null) {
                    for (String name : chars.keySet()) {
                        if (!hasAsset(files, name)) errors.add("角色卡缺图: " + name + "（" + charsDir + "）");
                    }
                }
            }
        }
        List<String> scenes = new ArrayList<>();
        for (Object o : Json.arrOr(sb, "scenes")) scenes.add(String.valueOf(o));
        if (!assetCheck) {
            /* assetCheck=false：已在上方显式记 SKIPPED，场景实存判据一并跳过 */
        } else if (scenes.isEmpty()) {
            out.put("sceneCheck", "N/A（分镜未声明 scenes：无场景图可核，不等于「已核验」）");
        } else if (scenesDir == null || scenesDir.isBlank()) {
            errors.add("scenesDir 未配置：场景库实存判据无法执行（分镜已声明 " + scenes.size() + " 个场景）");
        } else {
            Path sd = Path.of(scenesDir);
            if (!Files.isDirectory(sd)) {
                errors.add("scenesDir 不存在: " + scenesDir);
            } else {
                List<Path> files = null;
                try {
                    files = listFiles(sd);
                } catch (Exception e) {
                    errors.add("scenesDir 不可读，场景图是否齐备**无法判定**（查不了，不是缺图）: " + scenesDir + " — " + e);
                }
                if (files != null) {
                    for (String src : scenes) {
                        if (!sceneAssetExists(files, src)) errors.add("场景库缺图: " + src + "（文件名需含该场景ID）");
                    }
                }
            }
        }
        if (!assetCheck) {
            /* 已在上方显式记 SKIPPED，不覆盖 */
        } else {
            out.put("charsAssetCheck", chars.isEmpty() ? "N/A（分镜未声明 chars）"
                    : (charsDir == null || charsDir.isBlank() ? "UNVERIFIED（charsDir 未配置）" : "checked"));
        }
        if (!assetCheck) {
            /* 已在上方显式记 SKIPPED，不覆盖 */
        } else if (scenes.isEmpty()) {
            out.put("sceneAssetCheck", "N/A（未声明 scenes）");
        } else {
            out.put("sceneAssetCheck", scenesDir == null || scenesDir.isBlank() ? "UNVERIFIED（scenesDir 未配置）" : "checked");
        }

        out.put("shots", i);
        out.put("chars", chars.size());
        out.put("checkedScope", only.isEmpty() ? "全部 " + i + " 镜" : ("only=" + only + "（其余镜不在本次工作范围，未检）"));
        out.put("pictureRefCheck", requirePictureRefs
                ? ("checked=" + picStat[0] + " 镜（另有 " + picStat[1] + " 镜未使用 <Picture N> 语法，判据不适用）")
                : "OFF（requirePictureRefs=false）");
        if (!errors.isEmpty()) {
            out.put("errors", errors);
            out.put("why", "分镜前置验收未过（" + errors.size() + " 项）——风险前移：不进 gen");
            return Capability.ActionResult.fail(out);
        }
        // 素材版本凭据（供 G3 比对：gen 吃的分镜必须和验收时一致）
        // B9：戳不可读时一律 FAIL（与 G3 assetStamp 失败语义对齐；旧实现返回 "unreadable" 照常 PASS）
        String stamp = md5(Path.of(sbPath));
        if (stamp == null) {
            out.put("why", "分镜表素材版本戳计算失败（不可读，不许当作已验收）: " + sbPath);
            return Capability.ActionResult.fail(out);
        }
        out.put("storyboardStamp", stamp);
        return Capability.ActionResult.pass(out);
    }

    /**
     * gates.pictureRefs —— **参考图绑定专项门禁**（`<Picture N>` 缺图即 FAIL）。
     *
     * <p>为什么要有这个独立入口：`drama-episode-refs/v1`（带参考图的 H3 原生出片流）此前只有 creative
     * 素材存在性检查、**没有任何 storyboard 门禁** ⇒ 2026-10-06 天师预告片 12 镜全部引用
     * `<Picture 2>`（=起始帧构图）却每镜只绑 1 张定妆照，ComfyUI 照常返回 success、
     * 产物照常落盘、全链照常 PASS ⇒ **一张参考图静默丢失**，模型只能靠文字猜开局构图。
     *
     * <p>为什么不是直接给它挂完整的 {@code gates.storyboard}：完整 G0 还要求 charsDir/scenesDir
     * **路径绑定**与逐镜 visualBasis（协议 v2）。refs 流现存项目这两条数据都不成立
     * （实测：refs 流现存两个项目共 39 镜**均无 visualBasis**、两条 profile 均未配这两个目录）——
     * 硬挂的结果是老项目在开工第一秒被 `@paths.charsDir 未绑定` 与「缺 visualBasis」挡死，
     * 那是**措施漂移**（把整批作业挡在门外）而不是加固。故开出这条只跑第⑤判据的专用门禁：
     * 新增路径依赖为零（只吃 `@paths.storyboard`，本流 creative/gen 已强制绑定该键），
     * 判据代码与 G0 同源（共用 {@link #pictureErrors}），强度不打折。三态语义与 G0 完全一致。
     */
    public static Capability.ActionResult checkPictureRefs(Map<String, Object> args) {
        String sbPath = Json.strOr(args, "storyboard", null);
        if (sbPath == null || sbPath.isBlank()) {
            return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 storyboard"));
        }
        boolean requirePictureRefs = Json.boolOr(args, "requirePictureRefs", true);
        int[] stat = new int[2];
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();

        Map<String, Object> sb;
        try {
            sb = Json.parseObj(Files.readString(Path.of(sbPath)));
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "分镜表读取/解析失败: " + e));
        }
        List<Object> shots = Json.arr(sb, "shots");
        if (shots.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "shots 为空（没有镜可验）"));
        // ★ only 范围过滤（与 check() 同一口径）：门禁范围=工作范围；输出显式写明检查范围。
        Set<Long> only = new LinkedHashSet<>();
        for (Object o : Json.arrOr(args, "only")) {
            try { only.add(Long.parseLong(String.valueOf(o).trim())); }
            catch (NumberFormatException e) { /* 非数字项忽略 */ }
        }
        int i = 0;
        for (Object o : shots) {
            i++;
            if (!(o instanceof Map<?, ?> mm)) {
                errors.add("shot " + i + ": 元素不是对象（分镜表结构非法）: " + clip(o));
                continue;
            }
            Map<String, Object> shot = castMap(mm);
            long id = Json.longOr(shot, "id", 0);
            if (!only.isEmpty() && !only.contains(id)) continue;
            String visual = String.valueOf(shot.getOrDefault("visual", "")).trim();
            if (visual.isEmpty()) errors.add("shot " + i + ": visual 为空（没有提示词无从谈参考图）");
            errors.addAll(pictureErrors(shot, i, visual, requirePictureRefs, stat));
        }
        out.put("shots", i);
        out.put("checkedScope", only.isEmpty() ? "全部 " + i + " 镜" : ("only=" + only + "（其余镜不在本次工作范围，未检）"));
        out.put("pictureRefCheck", requirePictureRefs
                ? ("checked=" + stat[0] + " 镜（另有 " + stat[1] + " 镜未使用 <Picture N> 语法，判据不适用）")
                : "OFF（requirePictureRefs=false）");
        if (!errors.isEmpty()) {
            out.put("errors", errors);
            out.put("why", "参考图绑定未过（" + errors.size() + " 项）——不进 gen：缺一张就是少一张参考图");
            return Capability.ActionResult.fail(out);
        }
        String stamp = md5(Path.of(sbPath));
        if (stamp == null) {
            out.put("why", "分镜表素材版本戳计算失败（不可读，不许当作已验收）: " + sbPath);
            return Capability.ActionResult.fail(out);
        }
        out.put("storyboardStamp", stamp);
        return Capability.ActionResult.pass(out);
    }

    /**
     * ⑤ `<Picture N>` ↔ `refs_all` 绑定判据 —— **单一真源**。
     *
     * <p>抽成独立方法是因为它现在被两个入口共用：完整 G0（{@link #check}）与参考图出片流的
     * 专项门禁（{@link #checkPictureRefs}）。同一条判据若在各入口各写一份，迟早分叉成两种口径
     * （一处 FAIL 一处 PASS），而参考图丢失恰恰是**不会报错**的那类故障，分叉即防线失效。
     *
     * @param visual              该镜提示词（已 trim）
     * @param stat                统计出参 int[2]：{0}=判据实际执行的镜数，{1}=判据不适用的镜数
     * @return 该镜的判据错误（空 = 通过）；缺图时最后一号若为起始帧会单独点名
     */
    private static List<String> pictureErrors(Map<String, Object> shot, int idx, String visual,
                                              boolean requirePictureRefs, int[] stat) {
        List<String> errs = new ArrayList<>();
        if (!requirePictureRefs) return errs;
        List<Integer> pics = pictureRefs(visual);
        if (pics.isEmpty()) { stat[1]++; return errs; }   // 未用 <Picture N> 语法：判据不适用，不假装核过
        stat[0]++;
        int actual = Json.arrOr(shot, "refs_all").size();
        int max = 0;
        for (int p : pics) if (p > max) max = p;
        // 编号须为连续的 1..max：断层说明提示词写错了号（N 与实际图对不上位）
        boolean contiguous = true;
        for (int n = 1; n <= max; n++) if (!pics.contains(Integer.valueOf(n))) contiguous = false;
        if (!contiguous) {
            errs.add("shot " + idx + ": <Picture N> 编号不连续 " + pics + "（须为 1.." + max
                    + "，否则 N 与绑定图对不上位）");
        }
        if (max > actual) {
            StringBuilder miss = new StringBuilder();
            for (int n = actual + 1; n <= max; n++) {
                if (miss.length() > 0) miss.append('/');
                miss.append("Picture ").append(n);
                // 最后一号通常是「起始帧/开局构图」——单独点名，避免被当成普通出戏参考漏改
                if (n == max && isOpeningFrame(visual, n)) miss.append("(起始帧)");
            }
            errs.add("shot " + idx + ": 缺参考图绑定 —— 提示词引用 <Picture 1.." + max
                    + ">，实际只绑 " + actual + " 张；未绑定：" + miss
                    + "（ComfyUI 会照常出片并 success ⇒ 参考图静默丢失，必须在这里拦）");
        }
        return errs;
    }

    /**
     * 手工扫出 visual 里引用的 `<Picture N>` 编号（去重、升序）。
     * <p>为什么要手扫而不用正则：本文件头已注明"全零正则（本机 JDK 正则不可信）"，
     * 且这里要的只是 `<Picture ` + 数字 + `>` 这种极简模式，手扫既可靠也更容易说清判定边界。
     */
    private static List<Integer> pictureRefs(String visual) {
        List<Integer> out = new ArrayList<>();
        if (visual == null || visual.isEmpty()) return out;
        String low = visual.toLowerCase(java.util.Locale.ROOT);
        int i = 0;
        while (true) {
            int at = low.indexOf("<picture", i);
            if (at < 0) break;
            int p = at + "<picture".length();
            while (p < low.length() && (low.charAt(p) == ' ' || low.charAt(p) == '\t')) p++;
            int q = p;
            while (q < low.length() && low.charAt(q) >= '0' && low.charAt(q) <= '9') q++;
            if (q == p) { i = at + "<picture".length(); continue; }   // `<Picture X>` 无名也没有编号
            int close = low.indexOf('>', q);
            if (close < 0) break;
            try {
                int n = Integer.parseInt(low.substring(p, q));
                if (n > 0 && !out.contains(Integer.valueOf(n))) out.add(n);
            } catch (NumberFormatException ignored) {
                // 数字过长等非预期输入：不当引用，跳过（不计入缺失判据）
            }
            i = close + 1;
        }
        out.sort(Integer::compareTo);
        return out;
    }

    /** 该 Picture 是否被写成了「起始帧/开局构图」（这一张漏绑最致命，故单独点名）。 */
    private static boolean isOpeningFrame(String visual, int n) {
        String low = visual.toLowerCase(java.util.Locale.ROOT);
        return low.contains("opening composition") || low.contains("起始帧")
                || low.contains("首帧") || low.contains("first frame");
    }

    /** 列目录里的普通文件。IOException 交给调用方转成"查不了"，绝不在这里吞成"缺图"。 */
    private static List<Path> listFiles(Path dir) throws java.io.IOException {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> ls = Files.newDirectoryStream(dir)) {
            for (Path p : ls) if (Files.isRegularFile(p)) out.add(p);
        }
        return out;
    }

    /** 角色卡图片后缀白名单（定妆图才是素材；'.txt' 同名文件、同名**目录**都不算）。 */
    private static final String[] IMG_EXT = {".png", ".jpg", ".jpeg", ".webp"};

    /**
     * 角色卡是否实存。
     * <p>必须是**普通文件** + 图片后缀：旧实现只比"词干 == name"，于是 {@code 角色库/<角色>/}
     * 这种同名**目录**就能满足"角色卡缺图"判据——而项目的角色库恰是这种结构，
     * 一旦 charsDir 指到角色库，每个角色都有同名子目录 → 判据全过而一张定妆图都没有。
     */
    private static boolean hasAsset(List<Path> files, String name) {
        for (Path p : files) {
            String n = p.getFileName().toString();
            int dot = n.lastIndexOf('.');
            if (dot <= 0) continue;
            String ext = n.substring(dot).toLowerCase(java.util.Locale.ROOT);
            boolean img = false;
            for (String e : IMG_EXT) if (e.equals(ext)) { img = true; break; }
            if (!img) continue;
            if (n.substring(0, dot).equals(name)) return true;
        }
        return false;
    }

    /** 场景库是否有该 src 的图（文件词干整体等于，或 src 以 ID 边界出现在词干里）。 */
    private static boolean sceneAssetExists(List<Path> files, String src) {
        // 归一化双侧（全角→半角、转小写、数字词元去前导零）后再按 ID 边界比：
        //   · 旧实现用 Character.isLetterOrDigit 当"词字符"，CJK 也算 → src="饺子馆" 撞上
        //     文件 "01-饺子馆内景.png" 时右边界落在 '内' → 判不匹配 → 误报"场景库缺图"；
        //     现在边界只认 ASCII 字母数字（场景 ID 是 ASCII 词元，中文是分隔/描述）。
        //   · 大小写、全角数字、前导零（SC-01 vs SC-1）一并抹平，避免同一素材两种写法互不匹配。
        String ns = stripLeadingZeros(normId(src));
        if (ns.isEmpty()) return false;
        for (Path p : files) {
            String n = p.getFileName().toString();
            String base = n.contains(".") && !n.startsWith(".")
                    ? n.substring(0, n.lastIndexOf('.')) : n;
            String nb = stripLeadingZeros(normId(base));
            if (nb.equals(ns)) return true;
            int i = nb.indexOf(ns);
            while (i >= 0) {
                boolean leftOk = i == 0 || !isIdChar(nb.charAt(i - 1));
                int end = i + ns.length();
                boolean rightOk = end >= nb.length() || !isIdChar(nb.charAt(end));
                if (leftOk && rightOk) return true;
                i = nb.indexOf(ns, i + 1);
            }
        }
        return false;
    }

    /** ID 边界字符：只认 ASCII 字母数字（'_' '-' 与中文都当分隔符）。 */
    private static boolean isIdChar(char c) {
        return c < 0x80 && Character.isLetterOrDigit(c);
    }

    /** 归一化：全角数字/字母 → 半角，统一小写。 */
    static String normId(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '０' && c <= '９') c = (char) (c - '０' + '0');
            else if (c >= 'Ａ' && c <= 'Ｚ') c = (char) (c - 'Ａ' + 'a');
            else if (c >= 'ａ' && c <= 'ｚ') c = (char) (c - 'ａ' + 'a');
            else c = Character.toLowerCase(c);
            b.append(c);
        }
        return b.toString();
    }

    /** 数字词元去前导零（'01-x' → '1-x'；两侧同款才保证 SC-01 与 SC-1 等价）。 */
    static String stripLeadingZeros(String s) {
        StringBuilder b = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9' && (i == 0 || !isIdChar(s.charAt(i - 1)))) {
                int j = i;
                while (j < s.length() && s.charAt(j) >= '0' && s.charAt(j) <= '9') j++;
                int k = i;
                while (k < j - 1 && s.charAt(k) == '0') k++;
                b.append(s, k, j);
                i = j;
                continue;
            }
            b.append(c);
            i++;
        }
        return b.toString();
    }

    /** 失败返回 null（不是 "unreadable" 之类的占位串）——占位串会让调用方误读成"已验收"。 */
    private static String md5(Path f) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(Files.readAllBytes(f)));
        } catch (Exception e) {
            return null;
        }
    }

    private static String clip(Object o) {
        String s = String.valueOf(o);
        return s.length() > 50 ? s.substring(0, 50) + "…" : s;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> m) { return (Map<String, Object>) m; }
}
