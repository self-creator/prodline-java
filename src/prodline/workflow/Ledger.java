package prodline.workflow;

import prodline.util.Json;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 出片台账（JSONL）= 证据链。
 * 铁律（源自产线实测教训）：
 *  - 「意图先落、结果后补」：stage 开跑前写 intent，所有分支（含异常/跳过）补写 result ——
 *    「有意图无结果」成为可判定异常；
 *  - 「读到 0 条」≠「读不到」：read() 返回 (rows, diag)，ABSENT/UNREADABLE 不得读成"没问题"；
 *  - 写后读回校验：落盘内容与本次要写的不一致就抛错；
 *  - 重复结果、孤儿结果都是异常（报而不阻断 = 有噪音的放行）。
 */
public final class Ledger {

    private final Path file;
    // 持柄追加写（ISS-2，2026-10-03 首跑实证）：每次 write 重新 open(APPEND) 在受限环境
    // （沙箱文件写代理）下第二次写确定性 AccessDenied；持柄后同进程内追加全程复用同一句柄。
    private java.nio.channels.FileChannel ch;

    public Ledger(Path file) { this.file = file; }

    public Path file() { return file; }

    public synchronized void write(Map<String, Object> entry) {
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            byte[] line = (Json.write(entry) + "\n").getBytes(StandardCharsets.UTF_8);
            if (ch == null) {
                ch = java.nio.channels.FileChannel.open(file,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            }
            ch.write(java.nio.ByteBuffer.wrap(line));
            ch.force(false);
            // 写后读回校验
            List<String> all = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (all.isEmpty() || !all.get(all.size() - 1).equals(new String(line, StandardCharsets.UTF_8).trim())) {
                throw new IllegalStateException("台账写后读回不一致: " + file);
            }
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new UncheckedIOException(new java.io.IOException(ex));
        }
    }

    public void intent(String runId, String stage) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "intent");
        m.put("runId", runId);
        m.put("stage", stage);
        m.put("ts", Instant.now().toString());
        m.put("pid", ProcessHandle.current().pid());
        write(m);
    }

    public void result(String runId, String stage, String status, Map<String, Object> data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "result");
        m.put("runId", runId);
        m.put("stage", stage);
        m.put("status", status);
        m.put("ts", Instant.now().toString());
        if (data != null) m.put("data", data);
        write(m);
    }

    public record ReadDiag(String state, int lines, int badLines) {
        public static final String OK = "OK";
        public static final String ABSENT = "ABSENT";
        public static final String UNREADABLE = "UNREADABLE";
    }

    public record ReadOut(List<Map<String, Object>> rows, ReadDiag diag) {}

    public ReadOut read() {
        if (!Files.exists(file)) return new ReadOut(List.of(), new ReadDiag(ReadDiag.ABSENT, 0, 0));
        try {
            List<String> ls = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<Map<String, Object>> rows = new ArrayList<>();
            int bad = 0;
            for (String l : ls) {
                if (l.isBlank()) continue;
                try {
                    rows.add(Json.parseObj(l));
                } catch (Exception x) {
                    bad++; // 坏行照样跳过但必须计数
                }
            }
            return new ReadOut(rows, new ReadDiag(ReadDiag.OK, ls.size(), bad));
        } catch (Exception e) {
            return new ReadOut(List.of(), new ReadDiag(ReadDiag.UNREADABLE, 0, 0));
        }
    }

    private static String key(String runId, String stage) { return runId + "/" + stage; }

    /** 硬异常：有意图无结果(超宽限) / 重复结果 / 孤儿结果 / 台账不可读 / 坏行。 */
    public List<String> anomalies(long graceMinutes) {
        List<String> out = new ArrayList<>();
        ReadOut r = read();
        switch (r.diag().state()) {
            case ReadDiag.UNREADABLE -> { out.add("台账不可读: " + file); return out; }
            case ReadDiag.ABSENT -> { out.add("台账不存在: " + file); return out; }
            default -> {}
        }
        if (r.diag().badLines() > 0) out.add("台账含坏行 " + r.diag().badLines() + " 条");

        Map<String, Instant> intents = new HashMap<>();
        Map<String, Integer> resultCount = new HashMap<>();
        Map<String, String> resultStatus = new HashMap<>();
        Map<String, Boolean> consecutiveDup = new HashMap<>();
        String prevKind = null, prevKey = null;
        for (Map<String, Object> row : r.rows()) {
            String kind = String.valueOf(row.get("kind"));
            String runId = String.valueOf(row.get("runId"));
            String stage = String.valueOf(row.get("stage"));
            String k = key(runId, stage);
            if ("intent".equals(kind)) {
                // 新 intent = 新一轮尝试的开始（合法重跑：intent 隔开的两条 result 不是重复）
                intents.put(k, parseTs(row.get("ts")));
            } else if ("result".equals(kind)) {
                resultCount.merge(k, 1, Integer::sum);
                resultStatus.put(k, String.valueOf(row.get("status")));
                // 相邻判定：上一行同 key 且也是 result → 连续无新 intent 的重复
                if ("result".equals(prevKind) && k.equals(prevKey)) consecutiveDup.put(k, true);
            }
            prevKind = kind; prevKey = k;
        }
        long nowMs = System.currentTimeMillis();
        for (var e : intents.entrySet()) {
            if (resultCount.containsKey(e.getKey())) continue;
            long ageMs = nowMs - e.getValue().toEpochMilli();
            if (ageMs > graceMinutes * 60_000) out.add("有意图无结果(超宽限): " + e.getKey());
        }
        for (var e : resultCount.entrySet()) {
            // 重复结果 = 同 stage **连续**两条 result（中间无新 intent = 没有新尝试却再出结论）
            // 合法重跑（intent 隔开的多条 result）不算——V1 复检 三家一致命中的语义矛盾，已修
            if (Boolean.TRUE.equals(consecutiveDup.get(e.getKey())))
                out.add("重复结果(连续无新intent): " + e.getKey());
            if (!intents.containsKey(e.getKey())) out.add("孤儿结果: " + e.getKey());
        }
        // 注意：FAIL/ERROR 结论是台账里的合法记录（交付判定走 verify 的状态表），不算证据链异常。
        return out;
    }

    /** 各 stage 的**最后一条** result 状态（--resume 重建事件集用；无 result 的 stage 不在表内）。 */
    public Map<String, String> lastStatuses(String runId) {
        Map<String, String> out = new LinkedHashMap<>();
        ReadOut r = read();
        if (!ReadDiag.OK.equals(r.diag().state())) return out;
        for (Map<String, Object> row : r.rows()) {
            if (!"result".equals(String.valueOf(row.get("kind")))) continue;
            if (!runId.equals(String.valueOf(row.get("runId")))) continue;
            String stage = String.valueOf(row.get("stage"));
            String status = String.valueOf(row.get("status"));
            // ISS-10b（2026-10-03 首跑实证）：resume 的 assumed-pass 行是**重述**不是**新验**——
            // 它不得覆盖先前的真实 PASS，否则一次中断的 resume 会毒化信任判定，
            // 导致下一次 resume 把已完成 stage 全部真重跑（代价实测 3.5h GPU）。
            if ("SKIP".equals(status)) {
                Object why = (row.get("data") instanceof Map<?, ?> dd) ? dd.get("why") : null;
                if (String.valueOf(why).startsWith("assumed-pass") && out.containsKey(stage)
                        && "PASS".equals(out.get(stage))) {
                    continue; // 保留真实 PASS，不被 assumed-pass 重述覆盖
                }
            }
            out.put(stage, status);
        }
        return out;
    }

    /** 进行中（有意图无结果，但在宽限期内）——显式列出，不静默。 */
    public List<String> pending(long graceMinutes) {
        List<String> out = new ArrayList<>();
        ReadOut r = read();
        if (!ReadDiag.OK.equals(r.diag().state())) return out;
        Map<String, Instant> intents = new HashMap<>();
        for (Map<String, Object> row : r.rows()) {
            if ("intent".equals(String.valueOf(row.get("kind")))) {
                intents.putIfAbsent(key(String.valueOf(row.get("runId")), String.valueOf(row.get("stage"))),
                        parseTs(row.get("ts")));
            }
        }
        long nowMs = System.currentTimeMillis();
        for (var e : intents.entrySet()) {
            boolean hasResult = r.rows().stream().anyMatch(row ->
                    "result".equals(String.valueOf(row.get("kind")))
                            && key(String.valueOf(row.get("runId")), String.valueOf(row.get("stage"))).equals(e.getKey()));
            if (!hasResult && nowMs - e.getValue().toEpochMilli() <= graceMinutes * 60_000) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    /** 某次 run 各 stage 的最终 status（无结果 = null）。 */
    public Map<String, String> statusByStage(String runId) {
        Map<String, String> m = new LinkedHashMap<>();
        ReadOut r = read();
        for (Map<String, Object> row : r.rows()) {
            if (!"result".equals(String.valueOf(row.get("kind")))) continue;
            if (!runId.equals(String.valueOf(row.get("runId")))) continue;
            m.put(String.valueOf(row.get("stage")), String.valueOf(row.get("status")));
        }
        return m;
    }

    private static Instant parseTs(Object ts) {
        try {
            return Instant.parse(String.valueOf(ts));
        } catch (DateTimeParseException | NullPointerException e) {
            return Instant.EPOCH; // 坏时间戳按最老处理（超宽限→异常），不静默放过
        }
    }
}
