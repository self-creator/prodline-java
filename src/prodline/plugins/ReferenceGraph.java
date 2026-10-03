package prodline.plugins;

import prodline.kernel.Capability;
import prodline.util.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * G4 引用完整性校验（59 号报告 §5-①，协议借鉴 oh-story-dsh 的"悬空引用带行号"）：
 *   - 镜头 id 唯一
 *   - 每句台词 who 必须是分镜表 chars 里已声明的角色（悬空角色引用）
 *   - 剪辑单的 shot 号必须落在分镜表镜头数内
 *   - 剪辑单 src（场景 ID）必须在分镜表 scenes 里声明——scenes 未声明则记 UNVERIFIED
 *     （requireRefs=true 时不许 UNVERIFIED，直接 FAIL）
 * 纯静态解析，零正则（本机 JDK 正则不可信，见 README）。
 */
public final class ReferenceGraph {

    private ReferenceGraph() {}

    /** args: { storyboard, edl?, requireRefs? } */
    public static Capability.ActionResult check(Map<String, Object> args) {
        Path sb = Path.of(Json.str(args, "storyboard"));
        if (!Files.exists(sb)) return Capability.ActionResult.fail(Map.of("why", "分镜表不存在: " + sb));
        Map<String, Object> doc;
        try {
            doc = Json.parseObj(Files.readString(sb));
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "分镜表解析失败: " + e));
        }
        boolean requireRefs = Json.boolOr(args, "requireRefs", false);
        List<String> errors = new ArrayList<>();
        List<String> unverified = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();

        // ① 镜头 id 唯一
        List<Object> shots = Json.arr(doc, "shots");
        Set<Object> ids = new HashSet<>();
        for (Object o : shots) {
            // B14：非对象元素不得强转（旧实现 → CCE 冒到 action ERROR，看不出是哪一镜坏）
            if (!(o instanceof Map<?, ?> m)) {
                errors.add("shots 元素不是对象（分镜表结构非法）: " + clip(o));
                continue;
            }
            Object id = m.get("id");
            if (id != null && !ids.add(id)) errors.add("镜头 id 重复: " + id);
        }
        out.put("shots", shots.size());

        // ② 台词 who 必须 ∈ chars（悬空角色引用）
        Map<String, Object> chars = doc.get("chars") instanceof Map<?, ?> c ? (Map<String, Object>) c : Map.of();
        int dialogues = 0;
        for (Object o : shots) {
            if (!(o instanceof Map<?, ?>)) continue;   // 结构非法已在 ① 记账，不重复报
            Map<String, Object> shot = castMap(o);
            if (!(shot.get("dialogue") instanceof List<?> dl)) continue;
            for (Object d : dl) {
                if (!(d instanceof Map<?, ?> dm)) continue;
                Object who = dm.get("who");
                dialogues++;
                if (who != null && !chars.containsKey(String.valueOf(who))) {
                    errors.add("台词引用未声明角色: " + who + "（shot " + shot.get("id") + "）");
                }
            }
        }
        out.put("dialogues", dialogues);
        out.put("chars", chars.keySet());

        // ③ 剪辑单交叉校验
        String edlPath = Json.strOr(args, "edl", null);
        if (edlPath != null) {
            Path edl = Path.of(edlPath);
            if (!Files.exists(edl)) {
                errors.add("剪辑单不存在: " + edl);
            } else {
                try {
                    Map<String, Object> e = Json.parseObj(Files.readString(edl));
                    List<Object> clips = Json.arr(e, "clips");
                    out.put("edlClips", clips.size());
                    for (Object o : clips) {
                        if (!(o instanceof Map<?, ?> cm)) {   // B14：非对象元素不得强转
                            errors.add("clips 元素不是对象（剪辑单结构非法）: " + clip(o));
                            continue;
                        }
                        Map<String, Object> c = castMap(cm);
                        long shot = Json.longOr(c, "shot", -1);
                        if (shot > shots.size()) {
                            errors.add("剪辑单引用不存在的镜头: shot " + shot + "（分镜表只有 " + shots.size() + " 镜）");
                        }
                        Object src = c.get("src");
                        if (src != null) {
                            if (doc.get("scenes") instanceof List<?> scenes && !scenes.isEmpty()) {
                                if (!scenes.contains(String.valueOf(src))) {
                                    errors.add("剪辑单 src 引用未声明的场景: " + src);
                                }
                            } else {
                                unverified.add("分镜表未声明 scenes，EDL src（" + src + "）无法校验");
                            }
                        }
                    }
                } catch (Exception e) {
                    errors.add("剪辑单解析失败: " + e);
                }
            }
        }

        // ④ UNVERIFIED 处置：默认记账；requireRefs=true 时不许 UNVERIFIED（fail-closed）
        out.put("unverified", unverified);
        if (!unverified.isEmpty() && requireRefs) {
            errors.add("存在 UNVERIFIED 且 requireRefs=true：" + unverified);
        }

        if (!errors.isEmpty()) {
            out.put("why", "引用完整性校验失败");
            out.put("errors", errors);
            return Capability.ActionResult.fail(out);
        }
        return Capability.ActionResult.pass(out);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) { return (Map<String, Object>) o; }

    private static String clip(Object o) {
        String s = String.valueOf(o);
        return s.length() > 50 ? s.substring(0, 50) + "…" : s;
    }
}
