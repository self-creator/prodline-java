package prodline.workflow;

import prodline.util.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 交付边界声明（协议借鉴 oh-story-dsh 的 QA limitations）：
 * verify 报告必须写明"本次没证明什么"——没有 UNVERIFIED 字段的报告才是可疑的。
 */
public final class Limitations {

    private Limitations() {}

    /** 从 profile 配置缺口 + 各门禁最新数据推导"未证明清单"。 */
    public static List<String> of(Map<String, Object> profile, Map<String, String> statusByStage,
                                  Map<String, Map<String, Object>> dataByStage) {
        List<String> out = new ArrayList<>();
        Map<String, Object> paths = profile.get("paths") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();

        // 字幕
        if (Json.strOr(paths, "subtitle", null) == null) {
            out.add("字幕未烧录/未验（profile.paths.subtitle 未配置）");
        }
        // 台词转写（whisper）
        Map<String, Object> g3 = dataByStage.getOrDefault("g3", Map.of());
        if (String.valueOf(g3.getOrDefault("whisper", "")).startsWith("UNVERIFIED")) {
            out.add("台词转写未验（whisper UNVERIFIED：未提供 transcript）");
        }
        // 素材版本戳
        if (g3.get("assetStamp") == null) {
            out.add("素材版本戳未锁定（首次 G3 通过后回填 expectedAssetStamp）");
        }
        // 分辨率
        Map<String, Object> video = profile.get("video") instanceof Map<?, ?> v ? (Map<String, Object>) v : Map.of();
        if (Json.strOr(video, "expectResolution", null) == null) {
            out.add("分辨率未校验（video.expectResolution 未配置）");
        }
        // runTag 强制
        Map<String, Object> wf = profile.get("workflow") instanceof Map<?, ?> w ? (Map<String, Object>) w : Map.of();
        boolean requireTag = false;
        for (Object o : Json.arrOr(wf, "stages")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> st = (Map<String, Object>) o;
            if (!"g2".equals(st.get("id"))) continue;
            if (st.get("args") instanceof Map<?, ?> a) {
                Object rt = ((Map<?, ?>) a).get("requireTag");
                requireTag = Boolean.TRUE.equals(rt);
            }
        }
        if (!requireTag) {
            out.add("音频段 runTag 命名未强制（g2.requireTag=false）");
        }
        // 未跑的 stage（可判定"没做过"）
        for (var e : statusByStage.entrySet()) {
            if (e.getValue() == null) out.add("stage 未执行: " + e.getKey());
        }
        return out;
    }

    /** 从台账行抽取各 stage 最新 data。 */
    public static Map<String, Map<String, Object>> dataByStage(Ledger ledger, String runId) {
        Map<String, Map<String, Object>> m = new LinkedHashMap<>();
        var r = ledger.read();
        for (Map<String, Object> row : r.rows()) {
            if (!"result".equals(String.valueOf(row.get("kind")))) continue;
            if (!runId.equals(String.valueOf(row.get("runId")))) continue;
            if (row.get("data") instanceof Map<?, ?> d) {
                @SuppressWarnings("unchecked")
                Map<String, Object> dm = (Map<String, Object>) d;
                m.put(String.valueOf(row.get("stage")), dm);
            }
        }
        return m;
    }

    @SuppressWarnings("unused")
    private static Path unused(Path p) { return p; }
}
