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
        // 素材版本戳（V1 复检 GLM：不得自证——引擎**不自动回填**，须人工把首跑 G3 输出的 stamp 写进 profile）
        if (g3.get("assetStamp") == null) {
            out.add("素材版本戳未锁定（把首跑 G3 输出的 assetStamp 人工写入 profile.expectedAssetStamp 后才生效；引擎不自动回填）");
        }
        // SKIP（assumed-pass / blocked）——V1 复检（三家一致）：SKIP ≠ 验过
        for (var e : statusByStage.entrySet()) {
            if ("SKIP".equals(e.getValue())) {
                String why = String.valueOf(dataByStage.getOrDefault(e.getKey(), Map.of()).getOrDefault("why", ""));
                out.add("stage 未验（SKIP: " + e.getKey() + (why.isBlank() ? "" : " — " + why) + "）");
            }
        }

        // 分辨率
        Map<String, Object> video = profile.get("video") instanceof Map<?, ?> v ? (Map<String, Object>) v : Map.of();
        if (Json.strOr(video, "expectResolution", null) == null) {
            out.add("分辨率未校验（video.expectResolution 未配置）");
        }
        // runTag 强制
        Map<String, Object> wf = profile.get("workflow") instanceof Map<?, ?> w ? (Map<String, Object>) w : Map.of();
        boolean requireTag = false;
        boolean hasExec = false;
        for (Object o : Json.arrOr(wf, "stages")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> st = (Map<String, Object>) o;
            if ("exec.run".equals(st.get("action"))) hasExec = true;
            if (!"g2".equals(st.get("id"))) continue;
            if (st.get("args") instanceof Map<?, ?> a) {
                Object rt = ((Map<?, ?>) a).get("requireTag");
                requireTag = Boolean.TRUE.equals(rt);
            }
        }
        if (!requireTag) {
            out.add("音频段 runTag 命名未强制（g2.requireTag=false）");
        }
        if (hasExec) {
            out.add("exec.run 无命令白名单（信任边界=profile 作者；防篡改需自建签名/校验，引擎不提供）");
        }
        // 未跑的 stage（可判定"没做过"）
        for (var e : statusByStage.entrySet()) {
            if (e.getValue() == null) out.add("stage 未执行: " + e.getKey());
        }
        return out;
    }

    /** 曾 FAIL/ERROR 而最后状态为 PASS 的 stage（重跑覆盖）——显式声明，不留静默洗白（V2 复检 DeepSeek）。
     *
     *  <p>⚠ 为什么 ERROR 必须同罪（清单第 7 条）：WorkflowEngine 把 <code>FAIL</code> **和**
     *  <code>ERROR</code> 都写进台账，而 ERROR 更可疑（action 抛异常 / action 未注册）。
     *  只记 FAIL 会漏判「抛异常后重跑 PASS」——那正是"覆盖式通过"里最该拦的一种。 */
    public static List<String> failOverridden(Ledger ledger, String runId) {
        List<String> out = new ArrayList<>();
        Map<String, Boolean> sawBad = new LinkedHashMap<>();
        Map<String, String> last = new LinkedHashMap<>();
        for (var row : ledger.read().rows()) {
            if (!"result".equals(String.valueOf(row.get("kind")))) continue;
            if (!runId.equals(String.valueOf(row.get("runId")))) continue;
            String st = String.valueOf(row.get("stage"));
            String status = String.valueOf(row.get("status"));
            if ("FAIL".equals(status) || "ERROR".equals(status)) sawBad.put(st, true);
            last.put(st, status);
        }
        for (var e : sawBad.entrySet()) {
            if ("PASS".equals(last.get(e.getKey()))) out.add(e.getKey());
        }
        return out;
    }

    /** 从台账行抽取各 stage 最新 data。
     *
     *  <p>⚠ 必须与状态表同一口径（清单第 6 条）：状态表走 <code>Ledger.lastStatuses</code>
     *  （assumed-pass 重述不得覆盖真实 PASS），若这里按文件顺序取最后一条 data，
     *  就会出现"状态是 PASS、却挂着 assumed-pass 那一行的 why"的错配 ——
     *  limitations 与实际结论互相打脸。故只接受「与聚合结论同状态」的行。 */
    public static Map<String, Map<String, Object>> dataByStage(Ledger ledger, String runId) {
        Map<String, String> agg = ledger.lastStatuses(runId);   // 与 verify / board / resume 同一份聚合
        Map<String, Map<String, Object>> m = new LinkedHashMap<>();
        var r = ledger.read();
        for (Map<String, Object> row : r.rows()) {
            if (!"result".equals(String.valueOf(row.get("kind")))) continue;
            if (!runId.equals(String.valueOf(row.get("runId")))) continue;
            String stage = String.valueOf(row.get("stage"));
            if (!String.valueOf(row.get("status")).equals(agg.get(stage))) continue;
            if (row.get("data") instanceof Map<?, ?> d) {
                @SuppressWarnings("unchecked")
                Map<String, Object> dm = (Map<String, Object>) d;
                m.put(stage, dm);
            }
        }
        return m;
    }

    @SuppressWarnings("unused")
    private static Path unused(Path p) { return p; }
}
