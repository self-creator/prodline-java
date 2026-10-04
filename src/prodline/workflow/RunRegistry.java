package prodline.workflow;

import prodline.util.Json;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运行治理层（引擎之上）——把「一次 run 的进程」当被管对象。
 *
 * <p>分层（2026-10-04 与用户对齐）：
 * <pre>
 *   服务守护层  scaffold.keeper 三件套 + infra.*   —— 守护长跑 GPU 服务（ComfyUI 等）
 *   运行治理层  RunRegistry + run --continue + watch —— 守护「run 进程」：登记/发现/续跑/重启
 *   工作流引擎  WorkflowEngine                      —— 只跑一次 run（DAG/事件/台账/fail-closed）
 * </pre>
 *
 * <p>引擎已有的 --resume/--fromStage 解决「怎么续」；本层解决治理三问：
 * <ol>
 *   <li><b>登记</b>：每个 runDir 落 {@code run.json}（runId/flow/profileSha/status/pid）——
 *       进程死了它还是 RUNNING，这就是「未完成」的证据，与台账证据链同一哲学；</li>
 *   <li><b>发现</b>：扫 runsDir 找「可续跑」的 run（status != DONE），按 profileSha 匹配配置——
 *       配置变了不自动续（fail-closed，改了 paths 还拿旧断点跑是错的），只显式提示；</li>
 *   <li><b>守护</b>：{@code prodline watch} 以子进程方式拉起 {@code run --continue}，
 *       崩溃/锁占用按决策表自动重启（有上限），门禁红灯不重启（重启无意义，需修输入）。</li>
 * </ol>
 *
 * <p>为什么 run.json 是小文件直写而非记进台账：台账是 stage 级证据链（intent/result），
 * run 级状态由治理层自持，两层互不掺和——坏一行 run.json 只降级为「未登记」（显式提示，
 * 不自动续），绝不污染台账判据。
 */
public final class RunRegistry {

    private RunRegistry() {}

    /** run.json 状态字面量。RUNNING=在跑（含进程已死未收尾）；FAILED=跑完但有红灯；DONE=全绿完成。 */
    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";

    /** 可续跑 = 非 DONE（RUNNING=进程没了/还活着由 run.lock 兜底；FAILED=红灯修完后续跑）。 */
    public static boolean continuable(Map<String, Object> state) {
        if (state == null) return false;
        String st = String.valueOf(state.get("status"));
        return RUNNING.equals(st) || FAILED.equals(st);
    }

    // ── profileSha：配置指纹（canonical JSON + SHA-256）────────────────────

    /**
     * profile 的稳定指纹：canonical（键递归排序）序列化后取 SHA-256。
     * 用途：--continue 只续「同一份配置」的 run——改了 paths/flow.args 后旧断点不自动接，
     * 显式提示而不是静默混跑新旧输入。
     */
    public static String profileSha(Map<String, Object> profile) {
        return sha256(Json.canonical(profile));
    }

    static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (byte x : d) {
                int hi = (x >> 4) & 0xF, lo = x & 0xF;
                b.append("0123456789abcdef".charAt(hi)).append("0123456789abcdef".charAt(lo));
            }
            return b.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用（JDK 异常）", e);
        }
    }

    // ── 登记读写 ───────────────────────────────────────────────────────────

    /** 新建或更新 run.json（先读旧值合并，保 runId/profileSha/flow/startedAt 稳定）。 */
    public static void write(Path runDir, Map<String, Object> patch) {
        Map<String, Object> m = read(runDir);
        if (m == null) m = new LinkedHashMap<>();
        m.putAll(patch);
        try {
            Files.createDirectories(runDir);
            Path tmp = runDir.resolve("run.json.tmp");
            Path dst = runDir.resolve("run.json");
            Files.writeString(tmp, Json.write(m), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicFallback) {
                Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING); // ATOMIC_MOVE 不被支持时降级
            }
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new IllegalStateException("run.json 写入失败: " + runDir, e);
        }
    }

    /** 读 run.json；缺失/损坏返回 null（调用方按「未登记」处理，不猜）。 */
    public static Map<String, Object> read(Path runDir) {
        Path f = runDir.resolve("run.json");
        if (!Files.isRegularFile(f)) return null;
        try {
            String s = Files.readString(f, StandardCharsets.UTF_8);
            if (s.isBlank()) return null;
            return Json.parseObj(s);
        } catch (Exception e) {
            return null; // 损坏 = 未登记，显式降级，绝不猜内容
        }
    }

    /** run 收尾：写终态（DONE/FAILED + 退出码 + outcome）。进程被杀时不会走到这里 = 留在 RUNNING。 */
    public static void finish(Path runDir, int exitCode, String outcome) {
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("status", exitCode == 0 ? DONE : FAILED);
        patch.put("exitCode", (long) exitCode);
        patch.put("outcome", outcome == null ? "" : outcome);
        patch.put("endedAt", java.time.Instant.now().toString());
        write(runDir, patch);
    }

    // ── 发现：扫 runsDir ───────────────────────────────────────────────────

    /** 一条可续跑 run 的登记快照。 */
    public record Found(Path dir, String runId, String status, String flow, String profileSha) {}

    /** 扫描结果：可续跑清单（新→旧）＋未登记 run 数（旧版目录没有 run.json，只提示不自动接）。 */
    public record ScanOut(List<Found> continuableRuns, List<Path> unregisteredDirs) {}

    /**
     * 扫 runsRoot 下所有 runDir 的 run.json，收集可续跑项（按目录名倒序 = 新的在前）。
     * @param profileSha 非空则只留匹配项；null 返回全部可续跑项
     */
    public static ScanOut scan(Path runsRoot, String profileSha) {
        List<Found> cont = new ArrayList<>();
        List<Path> unreg = new ArrayList<>();
        if (runsRoot == null || !Files.isDirectory(runsRoot)) return new ScanOut(cont, unreg);
        List<Path> dirs = new ArrayList<>();
        try (var ls = Files.list(runsRoot)) {
            ls.filter(Files::isDirectory).forEach(dirs::add);
        } catch (Exception ignore) {
            return new ScanOut(cont, unreg);
        }
        dirs.sort((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString())); // 新→旧
        for (Path d : dirs) {
            Map<String, Object> st = read(d);
            if (st == null) {
                // 没登记 ≠ 没跑过：旧版 run 目录没有 run.json——只上报，不自动续（fail-closed）
                if (Files.exists(d.resolve("ledger.jsonl"))) unreg.add(d);
                continue;
            }
            if (!continuable(st)) continue;
            String sha = String.valueOf(st.get("profileSha"));
            if (profileSha != null && !profileSha.equals(sha)) continue;
            cont.add(new Found(d, String.valueOf(st.get("runId")), String.valueOf(st.get("status")),
                    String.valueOf(st.get("flow")), sha));
        }
        return new ScanOut(cont, unreg);
    }

    // ── 托管（独立于沙箱的哨兵模式） ──────────────────────────────────────

    /**
     * 读托管计划文件（哨兵模式 {@code watch --ensure --plan} 的工单）：
     * 每行一个 profile 绝对路径；{@code #} 注释与空行跳过。
     *
     * <p>编码自适应：UTF-8 严格解码（REPORT）优先——agent 写入必然严格合法；
     * 解码失败（非法序列）回退 GBK——cmd {@code echo} 落盘是 ANSI/GBK 字节。
     * 极端情况下 GBK 字节碰巧构成合法 UTF-8 会误读成乱码路径 → run 显式报
     * 「profile 不存在」（fail-visible，不炸产线）；故中文路径建议由 agent 侧写入。
     */
    public static List<String> readPlanFile(Path plan) {
        if (plan == null || !Files.isRegularFile(plan)) return List.of();
        byte[] raw;
        try {
            raw = Files.readAllBytes(plan);
        } catch (Exception e) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        String text = decodeUtf8OrGbk(raw).replace("\uFEFF", ""); // BOM 不是路径的一部分
        for (String ln : text.split("\\r?\\n")) {
            String s = ln.strip();
            if (!s.isEmpty() && !s.startsWith("#")) out.add(s);
        }
        return out;
    }

    /** UTF-8 严格解码优先，失败回退 GBK（见 {@link #readPlanFile} 注释）。 */
    static String decodeUtf8OrGbk(byte[] raw) {
        try {
            return java.nio.charset.Charset.forName("UTF-8").newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(raw)).toString();
        } catch (Exception e) {
            return new String(raw, java.nio.charset.Charset.forName("GBK"));
        }
    }

    /**
     * 探 run.lock 是否空闲：true=空闲（可拉起）；false=被活进程持有；null=判不了。
     * run.lock 是 OS 级 FileLock——进程死了 OS 自动释放，所以「锁空闲」≈「没有实例在跑」。
     * 判不了（打不开等）按保守方处理：调用方应视为「别拉起」（误判"在跑"=停摆可恢复，
     * 误判"没跑"=双跑撞锁——两个方向的错代价不对称，见 skill infra-ops §3）。
     */
    public static Boolean probeLockFree(Path runDir) {
        Path f = runDir.resolve("run.lock");
        try (var ch = java.nio.channels.FileChannel.open(f,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
            var lk = ch.tryLock();
            if (lk != null) {
                lk.release();
                return true;
            }
            return false;
        } catch (Exception e) {
            return null; // 判不了 ≠ 判定空闲
        }
    }

    /**
     * 哨兵（ensure）门控决策表——「没有任务自动销毁」的核心纯函数。
     *
     * @param status   最新可续跑 run 的状态；null = 该 profile 没有未完成 run
     * @param lockFree {@link #probeLockFree} 的结果（true/false/null）
     * @return 0=无任务·跳过（不开新工单）；1=有实例在跑或判不了·保守跳过；2=拉起续跑
     */
    public static int ensureGate(String status, Boolean lockFree) {
        if (status == null) return 0;                 // 没有未完成 run = 无任务 → 哨兵无事可做
        if (lockFree == null || !lockFree) return 1;  // 锁被持（在跑）或判不了 → 绝不叠加
        if (FAILED.equals(status)) return 3;          // 红灯=修输入的人工领域，哨兵不自动重烧
        return 2;                                     // RUNNING+锁空闲（进程已死）→ 拉起续跑
    }

    // ── 守护决策（纯逻辑，自测钉住） ──────────────────────────────────────

    /**
     * watch 的重启决策表。
     *
     * @param rc           子进程退出码：0=DONE；1=工作流跑完但有红灯/台账异常；2=用法/配置错误；
     *                     3=runDir 锁被占（可能另一进程还在跑）；4=dry-run 校验失败；其他=崩溃/异常退出
     * @param restartsLeft 剩余重启次数
     * @return 0=收工；1=间隔后重启；2=放弃·需人工（修输入后续跑）；3=放弃·配置错误（重启无意义）
     */
    public static int watchDecision(int rc, int restartsLeft) {
        if (rc == 0) return 0;                       // 完成
        if (rc == 1) return 2;                       // 红灯是输入问题，重启不解决
        if (rc == 2 || rc == 4) return 3;            // 配置/用法错误，重启无意义
        return restartsLeft > 0 ? 1 : 2;             // 崩溃(其他)/锁占用(rc=3)：还有额度就重启
    }

    /** watch 拉起子进程的命令：同一 JVM（同 classpath）跑 {@code run --continue}。 */
    public static List<String> childRunCommand(String profilePath) {
        String home = System.getProperty("java.home");
        boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
        String javaBin = Path.of(home, "bin", win ? "java.exe" : "java").toString();
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Dstdout.encoding=UTF-8");
        cmd.add("-Dstderr.encoding=UTF-8");
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add("prodline.Main");
        cmd.add("run");
        cmd.add("--profile");
        cmd.add(profilePath);
        cmd.add("--continue");
        return cmd;
    }

    // ── GPU 空转守卫（2026-10-05）─────────────────────────────────────────
    // 起因：EP01 v41 红灯后，旧口径遗留任务卡死在 ComfyUI LoRA 错误循环里，
    // GPU 100% 空烧 2.8h 零产出——红灯转人工 ≠ 允许 GPU 无主空转。

    /** GPU 空转守卫的裁决：triggered=是否动手；reason=裁决原因（哨兵日志留痕用）。 */
    public record IdleGuardVerdict(boolean triggered, String reason) {}

    /**
     * GPU 空转守卫：红灯 run 超时后，若 ComfyUI 队列还有任务在烧 GPU、而本 runsRoot 下
     * <b>没有任何活跃 run</b> 在等产出 → 队列任务已无人消费 = 空转，自动 interrupt + 清 pending。
     *
     * <p>判据（三条全满足才动手，防误伤多项目共用 ComfyUI 的场景）：
     * <ol>
     *   <li>①红灯超时：runsRoot 下存在 status=FAILED 的 run，其 endedAt（缺失用 startedAt 兜底）
     *       距今 &gt; {@code idleLimitMin} 分钟；</li>
     *   <li>②全局无活跃：本 runsRoot 下所有 run 都不在活跃态——RUNNING 且锁被持 = 活跃；
     *       RUNNING 且锁空闲 = 死残留（不算）；锁判不了 = <b>保守当活跃，绝不动 GPU</b>；</li>
     *   <li>③队列非空：ComfyUI {@code /queue} 的 running+pending &gt; 0。</li>
     * </ol>
     * 动作：{@code POST /interrupt}（停当前）+ {@code POST /queue {"clear":true}}（清 pending）。
     * ComfyUI 请求失败按「不触发」处理（网络抖动不该让哨兵崩，下轮再试）。
     *
     * @param runsRoot      工单 profile 的 runsDir（多项目共用一个 runsDir 时即全局判定）
     * @param comfyUrl      profile 的 {@code comfyUrl}
     * @param idleLimitMin  红灯超时限（分钟）
     * @param http          共享 HttpClient（调用方持有，自检可注入）
     * @return 裁决（是否动手 + 原因）
     */
    public static IdleGuardVerdict gpuIdleGuard(Path runsRoot, String comfyUrl, long idleLimitMin,
                                                java.net.http.HttpClient http) {
        if (comfyUrl == null || comfyUrl.isBlank()) {
            return new IdleGuardVerdict(false, "无 comfyUrl，守卫不适用");
        }
        // ① 红灯超时
        java.time.Instant now = java.time.Instant.now();
        java.time.Instant redEnd = null;
        String redRunId = null;
        for (Path d : runDirs(runsRoot)) {
            Map<String, Object> st = read(d);
            if (st == null || !FAILED.equals(String.valueOf(st.get("status")))) continue;
            Object tsObj = st.get("endedAt") != null ? st.get("endedAt") : st.get("startedAt");
            java.time.Instant ts;
            try {
                ts = java.time.Instant.parse(String.valueOf(tsObj));
            } catch (Exception e) {
                continue; // 时间戳坏 → 不当红灯超时证据（宁可不动 GPU）
            }
            if (redEnd == null || ts.isBefore(redEnd)) { redEnd = ts; redRunId = String.valueOf(st.get("runId")); }
        }
        if (redEnd == null) return new IdleGuardVerdict(false, "无 FAILED run，守卫待命");
        long idleMin = java.time.Duration.between(redEnd, now).toMinutes();
        if (idleMin <= idleLimitMin) {
            return new IdleGuardVerdict(false, "红灯未超时限（" + idleMin + "/" + idleLimitMin + " 分钟）");
        }
        // ② 全局无活跃 run
        for (Path d : runDirs(runsRoot)) {
            Map<String, Object> st = read(d);
            if (st == null) continue;
            if (!"RUNNING".equals(String.valueOf(st.get("status")))) continue;
            Boolean free = probeLockFree(d);
            if (free == null) {
                return new IdleGuardVerdict(false, "有 run 锁状态判不了（" + d.getFileName() + "）→ 保守不动 GPU");
            }
            if (!free) {
                return new IdleGuardVerdict(false, "有活跃 run（" + d.getFileName() + "）在等产出 → 不清队列");
            }
        }
        // ③ ComfyUI 队列非空
        int queueSize;
        try {
            var req = java.net.http.HttpRequest.newBuilder(URI.create(comfyUrl + "/queue"))
                    .timeout(java.time.Duration.ofSeconds(8)).GET().build();
            var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            Map<String, Object> q = Json.parseObj(resp.body());
            queueSize = Json.arr(q, "queue_running").size() + Json.arr(q, "queue_pending").size();
        } catch (Exception e) {
            return new IdleGuardVerdict(false, "ComfyUI /queue 查询失败（下轮再试）: " + e.getMessage());
        }
        if (queueSize == 0) return new IdleGuardVerdict(false, "队列已空，无需清理");
        // 动手：interrupt 停当前 + clear 清 pending
        try {
            http.send(java.net.http.HttpRequest.newBuilder(URI.create(comfyUrl + "/interrupt"))
                            .timeout(java.time.Duration.ofSeconds(8)).POST(java.net.http.HttpRequest.BodyPublishers.noBody()).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            http.send(java.net.http.HttpRequest.newBuilder(URI.create(comfyUrl + "/queue"))
                            .timeout(java.time.Duration.ofSeconds(8))
                            .header("Content-Type", "application/json")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"clear\":true}")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            return new IdleGuardVerdict(false, "清理请求失败（下轮再试）: " + e.getMessage());
        }
        return new IdleGuardVerdict(true, "红灯超时（" + redRunId + " 空转 " + idleMin
                + " 分钟）+ 无活跃 run + 队列 " + queueSize + " 条 → 已 interrupt 并清 pending");
    }

    /** runsRoot 下的 run 目录（含 run.json 的），按名排序保证判定稳定。 */
    private static List<Path> runDirs(Path runsRoot) {
        if (runsRoot == null || !Files.isDirectory(runsRoot)) return List.of();
        try (var ls = Files.list(runsRoot)) {
            return ls.filter(Files::isDirectory)
                    .filter(d -> Files.exists(d.resolve("run.json")))
                    .sorted(java.util.Comparator.comparing(d -> d.getFileName().toString()))
                    .toList();
        } catch (Exception e) {
            return List.of();
        }
    }
}
