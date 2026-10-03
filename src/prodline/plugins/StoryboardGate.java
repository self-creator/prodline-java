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
import java.util.List;
import java.util.Map;

/**
 * G0 gates.storyboard —— 分镜前置门禁（59 号报告 §5-②"风险前移"的落地）。
 *
 * 分工：G4 管引用合法性（id/角色/场景/越镜——结构），本门禁管"质量与素材齐备"：
 *   ① 锚点齐备：chars 非空且每个值非空（防"只有名字没有锚点"→ 旧脸/路人脸）
 *   ② 每镜 visual 非空、frames>0（空镜头进了 gen 就是白烧一张卡）
 *   ③ 协议 v2：visualBasis（视觉依据）逐镜非空（requireVisualBasis，默认 true）
 *   ④ 素材实存：每个角色 → 角色卡/<名>.png|.jpg 实存；scenes 声明的每个 src → 场景库文件名含该 src
 *      （素材缺失在 gen 前拦，而不是出了 16 镜才发现"路人脸"）
 * 全零正则（本机 JDK 正则不可信，见 README）；素材实存检查即 G3 素材版本戳的"前移半"。
 */
public final class StoryboardGate {

    public static Capability.ActionResult check(Map<String, Object> args) {
        String sbPath = Json.str(args, "storyboard");
        boolean requireBasis = Json.boolOr(args, "requireVisualBasis", true);
        long framesDefault = Json.longOr(args, "framesDefault", 96);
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
        int i = 0;
        for (Object o : shots) {
            i++;
            // B14：非对象元素不得靠静默降级成空 Map（旧实现 → 只报 "visual 为空"，看不出表坏了）
            if (!(o instanceof Map<?, ?> mm)) {
                errors.add("shot " + i + ": 元素不是对象（分镜表结构非法）: " + clip(o));
                continue;
            }
            Map<String, Object> shot = castMap(mm);
            String visual = String.valueOf(shot.getOrDefault("visual", "")).trim();
            if (visual.isEmpty()) errors.add("shot " + i + ": visual 为空");
            if (Json.longOr(shot, "frames", framesDefault) <= 0) errors.add("shot " + i + ": frames<=0");
            if (requireBasis && String.valueOf(shot.getOrDefault("visualBasis", "")).isBlank()) {
                errors.add("shot " + i + ": 缺 visualBasis（60号协议v2：视觉依据必填）");
            }
        }

        // ④ 素材实存（角色卡 / 场景库）
        String charsDir = Json.strOr(args, "charsDir", null);
        String scenesDir = Json.strOr(args, "scenesDir", null);
        if (charsDir != null && !chars.isEmpty()) {
            Path cd = Path.of(charsDir);
            if (!Files.isDirectory(cd)) {
                errors.add("charsDir 不存在: " + charsDir);
            } else {
                for (String name : chars.keySet()) {
                    if (!hasAsset(cd, name)) errors.add("角色卡缺图: " + name + "（" + charsDir + "）");
                }
            }
        }
        List<String> scenes = new ArrayList<>();
        for (Object o : Json.arrOr(sb, "scenes")) scenes.add(String.valueOf(o));
        String scenesDirStr = scenesDir;
        if (scenesDirStr != null && !scenes.isEmpty()) {
            Path sd = Path.of(scenesDirStr);
            if (!Files.isDirectory(sd)) {
                errors.add("scenesDir 不存在: " + scenesDirStr);
            } else {
                for (String src : scenes) {
                    if (!sceneAssetExists(sd, src)) errors.add("场景库缺图: " + src + "（文件名需含该场景ID）");
                }
            }
        }

        out.put("shots", i);
        out.put("chars", chars.size());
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

    private static boolean hasAsset(Path dir, String name) {
        try (DirectoryStream<Path> ls = Files.newDirectoryStream(dir)) {
            for (Path p : ls) {
                String n = p.getFileName().toString();
                String base = n.contains(".") ? n.substring(0, n.lastIndexOf('.')) : n;
                if (base.equals(name)) return true;
            }
        } catch (Exception ignore) { }
        return false;
    }

    private static boolean sceneAssetExists(Path dir, String src) {
        // 边界匹配（V1 复检 DeepSeek：contains 会把 src=1 匹配到 场景10）——
        // 规则：去掉扩展名后 整名等于 src，或 src 以「非字母数字字符为界」出现在文件名里
        try (DirectoryStream<Path> ls = Files.newDirectoryStream(dir)) {
            for (Path p : ls) {
                String n = p.getFileName().toString();
                String base = n.contains(".") && !n.startsWith(".") ? n.substring(0, n.lastIndexOf('.')) : n;
                if (base.equals(src)) return true;
                int i = base.indexOf(src);
                while (i >= 0) {
                    boolean leftOk = i == 0 || !isWordChar(base.charAt(i - 1));
                    int end = i + src.length();
                    boolean rightOk = end >= base.length() || !isWordChar(base.charAt(end));
                    if (leftOk && rightOk) return true;
                    i = base.indexOf(src, i + 1);
                }
            }
        } catch (Exception ignore) { }
        return false;
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c); // '_' 与 '-' 同为分隔符（命名约定），不构成 ID 边界内的字符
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
