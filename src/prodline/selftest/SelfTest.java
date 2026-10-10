package prodline.selftest;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.kernel.CapabilityLoader;
import prodline.kernel.EventBus;
import prodline.plugins.GatesPlugin;
import prodline.util.Json;
import prodline.workflow.Ledger;
import prodline.workflow.RunRegistry;
import prodline.workflow.StandardFlows;
import prodline.workflow.WorkflowEngine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内置自检：零 GPU、零外部网络；子进程仅限 ffmpeg 就位实测（见 t27 开头的 ffmpegProbe）。
 * 纪律：每个守卫必须配"反向自检"（恒真的守卫和恒假的守卫一样没用）。
 * <p>2026-10-04 加"执行条数"闸门（{@link #EXPECTED_CHECKS}）：本轮实测过一次"只跑了 22 条却全绿"——
 * 在 cwd 不是仓库根时 {@code Files.walk(Path.of("src"))} 抛异常，被 runAll 的唯一 catch 兜住，
 * 后面 T21–T41 一条没跑，输出与正常次长得一模一样。所以条数必须显式断言。
 */
public final class SelfTest {

    private static final List<String> FAILURES = new ArrayList<>();
    private static int passed = 0;

    /**
     * 断言总条数——**必须与实际 check() 调用数一致**（改动断言时同步改）。
     * 为什么要写死：本轮实测过"只跑了 22 条却全绿"（cwd 不对时 walk("src") 抛异常被兜住，
     * T21–T41 全没跑）。写死数字是一次**显式**的代价，换"少跑必然变红"；
     * 不一致时输出里会直接给出正确数字，照抄即可（零猜测成本）。
     */
    private static final int EXPECTED_CHECKS = 149;   // 改断言后按输出提示同步改（T17 参考图槽位 +1、gates.pictureRefs 专项门禁 +1、T48 事件图谱与双模块 +12、T48 扩展阶段按需挂载 +1、T49 标准模板 +1；2026-10-09 boot 必选项为既有断言的内容强化，不新增条数）

    /** 实际执行的断言条数（check 的"真值表"条数，不受早期 return 影响）。 */
    private static int executedChecks = 0;

    public static int runAll() {
        System.out.println("── prodline selftest ─────────────────");
        executedChecks = 0;
        try {
            cwdPreconditions();
            t01_jsonRoundtrip();
            t02_jsonErrors();
            t03_loaderTopoAndCycle();
            t04_loaderIsolation();
            t05_eventBusThreadContract();
            t06_ledgerEvidenceChain();
            t26_ledgerHeldChannelAndPoison();
            t07_engineEventDriven();
            t08_engineFailClosed();
            t09_engineOptionalAndResume();
            t10_gateAudioSegments();
            t11_gateFinalPureLogic();
            t12_regexEnvironmentSentinel();
            t13_edlValidation();
            t14_referenceGraph();
            t15_limitationsAndBoard();
            t16_scaffold();
            t17_storyboardGate();
            t18_tomatoNovelGates();
            t19_tomatoKnowledge();
            t20_protocolClean();
            t21_resumeRebuild();
            t23_standardFlowGuard();
            t24_execExpectGlobMin();
            t25_h3nativeGenerate();
            t27_voiceSynthAndMix();
            t28_subtitleBuildAndBurn();
            t29_voiceSubtitleFlowCoverage();
            t30_durationParseAndConfigExternal();
            t31_lipsyncPlanShotBatch();
            t32_upscaleQualityChain();
            t33_qcGate();
            t34_eraseAndWatermark();
            t35_refsAndDramaExt();
            t36_bootstrapAndInfraOps();
            t37_queueAndFlowRun();
            t38_voiceExtras();
            t39_stageGatesCoverage();
            t40_deliverCompliance();
            t41_migrationCoverage();
            t42_buildFreshness();
            t43_flowDeadLinkSentinel();
            t44_standardFlowLintAll();
            t47_synthRigidWiring();
            t45_runGovernance();
            t46_gpuIdleGuard();
            t48_eventGraphAndModules();
            t49_profileTemplates();
        } catch (Exception e) {
            check("selftest 自身未捕获异常", false, prodline.util.Proc.stack(e));
        }
        // 条数闸门：少跑了就必须红，且把正确数字打出来给人照抄
        int ran = executedChecks;                       // 闸门自身那一条不计入"执行条数"
        boolean countOk = ran == EXPECTED_CHECKS;
        check("T00 自检条数闸门：执行 " + ran + "/" + EXPECTED_CHECKS
                        + "（少跑=静默降级，必须红；数字不符就把 EXPECTED_CHECKS 改成 " + ran + "）",
                countOk, countOk ? null : "实际 " + ran + " 条 ≠ 期望 " + EXPECTED_CHECKS
                        + " 条：EXPECTED_CHECKS 应改为 " + ran);
        System.out.println("──────────────────────────────────────");
        System.out.println(passed + " 通过, " + FAILURES.size() + " 失败 (执行 " + ran + "/"
                + EXPECTED_CHECKS + ")");
        if (ran < EXPECTED_CHECKS) {
            System.out.println("  ⚠ 执行条数偏少：某条用例在入口就 return 了（如 ffmpeg 实测不可用 ⇒ "
                    + "T27/T28/T30/T31/T32 各只留一条守卫红）。先看上面哪条守卫红了，别把它当成偶发。");
        }
        for (String f : FAILURES) System.out.println("  ✗ " + f);
        return FAILURES.isEmpty() ? 0 : 1;
    }

    // ── T45 运行治理层（RunRegistry：登记/发现/守护决策，引擎之上）──────────
    private static void t45_runGovernance() throws Exception {
        Path root = Files.createTempDirectory("t45gov");
        try {
            Path reg = root.resolve("reg");
            Path runs = root.resolve("runs");
            Files.createDirectories(reg);
            Files.createDirectories(runs);

            // ① canonical：键序无关 + 内容敏感（profileSha 指纹的地基）
            Map<String, Object> ma = new LinkedHashMap<>();
            ma.put("flow", "drama-episode");
            ma.put("paths", Map.of("b", 2, "a", 1));
            Map<String, Object> mb = new LinkedHashMap<>();
            mb.put("paths", Map.of("a", 1, "b", 2));
            mb.put("flow", "drama-episode");
            boolean canonSame = Json.canonical(ma).equals(Json.canonical(mb));
            check("T45 canonical: 键序无关（同内容异序 → 同串）", canonSame,
                    Json.canonical(ma) + " vs " + Json.canonical(mb));
            ma.put("extra", 1);
            check("T45 canonical: 内容不同 → 串必不同", !Json.canonical(ma).equals(Json.canonical(mb)), null);

            // ② profileSha：稳定 + 区分 + 64 位 hex 形状
            Map<String, Object> p1 = Json.parseObj("{\"x\":1,\"y\":{\"b\":2,\"a\":3}}");
            Map<String, Object> p2 = Json.parseObj("{\"y\":{\"a\":3,\"b\":2},\"x\":1}");
            Map<String, Object> p3 = Json.parseObj("{\"x\":2,\"y\":{\"a\":3,\"b\":2}}");
            String s1 = RunRegistry.profileSha(p1), s2 = RunRegistry.profileSha(p2), s3 = RunRegistry.profileSha(p3);
            check("T45 profileSha: 同配置同指纹/异配置异指纹/64hex",
                    s1.equals(s2) && !s1.equals(s3) && s1.length() == 64, s1 + "/" + s2 + "/" + s3);

            // ③ 登记写读回 + 状态判定 + 终态
            Map<String, Object> init = new LinkedHashMap<>();
            init.put("runId", "20261004-000000-ffff");
            init.put("flow", "drama-episode/v1");
            init.put("profileSha", "abc");
            init.put("status", RunRegistry.RUNNING);
            RunRegistry.write(reg, init);
            Map<String, Object> back = RunRegistry.read(reg);
            check("T45 登记: 写读回字段一致", back != null && "20261004-000000-ffff".equals(back.get("runId"))
                    && "abc".equals(back.get("profileSha")), String.valueOf(back));
            check("T45 continuable: RUNNING/FAILED 可续，DONE/null 不可续",
                    RunRegistry.continuable(Map.of("status", RunRegistry.RUNNING))
                            && RunRegistry.continuable(Map.of("status", RunRegistry.FAILED))
                            && !RunRegistry.continuable(Map.of("status", RunRegistry.DONE))
                            && !RunRegistry.continuable(null), null);
            RunRegistry.finish(reg, 0, "DONE");
            check("T45 finish: rc=0 → DONE 终态（不可续）",
                    !RunRegistry.continuable(RunRegistry.read(reg)), String.valueOf(RunRegistry.read(reg)));

            // ④ scan：收录/排除/新→旧/sha 过滤/未登记上报
            Path rOld = Files.createDirectories(runs.resolve("20261004-010000-aaaa"));
            Path rNew = Files.createDirectories(runs.resolve("20261004-020000-bbbb"));
            Path rDone = Files.createDirectories(runs.resolve("20261004-030000-cccc"));
            Path rOther = Files.createDirectories(runs.resolve("20261004-040000-dddd"));
            Path rLegacy = Files.createDirectories(runs.resolve("20261004-050000-eeee"));
            RunRegistry.write(rOld, Map.of("runId", "old", "status", RunRegistry.RUNNING, "profileSha", "abc", "flow", "f"));
            RunRegistry.write(rNew, Map.of("runId", "new", "status", RunRegistry.FAILED, "profileSha", "abc", "flow", "f"));
            RunRegistry.write(rDone, Map.of("runId", "done", "status", RunRegistry.DONE, "profileSha", "abc", "flow", "f"));
            RunRegistry.write(rOther, Map.of("runId", "other", "status", RunRegistry.RUNNING, "profileSha", "zzz", "flow", "f"));
            Files.writeString(rLegacy.resolve("ledger.jsonl"), "{}\n");
            var all = RunRegistry.scan(runs, null);
            var matched = RunRegistry.scan(runs, "abc");
            boolean scanOk = all.continuableRuns().size() == 3
                    && all.continuableRuns().get(0).dir().getFileName().toString().endsWith("dddd")
                    && matched.continuableRuns().size() == 2
                    && matched.continuableRuns().get(0).dir().getFileName().toString().endsWith("bbbb")
                    && matched.continuableRuns().get(1).dir().getFileName().toString().endsWith("aaaa")
                    && all.unregisteredDirs().size() == 1;
            check("T45 scan: 新→旧排序/DONE 排除/sha 过滤/未登记上报", scanOk,
                    "all=" + all.continuableRuns().size() + " matched=" + matched.continuableRuns().size()
                            + " unreg=" + all.unregisteredDirs().size());

            // ⑤ 守护决策表（watch 的重启策略，纯逻辑钉死）
            check("T45 watch: rc0→收工, rc1→人工（红灯=输入问题，重启不解决）",
                    RunRegistry.watchDecision(0, 5) == 0 && RunRegistry.watchDecision(1, 5) == 2, null);
            check("T45 watch: rc2/rc4→配置错误（重启无意义）",
                    RunRegistry.watchDecision(2, 5) == 3 && RunRegistry.watchDecision(4, 5) == 3, null);
            check("T45 watch: 崩溃/锁占用→有额度重启、无额度转人工",
                    RunRegistry.watchDecision(3, 2) == 1 && RunRegistry.watchDecision(3, 0) == 2
                            && RunRegistry.watchDecision(137, 1) == 1 && RunRegistry.watchDecision(137, 0) == 2, null);

            // ⑥ 子进程命令：同一 JVM/classpath 拉 run --continue
            List<String> cmd = RunRegistry.childRunCommand("p.json");
            check("T45 子进程命令: java + prodline.Main run --continue + profile",
                    cmd.get(0).contains("java") && cmd.contains("prodline.Main")
                            && cmd.contains("run") && cmd.contains("--continue") && cmd.contains("p.json"),
                    String.join(" ", cmd));

            // ⑦ 托管工单 readPlanFile：UTF-8 优先/GBK 回退/注释空行跳过/缺失容错
            Path plan = root.resolve("plan.txt");
            Files.writeString(plan, "# 注释行\n\nx/a.json\n", StandardCharsets.UTF_8);
            var planLines = RunRegistry.readPlanFile(plan);
            check("T45 plan: 注释+空行跳过，只留有效行", planLines.size() == 1
                    && "x/a.json".equals(planLines.get(0)), String.valueOf(planLines));
            Files.writeString(plan, "/目录/分镜.json\n", StandardCharsets.UTF_8);
            var utf8Lines = RunRegistry.readPlanFile(plan);
            check("T45 plan: UTF-8 中文路径（agent 写入）原样读回",
                    utf8Lines.size() == 1 && "/目录/分镜.json".equals(utf8Lines.get(0)),
                    String.valueOf(utf8Lines));
            Files.write(plan, "/目录/分镜.json\n".getBytes(java.nio.charset.Charset.forName("GBK")));
            var gbkLines = RunRegistry.readPlanFile(plan);
            check("T45 plan: GBK 中文路径（cmd echo 落盘）回退解码不乱",
                    gbkLines.size() == 1 && "/目录/分镜.json".equals(gbkLines.get(0)),
                    String.valueOf(gbkLines));
            check("T45 plan: 文件不存在 → 空清单（不抛）",
                    RunRegistry.readPlanFile(root.resolve("nope.txt")).isEmpty(), null);

            // ⑧ 锁探活 probeLockFree：run.lock 是 OS 级 FileLock——进程死 OS 自动释放；
            //   同 JVM 重叠锁会抛 OverlappingFileLockException → 探活返回 null（判不了），
            //   行为保证落在 ensureGate：无论 false 还是 null 都拒绝拉起（防叠加）。
            Path lockDir = Files.createDirectories(root.resolve("lockprobe"));
            Boolean freeRes = RunRegistry.probeLockFree(lockDir);
            check("T45 lockProbe: 无锁 → 空闲(true)", Boolean.TRUE.equals(freeRes), String.valueOf(freeRes));
            Path lockFile = lockDir.resolve("run.lock");
            Boolean heldRes = null;
            try (var ch = java.nio.channels.FileChannel.open(lockFile,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
                var lk = ch.tryLock();
                if (lk != null) {
                    heldRes = RunRegistry.probeLockFree(lockDir);   // 同 JVM 重叠 → null（保守）
                    Boolean afterRes = null;
                    lk.release();
                    afterRes = RunRegistry.probeLockFree(lockDir);  // 释放后 → 空闲
                    check("T45 lockProbe: 持锁中非 true 且门控拒绝拉起（防叠加）",
                            !Boolean.TRUE.equals(heldRes)
                                    && RunRegistry.ensureGate(RunRegistry.RUNNING, heldRes) == 1,
                            "held=" + heldRes);
                    check("T45 lockProbe: 释放后 → 空闲(true)", Boolean.TRUE.equals(afterRes),
                            String.valueOf(afterRes));
                } else {
                    check("T45 lockProbe: 夹具自持锁失败（环境异常）", false, "tryLock=null");
                }
            }

            // ⑨ 哨兵门控 ensureGate（「没有任务自动销毁」的决策核心，纯逻辑钉死）
            check("T45 ensureGate: 无未完成 run → 0（无任务，秒退=自动销毁）",
                    RunRegistry.ensureGate(null, true) == 0 && RunRegistry.ensureGate(null, null) == 0, null);
            check("T45 ensureGate: 锁被持/判不了 → 1（保守防叠加，绝不双跑）",
                    RunRegistry.ensureGate(RunRegistry.RUNNING, false) == 1
                            && RunRegistry.ensureGate(RunRegistry.RUNNING, null) == 1
                            && RunRegistry.ensureGate(RunRegistry.FAILED, null) == 1, null);
            check("T45 ensureGate: 锁空闲 RUNNING(进程死)→2 拉起；FAILED→3 转人工（不自动重烧 GPU）",
                    RunRegistry.ensureGate(RunRegistry.RUNNING, true) == 2
                            && RunRegistry.ensureGate(RunRegistry.FAILED, true) == 3, null);
        } finally {
            try (Stream<Path> w = Files.walk(root)) {
                w.sorted((x, y) -> y.toString().compareTo(x.toString())).forEach(f -> f.toFile().delete());
            } catch (Exception ignore) { /* 夹具清理失败不遮蔽断言结果 */ }
        }
    }

    // ── T46 GPU 空转守卫（gpuIdleGuard：红灯超时 × 无活跃 run × 队列非空，三判据全过才动手）──
    // 起因 2026-10-05：v41 红灯后旧口径遗留任务在 ComfyUI 里 LoRA 错误循环空烧 2.8h——
    // 守卫的三条判据每一条都在防误伤（多项目共用 ComfyUI），必须逐条钉死。
    private static void t46mkRun(Path runs, String id, String json) throws Exception {
        Path d = Files.createDirectories(runs.resolve(id));
        Files.writeString(d.resolve("run.json"), json, StandardCharsets.UTF_8);
    }

    private static void t46_gpuIdleGuard() throws Exception {
        Path root = Files.createTempDirectory("t46_guard");
        // mock ComfyUI：/queue GET 按 queueN 返回 running+pending 共 n 条；POST 记进 hits
        com.sun.net.httpserver.HttpServer srv =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(0), 0);
        java.util.List<String> hits = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicInteger queueN = new java.util.concurrent.atomic.AtomicInteger(0);
        srv.createContext("/queue", ex -> {
            byte[] b;
            if ("GET".equals(ex.getRequestMethod())) {
                int n = queueN.get();
                StringBuilder sb = new StringBuilder("{\"queue_running\":[");
                if (n > 0) sb.append("{\"x\":1}");
                sb.append("],\"queue_pending\":[");
                for (int i = 1; i < n; i++) sb.append("{\"x\":1},");
                if (n > 1) sb.setLength(sb.length() - 1);
                sb.append("]}");
                b = sb.toString().getBytes(StandardCharsets.UTF_8);
            } else {
                hits.add("POST /queue " + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                b = "{}".getBytes(StandardCharsets.UTF_8);
            }
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        srv.createContext("/interrupt", ex -> {
            hits.add("POST /interrupt");
            byte[] b = "{}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        srv.start();
        String comfy = "http://127.0.0.1:" + srv.getAddress().getPort();
        java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
        Path runs = root.resolve("runs");
        try {
            // ① 空 runsRoot：无 FAILED run → 守卫待命
            var v = RunRegistry.gpuIdleGuard(runs, comfy, 30, http);
            check("T46 守卫: 无 FAILED run → 待命不动", !v.triggered() && v.reason().contains("待命"), v.reason());

            // ② FAILED run 但时间戳损坏 → 不当红灯证据（宁可不动 GPU，也不凭坏数据动手）
            t46mkRun(runs, "20261005-010000-bad",
                    "{\"runId\":\"bad\",\"status\":\"FAILED\",\"endedAt\":\"not-a-time\"}");
            v = RunRegistry.gpuIdleGuard(runs, comfy, 30, http);
            check("T46 守卫: 坏时间戳不算红灯证据", !v.triggered() && v.reason().contains("待命"), v.reason());

            // ③ 红灯 5 分钟（未超 30 分钟时限）+ 队列有活 → 不动手
            t46mkRun(runs, "20261005-020000-red2",
                    "{\"runId\":\"red2\",\"status\":\"FAILED\",\"endedAt\":\"" + java.time.Instant.now().minusSeconds(300) + "\"}");
            queueN.set(2);
            v = RunRegistry.gpuIdleGuard(runs, comfy, 30, http);
            check("T46 守卫: 红灯未超时限 → 不动手", !v.triggered() && v.reason().contains("未超时限"), v.reason());

            // ④ 红灯 60 分钟（超时）但队列已空 → 不动手（没东西可清）
            t46mkRun(runs, "20261005-030000-red1",
                    "{\"runId\":\"red1\",\"status\":\"FAILED\",\"endedAt\":\"" + java.time.Instant.now().minusSeconds(3600) + "\"}");
            queueN.set(0);
            v = RunRegistry.gpuIdleGuard(runs, comfy, 30, http);
            check("T46 守卫: 红灯超时但队列已空 → 不动手", !v.triggered() && v.reason().contains("队列已空"), v.reason());

            // ⑤ 红灯超时 + 有 RUNNING run 锁被持（同 JVM 重叠 → 判不了）→ 保守不动 GPU
            t46mkRun(runs, "20261005-040000-live1", "{\"runId\":\"live1\",\"status\":\"RUNNING\"}");
            queueN.set(2);
            Path liveDir = runs.resolve("20261005-040000-live1");
            try (var ch = java.nio.channels.FileChannel.open(liveDir.resolve("run.lock"),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
                var lk = ch.tryLock();
                if (lk != null) {
                    v = RunRegistry.gpuIdleGuard(runs, comfy, 30, http);
                    check("T46 守卫: 活跃 run 锁判不了 → 保守不动 GPU",
                            !v.triggered() && v.reason().contains("保守不动"), v.reason());
                    lk.release();
                    // ⑥ 锁释放后 RUNNING=死残留（进程死 OS 自动放锁）→ 不再挡守卫；
                    //    红灯超时 + 无活跃 + 队列非空 → 三判据全过 → 动手 interrupt + clear
                    hits.clear();
                    v = RunRegistry.gpuIdleGuard(runs, comfy, 30, http);
                    check("T46 守卫: 超时+死残留+队列非空 → 动手",
                            v.triggered(), v.reason());
                    check("T46 守卫: 动手即收到 /interrupt 与 /queue clear",
                            hits.stream().anyMatch(h -> h.contains("/interrupt"))
                                    && hits.stream().anyMatch(h -> h.contains("/queue") && h.contains("clear")),
                            String.valueOf(hits));
                } else {
                    check("T46 守卫: 夹具自持锁失败（环境异常）", false, "tryLock=null");
                }
            }

            // ⑦ 无 comfyUrl → 守卫不适用（陪跑无 ComfyUI 的工单不该报错）
            v = RunRegistry.gpuIdleGuard(runs, "", 30, http);
            check("T46 守卫: 无 comfyUrl → 不适用不报错", !v.triggered() && v.reason().contains("不适用"), v.reason());
        } finally {
            srv.stop(0);
            try (Stream<Path> w = Files.walk(root)) {
                w.sorted((x, y) -> y.toString().compareTo(x.toString())).forEach(f -> f.toFile().delete());
            } catch (Exception ignore) { /* 夹具清理失败不遮蔽断言结果 */ }
        }
    }

    /** T48：事件图谱门禁（gates.eventGraph，借鉴 Toonflow 章节事件图谱）+ 双模块标准流结构。2026-10-09。 */
    private static void t48_eventGraphAndModules() throws Exception {
        Path root = Files.createTempDirectory("t48_evgraph");
        try {
            // 合法图谱夹具：两个事件
            Path ef = root.resolve("novel-events.json");
            Files.writeString(ef, "{\"novel\":\"测试书\",\"events\":["
                    + "{\"id\":\"ev01\",\"chapter\":3,\"title\":\"开局\",\"summary\":\"主角入场\",\"chars\":[\"林晚\"]},"
                    + "{\"id\":\"ev02\",\"chapter\":4,\"title\":\"转折\",\"summary\":\"盟友现身\",\"chars\":[\"林晚\",\"陈默\"]}]}");
            var ok = prodline.plugins.EventGraph.check(Map.of("eventsFile", ef.toString()));
            check("T48 图谱: 合法图谱（2 事件/id 唯一/chapter 正整数）→ PASS",
                    prodline.kernel.Capability.ActionResult.PASS.equals(ok.status())
                            && ok.data().get("events") instanceof Number n && n.intValue() == 2,
                    String.valueOf(ok.data()));

            // 结构非法三连：重复 id / chapter 非正整数 / events 空
            Path dup = root.resolve("dup.json");
            Files.writeString(dup, "{\"events\":[{\"id\":\"ev01\",\"chapter\":1},{\"id\":\"ev01\",\"chapter\":2}]}");
            check("T48 图谱: 事件 id 重复 → FAIL",
                    prodline.kernel.Capability.ActionResult.FAIL.equals(prodline.plugins.EventGraph.check(Map.of("eventsFile", dup.toString())).status()), null);
            Path badCh = root.resolve("badch.json");
            Files.writeString(badCh, "{\"events\":[{\"id\":\"ev01\",\"chapter\":0}]}");
            var chR = prodline.plugins.EventGraph.check(Map.of("eventsFile", badCh.toString()));
            check("T48 图谱: chapter 非正整数 → FAIL 且点名",
                    prodline.kernel.Capability.ActionResult.FAIL.equals(chR.status()) && String.valueOf(chR.data()).contains("chapter"), String.valueOf(chR.data()));
            Path empty = root.resolve("empty.json");
            Files.writeString(empty, "{\"events\":[]}");
            check("T48 图谱: events 空数组 → FAIL（模块一必须先产出事件）",
                    prodline.kernel.Capability.ActionResult.FAIL.equals(prodline.plugins.EventGraph.check(Map.of("eventsFile", empty.toString())).status()), null);

            // 分镜溯源：合法（events 落图内 + 未引用记账）与两种非法（缺声明 / 引用不存在）
            Path sbOk = root.resolve("sb-ok.json");
            Files.writeString(sbOk, "{\"shots\":[{\"id\":1,\"events\":[\"ev01\"]},{\"id\":2,\"events\":[\"ev01\"]}]}");
            var srcOk = prodline.plugins.EventGraph.check(Map.of("eventsFile", ef.toString(), "storyboard", sbOk.toString()));
            boolean uncoveredHasEv02 = srcOk.data().get("uncovered") instanceof java.util.Collection<?> u && u.contains("ev02");
            check("T48 溯源: 每镜 events 合法 → PASS；未引用事件进 uncovered；relations 有 shot-event 边",
                    prodline.kernel.Capability.ActionResult.PASS.equals(srcOk.status()) && uncoveredHasEv02
                            && String.valueOf(srcOk.data().get("relations")).contains("shot-event"),
                    String.valueOf(srcOk.data()));
            Path sbNo = root.resolve("sb-no.json");
            Files.writeString(sbNo, "{\"shots\":[{\"id\":1,\"dialogue\":[]}]}");
            var missR = prodline.plugins.EventGraph.check(Map.of("eventsFile", ef.toString(), "storyboard", sbNo.toString()));
            check("T48 溯源: 镜头缺 events 声明 → FAIL（fail-closed：改编自哪段不许悬空）",
                    prodline.kernel.Capability.ActionResult.FAIL.equals(missR.status()) && String.valueOf(missR.data()).contains("缺 events"), String.valueOf(missR.data()));
            Path sbBad = root.resolve("sb-bad.json");
            Files.writeString(sbBad, "{\"shots\":[{\"id\":1,\"events\":[\"ev09\"]}]}");
            check("T48 溯源: 引用不存在的事件 → FAIL",
                    prodline.kernel.Capability.ActionResult.FAIL.equals(prodline.plugins.EventGraph.check(Map.of("eventsFile", ef.toString(), "storyboard", sbBad.toString())).status()), null);

            // 分集地图：全覆盖 PASS / 重复改编 FAIL / 悬空 FAIL
            Path planOk = root.resolve("plan-ok.json");
            Files.writeString(planOk, "{\"episodes\":[{\"ep\":1,\"events\":[\"ev01\",\"ev02\"]}]}");
            check("T48 分集: 全部分配 → PASS",
                    prodline.kernel.Capability.ActionResult.PASS.equals(prodline.plugins.EventGraph.check(Map.of("eventsFile", ef.toString(), "episodePlan", planOk.toString())).status()), null);
            Path planDup = root.resolve("plan-dup.json");
            Files.writeString(planDup, "{\"episodes\":[{\"ep\":1,\"events\":[\"ev01\"]},{\"ep\":2,\"events\":[\"ev01\",\"ev02\"]}]}");
            check("T48 分集: 同事件分给两集（重复改编）→ FAIL",
                    prodline.kernel.Capability.ActionResult.FAIL.equals(prodline.plugins.EventGraph.check(Map.of("eventsFile", ef.toString(), "episodePlan", planDup.toString())).status()), null);
            Path planGap = root.resolve("plan-gap.json");
            Files.writeString(planGap, "{\"episodes\":[{\"ep\":1,\"events\":[\"ev01\"]}]}");
            check("T48 分集: 悬空事件（未分配也未显式 drop）→ FAIL",
                    prodline.kernel.Capability.ActionResult.FAIL.equals(prodline.plugins.EventGraph.check(Map.of("eventsFile", ef.toString(), "episodePlan", planGap.toString())).status()), null);

            // 双模块标准流结构：模块一/模块二存在、必经阶段数、可选项路由正确
            var flows = prodline.workflow.StandardFlows.all(prodline.workflow.StandardFlows.dir());
            prodline.workflow.StandardFlows.Template writing = null, adapt = null;
            for (var t : flows) {
                if ("novel-writing".equals(t.name()) && "v1".equals(t.version())) writing = t;
                if ("novel-adapt".equals(t.name()) && "v1".equals(t.version())) adapt = t;
            }
            check("T48 双模块: 模块一 novel-writing/v1 在册（必经 7 阶段，收官 events 事件图谱）",
                    writing != null && writing.required().size() == 7 && writing.required().contains("events")
                            && writing.extendAllow().contains("uat"),
                    writing == null ? "未发现 novel-writing/v1" : String.valueOf(writing.required()));
            check("T48 双模块: 模块二 novel-adapt/v1 在册（2026-10-09 二次修订：必经 17 阶段 g0→boot 启动参数必选项→preflight 配置预检→gen→g1→accept 分镜验收单→qc→muxaudio→assemble→upscale→normalize→srcheck→subtitle→burn 字幕烧录→final，含 graph 溯源；可选 review 回路）",
                    adapt != null && adapt.required().size() == 17 && adapt.required().contains("graph")
                            && adapt.required().containsAll(List.of("preflight", "boot", "accept", "qc", "muxaudio",
                                    "upscale", "normalize", "srcheck", "subtitle", "burn", "final"))
                            && adapt.extendAllow().containsAll(List.of("review", "g4", "archive", "archive_audio")),
                    adapt == null ? "未发现 novel-adapt/v1" : String.valueOf(adapt.required()));
            // 2026-10-09 加：扩展阶段按需挂载（15 秒验证片 dry-run 实锤——未挂载的 review
            // 也会被全量注入并强制解析 @paths.reviewFile，没绑就当场炸）
            var mountedAdapt = StandardFlows.inject(adapt, Map.of(), List.of("g4"));
            boolean noReview = mountedAdapt.stream().noneMatch(s ->
                    s instanceof Map<?, ?> m2 && "review".equals(String.valueOf(m2.get("id"))));
            check("T48 挂载: flow.mount=[g4] 只注入 required+g4=18 阶段（未挂载的 review/archive 不注入、不强制绑 paths）",
                    adapt != null && mountedAdapt.size() == 18 && noReview, "mounted=" + mountedAdapt.size());
        } finally {
            // 临时目录留给系统清理（自检零依赖原则：不装不卸）
        }
    }

    /** T49：标准 profile 模板资产（profiles/templates）——模板在册、JSON 可解析、占位齐备。2026-10-09。 */
    private static void t49_profileTemplates() throws Exception {
        // 查找口径与 Main.findTemplate 一致：codeRoot 下 out/profiles/templates（build 拷入）→ src 侧 profiles/templates
        Path tpl = null;
        for (Path base : new Path[]{codeRoot().resolve("profiles/templates"),
                codeRoot().getParent() == null ? null : codeRoot().getParent().resolve("profiles/templates")}) {
            if (base != null && Files.isRegularFile(base.resolve("novel-adapt.v1.profile.json"))) { tpl = base.resolve("novel-adapt.v1.profile.json"); break; }
        }
        if (tpl == null) {
            check("T49 模板: novel-adapt.v1.profile.json 在册（profiles/templates 随 build 拷入 out）", false,
                    "两处都没找到：" + codeRoot().resolve("profiles/templates") + " 及源码侧");
            return;
        }
        String text = Files.readString(tpl, java.nio.charset.StandardCharsets.UTF_8);
        boolean hasFlow = text.contains("\"flow\"");
        boolean hasSchema = text.contains("profile-template/v1");
        int mustCount = text.split("<必填:", -1).length - 1;
        int machineCount = text.split("<按本机改:", -1).length - 1;
        java.util.Map<String, Object> parsed = null;
        try { parsed = prodline.util.Json.parseObj(text); } catch (Exception ignore) { /* 解析失败由下方断言点名 */ }
        check("T49 模板: 合法 JSON + 含 flow/_schema + 必填占位≥20 + 本机占位≥2（novel-adapt.v1）",
                parsed != null && hasFlow && hasSchema && mustCount >= 20 && machineCount >= 2,
                "parsed=" + (parsed != null) + " flow=" + hasFlow + " schema=" + hasSchema
                        + " 必填=" + mustCount + " 本机=" + machineCount + "（" + tpl + "）");
    }

    private static void check(String name, boolean ok, String detail) {
        executedChecks++;
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { FAILURES.add(name + (detail == null ? "" : " —— " + detail)); System.out.println("  ✗ " + name + "  " + detail); }
    }

    // ── T1/T2 JSON ──────────────────────────────────────────────────────────
    private static void t01_jsonRoundtrip() {
        try {
            String src = "{\"a\":\"中文\\n引\\\"号\",\"b\":[1,2.5,-3,true,false,null],"
                    + "\"c\":{\"d\":[{\"e\":\"ü\\u4e2d\"}]}}";
            Map<String, Object> m = Json.parseObj(src);
            @SuppressWarnings("unchecked")
            List<Object> b = (List<Object>) m.get("b");
            @SuppressWarnings("unchecked")
            Map<String, Object> c = (Map<String, Object>) m.get("c");
            @SuppressWarnings("unchecked")
            List<Object> d = (List<Object>) c.get("d");
            @SuppressWarnings("unchecked")
            Map<String, Object> d0 = (Map<String, Object>) d.get(0);

            boolean ok = "中文\n引\"号".equals(m.get("a"))
                    && b.size() == 6
                    && Long.valueOf(1L).equals(b.get(0))
                    && Double.valueOf(2.5).equals(b.get(1))
                    && "ü中".equals(d0.get("e"));
            Map<String, Object> back = Json.parseObj(Json.write(m));
            ok &= Json.write(back).equals(Json.write(m));
            // V1 复检：深嵌套 StackOverflow / 1e999 溢出 / BOM（都应被拒而非崩溃）
            try {
                Json.parse("[".repeat(200) + "]".repeat(200));
                ok &= false;  // 不炸 = 未设防
            } catch (IllegalArgumentException expected) {
                ok &= String.valueOf(expected).contains("嵌套过深");
            }
            try {
                Json.parse("{\"x\":1e999}");
                ok &= false;
            } catch (IllegalArgumentException expected) {
                ok &= String.valueOf(expected).contains("数值溢出");
            }
            Map<?, ?> bom = (Map<?, ?>) Json.parse("\uFEFF{\"y\":7}");
            ok &= ((Number) bom.get("y")).longValue() == 7L;
            check("T1 JSON roundtrip(中文/转义/嵌套/数值)", ok, null);
        } catch (Exception e) {
            check("T1 JSON roundtrip", false, String.valueOf(e));
        }
    }

    private static void t02_jsonErrors() {
        boolean threw1 = false, threw2 = false, threw3 = false;
        try { Json.parse("{\"a\":}"); } catch (Exception e) { threw1 = true; }
        try { Json.parse("{\"a\":1} extra"); } catch (Exception e) { threw2 = true; }
        try { Json.parse("{\"a\":\"未闭合}"); } catch (Exception e) { threw3 = true; }
        check("T2 JSON 非法输入必须报错(3例)", threw1 && threw2 && threw3, null);
    }

    // ── T3/T4 装载器 ────────────────────────────────────────────────────────
    private record Cap(String n, List<String> req, Runnable onApply) implements Capability {
        @Override public String name() { return n; }
        @Override public List<String> requires() { return req; }
        @Override public void apply(CapabilityContext ctx) { if (onApply != null) onApply.run(); }
    }

    private static void t03_loaderTopoAndCycle() {
        List<String> order = new ArrayList<>();
        List<Capability> caps = List.of(
                new Cap("c", List.of("b"), () -> order.add("c")),
                new Cap("b", List.of("a"), () -> order.add("b")),
                new Cap("a", List.of(), () -> order.add("a")));
        List<Capability> sorted = CapabilityLoader.topo(caps);
        boolean topoOk = sorted.get(0).name().equals("a") && sorted.get(2).name().equals("c");
        boolean cyc = false;
        try {
            CapabilityLoader.topo(List.of(
                    new Cap("x", List.of("y"), null),
                    new Cap("y", List.of("x"), null)));
        } catch (IllegalStateException e) { cyc = true; }
        boolean dup = false;
        try {
            CapabilityLoader.topo(List.of(new Cap("z", List.of(), null), new Cap("z", List.of(), null)));
        } catch (IllegalStateException e) { dup = true; }
        boolean unknown = false;
        try {
            CapabilityLoader.topo(List.of(new Cap("q", List.of("ghost"), null)));
        } catch (IllegalStateException e) { unknown = true; }
        check("T3 装载器: 拓扑排序/循环依赖报错/重名报错/依赖缺失报错", topoOk && cyc && dup && unknown, null);
    }

    private static void t04_loaderIsolation() {
        EventBus bus = new EventBus();
        try {
            CapabilityContext ctx = new CapabilityContext(io.cordis4j.core.Contexts.create(), bus,
                    Map.of(), Path.of("."));
            List<Capability> caps = List.of(
                    new Cap("bad", List.of(), () -> { throw new RuntimeException("boom"); }),
                    new Cap("dep", List.of("bad"), null),
                    new Cap("good", List.of(), () -> { }));
            var res = CapabilityLoader.install(caps, ctx);
            boolean ok = res.stream().anyMatch(r -> "bad".equals(r.name()) && CapabilityLoader.InstallResult.FAILED.equals(r.status()))
                    && res.stream().anyMatch(r -> "dep".equals(r.name()) && CapabilityLoader.InstallResult.SKIPPED.equals(r.status()))
                    && res.stream().anyMatch(r -> "good".equals(r.name()) && CapabilityLoader.InstallResult.INSTALLED.equals(r.status()));
            check("T4 装载器: 单插件失败被隔离, 依赖者连带跳过, 无关者照常", ok, null);
        } catch (Exception e) {
            check("T4 装载器隔离", false, String.valueOf(e));
        } finally {
            bus.close();
        }
    }

    // ── T5 事件总线线程契约（含反向自检） ───────────────────────────────────
    private static void t05_eventBusThreadContract() throws Exception {
        EventBus bus = new EventBus();
        try {
            List<String> got = new ArrayList<>();
            CountDownLatch l = new CountDownLatch(2);
            bus.on("t5.a", e -> { synchronized (got) { got.add("a"); } l.countDown(); });
            bus.on("*", e -> { synchronized (got) { got.add("*"); } l.countDown(); });
            bus.publish(EventBus.Event.of("t5.a", "r1", Map.of()));
            boolean ok = l.await(5, TimeUnit.SECONDS);
            synchronized (got) { ok &= got.containsAll(List.of("a", "*")); }

            // 反向自检：外来线程直接 dispatch 必须抛
            final boolean[] threw = {false};
            Thread foreign = new Thread(() -> {
                try { bus.dispatch(EventBus.Event.of("x", "r", Map.of())); }
                catch (IllegalStateException e) { threw[0] = true; }
            });
            foreign.start();
            foreign.join(3000);
            check("T5 事件总线: 发布/通配/分发线程契约(外来线程必抛)", ok && threw[0], null);
        } finally {
            bus.close();
        }
    }

    // ── T6 台账证据链 ───────────────────────────────────────────────────────
    private static void t06_ledgerEvidenceChain() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t6");
        Ledger led = new Ledger(dir.resolve("ledger.jsonl"));
        boolean absentIsAnomaly = !led.anomalies(0).isEmpty(); // ABSENT 不得读成"没问题"
        led.intent("r1", "s1");
        boolean pendingGrace = !led.pending(60).isEmpty() && led.anomalies(60).isEmpty();
        led.result("r1", "s1", "PASS", Map.of());
        boolean doneClean = led.anomalies(0).isEmpty();
        // 多 run 混一个台账（先查干净，再加孤儿/重复——写入顺序本身是被测行为）
        led.intent("r2", "s1");
        led.intent("r2", "s1");
        led.result("r2", "s1", "PASS", Map.of());
        boolean multiRunOk = led.anomalies(0).isEmpty();
        led.result("r1", "s2", "PASS", Map.of()); // 孤儿结果（无 intent）
        boolean orphan = led.anomalies(0).stream().anyMatch(a -> a.contains("孤儿"));
        led.result("r3", "s9", "PASS", Map.of());
        led.result("r3", "s9", "PASS", Map.of());
        boolean dup = led.anomalies(0).stream().anyMatch(a -> a.contains("重复结果"));
        // 合法重跑：intent 隔开的两条 result 不算重复（V1 复检 三家一致命中的语义矛盾，已修）
        led.intent("r4", "s1");
        led.result("r4", "s1", "PASS", Map.of());
        led.intent("r4", "s1");          // 第二轮尝试
        led.result("r4", "s1", "PASS", Map.of());
        boolean rerunOk = led.anomalies(0).stream().noneMatch(a -> a.contains("r4"));
        var ls = led.lastStatuses("r1");
        boolean statusesOk = "PASS".equals(ls.get("s1"));
        var diag = led.read().diag();
        check("T6 台账: ABSENT≠通过/意图-结果配对/孤儿/连续重复才报/合法重跑不报/lastStatuses",
                absentIsAnomaly && pendingGrace && doneClean && orphan && multiRunOk && dup && rerunOk
                        && statusesOk && Ledger.ReadDiag.OK.equals(diag.state()), null);
    }

    // ── T26 Ledger持柄双写 + assumed-pass 不毒化（ISS-2/ISS-10，2026-10-03 首跑实证） ──
    private static void t26_ledgerHeldChannelAndPoison() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t26");
        Ledger led = new Ledger(dir.resolve("ledger.jsonl"));
        led.intent("r1", "s1");
        led.result("r1", "s1", "PASS", Map.of());   // 同进程第二次写——open-per-write 在受限环境必挂（ISS-2）
        led.intent("r1", "s2");
        led.result("r1", "s2", "PASS", Map.of());
        boolean doubleAppend = led.read().rows().size() == 4;
        // assumed-pass SKIP 是重述不是新验，不得覆盖真实 PASS（ISS-10b 毒化防护）
        led.intent("r1", "s1");
        led.result("r1", "s1", "SKIP", Map.of("why", "assumed-pass(resume)"));
        boolean noPoison = "PASS".equals(led.lastStatuses("r1").get("s1"));
        // 真实 SKIP（无先前 PASS）仍如实呈现
        led.intent("r1", "s3");
        led.result("r1", "s3", "SKIP", Map.of("why", "blocked by earlier failure"));
        boolean realSkip = "SKIP".equals(led.lastStatuses("r1").get("s3"));
        check("T26 台账: 持柄双写/assumed-pass不毒化PASS/真实SKIP如实",
                doubleAppend && noPoison && realSkip, null);
    }

    // ── T13 剪辑单校验（引用完整性，协议借鉴 oh-story-dsh） ─────────────────
    private static void t13_edlValidation() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t13");
        Path clips = dir.resolve("clips");
        Files.createDirectories(clips);
        for (String f : new String[]{"sr01_00002.mp4", "sr02_00002.mp4", "sr03_00002.mp4"})
            Files.writeString(clips.resolve(f), "x");
        Path edl = dir.resolve("剪辑单.json");
        // ① 全用 + 无未采用交代 → FAIL（用了 sr01/02，sr03 没交代）
        Files.writeString(edl, "{\"clips\":[{\"shot\":1},{\"shot\":2}],\"unusedShots\":[]}");
        var r1 = prodline.plugins.EditPlugin.validateEdl(Map.of(
                "edl", edl.toString(), "clipsDir", clips.toString(), "clipPrefix", "sr", "clipSuffix", ".mp4"));
        boolean undeclared = Capability.ActionResult.FAIL.equals(r1.status())
                && String.valueOf(r1.data().get("errors")).contains("未在 unusedShots 交代");
        // ② 交代 sr03 → PASS
        Files.writeString(edl, "{\"clips\":[{\"shot\":1},{\"shot\":2}],\"unusedShots\":[3]}");
        var r2 = prodline.plugins.EditPlugin.validateEdl(Map.of(
                "edl", edl.toString(), "clipsDir", clips.toString(), "clipPrefix", "sr", "clipSuffix", ".mp4"));
        boolean ok = Capability.ActionResult.PASS.equals(r2.status());
        // ③ 重复镜头 → FAIL
        Files.writeString(edl, "{\"clips\":[{\"shot\":1},{\"shot\":1}],\"unusedShots\":[2,3]}");
        var r3 = prodline.plugins.EditPlugin.validateEdl(Map.of(
                "edl", edl.toString(), "clipsDir", clips.toString(), "clipPrefix", "sr", "clipSuffix", ".mp4"));
        boolean dup = Capability.ActionResult.FAIL.equals(r3.status());
        // ④ 用不存在的镜头 → FAIL
        Files.writeString(edl, "{\"clips\":[{\"shot\":1},{\"shot\":9}],\"unusedShots\":[2,3]}");
        var r4 = prodline.plugins.EditPlugin.validateEdl(Map.of(
                "edl", edl.toString(), "clipsDir", clips.toString(), "clipPrefix", "sr", "clipSuffix", ".mp4"));
        boolean missing = Capability.ActionResult.FAIL.equals(r4.status());
        check("T13 剪辑单: 未采用未交代FAIL/全交代PASS/重复FAIL/悬空引用FAIL", undeclared && ok && dup && missing,
                "r1=" + r1.status() + " r2=" + r2.status() + " r3=" + r3.status() + " r4=" + r4.status());
    }

    // ── T14 G4 引用完整性 ───────────────────────────────────────────────────
    private static void t14_referenceGraph() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t14");
        // 坏分镜表：重复 id + 悬空角色 + 剪辑单引用越镜 + src 引用未声明场景
        Path bad = dir.resolve("bad.json");
        Files.writeString(bad, """
            {"chars":{"char_a":"锚点"},"scenes":["SC-001"],
             "shots":[
               {"id":1,"dialogue":[{"who":"char_a","text":"斩因。"}]},
               {"id":1,"dialogue":[{"who":"ghost","text":"谁？"}]},
               {"id":2}
             ]}
            """);
        Path edl = dir.resolve("edl.json");
        Files.writeString(edl, "{\"clips\":[{\"shot\":1,\"src\":\"SC-001\"},{\"shot\":9,\"src\":\"SC-999\"}]}");
        var r1 = prodline.plugins.ReferenceGraph.check(Map.of(
                "storyboard", bad.toString(), "edl", edl.toString()));
        String errs = String.valueOf(r1.data().get("errors"));
        boolean badOk = Capability.ActionResult.FAIL.equals(r1.status())
                && errs.contains("id 重复") && errs.contains("未声明角色: ghost")
                && errs.contains("不存在的镜头: shot 9") && errs.contains("未声明的场景: SC-999");
        // 好分镜表：全对
        Path good = dir.resolve("good.json");
        Files.writeString(good, """
            {"chars":{"char_a":"锚点"},"scenes":["SC-001"],
             "shots":[{"id":1,"dialogue":[{"who":"char_a","text":"斩因。"}]}]}
            """);
        var r2 = prodline.plugins.ReferenceGraph.check(Map.of(
                "storyboard", good.toString(), "edl", edl.toString()));
        boolean goodBad = Capability.ActionResult.FAIL.equals(r2.status()); // shot9 仍越界
        Files.writeString(edl, "{\"clips\":[{\"shot\":1,\"src\":\"SC-001\"}]}");
        var r3 = prodline.plugins.ReferenceGraph.check(Map.of(
                "storyboard", good.toString(), "edl", edl.toString()));
        boolean goodOk = Capability.ActionResult.PASS.equals(r3.status());
        // UNVERIFIED：分镜表无 scenes + requireRefs=true → FAIL
        Path noscenes = dir.resolve("noscenes.json");
        Files.writeString(noscenes, "{\"chars\":{},\"shots\":[{\"id\":1}]}");
        Files.writeString(edl, "{\"clips\":[{\"shot\":1,\"src\":\"SC-001\"}]}");
        var r4 = prodline.plugins.ReferenceGraph.check(Map.of(
                "storyboard", noscenes.toString(), "edl", edl.toString(), "requireRefs", true));
        boolean unv = Capability.ActionResult.FAIL.equals(r4.status())
                && String.valueOf(r4.data().get("unverified")).contains("scenes");
        check("T14 G4引用图: 重复id/悬空角色/越镜引用/未声明场景/UNVERIFIED处置",
                badOk && goodBad && goodOk && unv, errs);
    }

    // ── T15 交付边界声明 + 看板 ─────────────────────────────────────────────
    private static void t15_limitationsAndBoard() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t15");
        Ledger led = new Ledger(dir.resolve("ledger.jsonl"));
        led.intent("r1", "g3");
        led.result("r1", "g3", "PASS", Map.of("whisper", "UNVERIFIED（未提供 transcript）"));
        Map<String, String> st = new java.util.LinkedHashMap<>();
        st.put("g3", "PASS");
        st.put("g4", null);
        Map<String, Map<String, Object>> data = prodline.workflow.Limitations.dataByStage(led, "r1");
        Map<String, Object> profile = Json.parseObj("""
            {"paths":{},"video":{},"workflow":{"stages":[
              {"id":"g3","action":"x","args":{"requireTag":false}},
              {"id":"g4","action":"x"}]}}
            """);
        List<String> lims = prodline.workflow.Limitations.of(profile, st, data);
        boolean ok = lims.stream().anyMatch(l -> l.contains("whisper"))
                && lims.stream().anyMatch(l -> l.contains("素材版本戳"))
                && lims.stream().anyMatch(l -> l.contains("runTag"))
                && lims.stream().anyMatch(l -> l.contains("字幕"))
                && lims.stream().anyMatch(l -> l.contains("stage 未执行: g4"));
        Path html = dir.resolve("看板.html");
        prodline.workflow.Board.write(html, "r1", st, data, lims, List.of());
        String h = Files.readString(html);
        ok &= h.contains("g3") && h.contains("本次没证明什么") && h.contains("UNVERIFIED");
        check("T15 limitations声明+HTML看板投影", ok, String.join(" | ", lims));
    }

    // ── T16 脚手架 ──────────────────────────────────────────────────────────
    private static void t16_scaffold() throws Exception {
        Path root = Files.createTempDirectory("prodline-t16");
        Path repo = Files.createTempDirectory("prodline-t16-repo");
        Files.writeString(repo.resolve("boot.py"), "BOOT");
        var r1 = prodline.plugins.ScaffoldPlugin.dirs(Map.of("projectRoot", root.toString()));
        boolean dirsOk = Capability.ActionResult.PASS.equals(r1.status())
                && Files.isDirectory(root.resolve("角色卡")) && Files.isDirectory(root.resolve("产线/_project_data"));
        var r2 = prodline.plugins.ScaffoldPlugin.keeper(Map.of(
                "projectRoot", root.toString(), "repo", repo.toString(), "slug", "tst"));
        boolean keeperOk = Capability.ActionResult.PASS.equals(r2.status())
                && Boolean.TRUE.equals(r2.data().get("md5一致"))
                && Files.exists(root.resolve("产线/_restart_service.py"))
                && Files.exists(root.resolve("产线/_project_data/boot.json"))
                && Files.exists(repo.resolve("tst_boot.py"))
                && Files.exists(root.resolve("产线/tst_boot_replica.py"));
        var r3 = prodline.plugins.ScaffoldPlugin.dirs(Map.of("projectRoot", root.toString()));
        boolean idem = Capability.ActionResult.PASS.equals(r3.status());
        var r4 = prodline.plugins.ScaffoldPlugin.keeper(Map.of(
                "projectRoot", root.toString(), "repo", repo.toString(), "slug", "坏名字"));
        boolean slugFail = Capability.ActionResult.FAIL.equals(r4.status());
        String keeperSrc = Files.readString(root.resolve("产线/_restart_service.py"));
        boolean srcOk = keeperSrc.contains("log_keeper") && keeperSrc.contains("REPLICAS")
                && keeperSrc.contains("--ensure") && !keeperSrc.contains("{REPO}");
        check("T16 脚手架: 目录树/守护三件套/md5一致/幂等/非法slug拒", dirsOk && keeperOk && idem && slugFail && srcOk,
                "r2=" + r2.status() + r2.data());
    }

    // ── T17 G0 分镜前置门禁 ─────────────────────────────────────────────────
    private static void t17_storyboardGate() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t17");
        Path cards = dir.resolve("角色卡"); Path scenes = dir.resolve("场景库");
        Files.createDirectories(cards); Files.createDirectories(scenes);
        Files.writeString(cards.resolve("测试角色甲.png"), "x");
        Files.writeString(scenes.resolve("SC-001_旧木高台.png"), "x");
        Path sb = dir.resolve("sb.json");
        // ① 全合格（visualBasis 齐备）
        Files.writeString(sb, "{\"chars\":{\"测试角色甲\":\"灰袍木簪\"},\"scenes\":[\"SC-001\"],"
            + "\"shots\":[{\"id\":1,\"visual\":\"雨夜高台\",\"frames\":96,\"visualBasis\":\"剧本SC001\"}]}");
        var r1 = prodline.plugins.StoryboardGate.check(Map.of(
                "storyboard", sb.toString(), "charsDir", cards.toString(),
                "scenesDir", scenes.toString(), "requireVisualBasis", true));
        boolean ok = Capability.ActionResult.PASS.equals(r1.status())
                && !String.valueOf(r1.data().get("storyboardStamp")).equals("unreadable");
        // ② 缺 visualBasis → FAIL（协议 v2 强制）
        Files.writeString(sb, "{\"chars\":{\"测试角色甲\":\"灰袍木簪\"},\"scenes\":[\"SC-001\"],"
            + "\"shots\":[{\"id\":1,\"visual\":\"雨夜高台\",\"frames\":96}]}");
        var r2 = prodline.plugins.StoryboardGate.check(Map.of(
                "storyboard", sb.toString(), "requireVisualBasis", true));
        boolean basisFail = Capability.ActionResult.FAIL.equals(r2.status())
                && String.valueOf(r2.data().get("errors")).contains("visualBasis");
        // ③ 角色卡缺图 → FAIL（素材不齐不进 gen）
        Files.writeString(sb, "{\"chars\":{\"测试角色甲\":\"灰袍木簪\",\"测试角色乙\":\"青布衣\"},\"scenes\":[\"SC-001\"],"
            + "\"shots\":[{\"id\":1,\"visual\":\"雨夜高台\",\"frames\":96,\"visualBasis\":\"x\"}]}");
        var r3 = prodline.plugins.StoryboardGate.check(Map.of(
                "storyboard", sb.toString(), "charsDir", cards.toString(), "requireVisualBasis", true));
        boolean assetFail = Capability.ActionResult.FAIL.equals(r3.status())
                && String.valueOf(r3.data().get("errors")).contains("角色卡缺图: 测试角色乙");
        // ④ 锚点为空 → FAIL（旧脸根因）
        Files.writeString(sb, "{\"chars\":{\"测试角色甲\":\"\"},\"shots\":[{\"id\":1,\"visual\":\"雨夜\",\"frames\":96,\"visualBasis\":\"x\"}]}");
        var r4 = prodline.plugins.StoryboardGate.check(Map.of("storyboard", sb.toString()));
        boolean anchorFail = Capability.ActionResult.FAIL.equals(r4.status())
                && String.valueOf(r4.data().get("errors")).contains("角色锚点为空");
        // ⑤ 参考图槽位齐备（2026-10-06 天师预告片：12 镜全部引用 <Picture 2>=起始帧却只绑 1 张图，
        //    ComfyUI 照常 success ⇒ 参考图静默丢失）。守卫不能恒真：补齐后必须转 PASS。
        Files.writeString(sb, "{\"chars\":{\"测试角色甲\":\"灰袍木簪\"},\"scenes\":[\"SC-001\"],"
            + "\"shots\":[{\"id\":1,\"visual\":\"<Picture 1> is the man. <Picture 2> is the opening composition of this shot.\","
            + "\"frames\":96,\"visualBasis\":\"x\",\"refs_all\":[\"a.png\"]}]}");
        var r5 = prodline.plugins.StoryboardGate.check(Map.of(
                "storyboard", sb.toString(), "charsDir", cards.toString(),
                "scenesDir", scenes.toString(), "requireVisualBasis", true));
        boolean picFail = Capability.ActionResult.FAIL.equals(r5.status())
                && String.valueOf(r5.data().get("errors")).contains("缺参考图绑定")
                && String.valueOf(r5.data().get("errors")).contains("Picture 2(起始帧)");
        Files.writeString(sb, "{\"chars\":{\"测试角色甲\":\"灰袍木簪\"},\"scenes\":[\"SC-001\"],"
            + "\"shots\":[{\"id\":1,\"visual\":\"<Picture 1> is the man. <Picture 2> is the opening composition of this shot.\","
            + "\"frames\":96,\"visualBasis\":\"x\",\"refs_all\":[\"a.png\",\"b.png\"]}]}");
        var r6 = prodline.plugins.StoryboardGate.check(Map.of(
                "storyboard", sb.toString(), "charsDir", cards.toString(),
                "scenesDir", scenes.toString(), "requireVisualBasis", true));
        boolean picPass = Capability.ActionResult.PASS.equals(r6.status());
        check("T17 G0分镜前置: 全合格PASS/缺visualBasis/角色卡缺图/空锚点 均FAIL",
                ok && basisFail && assetFail && anchorFail,
                "r1=" + r1.status() + " r2=" + r2.status() + " r3=" + r3.status() + " r4=" + r4.status());
        check("T17 参考图槽位: <Picture N> 缺绑 FAIL（点名起始帧）/ 补齐 PASS",
                picFail && picPass,
                "r5=" + r5.status() + r5.data() + " r6=" + r6.status() + r6.data());
        // ⑥ gates.pictureRefs —— refs 出片流的专项门禁（天师事故左移）。
        //    守卫不能恒真：同一个缺绑分镜在两个入口都必须 FAIL，补齐后都必须 PASS（同源判据不许分叉口径）。
        boolean prFailMissing = true, prPassOk = true, prNaOk = true, prNoArgs = true;
        for (int k = 0; k < 6; k++) {
            String visual = k == 0
                    ? "<Picture 1> is the man. <Picture 2> is the opening composition of this shot."
                    : "雨夜高台决斗（不用 Picture 语法）";
            int refs = k % 3;                       // 0/1/2 张绑定
            String refsJson = refs == 0 ? "" : refs == 1 ? ",\"refs_all\":[\"a.png\"]"
                    : ",\"refs_all\":[\"a.png\",\"b.png\"]";
            Files.writeString(sb, "{\"chars\":{\"测试角色甲\":\"灰袍木簪\"},"
                    + "\"shots\":[{\"id\":1,\"visual\":\"" + visual + "\",\"frames\":96" + refsJson + "}]}");
            Map<String, Object> a = new java.util.LinkedHashMap<>();
            a.put("storyboard", sb.toString());
            var pr = prodline.plugins.StoryboardGate.checkPictureRefs(a);
            boolean usesPic = (k == 0);
            boolean wantFail = usesPic && refs < 2;
            boolean failed = Capability.ActionResult.FAIL.equals(pr.status());
            if (wantFail != failed) prFailMissing = false;
            if (failed && usesPic && !String.valueOf(pr.data().get("errors")).contains("Picture 2(起始帧)")) {
                prFailMissing = false;              // FAIL 了但没点名起始帧 = 报告不可用
            }
            if (!wantFail && !Capability.ActionResult.PASS.equals(pr.status())) prPassOk = false;
            if (!usesPic && refs == 0 && Capability.ActionResult.PASS.equals(pr.status())) {
                // 不用 <Picture N> 语法：判据不适用 → 记 N/A 后放行（不得假装核过）
                prNaOk = String.valueOf(pr.data().get("pictureRefCheck")).contains("判据不适用");
            }
        }
        prNoArgs = Capability.ActionResult.FAIL.equals(
                prodline.plugins.StoryboardGate.checkPictureRefs(Map.of()).status());
        check("T17 参考图专项门禁 gates.pictureRefs: 缺绑FAIL(点名起始帧)/补齐PASS/未用Picture记N·A/缺参FAIL，且与G0同口径",
                prFailMissing && prPassOk && prNaOk && prNoArgs,
                "missing=" + prFailMissing + " pass=" + prPassOk + " na=" + prNaOk + " args=" + prNoArgs);
    }

    // ── T18 tomato 番茄平台小说门禁 ─────────────────────────────────────────
    private static void t18_tomatoNovelGates() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t18");
        Path text = dir.resolve("10-正文"); Files.createDirectories(text);
        String pad = "字".repeat(2300);
        // 好章：钩子=短对话收尾
        Files.writeString(text.resolve("01.md"),
                "# 第一章 试刀\n\n他把剑横在膝上。\n\n" + pad + "\n\n\u201c雪还在下。\u201d\n");
        // 坏章：仅 300 字 + 叙述层术语泄漏 + 半角引号
        Files.writeString(text.resolve("02.md"),
                "# 第二章 试刀\n\n这一章要埋伏笔。\n\n他说\"好\"。\n\n结尾是很长很长的叙述性文字没有任何钩子特征依旧继续平铺直叙地往下写去直到超过四十个字的判定线为止。\n");
        var sb = java.util.Map.<String, Object>of("textDir", text.toString());
        // ① wordCount：300 字章 → FAIL（<hardMin）
        var r1 = prodline.plugins.TomatoPlugin.wordCount(sb);
        boolean wcFail = Capability.ActionResult.FAIL.equals(r1.status())
                && String.valueOf(r1.data().get("violations")).contains("字 < 平台下限");
        // ② pollution：术语泄漏(叙述层)/半角引号/喊话 → FAIL；引号内"钩子"不报
        var r2 = prodline.plugins.TomatoPlugin.pollution(sb);
        String errs = String.valueOf(r2.data().get("violations"));
        boolean polFail = Capability.ActionResult.FAIL.equals(r2.status())
                && errs.contains("术语泄漏[伏笔]")
                && !errs.contains("半角引号")  // 半角引号=排版卫生，只警告不拦
                && (int) r2.data().get("halfQuoteWarn") >= 1;
        // ③ chapterHook 软指标：第二章疑似无钩子；requireHook=true → FAIL
        var r3 = prodline.plugins.TomatoPlugin.chapterHook(java.util.Map.of(
                "textDir", text.toString(), "requireHook", true));
        boolean hookFail = Capability.ActionResult.FAIL.equals(r3.status())
                && String.valueOf(r3.data().get("noHookChapters")).contains("2");
        // ④ cnToInt：三十一=31、九十九=99、一百零三=103、31=31
        boolean cn = prodline.plugins.TomatoPlugin.cnToInt("三十一") == 31
                && prodline.plugins.TomatoPlugin.cnToInt("九十九") == 99
                && prodline.plugins.TomatoPlugin.cnToInt("一百零三") == 103
                && prodline.plugins.TomatoPlugin.cnToInt("31") == 31;
        // ④b 物理挂钩不误报（真书原句：挂在钩子上的布）
        Files.writeString(text.resolve("03.md"),
                "# 第三章 试刀\n\n他喊得那么用力，抖得像一片挂在钩子上的布。\n\n" + pad + "\n\n\u201c嗯。\u201d\n");
        var r5 = prodline.plugins.TomatoPlugin.pollution(sb);
        boolean hookOk = !String.valueOf(r5.data().get("violations")).contains("钩子");  // 整体仍FAIL(ch2伏笔)，但不得出现钩子误报
        // ⑤ dailyQuota：limit=10，超限文件 → FAIL
        Path up = dir.resolve("上传件"); Files.createDirectories(up);
        Files.writeString(up.resolve("d1.md"), "字".repeat(11));
        Files.writeString(up.resolve("d2.md"), "字".repeat(5));
        var r4 = prodline.plugins.TomatoPlugin.dailyQuota(java.util.Map.of(
                "uploadDir", up.toString(), "dailyLimit", 10L));
        boolean quotaFail = Capability.ActionResult.FAIL.equals(r4.status())
                && String.valueOf(r4.data().get("violations")).contains("d1.md 11");
        check("T18 tomato: 字数FAIL/污染FAIL(术语拦,半角引号warn,物理挂钩不误报)/钩子/cnToInt/quota",
                wcFail && polFail && hookFail && cn && quotaFail && hookOk,
                "wc=" + r1.status() + " pol=" + r2.status() + " hook=" + r3.status() + " cn=" + cn
                        + " quota=" + r4.status() + " hookOk=" + hookOk);
        // ⑥ 叙述者口呼禁名（63 号复检 P0-1 实证）：我说："张三" → 拦；他人说 → 不拦
        //    含半角冒号形态（卷二 49-60 章污染带，第三段留痕 P0-N1 实证：59 章 我说:" 漏网）
        Files.writeString(text.resolve("04.md"),
                "# 第四章 试刀\n\n" + pad + "\n\n我说：\"张三在山下。\"\n\n他说：\"张三在山下。\"\n\n"
                        + "我说:" + '"' + "张三在山上。" + '"' + "\n");
        var r6 = prodline.plugins.TomatoPlugin.pollution(java.util.Map.of(
                "textDir", text.toString(), "spokenForbidden", java.util.List.of("张三")));
        String spokenErrs = String.valueOf(r6.data().get("violations"));
        int spokenHits = spokenErrs.split("叙述者口呼禁名", -1).length - 1;
        boolean spokenFail = Capability.ActionResult.FAIL.equals(r6.status())
                && spokenHits == 2;  // 全角冒号+半角冒号两种"我说"都拦，"他说"合法
        Files.delete(text.resolve("04.md"));
        check("T18b tomato: 叙述者口呼禁名拦我说/他人说不拦",
                spokenFail, "spoken=" + r6.status() + " hits=" + spokenHits);
        // ⑦ UAT 必检门禁：无报告FAIL/报告过期FAIL/放行PASS/不放行FAIL
        Path uat = dir.resolve("30-质检报告"); Files.createDirectories(uat);
        var uatArgs = java.util.Map.<String, Object>of(
                "uatDir", uat.toString(), "textDir", text.toString());
        boolean noReport = Capability.ActionResult.FAIL.equals(
                prodline.plugins.TomatoPlugin.uat(uatArgs).status());                     // ① 无报告
        Path rp = uat.resolve("63-单元O复检报告.md");
        Files.writeString(rp, "## 五、最终裁决\n\n**放行。**\n");
        java.nio.file.attribute.FileTime tOld = java.nio.file.attribute.FileTime.fromMillis(1000000000000L);
        java.nio.file.attribute.FileTime tMid = java.nio.file.attribute.FileTime.fromMillis(1000000000001L);
        java.nio.file.attribute.FileTime tNew = java.nio.file.attribute.FileTime.fromMillis(1000000000002L);
        Files.setLastModifiedTime(rp, tMid);
        Files.setLastModifiedTime(text.resolve("01.md"), tOld);   // 正文旧 → 报告有效
        Files.setLastModifiedTime(text.resolve("02.md"), tOld);
        Files.setLastModifiedTime(text.resolve("03.md"), tOld);
        boolean passOk = Capability.ActionResult.PASS.equals(
                prodline.plugins.TomatoPlugin.uat(uatArgs).status());                     // ③ 放行+未过期
        Files.setLastModifiedTime(text.resolve("02.md"), tNew);   // 正文比报告新 → 过期
        boolean staleFail = Capability.ActionResult.FAIL.equals(
                prodline.plugins.TomatoPlugin.uat(uatArgs).status());                     // ② 过期
        Files.writeString(uat.resolve("64-旧轮复检.md"), "本轮不放行。\n");
        Files.setLastModifiedTime(uat.resolve("64-旧轮复检.md"), tNew);           // 变成最新报告
        boolean notPassFail = Capability.ActionResult.FAIL.equals(
                prodline.plugins.TomatoPlugin.uat(uatArgs).status());                     // ④ 最终结论不放行
        Files.delete(uat.resolve("64-旧轮复检.md"));
        check("T18c tomato: UAT必检(无报告FAIL/过期FAIL/放行PASS/不放行FAIL)",
                noReport && staleFail && passOk && notPassFail,
                "noReport=" + noReport + " stale=" + staleFail + " pass=" + passOk + " notPass=" + notPassFail);
        // T22 gates.requires 内容包存在性检查（flow-run "check" 契约取优移植）：齐 PASS / 缺 FAIL 列清单
        Path req = dir.resolve("内容包"); Files.createDirectories(req);
        Files.writeString(req.resolve("a.txt"), "x");
        var okReq = prodline.plugins.GatesPlugin.requires(java.util.Map.of(
                "requires", java.util.List.of(req.resolve("a.txt").toString())));
        var badReq = prodline.plugins.GatesPlugin.requires(java.util.Map.of(
                "requires", java.util.List.of(req.resolve("a.txt").toString(), req.resolve("不存在.txt"))));
        boolean reqOk = Capability.ActionResult.PASS.equals(okReq.status())
                && Capability.ActionResult.FAIL.equals(badReq.status())
                && String.valueOf(badReq.data().get("missing")).contains("不存在.txt")
                && String.valueOf(badReq.data().get("missing")).contains("a.txt") == false;
        check("T22 gates.requires: 内容包齐PASS/缺FAIL并列出缺失项",
                reqOk, "ok=" + okReq.status() + " bad=" + badReq.status() + " missing=" + badReq.data().get("missing"));
    }

    // ── T19 tomato 知识库 ───────────────────────────────────────────────────
    private static void t19_tomatoKnowledge() throws Exception {
        // 入口前置：默认知识库以 cwd=仓库根为真相源；cwd 不对就**记 FAIL**，不静默跳过
        //（2026-10-04：cwd 不对时旧写法会让本条直接失败得莫名其妙，而 T21+ 干脆不跑）
        boolean kbInPlace = Files.isDirectory(Path.of("knowledge/tomato"))
                && Files.isReadable(Path.of("knowledge/tomato"));
        check("T19 前置：knowledge/tomato/ 存在且可读（cwd=" + Path.of("").toAbsolutePath() + "）",
                kbInPlace, kbInPlace ? null : "以仓库根为 cwd 运行自检");
        // ① 真实知识库在位（vendored knowledge/tomato，工作目录=仓库根跑自检）
        var r1 = prodline.plugins.TomatoKnowledge.knowledge(Map.of());
        boolean real = Capability.ActionResult.PASS.equals(r1.status())
                && ((int) r1.data().get("references")) >= 40
                && ((int) r1.data().get("scripts")) >= 20;
        // ② 缺失 → FAIL
        Path empty = Files.createTempDirectory("prodline-t19-empty");
        var r2 = prodline.plugins.TomatoKnowledge.knowledge(java.util.Map.of("kbDir", empty.toString()));
        boolean miss = Capability.ActionResult.FAIL.equals(r2.status());
        // ③ tool 白名单：非法字符 / 不存在的脚本 → FAIL（不执行）
        var r3 = prodline.plugins.TomatoKnowledge.tool(java.util.Map.of(
                "tool", "坏 名字", "kbDir", empty.toString()));
        var r4 = prodline.plugins.TomatoKnowledge.tool(java.util.Map.of(
                "tool", "no_such_tool", "kbDir", empty.toString()));
        boolean wl = Capability.ActionResult.FAIL.equals(r3.status())
                && Capability.ActionResult.FAIL.equals(r4.status());
        check("T19 tomato知识库: 真库在位(≥40refs/≥20脚本)/缺失FAIL/tool白名单拒",
                real && miss && wl, "refs=" + r1.data().get("references") + " scripts=" + r1.data().get("scripts"));
    }

    // ── T20 协议洁净哨兵 ────────────────────────────────────────────────────
    private static void t20_protocolClean() throws Exception {
        // 协议（src/ + profiles/ + 根目录 *.md + flows/）零盘符、零具体项目名——用户 2026-10-03 立：新协议不得涉及具体项目与盘符
        //（2026-10-03 二扩：README 曾漏出项目名两处而哨兵没拦——文档层也是协议面，一并纳扫）
        List<String> hits = new ArrayList<>();
        // ⚠ 2026-10-04：src/ 用 walk 直接抛 NoSuchFileException 曾把整个自检从 T21 起掐断（少跑却全绿）。
        //   这里先显式断言，再扫；缺了记 FAIL 而不是抛异常。
        if (Files.isDirectory(Path.of("src")) && Files.isReadable(Path.of("src"))) {
            try (Stream<Path> walk = Files.walk(Path.of("src"))) {
                walk.filter(f -> f.toString().endsWith(".java")).forEach(f -> scan(f, hits));
            }
        } else {
            hits.add("src/ 目录不存在或不可读（协议面漏扫）");
        }
        try (Stream<Path> md = Files.list(Path.of("."))) {
            md.filter(f -> f.toString().endsWith(".md")).forEach(f -> scan(f, hits));
        }
        try (Stream<Path> ls = Files.list(Path.of("profiles"))) {
            ls.filter(f -> f.toString().endsWith(".json")).forEach(f -> {
                scan(f, hits);
                try {
                    String t = Files.readString(f);
                    if (t.contains("\\\\" + "\\\\"))  // JSON 文本里 4 连反斜杠 = 真实 UNC 值
                        hits.add(f.getFileName() + " UNC路径");
                } catch (Exception ignore) { }
            });
        }
        // 标准编排资产同样属协议，一并纳入洁净哨兵（2026-10-03 新增 flows/）
        // ⚠ 2026-10-04：原写法是 `if (Files.isDirectory(...))` —— 目录不在就**静默 continue**，
        //   于是"漏扫一整块协议面"与"扫过且干净"长得一模一样。现在改为显式断言。
        boolean flowsDirOk = Files.isDirectory(Path.of("flows")) && Files.isReadable(Path.of("flows"));
        if (flowsDirOk) {
            try (Stream<Path> ls = Files.list(Path.of("flows"))) {
                ls.filter(f -> f.toString().endsWith(".json")).forEach(f -> scan(f, hits));
            }
        } else {
            hits.add("flows/ 目录不存在或不可读（协议面漏扫）");
        }
        check("T20 协议洁净: src/+profiles/+flows/ 零盘符/零具体项目名", hits.isEmpty(),
                hits.size() > 0 ? hits.get(0) + (hits.size() > 1 ? " 等" + hits.size() + "处" : "") : null);
    }

    private static void scan(Path f, List<String> hits) {
        try {
            String s = Files.readString(f);
            String name = f.getFileName().toString();
            for (int i = 1; i < s.length() - 1; i++) {
                char c = s.charAt(i);
                if (c == ':' && (s.charAt(i + 1) == '/' || s.charAt(i + 1) == '\\')
                        && Character.isLetter(s.charAt(i - 1))
                        && !(s.charAt(i + 1) == '/' && i + 2 < s.length() && s.charAt(i + 2) == '/')) {
                    hits.add(name + " 盘符@" + i);
                    return;
                }
            }
            // 黑名单拆串（避免 T20 自引用：源码里不得出现这些词本身）
            // 拆串防自引用（T20 不能在源码里出现被扫的形状本身）
            // UNC 判定只对 profiles/ 生效（Java 源码里转义对 \\ 与 UNC 文本不可区分——已知局限）
            String fileUrl = "fil" + "e://";
            if (s.contains(fileUrl)) { hits.add(name + " fil" + "e://URL"); return; }
            for (String bad : new String[]{"不归" + "伞", "son" + "gnv", "do" + "uyin", "年" + "兽", "外" + "星" + "人"}) {
                if (s.contains(bad)) { hits.add(name + " 项目名[" + bad + "]"); return; }
            }
        } catch (Exception ignore) { }
    }

    // ── T23 标准编排守门（2026-10-03 立：编排结构回归系统资产，项目不得自带 DAG 改写）──
    @SuppressWarnings("unchecked")
    private static void t23_standardFlowGuard() {
        var flows = prodline.workflow.StandardFlows.dir();
        var all = prodline.workflow.StandardFlows.all(flows);
        check("T23 标准编排资产可被发现（flows/ 非空）", !all.isEmpty(), "dir=" + flows);

        var opt = prodline.workflow.StandardFlows.find(flows, "trailer", "v1");
        if (opt.isEmpty()) { check("T23 取标准流 trailer/v1", false, "未找到（dir=" + flows + "）"); return; }
        var tpl = opt.get();
        java.util.Set<String> known = new java.util.LinkedHashSet<>();
        for (Object o : tpl.stages()) known.add(Json.str((Map<String, Object>) o, "action"));

        // ① 标准结构自洽 → PASS（守卫不能恒真：真漂移必须 FAIL）
        var self = prodline.workflow.StandardFlows.lint(tpl, null, known, java.util.Set.of());
        check("T23 flow.lint: 标准结构自洽 PASS", Capability.ActionResult.PASS.equals(self.status()),
                String.valueOf(self.data().get("issues")));

        // ② 缺必经阶段 → R1
        List<Object> drop = new ArrayList<>();
        String reqId = tpl.required().isEmpty() ? "" : tpl.required().get(0);
        for (Object o : tpl.stages()) {
            Map<String, Object> m = new java.util.LinkedHashMap<>((Map<String, Object>) o);
            if (!reqId.equals(Json.str(m, "id"))) drop.add(m);
        }
        var r1 = prodline.workflow.StandardFlows.lint(tpl, drop, null, java.util.Set.of());
        check("T23 flow.lint: 缺必经阶段 FAIL(R1)", Capability.ActionResult.FAIL.equals(r1.status())
                && String.valueOf(r1.data().get("issues")).contains("R1")
                && String.valueOf(r1.data().get("issues")).contains(reqId),
                String.valueOf(r1.data().get("issues")));

        // ③ action 被改写 → R3
        Map<String, Object> first = new java.util.LinkedHashMap<>((Map<String, Object>) tpl.stages().get(0));
        first.put("action", "x.rewritten");
        List<Object> rew = new ArrayList<>();
        rew.add(first);
        for (int i = 1; i < tpl.stages().size(); i++) rew.add(tpl.stages().get(i));
        var r3 = prodline.workflow.StandardFlows.lint(tpl, rew, null, java.util.Set.of());
        check("T23 flow.lint: action 被改写 FAIL(R3)", Capability.ActionResult.FAIL.equals(r3.status())
                && String.valueOf(r3.data().get("issues")).contains("R3"), String.valueOf(r3.data().get("issues")));

        // ④ 依赖被削弱（删掉等待）→ R4
        List<Object> weak = new ArrayList<>();
        for (Object o : tpl.stages()) {
            Map<String, Object> m = new java.util.LinkedHashMap<>((Map<String, Object>) o);
            if (!Json.arrOr(m, "waits").isEmpty()) m.put("waits", new ArrayList<>());
            weak.add(m);
        }
        var r4 = prodline.workflow.StandardFlows.lint(tpl, weak, null, java.util.Set.of());
        check("T23 flow.lint: 删依赖绕过门禁 FAIL(R4)", Capability.ActionResult.FAIL.equals(r4.status())
                && String.valueOf(r4.data().get("issues")).contains("R4"), String.valueOf(r4.data().get("issues")));

        // ⑤ 顺序漂移（整体倒序）→ R5
        List<Object> rev = new ArrayList<>();
        for (int i = tpl.stages().size() - 1; i >= 0; i--) rev.add(tpl.stages().get(i));
        var r5 = prodline.workflow.StandardFlows.lint(tpl, rev, null, java.util.Set.of());
        check("T23 flow.lint: 顺序漂移 FAIL(R5)", Capability.ActionResult.FAIL.equals(r5.status())
                && String.valueOf(r5.data().get("issues")).contains("R5"), String.valueOf(r5.data().get("issues")));

        // ⑥ 未注册 action → R6
        var r6 = prodline.workflow.StandardFlows.lint(tpl, null, java.util.Set.of("nothing.registered"), java.util.Set.of());
        check("T23 flow.lint: 未注册 action FAIL(R6)", Capability.ActionResult.FAIL.equals(r6.status())
                && String.valueOf(r6.data().get("issues")).contains("R6"), String.valueOf(r6.data().get("issues")));

        // ⑦ 凭空新增阶段 → R2
        List<Object> extra = new ArrayList<>(tpl.stages());
        extra.add(java.util.Map.of("id", "smuggle", "action", "exec.run"));
        var r2 = prodline.workflow.StandardFlows.lint(tpl, extra, null, java.util.Set.of());
        boolean r2fail = Capability.ActionResult.FAIL.equals(r2.status())
                && String.valueOf(r2.data().get("issues")).contains("R2");
        // 白名单内允许（契约要放行合法扩展）
        var r2ok = prodline.workflow.StandardFlows.lint(tpl, extra, null, java.util.Set.of("smuggle"));
        check("T23 flow.lint: 非白名单阶段 FAIL(R2)、白名单可放行",
                r2fail && Capability.ActionResult.PASS.equals(r2ok.status()),
                "fail=" + r2.data().get("issues") + " allow=" + r2ok.data().get("issues"));

        // ⑧ inject：结构不可改、参数可微调
        List<Object> inj = prodline.workflow.StandardFlows.inject(tpl, Map.of());
        Map<String, Object> patchStage = new java.util.LinkedHashMap<>();
        patchStage.put("tile", "512");
        List<Object> injPatch = prodline.workflow.StandardFlows.inject(tpl,
                Map.of(Json.str((Map<String, Object>) tpl.stages().get(0), "id"), patchStage));
        Map<String, Object> injFirst = (Map<String, Object>) injPatch.get(0);
        Object injArgs = injFirst.get("args");
        boolean patchOk = inj.size() == tpl.stages().size()
                && injArgs instanceof Map<?, ?> ia && "512".equals(String.valueOf(ia.get("tile")));
        check("T23 flow.inject: 阶段数与标准一致、flow.args 参数级覆盖生效", patchOk,
                "size=" + inj.size() + " vs " + tpl.stages().size());

        // ⑨ paths 绑定解析（含嵌套 list）＋齐备/缺失判定
        List<String> keys = prodline.workflow.StandardFlows.referencedPathKeys(tpl.stages());
        var miss = prodline.workflow.StandardFlows.resolve(tpl, Map.of());
        Map<String, Object> full = new java.util.LinkedHashMap<>();
        for (String k : keys) full.put(k, "v");
        var okr = prodline.workflow.StandardFlows.resolve(tpl, full);
        check("T23 flow.resolve: 能扫出 @paths 绑定键，缺 FAIL / 齐 PASS",
                !keys.isEmpty() && Capability.ActionResult.FAIL.equals(miss.status())
                        && Capability.ActionResult.PASS.equals(okr.status()),
                "keys=" + keys.size() + " miss=" + miss.status() + " ok=" + okr.status());
    }

    // ── T24 exec.run 批量产出「数量」断言（2026-10-03 事故固化）─────────────
    // 事故现场：21 段后处理段段失败，finalDir 目录始终存在 ⇒ expectExists 判 PASS
    // ⇒ 阶段全绿、零交付、GPU 空烧 87 分钟。批量阶段必须断言数量而非存在。
    @SuppressWarnings("unchecked")
    private static void t24_execExpectGlobMin() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t24");
        for (int i = 1; i <= 3; i++) Files.writeString(dir.resolve("seg0" + i + "_deliver.mp4"), "x");
        var ctx = new CapabilityContext(null, new EventBus(), Map.of(), dir);
        new prodline.plugins.ExecPlugin().apply(ctx);
        Capability.Action run = ctx.actions().get("exec.run");
        if (run == null) { check("T24 exec.run 注册可用", false, "actions=" + ctx.actions().keySet()); return; }

        Map<String, Object> base = new LinkedHashMap<>();
        base.put("cmd", List.of("cmd", "/c", "ver"));   // 必然成功的空命令：只测断言本身
        base.put("timeoutSec", 60);

        Map<String, Object> ok1 = new LinkedHashMap<>(base);
        ok1.put("expectGlobMin", List.of(Map.of("dir", dir.toString(), "glob", "*_deliver.mp4", "min", 2)));
        var r1 = run.run(ok1);
        check("T24 expectGlobMin: 实到 3 ≥ 要求 2 → PASS", Capability.ActionResult.PASS.equals(r1.status()),
                r1.status() + " " + r1.data());

        Map<String, Object> bad = new LinkedHashMap<>(base);
        bad.put("expectGlobMin", List.of(Map.of("dir", dir.toString(), "glob", "*_deliver.mp4", "min", 5)));
        var r2 = run.run(bad);
        check("T24 expectGlobMin: 实到 3 < 要求 5 → FAIL", Capability.ActionResult.FAIL.equals(r2.status()),
                r2.status() + " " + r2.data());

        Map<String, Object> gone = new LinkedHashMap<>(base);
        gone.put("expectGlobMin", List.of(Map.of("dir", dir.resolve("nope").toString(), "glob", "*_deliver.mp4", "min", 1)));
        var r3 = run.run(gone);
        check("T24 expectGlobMin: 目录缺失 → FAIL（fail-closed，不猜不静默）",
                Capability.ActionResult.FAIL.equals(r3.status()), r3.status() + " " + r3.data());

        var r4 = run.run(base);   // 不声明断言 ⇒ 行为不变（旧 profile 不得被破坏）
        check("T24 expectGlobMin 缺省时向后兼容 → PASS", Capability.ActionResult.PASS.equals(r4.status()),
                r4.status() + " " + r4.data());

        // ⑤ 子串级绑定（2026-10-03 事故回归）：
        //    旧实现只认「整串等于 @paths.x」，于是 "K=@paths.capProject"、"*@paths.suffix"
        //    这类嵌在中间的引用全被当字面量塞进子进程 —— dry-run 绿、实跑第一秒炸。
        Map<String, Object> sa = null;
        try {
            // 走真实解析链（含 @paths 深替换），而不是直接调私有方法
            Map<String, Object> args0 = new LinkedHashMap<>();
            args0.put("cmd", List.of(
                    "K=@paths.root",                       // 前缀式（环境变量场景）
                    "@paths.root/bin/x.exe",               // 拼路径尾缀
                    "*@paths.suffix",                      // 通配式（expectGlobMin 场景）
                    "A=@paths.root&B=@paths.suffix"));     // 复核点：同一串里两个引用都要替换
            args0.put("env", List.of("A=@paths.root"));    // 嵌套 list 里的字串
            Map<String, Object> stage0 = new LinkedHashMap<>();
            stage0.put("id", "s1");
            stage0.put("action", "exec.run");
            stage0.put("args", args0);
            stage0.put("waits", List.of());
            Map<String, Object> profile0 = new LinkedHashMap<>();
            // ⚠ 绑定值不得含盘符（T20 协议洁净会拦 src/ 下的字母:反斜杠 形状）
            profile0.put("paths", Map.of("root", "ROOTDIR", "suffix", "_done.mp4"));
            profile0.put("workflow", Map.of("stages", List.of(stage0)));
            sa = prodline.workflow.WorkflowEngine.parseStages(profile0).get(0).args();
        } catch (Throwable t) {
            check("T24 子串级 @paths 绑定", false, "buildStages 抛异常: " + t);
            return;
        }
        List<?> cmd = (List<?>) sa.get("cmd");
        List<?> env = (List<?>) sa.get("env");
        boolean subOk = cmd.size() == 4
                && "K=ROOTDIR".equals(String.valueOf(cmd.get(0)))
                && "ROOTDIR/bin/x.exe".equals(String.valueOf(cmd.get(1)))
                && "*_done.mp4".equals(String.valueOf(cmd.get(2)))
                // ⚠ 这条是 UAT 复核新增：初版遇未绑定键直接 break，会让**同一字符串后面
                //   所有合法引用跟着不替换**（静默半替换）。此处第一个占位符没绑出问题，
                //   第二个必须照常替换 —— 少换一个都不算过。
                && "A=ROOTDIR&B=_done.mp4".equals(String.valueOf(cmd.get(3)))
                && env.size() == 1 && "A=ROOTDIR".equals(String.valueOf(env.get(0)));
        check("T24 子串级 @paths 绑定：K=@paths.x / 路径尾缀 / *通配 / 复合串 / 嵌套 list 全替换", subOk,
                "cmd=" + cmd + " env=" + env);

        // ⑥ 未绑定键必须**当场 fail-fast**（初版：break → 半替换的串静默传给子进程，
        //    直到子进程报「路径不存在：@paths.xxx」才发现，与事故2同一失败模式）
        String failMsg = "";
        try {
            Map<String, Object> args1 = new LinkedHashMap<>();
            args1.put("cmd", List.of("K=@paths.nope"));
            Map<String, Object> stage1 = new LinkedHashMap<>();
            stage1.put("id", "s1");
            stage1.put("action", "exec.run");
            stage1.put("args", args1);
            stage1.put("waits", List.of());
            Map<String, Object> pf1 = new LinkedHashMap<>();
            pf1.put("paths", Map.of("root", "ROOTDIR"));
            pf1.put("workflow", Map.of("stages", List.of(stage1)));
            prodline.workflow.WorkflowEngine.parseStages(pf1);
        } catch (Throwable t) {
            failMsg = String.valueOf(t.getMessage());
        }
        check("T24 未绑定键 fail-fast（不再把半替换串下传）",
                failMsg.contains("未绑定") && failMsg.contains("nope"), failMsg);

        // ⑦ 替换值不再回扫：值里含占位符文本时按字面保留，不被二次解析
        String noRecurse = "";
        try {
            Map<String, Object> args2 = new LinkedHashMap<>();
            args2.put("cmd", List.of("@paths.trick"));
            Map<String, Object> stage2 = new LinkedHashMap<>();
            stage2.put("id", "s1");
            stage2.put("action", "exec.run");
            stage2.put("args", args2);
            stage2.put("waits", List.of());
            Map<String, Object> pf2 = new LinkedHashMap<>();
            pf2.put("paths", Map.of("trick", "v=ROOTDIR&k=@paths.root"));
            pf2.put("workflow", Map.of("stages", List.of(stage2)));
            noRecurse = String.valueOf(
                    ((List<?>) prodline.workflow.WorkflowEngine.parseStages(pf2).get(0).args()
                            .get("cmd")).get(0));
        } catch (Throwable t) {
            noRecurse = "throw:" + t;
        }
        check("T24 替换值不回扫（含占位符文本的值按字面保留，不无限展开）",
                "v=ROOTDIR&k=@paths.root".equals(noRecurse), noRecurse);

        // ⑧ 转义：`@@paths.x` = 字面量 "@paths.x"（R3：没有转义的话，模板里
        //    合法的字面占位文本会在缺键时把整个配置炸掉）
        String esc = "";
        try {
            Map<String, Object> args3 = new LinkedHashMap<>();
            args3.put("cmd", List.of("literal=@@paths.root", "real=@paths.root"));
            Map<String, Object> stage3 = new LinkedHashMap<>();
            stage3.put("id", "s1");
            stage3.put("action", "exec.run");
            stage3.put("args", args3);
            stage3.put("waits", List.of());
            Map<String, Object> pf3 = new LinkedHashMap<>();
            pf3.put("paths", Map.of("root", "ROOTDIR"));
            pf3.put("workflow", Map.of("stages", List.of(stage3)));
            List<?> cmd3 = (List<?>) prodline.workflow.WorkflowEngine.parseStages(pf3)
                    .get(0).args().get("cmd");
            esc = cmd3.get(0) + " | " + cmd3.get(1);
        } catch (Throwable t) {
            esc = "throw:" + t;
        }
        check("T24 转义 @@→字面 @，同串中未转义的引用照常替换",
                "literal=@paths.root | real=ROOTDIR".equals(esc), esc);

        // ⑨ 截断边界必须报错而非静默造坏串（R4：`@paths.root-后缀` 的键是 root，
        //    后面跟 '-' —— 若静默截断就得到 "<值>-后缀" 半截串且不吭声）
        String trunc = "";
        try {
            Map<String, Object> args4 = new LinkedHashMap<>();
            args4.put("cmd", List.of("@paths.root-后缀"));
            Map<String, Object> stage4 = new LinkedHashMap<>();
            stage4.put("id", "s1");
            stage4.put("action", "exec.run");
            stage4.put("args", args4);
            stage4.put("waits", List.of());
            Map<String, Object> pf4 = new LinkedHashMap<>();
            pf4.put("paths", Map.of("root", "ROOTDIR"));
            pf4.put("workflow", Map.of("stages", List.of(stage4)));
            prodline.workflow.WorkflowEngine.parseStages(pf4);
        } catch (Throwable t) {
            trunc = String.valueOf(t.getMessage());
        }
        check("T24 键名后非法字符显式报错（不静默截断造坏串）",
                trunc.contains("非法字符") && trunc.contains("-"), trunc.isEmpty() ? "（没有抛错！）" : trunc);
    }

    // ── T25 h3native.generate（mock ComfyUI：JDK 内置 HttpServer，零外部依赖）──
    @SuppressWarnings("unchecked")
    private static void t25_h3nativeGenerate() throws Exception {
        com.sun.net.httpserver.HttpServer srv =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicInteger submit = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger poll = new java.util.concurrent.atomic.AtomicInteger();
        final String[] lastBody = {""};
        srv.createContext("/prompt", ex -> {
            lastBody[0] = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean fail = lastBody[0].contains("FAILME");
            submit.incrementAndGet();
            byte[] resp = (fail ? "{\"error\":\"boom\"}" : "{\"prompt_id\":\"pid-t25\"}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(fail ? 500 : 200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        srv.createContext("/history/pid-t25", ex -> {
            int c = poll.incrementAndGet();
            String h = (c == 1)
                ? "{\"pid-t25\":{\"status\":{\"completed\":false,\"status_str\":\"running\"},\"outputs\":{}}}"
                : "{\"pid-t25\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},\"outputs\":{\"17\":{\"images\":[{\"filename\":\"out.mp4\",\"subfolder\":\"\"}]}}}}";
            byte[] resp = h.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        srv.start();

        Path dir = Files.createTempDirectory("prodline-t25");
        var ctx = new CapabilityContext(null, new EventBus(), Map.of(), dir);
        new prodline.plugins.H3NativePlugin().apply(ctx);
        Capability.Action run = ctx.actions().get("h3native.generate");
        if (run == null) { srv.stop(0); check("T25 h3native.generate 注册可用", false, "未注册"); return; }

        // ① 成功路径：$SEED/$PREFIX 替换 + 提交 + 两次轮询完成 + 收产物
        // ⚠ 模板必须带上"本轮有意使用的核心占位符"（PROMPT/SEED/REF_IMAGE/PREFIX）：
        //   插件新增了"占位符交叉校验"（2026-10-04，防"vars 里写了模板里没有的槽位"得到假绿 PASS），
        //   模板缺槽位会直接 FAIL。
        // ⚠ 还必须给 outputDir：否则产物只有文件名、拼不出绝对路径，插件会 FAIL
        //   （"ComfyUI 输入没变时走缓存 0.0 秒返回 success 而产物不重写"的防线——拼不出路径就核不了产物）。
        Path tplA = dir.resolve("tpl_a.json");
        Files.writeString(tplA, "{\"1\":{\"class_type\":\"X\",\"inputs\":{\"prompt\": \"$PROMPT\", "
                + "\"seed\": $SEED, \"ref\": \"$REF_IMAGE\", \"prefix\": \"$PREFIX\"}}}");
        // 造出 mock 承诺的产物（out.mp4），让"产物真的落地"这条判据有真值
        Files.writeString(dir.resolve("out.mp4"), "video-bytes");
        var ok = run.run(Map.of(
                "comfyUrl", "http://127.0.0.1:" + srv.getAddress().getPort(),
                "templatePath", tplA.toString(), "pollSec", 1, "timeoutSec", 60,
                "outputDir", dir.toString(),
                "vars", Map.of("SEED", 123, "PREFIX", "abc", "PROMPT", "p", "REF_IMAGE", "r.png")));
        boolean passOk = Capability.ActionResult.PASS.equals(ok.status())
                && String.valueOf(ok.data().get("files")).contains("out.mp4")
                && lastBody[0].contains("123") && lastBody[0].contains("abc");

        // ② 失败路径：/prompt 500 → FAIL（fail-closed）
        Path tplB = dir.resolve("tpl_b.json");
        Files.writeString(tplB, "{\"1\":{\"class_type\":\"X\",\"inputs\":{\"seed\": \"$SEED\"}}}");
        var bad = run.run(Map.of(
                "comfyUrl", "http://127.0.0.1:" + srv.getAddress().getPort(),
                "templatePath", tplB.toString(), "pollSec", 1, "timeoutSec", 60,
                "vars", Map.of("SEED", "FAILME")));
        boolean failOk = Capability.ActionResult.FAIL.equals(bad.status());

        srv.stop(0);
        check("T25 h3native: 变量替换+提交+轮询收产物 PASS / 500→FAIL",
                passOk && failOk, "pass=" + passOk + " fail=" + failOk + " okData=" + ok.data());
    }

    // ── T27 配音链路（mock GSV api_v2；时间轴真相源 = 实测时长累加）────────────
    @SuppressWarnings("unchecked")
    private static void t27_voiceSynthAndMix() throws Exception {
        String ffmpeg = systemFfmpeg();
        if (!requireFfmpeg("T27 voice")) return;
        com.sun.net.httpserver.HttpServer srv =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        final boolean[] failMode = {false};
        srv.createContext("/tts", ex -> {
            byte[] resp;
            int code;
            if (failMode[0]) { resp = "{\"code\":400,\"msg\":\"boom\"}".getBytes(StandardCharsets.UTF_8); code = 500; }
            else { resp = prodline.plugins.VoicePlugin.silentWav(1.5, 16000); code = 200; }
            ex.sendResponseHeaders(code, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        srv.start();
        String api = "http://127.0.0.1:" + srv.getAddress().getPort();

        Path dir = Files.createTempDirectory("prodline-t27");
        Path lines = dir.resolve("lines.json");
        Files.writeString(lines, "[{\"who\":\"role_a\",\"text\":\"第一句测试台词，用于校验时间轴累加。\",\"at\":0.5},"
                + "{\"who\":\"role_b\",\"text\":\"第二句测试台词。\",\"at\":5.0}]");
        // 参考音造真文件（前置校验用：不存在就 FAIL，不浪费 GPU）
        Path ref = dir.resolve("ref.wav");
        Files.write(ref, prodline.plugins.VoicePlugin.silentWav(4.0, 16000));
        Path vmap = dir.resolve("voice_map.json");
        Files.writeString(vmap, "{\"engine\":\"gpt-sovits\",\"role_a\":{\"ref_audio\":" + Json.write(ref.toString())
                + ",\"prompt_text\":\"参考音对应的文本\"},\"role_b\":{\"ref_audio\":"
                + Json.write(ref.toString()) + ",\"prompt_text\":\"参考音对应的文本\"}}");
        Path outDir = dir.resolve("_audio");
        Path tl = dir.resolve("timeline.json");

        var ctx = new CapabilityContext(null, new EventBus(), Map.of(), dir);
        new prodline.plugins.VoicePlugin().apply(ctx);
        Capability.Action synth = ctx.actions().get("voice.synth");
        if (synth == null) { srv.stop(0); check("T27 voice.synth 注册可用", false, "未注册"); return; }

        var ok = synth.run(Map.of("apiUrl", api, "lines", lines.toString(), "voiceMap", vmap.toString(),
                "outDir", outDir.toString(), "ffmpeg", ffmpeg, "gapSec", 0.35, "tailSec", 0.6,
                "timelineOut", tl.toString()));

        Map<String, Object> doc = Json.parseObj(Files.readString(tl, StandardCharsets.UTF_8));
        List<Object> tlLines = (List<Object>) doc.get("lines");
        Map<String, Object> l0 = (Map<String, Object>) tlLines.get(0);
        Map<String, Object> l1 = (Map<String, Object>) tlLines.get(1);
        // measured：首句起点取 at=0.5，时长实测 1.5 → end=2.0；次句起点=2.0+0.35=2.35
        boolean pass = Capability.ActionResult.PASS.equals(ok.status())
                && tlLines.size() == 2
                && Math.abs(prodline.plugins.VoicePlugin.num(l0.get("start"), -1) - 0.5) < 0.01
                && Math.abs(prodline.plugins.VoicePlugin.num(l0.get("end"), -1) - 2.0) < 0.05
                && Math.abs(prodline.plugins.VoicePlugin.num(l1.get("start"), -1) - 2.35) < 0.05
                && Math.abs(prodline.plugins.VoicePlugin.num(doc.get("totalSec"), -1) - (3.85 + 0.6)) < 0.05
                && Files.isRegularFile(outDir.resolve("line_00.wav"))
                && Files.isRegularFile(outDir.resolve("line_01.wav"));
        check("T27 voice.synth: 逐句合成+实测时长累加→timeline（音轨/字幕同源）", pass, "data=" + ok.data());

        // 失败路径 ①：GSV 500 → FAIL（fail-closed，不白等）
        failMode[0] = true;
        var bad1 = synth.run(Map.of("apiUrl", api, "lines", lines.toString(), "voiceMap", vmap.toString(),
                "outDir", dir.resolve("_audio_bad").toString(), "ffmpeg", ffmpeg, "timelineOut", dir.resolve("tl_bad.json").toString()));
        failMode[0] = false;
        // 失败路径 ②：角色没配音色 / 参考音缺失 → 合成前就 FAIL
        Path vmapBad = dir.resolve("voice_map_bad.json");
        Files.writeString(vmapBad, "{\"role_a\":{\"ref_audio\":" + Json.write(dir.resolve("nope-missing.wav").toString())
                + ",\"prompt_text\":\"x\"}}");
        var bad2 = synth.run(Map.of("apiUrl", api, "lines", lines.toString(), "voiceMap", vmapBad.toString(),
                "outDir", dir.resolve("_audio_bad2").toString(), "ffmpeg", ffmpeg, "timelineOut", dir.resolve("tl_bad2.json").toString()));
        check("T27 voice.synth: 服务500→FAIL / 音色表不全→FAIL（不浪费GPU）",
                Capability.ActionResult.FAIL.equals(bad1.status()) && Capability.ActionResult.FAIL.equals(bad2.status()),
                "b1=" + bad1.status() + " b2=" + bad2.status());

        // voice.mix 命令结构（自检零子进程：只验 adelay/amix/atrim 是否按 timeline 生成）
        List<String> mixCmd = prodline.plugins.VoicePlugin.mixCommand(ffmpeg,
                List.of(outDir.resolve("line_00.wav").toString(), outDir.resolve("line_01.wav").toString()),
                List.of(500L, 2350L), 4.45, dir.resolve("track.wav"), 32000);
        String joined = String.join(" ", mixCmd);
        boolean mixOk = joined.contains("adelay=500|500") && joined.contains("adelay=2350|2350")
                && joined.contains("amix=inputs=2") && joined.contains("atrim=0:4.450");
        check("T27 voice.mix: 按 timeline 生成 adelay/amix/atrim（时间轴不被重算）", mixOk, joined);
        // declared 模式重叠检测：实测 1.5s 撑破 0.6s 间隔 → 开 requireNoOverlap 即 FAIL
        Path lines2 = dir.resolve("lines_close.json");
        Files.writeString(lines2, "[{\"who\":\"role_a\",\"text\":\"甲。\",\"at\":0.5},{\"who\":\"role_a\",\"text\":\"乙。\",\"at\":1.1}]");
        var ov1 = synth.run(Map.of("apiUrl", api, "lines", lines2.toString(), "voiceMap", vmap.toString(),
                "outDir", dir.resolve("_audio_ov").toString(), "ffmpeg", ffmpeg, "mode", "declared",
                "timelineOut", dir.resolve("tl_ov.json").toString()));
        var ov2 = synth.run(Map.of("apiUrl", api, "lines", lines2.toString(), "voiceMap", vmap.toString(),
                "outDir", dir.resolve("_audio_ov2").toString(), "ffmpeg", ffmpeg, "mode", "declared",
                "requireNoOverlap", true, "timelineOut", dir.resolve("tl_ov2.json").toString()));
        check("T27 voice.synth: declared 实测撑破 at 间隔 → 重叠告警/开闸FAIL",
                Capability.ActionResult.PASS.equals(ov1.status()) && ov1.data().containsKey("warns")
                        && Capability.ActionResult.FAIL.equals(ov2.status()),
                "soft=" + ov1.status() + ov1.data().get("warns") + " hard=" + ov2.status() + ov2.data());

        // pushOverlap：前一句没说完就把后一句顺延（保序不重叠），顺延留痕
        var ov3 = synth.run(Map.of("apiUrl", api, "lines", lines2.toString(), "voiceMap", vmap.toString(),
                "outDir", dir.resolve("_audio_ov3").toString(), "ffmpeg", ffmpeg, "mode", "declared",
                "pushOverlap", true, "gapSec", 0.35,
                "timelineOut", dir.resolve("tl_ov3.json").toString()));
        Map<String, Object> ov3Doc = Json.parseObj(Files.readString(dir.resolve("tl_ov3.json"), StandardCharsets.UTF_8));
        Map<String, Object> ov3l1 = (Map<String, Object>) ((List<Object>) ov3Doc.get("lines")).get(1);
        boolean pushOk = Capability.ActionResult.PASS.equals(ov3.status())
                && Math.abs(prodline.plugins.VoicePlugin.num(ov3l1.get("start"), -1) - 2.35) < 0.05
                && String.valueOf(ov3Doc.get("warns")).contains("顺延");
        check("T27 voice.synth: pushOverlap 顺延防重叠 + 顺延留痕入 timeline", pushOk,
                "start=" + ov3l1.get("start") + " warns=" + ov3Doc.get("warns"));

        // 音色表双形态兼容：扁平小表 / audio-voice 回写的 engines.gpt-sovits.cast 标准表
        Path nested = dir.resolve("voice_map_nested.json");
        Files.writeString(nested, "{\"engines\":{\"gpt-sovits\":{\"cast\":{\"role_a\":{\"ref_audio\":"
                + Json.write(ref.toString()) + ",\"prompt_text\":\"p\"}}}}}");
        boolean vmOk = prodline.plugins.VoicePlugin.loadVoiceMap(vmap).containsKey("role_a")
                && prodline.plugins.VoicePlugin.loadVoiceMap(nested).containsKey("role_a");
        check("T27 voice: 音色表双形态兼容（扁平 / engines.gpt-sovits.cast）", vmOk, null);
        srv.stop(0);
    }

    // ── T28 字幕（SRT 生成 + 对齐守卫 + 烧录转义）────────────────────────────
    private static void t28_subtitleBuildAndBurn() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t28");
        String ffmpeg = systemFfmpeg();
        if (!requireFfmpeg("T28 字幕链路")) return;
        Path tl = dir.resolve("timeline.json");
        Files.writeString(tl, "{\"mode\":\"measured\",\"gapSec\":0.35,\"tailSec\":0.6,\"totalSec\":4.45,\"lines\":["
                + "{\"index\":0,\"who\":\"role_a\",\"text\":\"第一句测试台词，用于校验时间轴累加。\",\"textEn\":\"First line of dialogue for timeline check.\",\"file\":\"l0.wav\",\"start\":0.5,\"end\":2.0,\"duration\":1.5},"
                + "{\"index\":1,\"who\":\"role_b\",\"text\":\"第二句测试台词。\",\"file\":\"l1.wav\",\"start\":2.35,\"end\":3.85,\"duration\":1.5}]}");
        var ctx = new CapabilityContext(null, new EventBus(), Map.of(), dir);
        new prodline.plugins.SubtitlePlugin().apply(ctx);
        Capability.Action build = ctx.actions().get("subtitle.build");
        if (build == null) { check("T28 subtitle.build 注册可用", false, "未注册"); return; }

        Path srt = dir.resolve("ep1.srt");
        var r = build.run(Map.of("timeline", tl.toString(), "out", srt.toString(), "maxChars", 8));
        String body = Files.readString(srt, StandardCharsets.UTF_8);
        boolean buildOk = Capability.ActionResult.PASS.equals(r.status())
                && body.contains("00:00:00,500 --> 00:00:02,000")
                && body.contains("00:00:02,350 --> 00:00:03,850")
                && body.contains("第一句测试台词") && body.contains("第二句测试台词")
                && body.split("\n").length > 6;   // maxChars=8 → 长句被断行，不止 2 行
        check("T28 subtitle.build: SRT 时间轴取自 timeline（与音轨同源）+ 长句断行", buildOk, "data=" + r.data() + "\n" + body);

        // 双语两行式（2026-10-04）：带 textEn → 同一条目内中文行后紧跟英文行（业界惯例：原文上/译文下），
        // 英文长句按 maxCharsEn（默认 2×maxChars）折行；不带 textEn 的行保持单语（向后兼容）
        Path srtBi = dir.resolve("ep1_bi.srt");
        var bi = build.run(Map.of("timeline", tl.toString(), "out", srtBi.toString(), "maxChars", 8));
        String biBody = Files.readString(srtBi, StandardCharsets.UTF_8);
        String[] blocks = biBody.split("\n\n");
        boolean biOk = Capability.ActionResult.PASS.equals(bi.status()) && blocks.length >= 2
                && blocks[0].contains("第一句测试台词，") && blocks[0].contains("First line")
                && blocks[0].indexOf("First line") > blocks[0].indexOf("第一句测试台词，")
                && blocks[0].contains("check.")            // 42 字符英文 > 默认 maxCharsEn=16 → 被折成多行
                && !blocks[1].contains("First");           // 条目 2 无 textEn → 单语
        check("T28 subtitle.build: textEn→两行式双语块（中文上/英文下+英文折行），无 textEn 保持单语", biOk, biBody);

        // maxCharsEn 显式传参覆盖默认：给足宽度 → 英文整句不折行
        Path srtWide = dir.resolve("ep1_wide.srt");
        build.run(Map.of("timeline", tl.toString(), "out", srtWide.toString(), "maxChars", 8, "maxCharsEn", 100));
        String wideBody = Files.readString(srtWide, StandardCharsets.UTF_8);
        boolean wideOk = wideBody.contains("First line of dialogue for timeline check.");
        check("T28 subtitle.build: maxCharsEn 显式覆盖默认（宽度足够 → 英文整句不折行）", wideOk, wideBody);

        // 对齐守卫：整轨 1.5s vs 字幕末条 3.85s → 差 2.35s；requireAlign=false 留痕放行 / true 直接 FAIL
        Path track = dir.resolve("track.wav");
        Files.write(track, prodline.plugins.VoicePlugin.silentWav(1.5, 16000));
        var warn = build.run(Map.of("timeline", tl.toString(), "out", dir.resolve("ep1_warn.srt").toString(),
                "audio", track.toString(), "ffmpeg", ffmpeg, "toleranceSec", 0.5));
        var hard = build.run(Map.of("timeline", tl.toString(), "out", dir.resolve("ep1_fail.srt").toString(),
                "audio", track.toString(), "ffmpeg", ffmpeg, "toleranceSec", 0.5, "requireAlign", true));
        check("T28 subtitle.build: 字幕/音轨错位 → 未开闸留痕WARN、开 requireAlign 直接FAIL",
                Capability.ActionResult.PASS.equals(warn.status()) && warn.data().containsKey("warn")
                        && Capability.ActionResult.FAIL.equals(hard.status()),
                "warn=" + warn.status() + warn.data() + " hard=" + hard.status());

        // 烧录转义：Windows 盘符冒号 + 中文路径必须转义，否则滤镜解析崩
        // （盘符不写字面量——运行时取当前盘根，既验证转义又守住 src/ 零盘符）
        String root = Path.of("").toAbsolutePath().getRoot().toString();   // 运行时取当前盘根
        List<String> cmd = prodline.plugins.SubtitlePlugin.burnCommand("ffmpeg",
                Path.of(root + "proj/成片/in.mp4"), Path.of(root + "proj/成片/ep1.srt"),
                Path.of(root + "proj/成片/out.mp4"), "Microsoft YaHei", 20, 60, 2, "veryfast", "19");
        String vf = cmd.get(cmd.indexOf("-vf") + 1);
        String expect = root.replace("\\", "/") + "proj/成片/ep1.srt";
        expect = expect.replace(":", "\\:");
        boolean escOk = vf.contains(expect) && vf.contains("FontName=Microsoft YaHei") && vf.contains("Alignment=2");
        check("T28 subtitle.burn: 滤镜路径转义(盘符冒号)+字体样式注入", escOk, vf);
    }

    // ── T29 音色/字幕对齐已被标准编排覆盖（2026-10-04 立）────────────────────
    // 起因：EP1 vB「字幕对不上」——标准流里根本没有字幕环节（剪辑单长期写「字幕: 待烧录」），
    // 音色与字幕一直靠项目侧手搓脚本补，不在系统里。此哨兵防止有人把这两个阶段删掉后悄悄退回去。
    @SuppressWarnings("unchecked")
    private static void t29_voiceSubtitleFlowCoverage() {
        var flows = prodline.workflow.StandardFlows.dir();
        var opt = prodline.workflow.StandardFlows.find(flows, "drama-episode-voice", "v1");
        if (opt.isEmpty()) {
            check("T29 标准流 drama-episode-voice/v1 存在（音色+字幕路线）", false, "未找到 dir=" + flows);
            return;
        }
        var tpl = opt.get();
        Map<String, String> byId = new java.util.LinkedHashMap<>();
        Map<String, Map<String, Object>> argsById = new java.util.LinkedHashMap<>();
        for (Object o : tpl.stages()) {
            Map<String, Object> m = (Map<String, Object>) o;
            byId.put(Json.str(m, "id"), Json.str(m, "action"));
            argsById.put(Json.str(m, "id"), m.get("args") instanceof Map<?, ?> a ? (Map<String, Object>) a : Map.of());
        }
        boolean present = "voice.synth".equals(byId.get("voice_synth"))
                && "voice.mix".equals(byId.get("voice_mix"))
                && "subtitle.build".equals(byId.get("subtitle_build"))
                && "subtitle.burn".equals(byId.get("subtitle_burn"))
                && tpl.required().containsAll(java.util.List.of("voice_synth", "voice_mix", "subtitle_build", "subtitle_burn"));
        check("T29 标准编排必含音色与字幕四阶段（且为必经）", present, "stages=" + byId + " required=" + tpl.required());

        // 时间轴真相源：字幕必须读 timeline，且音轨由 voice.mix 消费同一份
        String tlSub = Json.strOr(argsById.get("subtitle_build"), "timeline", "");
        String tlMix = Json.strOr(argsById.get("voice_mix"), "timeline", "");
        String tlSyn = Json.strOr(argsById.get("voice_synth"), "timelineOut", "");
        boolean sameSource = !tlSub.isEmpty() && tlSub.equals(tlMix) && tlMix.equals(tlSyn);
        check("T29 音轨与字幕同源（synth→timeline→mix/build 同一份）", sameSource,
                "synth=" + tlSyn + " mix=" + tlMix + " build=" + tlSub);

        // 对齐守卫默认开闸（不许带病出片）
        boolean requireAlign = Json.boolOr(argsById.get("subtitle_build"), "requireAlign", false);
        check("T29 字幕/音轨对齐守卫默认开闸（requireAlign）", requireAlign,
                String.valueOf(argsById.get("subtitle_build")));

        // 结构自洽（新增阶段不得破坏 R1–R6）
        java.util.Set<String> known = new java.util.LinkedHashSet<>(byId.values());
        var self = prodline.workflow.StandardFlows.lint(tpl, null, known, java.util.Set.of());
        check("T29 flow.lint: 音色/字幕标准流结构自洽 PASS", Capability.ActionResult.PASS.equals(self.status()),
                String.valueOf(self.data().get("issues")));
    }

    // ── T30 时长解析回归 + 角色/方言外置哨兵 ────────────────────────────────
    private static void t30_durationParseAndConfigExternal() throws Exception {
        // ① durationSec 分钟位：00:01:05.00 必须=65s（曾漏乘 60 → 算成 6s，导致成片时长全错、
        //   G3 音画对齐与字幕对齐守卫都在拿错数判定）
        Path dir = Files.createTempDirectory("prodline-t30");
        Path w = dir.resolve("long.wav");
        Files.write(w, prodline.plugins.VoicePlugin.silentWav(65.0, 8000));
        String ffmpeg = systemFfmpeg();
        if (!requireFfmpeg("T30 时长/分辨率解析")) return;
        double d = prodline.util.Proc.durationSec(ffmpeg, w);
        check("T30 Proc.durationSec: 分钟位×60（00:01:05 → 65s，曾漏乘得 6s）",
                Math.abs(d - 65.0) < 0.3, "got=" + d);

        // ①b 分辨率解析：不得把 codec tag(0x31637661) 当成尺寸，必须取到真实 WxH
        Path vid = dir.resolve("probe.mp4");
        java.util.List<String> mk = java.util.List.of(ffmpeg, "-y", "-f", "lavfi", "-i",
                "color=c=black:s=768x1344:d=1:r=24", "-c:v", "libx264", "-preset", "ultrafast", vid.toString());
        if (prodline.util.Proc.run(mk, null, null, 120).code() == 0 && Files.exists(vid)) {
            String res = prodline.util.Proc.videoResolution(ffmpeg, vid);
            check("T30 Proc.videoResolution: 取真实分辨率（非 codec tag 0x…）",
                    "768x1344".equals(res), "got=" + res);
        } else {
            check("T30 Proc.videoResolution: 取真实分辨率（非 codec tag 0x…）", false, "造测试视频失败");
        }

        // ② 配置外置：系统侧（src/ + flows/）不得内嵌任何方言/口音——音色属项目侧数据
        // ⚠ 原写法 `if (!Files.isDirectory(...)) continue;` 是**静默跳过**：目录不在 ⇒ 报"零方言内嵌"绿灯，
        //   而实际一个文件都没扫。现在目录缺失直接进 hits（记 FAIL）。
        List<String> hits = new ArrayList<>();
        for (String[] pair : new String[][]{{"src", ".java"}, {"flows", ".json"}}) {
            Path root = Path.of(pair[0]);
            if (!Files.isDirectory(root)) { hits.add(pair[0] + "/ 目录不存在（配置外置哨兵漏扫）"); continue; }
            try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
                walk.filter(f -> f.toString().endsWith(pair[1])).forEach(f -> {
                    try {
                        String t = Files.readString(f);
                        // 拆串防自引用（同 T20）：词表本身不得算作"内嵌方言"
                        for (String dia : new String[]{"山" + "西", "广" + "东", "四" + "川", "东" + "北", "粤" + "语", "闽" + "南", "口音" + "浓重", "方言" + "口音"}) {
                            if (t.contains(dia)) { hits.add(f.getFileName() + " 内嵌方言[" + dia + "]"); return; }
                        }
                    } catch (Exception ignore) { }
                });
            }
        }
        check("T30 配置外置: 系统侧零方言内嵌（音色/口音一律项目侧配置驱动）", hits.isEmpty(),
                hits.isEmpty() ? null : String.join("; ", hits));
    }

    // ── T31 口型能力（lipsync）：plan 切片 / shot 单镜 / batch 批量 ─────────────
    private static void t31_lipsyncPlanShotBatch() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t31");
        String ffmpeg = systemFfmpeg();
        if (!requireFfmpeg("T31 口型链路")) return;

        // ① plan 缺 timeline 必须 FAIL（驱动音频必须与音轨同源，不许另算一套时间）
        Map<String, Object> a0 = new LinkedHashMap<>();
        a0.put("lineAudioDir", dir.resolve("aud").toString());
        check("T31 lipsync.plan: 缺 timeline → FAIL",
                prodline.plugins.LipsyncPlugin.plan(a0).status().equals(Capability.ActionResult.FAIL),
                "驱动音频必须与 timeline 同源，缺了不能放行");

        // ② 备料：2 句时间轴 + 2 个句音频
        Path aud = dir.resolve("aud");
        Files.createDirectories(aud);
        Files.write(aud.resolve("line_00.wav"), prodline.plugins.VoicePlugin.silentWav(1.0, 16000));
        Files.write(aud.resolve("line_01.wav"), prodline.plugins.VoicePlugin.silentWav(2.0, 16000));
        Path tl = dir.resolve("timeline.json");
        Files.writeString(tl, "[{\"index\":0,\"who\":\"role_a\",\"start\":0.0,\"end\":1.0,"
                + "\"duration\":1.0,\"text\":\"第一句测试台词\"},"
                + "{\"index\":1,\"who\":\"role_b\",\"start\":1.5,\"end\":3.5,"
                + "\"duration\":2.0,\"text\":\"第二句测试台词\"}]");

        // ③ 缺 shotMap 必须 FAIL（镜→句映射是项目侧数据，系统不替项目猜）
        Map<String, Object> a1 = new LinkedHashMap<>();
        a1.put("timeline", tl.toString());
        a1.put("lineAudioDir", aud.toString());
        a1.put("outDir", dir.resolve("drv").toString());
        a1.put("listOut", dir.resolve("list.json").toString());
        check("T31 lipsync.plan: 缺 shotMap → FAIL",
                prodline.plugins.LipsyncPlugin.plan(a1).status().equals(Capability.ActionResult.FAIL),
                "镜→句映射由项目侧提供，缺了不能瞎猜");

        // ④ plan 正常：单句镜直取、多句镜按 gap 拼接
        Map<String, Object> a2 = new LinkedHashMap<>(a1);
        Map<String, Object> sm = new LinkedHashMap<>();
        sm.put("1", List.of(0));
        sm.put("2", List.of(0, 1));
        a2.put("shotMap", sm);
        a2.put("gapSec", 0.35);
        a2.put("ffmpeg", ffmpeg);
        Capability.ActionResult r2 = prodline.plugins.LipsyncPlugin.plan(a2);
        boolean planOk = r2.status().equals(Capability.ActionResult.PASS);
        double multi = -1;
        if (planOk && Files.isRegularFile(dir.resolve("list.json"))) {
            // 清单必须是顶层数组（下游 batch 脚本直接 for item in lst，包一层对象会 TypeError）
            Object root = Json.parse(Files.readString(dir.resolve("list.json")));
            boolean isArr = root instanceof List<?>;
            check("T31 lipsync.plan: 清单为顶层数组（下游 batch 直接遍历）", isArr,
                    isArr ? null : "got=" + root.getClass().getSimpleName());
            if (isArr) {
                for (Object o : (List<?>) root) {
                    Map<String, Object> s = (Map<String, Object>) o;
                    if (prodline.plugins.VoicePlugin.num(s.get("shot"), -1) == 2) multi = prodline.plugins.VoicePlugin.num(s.get("audioSec"), -1);
                }
            }
        }
        check("T31 lipsync.plan: 生成清单与驱动音频", planOk,
                planOk ? null : String.valueOf(r2.data().get("why")));
        // 1.0s + 0.35s 间隔 + 2.0s = 3.35s
        check("T31 lipsync.plan: 多句镜按 gap 拼接（1.0+0.35+2.0≈3.35s）",
                Math.abs(multi - 3.35) < 0.25, "got=" + multi);

        // ⑤ shot 缺 video 必须 FAIL
        Map<String, Object> a3 = new LinkedHashMap<>();
        a3.put("audio", aud.resolve("line_00.wav").toString());
        a3.put("out", dir.resolve("o.mp4").toString());
        check("T31 lipsync.shot: 缺 video → FAIL",
                prodline.plugins.LipsyncPlugin.shot(a3).status().equals(Capability.ActionResult.FAIL), null);

        // ⑥ shot 命令构造：参数必须原样透传给既有脚本（不跑推理，只验命令）
        Map<String, Object> a4 = new LinkedHashMap<>();
        a4.put("python", "py");
        a4.put("pluginsDir", dir.resolve("plugins").toString());
        a4.put("video", dir.resolve("s01.mp4").toString());
        a4.put("audio", aud.resolve("line_00.wav").toString());
        a4.put("out", dir.resolve("o.mp4").toString());
        a4.put("model", "1.5");
        a4.put("steps", 32);
        a4.put("guidanceScale", 1.0);
        a4.put("deepcache", false);
        a4.put("padAudio", false);
        a4.put("trimToVideo", false);
        a4.put("leadSec", 0.30);
        a4.put("seed", 99);
        List<String> c4 = prodline.plugins.LipsyncPlugin.shotCommand(a4);
        String joined = String.join(" ", c4);
        boolean cmdOk = joined.contains("--model 1.5") && joined.contains("--steps 32")
                && joined.contains("--guidance-scale 1.000") && joined.contains("--seed 99")
                && joined.contains("--no-deepcache") && joined.contains("--no-pad-audio")
                && joined.contains("--no-trim-to-video") && joined.contains("--lead-sec 0.300")
                && !joined.contains("--fps-out");
        check("T31 lipsync.shot: 参数原样透传（model/steps/gs/seed/开关/lead）", cmdOk, joined);

        // ⑦ batch 缺清单必须 FAIL；命令构造带 --list
        Map<String, Object> a5 = new LinkedHashMap<>();
        a5.put("python", "py");
        a5.put("pluginsDir", dir.resolve("plugins").toString());
        check("T31 lipsync.batch: 缺 list → FAIL",
                prodline.plugins.LipsyncPlugin.batch(a5).status().equals(Capability.ActionResult.FAIL), null);
        a5.put("list", dir.resolve("list.json").toString());
        a5.put("guidanceScale", 1.5);
        List<String> c5 = prodline.plugins.LipsyncPlugin.batchCommand(a5);
        check("T31 lipsync.batch: 命令带 --list 与 --guidance-scale",
                String.join(" ", c5).contains("--list") && String.join(" ", c5).contains("--guidance-scale 1.500"),
                String.join(" ", c5));
    }

    // ── T32 画质链路（upscale）：空放大/闪烁检测 + 超分 + 后处理串链 ──────────
    private static void t32_upscaleQualityChain() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t32");
        String ffmpeg = systemFfmpeg();
        if (!requireFfmpeg("T32 画质链路")) return;
        // 造两个小视频当 raw / delivered（只验参数与命令，不跑超分推理）
        Path raw = dir.resolve("raw.mp4");
        Path delivered = dir.resolve("delivered.mp4");
        java.util.List<String> mk = java.util.List.of(ffmpeg, "-y", "-f", "lavfi", "-i",
                "color=c=gray:s=320x240:d=1:r=24", "-c:v", "libx264", "-preset", "ultrafast", raw.toString());
        prodline.util.Proc.run(mk, null, null, 120);
        Files.copy(raw, delivered, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        String plugins = dir.resolve("plugins").toString();

        // ① 缺对照片必须 FAIL（空放大检测本质是两版比对，少了就判不了）
        Map<String, Object> a1 = new LinkedHashMap<>();
        a1.put("python", "py");
        a1.put("pluginsDir", plugins);
        a1.put("raw", raw.toString());
        check("T32 upscale.srCheck: 缺 delivered → FAIL",
                prodline.plugins.UpscalePlugin.srCheck(a1).status().equals(Capability.ActionResult.FAIL), null);

        // ② srCheck 命令构造：规格与阈值必须原样透传（规格是项目侧数据，系统不硬编码）
        a1.put("delivered", delivered.toString());
        a1.put("specW", 1080);
        a1.put("specH", 1920);
        a1.put("specFpsMin", 25.0);
        a1.put("specKbpsMin", 5500.0);
        a1.put("maxPsnr", 30.0);
        a1.put("baseline", "auto");
        String c1 = String.join(" ", prodline.plugins.UpscalePlugin.srCheckCommand(a1));
        check("T32 upscale.srCheck: 规格/阈值原样透传",
                c1.contains("--spec-w 1080") && c1.contains("--spec-h 1920")
                        && c1.contains("--spec-fps-min 25.000") && c1.contains("--spec-kbps-min 5500.000")
                        && c1.contains("--max-psnr 30.000") && c1.contains("--baseline auto")
                        && c1.contains("--raw") && c1.contains("--delivered"), c1);

        // ③ flicker 缺 video → FAIL；命令带 --video / --ref
        Map<String, Object> a2 = new LinkedHashMap<>();
        a2.put("python", "py");
        a2.put("pluginsDir", plugins);
        check("T32 upscale.flicker: 缺 video → FAIL",
                prodline.plugins.UpscalePlugin.flicker(a2).status().equals(Capability.ActionResult.FAIL), null);
        a2.put("video", delivered.toString());
        a2.put("ref", raw.toString());
        a2.put("maxFrames", 120);
        String c2 = String.join(" ", prodline.plugins.UpscalePlugin.flickerCommand(a2));
        check("T32 upscale.flicker: 命令带 --video/--ref/--max-frames",
                c2.contains("--video") && c2.contains("--ref") && c2.contains("--max-frames 120"), c2);

        // ④ 超分缺 in → FAIL（fail-closed：不静默退回插值放大）
        Map<String, Object> a3 = new LinkedHashMap<>();
        a3.put("python", "py");
        a3.put("pluginsDir", plugins);
        a3.put("out", dir.resolve("sr.mp4").toString());
        check("T32 upscale.run: 缺 in → FAIL（fail-closed，不静默插值）",
                prodline.plugins.UpscalePlugin.run(a3).status().equals(Capability.ActionResult.FAIL), null);

        // ⑤ postprocess 缺 rawDir → FAIL；命令带段清单与后缀
        Map<String, Object> a4 = new LinkedHashMap<>();
        a4.put("python", "py");
        a4.put("pluginsDir", plugins);
        a4.put("rawDir", dir.resolve("nodir").toString());
        check("T32 upscale.postprocess: rawDir 不存在 → FAIL",
                prodline.plugins.UpscalePlugin.postprocess(a4).status().equals(Capability.ActionResult.FAIL), null);
        a4.put("rawDir", dir.toString());
        a4.put("segments", java.util.List.of("s01", "s02"));
        a4.put("fps", 30.0);
        a4.put("skipErase", true);
        String c4 = String.join(" ", prodline.plugins.UpscalePlugin.postprocessCommand(a4));
        check("T32 upscale.postprocess: 命令带 --raw-dir/--segments/--fps/--skip-erase",
                c4.contains("--raw-dir") && c4.contains("--segments s01 s02")
                        && c4.contains("--fps 30.000") && c4.contains("--skip-erase"), c4);
    }

    // ── T21 cnToInt 千位扩展（V1 复检 GLM：>199 章解析失败→漏报） ────────────
    private static void t21_resumeRebuild() throws Exception {
        boolean cn = prodline.plugins.TomatoPlugin.cnToInt("二百三十") == 230
                && prodline.plugins.TomatoPlugin.cnToInt("九百九十九") == 999
                && prodline.plugins.TomatoPlugin.cnToInt("二百零三") == 203;
        check("T21 cnToInt 千位(230/999/203)", cn, null);
    }

    // ── T7/T8/T9 工作流引擎 ─────────────────────────────────────────────────
    private static WorkflowEngine makeEngine(List<WorkflowEngine.StageDef> stages,
                                             Map<String, Capability.Action> actions,
                                             Ledger ledger, List<String> skip) {
        EventBus bus = new EventBus();
        return new WorkflowEngine(stages, actions, bus, ledger, "t-run", skip);
    }

    private static WorkflowEngine.StageDef stage(String id, String action, List<String> waits, boolean optional) {
        return new WorkflowEngine.StageDef(id, action, Map.of(), waits, List.of(), optional);
    }

    private static void t07_engineEventDriven() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t7");
        Ledger led = new Ledger(dir.resolve("ledger.jsonl"));
        Path m1 = dir.resolve("marker1"), m2 = dir.resolve("marker2");
        Map<String, Capability.Action> actions = Map.of(
                "t.touch1", a -> { Files.writeString(m1, "1"); return Capability.ActionResult.pass(); },
                "t.touch2", a -> { Files.writeString(m2, "2"); return Capability.ActionResult.pass(); });
        List<WorkflowEngine.StageDef> stages = List.of(
                stage("s1", "t.touch1", List.of(), false),
                stage("s2", "t.touch2", List.of("stage.s1.done"), false));
        WorkflowEngine eng = makeEngine(stages, actions, led, List.of());
        eng.start();
        String outcome = eng.await(15);
        boolean ok = "DONE".equals(outcome)
                && Files.exists(m1) && Files.exists(m2)
                && "PASS".equals(led.statusByStage("t-run").get("s1"))
                && "PASS".equals(eng.state().get("s2"));
        eng.close();
        check("T7 引擎: 事件通知驱动(stage.s1.done 触发 s2), 顺序正确", ok, "outcome=" + outcome);
    }

    private static void t08_engineFailClosed() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t8");
        Ledger led = new Ledger(dir.resolve("ledger.jsonl"));
        Map<String, Capability.Action> actions = Map.of(
                "t.ok", a -> Capability.ActionResult.pass(),
                "t.boom", a -> Capability.ActionResult.fail(Map.of("why", "测试失败")));
        List<WorkflowEngine.StageDef> stages = List.of(
                stage("s1", "t.ok", List.of(), false),
                stage("s2", "t.boom", List.of("stage.s1.done"), false),
                stage("s3", "t.ok", List.of("stage.s2.done"), false));
        WorkflowEngine eng = makeEngine(stages, actions, led, List.of());
        eng.start();
        String outcome = eng.await(15);
        var st = eng.state();
        var anomalies = led.anomalies(0);
        boolean ok = "FAILED".equals(outcome)
                && "FAIL".equals(st.get("s2"))
                && "SKIP".equals(st.get("s3"))   // 被阻断的 stage 必须留痕，"什么都没有"≠"一切正常"
                && anomalies.isEmpty();          // FAIL 是台账合法结论（证据链完整），交付判定走状态表
        eng.close();
        check("T8 引擎: 非可选失败→立即FAILED+后续留痕SKIP(fail-closed)", ok, "outcome=" + outcome + " state=" + st + " anomalies=" + anomalies);
    }

    private static void t09_engineOptionalAndResume() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t9");
        Ledger led = new Ledger(dir.resolve("ledger.jsonl"));
        Map<String, Capability.Action> actions = Map.of(
                "t.ok", a -> Capability.ActionResult.pass(),
                "t.boom", a -> Capability.ActionResult.fail(Map.of("why", "测试失败")),
                "t.touch2", a -> Capability.ActionResult.pass());
        // ① optional 失败 → 降级 SKIP 继续 → DONE
        List<WorkflowEngine.StageDef> stages = List.of(
                stage("s1", "t.boom", List.of(), true),
                stage("s2", "t.ok", List.of("stage.s1.done"), false));
        WorkflowEngine eng = makeEngine(stages, actions, led, List.of());
        eng.start();
        String outcome = eng.await(15);
        boolean optOk = "DONE".equals(outcome) && "SKIP".equals(eng.state().get("s1"));
        eng.close();
        // ② 断点续跑：skip s1 → s1 记 assumed-pass，s2 直接开跑
        Ledger led2 = new Ledger(Files.createTempDirectory("prodline-t9b").resolve("ledger.jsonl"));
        List<WorkflowEngine.StageDef> stages2 = List.of(
                stage("s1", "t.boom", List.of(), false),
                stage("s2", "t.touch2", List.of("stage.s1.done"), false));
        WorkflowEngine eng2 = makeEngine(stages2, actions, led2, List.of("s1"));
        eng2.start();
        String outcome2 = eng2.await(15);
        boolean resumeOk = "DONE".equals(outcome2)
                && "SKIP".equals(led2.statusByStage("t-run").get("s1"));
        eng2.close();
        check("T9 引擎: optional失败降级继续 + 断点续跑(--skip)", optOk && resumeOk, "o1=" + outcome + " o2=" + outcome2);
    }

    // ── T10/T11 门禁 ────────────────────────────────────────────────────────
    private static void t10_gateAudioSegments() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t10");
        Path audio = dir.resolve("audio");
        Files.createDirectories(audio);
        for (int i = 1; i <= 12; i++) Files.writeString(audio.resolve(String.format("nar%02d.mp3", i)), "x");
        // 旧残留：不匹配音段 pattern、mtime 一天前（模拟 9 月旧剧残留——本次事故来源）
        Path old = audio.resolve("dlg13.mp3");
        Files.writeString(old, "old");
        old.toFile().setLastModified(System.currentTimeMillis() - 86_400_000L);

        Map<String, Object> okArgs = Map.of(
                "audioDir", audio.toString(),
                "segments", List.of(Map.of("prefix", "nar", "suffix", ".mp3")),
                "expectedCount", 12L, "freshMinutes", 720L);
        var r1 = GatesPlugin.audioSegments(okArgs);
        boolean ok = Capability.ActionResult.PASS.equals(r1.status())
                && String.valueOf(r1.data().get("warn")).contains("dlg13");

        Files.delete(audio.resolve("nar05.mp3"));
        var r2 = GatesPlugin.audioSegments(okArgs);
        boolean countFail = Capability.ActionResult.FAIL.equals(r2.status());
        Files.writeString(audio.resolve("nar05.mp3"), "x");
        audio.resolve("nar05.mp3").toFile().setLastModified(System.currentTimeMillis() - 86_400_000L);
        var r3 = GatesPlugin.audioSegments(okArgs);
        boolean staleFail = Capability.ActionResult.FAIL.equals(r3.status());
        check("T10 G2音段门禁: 数量不符FAIL/旧产物FAIL/旧残留可见(warn)", ok && countFail && staleFail,
                "r1=" + r1.status() + r1.data() + " r2=" + r2.status() + " r3=" + r3.status());
    }

    /** T12 环境哨兵：捕获组正则若再出现"静默 no-match"（2026-10-03 凌晨暂态故障），这里当场变红。 */
    private static void t12_regexEnvironmentSentinel() {
        // 注意语义：matches() 要求全串匹配，前缀正则必须补 .*；前缀提取一律用 find()。
        // （2026-10-04 修正：旧哨兵用 matches() 配 "^(\d+)_" 永远 false，是代码写错不是 JDK 问题，
        //   曾误导排查方向到"换 JDK"。现两种语义各测一次，任一异常才判环境故障。）
        Matcher mf = Pattern.compile("^(\\d+)_").matcher("12_ab");
        boolean findOk = mf.find() && mf.group(1).equals("12");
        Matcher mm = Pattern.compile("^(\\d+)_.*").matcher("12_ab");
        boolean matchesOk = mm.matches() && mm.group(1).equals("12");
        boolean ok = findOk && matchesOk;
        check("T12 环境哨兵: 正则 find/matches 均正常", ok,
                "JDK 正则引擎异常（find=" + findOk + " matches=" + matchesOk + "）——环境问题非代码问题；"
                + "处置见 win-env-pitfalls / 换干净 JDK 对照");
    }

    private static void t11_gateFinalPureLogic() {
        boolean tol = !GatesPlugin.withinTolerance(97.0, 110.0, 0.5)
                && GatesPlugin.withinTolerance(97.0, 97.3, 0.5);
        boolean norm = GatesPlugin.normalize("江爷，您刚说啥？").equals("江爷您刚说啥");
        Map<String, Object> sb = Json.parseObj("""
                {"shots":[
                  {"id":1,"dialogue":[{"who":"a","text":"江爷，您刚说啥？"}]},
                  {"id":2,"dialogue":[{"who":"b","text":"……忘了。"}]},
                  {"id":3}
                ]}
                """);
        List<String> miss1 = GatesPlugin.missingDialogues(sb, "杂音…… 江爷您刚说啥 …… 忘了 …… 杂音");
        List<String> miss2 = GatesPlugin.missingDialogues(sb, "只有半句 江爷您刚说啥");
        boolean cov = miss1.isEmpty() && miss2.size() == 1 && miss2.get(0).contains("忘了");
        check("T11 G3纯逻辑: 时长容差/归一化/台词覆盖比对", tol && norm && cov, "miss2=" + miss2);
    }

    // ── T33 质检门禁（旧 qc-gate）：缺范围/缺入参 FAIL + 阈值与设备原样透传 ────
    private static void t33_qcGate() {
        Map<String, Object> a0 = new LinkedHashMap<>();
        a0.put("python", "py");
        a0.put("pluginsDir", "nosuchdir");
        boolean r1 = prodline.plugins.QcGatePlugin.run(a0).status().equals(Capability.ActionResult.FAIL);
        a0.put("all", true);
        String c0 = String.join(" ", prodline.plugins.QcGatePlugin.runCommand(a0));
        boolean c0ok = c0.contains("qc_gate.py") && c0.contains("--all");

        Map<String, Object> a1 = new LinkedHashMap<>();
        a1.put("python", "py");
        a1.put("pluginsDir", "nosuchdir");
        boolean r2 = prodline.plugins.QcGatePlugin.identity(a1).status().equals(Capability.ActionResult.FAIL);
        a1.put("shots", "1-1,1-2");
        a1.put("char", "role_a");
        a1.put("passT", 0.62);
        a1.put("impostorT", 0.4);
        a1.put("intraT", 0.88);
        String c1 = String.join(" ", prodline.plugins.QcGatePlugin.identityCommand(a1));
        boolean c1ok = c1.contains("--shots 1-1,1-2") && c1.contains("--char role_a")
                && c1.contains("--pass-t 0.620") && c1.contains("--impostor-t 0.400")
                && c1.contains("--intra-t 0.880");

        // 口型门默认 CPU：质检不该抢出片的 GPU
        Map<String, Object> a2 = new LinkedHashMap<>();
        a2.put("python", "py");
        a2.put("pluginsDir", "nosuchdir");
        boolean r3 = prodline.plugins.QcGatePlugin.lipsync(a2).status().equals(Capability.ActionResult.FAIL);
        a2.put("shots", "1-1");
        a2.put("vshift", 12);
        String c2 = String.join(" ", prodline.plugins.QcGatePlugin.lipsyncCommand(a2));
        boolean c2ok = c2.contains("--device cpu") && c2.contains("--vshift 12");

        Map<String, Object> a3 = new LinkedHashMap<>();
        a3.put("python", "py");
        a3.put("pluginsDir", "nosuchdir");
        boolean r4 = prodline.plugins.QcGatePlugin.appearance(a3).status().equals(Capability.ActionResult.FAIL);

        // ── 正对照（2026-10-04 补）：入参齐备时必须"过校验、进到真正要跑脚本"那一步 ──
        // 为什么必须有：上面四个 FAIL 若被测 run() 恒返回 FAIL，每一条都成立 ⇒ 空洞。
        // 判据取"失败原因换了"——校验层放行后，失败来自"脚本不存在/子进程退出码非 0"，
        // 由 ScriptBridge 在数据里带 script 字段佐证（Fake 不了：ScriptBridge.run 只在
        // 通过 pluginsDir 目录校验后才写这个字段）。
        Map<String, Object> p0 = new LinkedHashMap<>();
        p0.put("python", "py");
        p0.put("pluginsDir", dir2().toString());
        p0.put("all", true);
        var pos0 = prodline.plugins.QcGatePlugin.run(p0);
        boolean pos0ok = "qc_gate.py".equals(pos0.data().get("script"));
        Map<String, Object> p2 = new LinkedHashMap<>();
        p2.put("python", "py");
        p2.put("pluginsDir", dir2().toString());
        p2.put("shots", "1-1");
        var pos2 = prodline.plugins.QcGatePlugin.lipsync(p2);
        boolean pos2ok = "gate_lipsync.py".equals(pos2.data().get("script"));
        check("T33 质检门禁: 各门缺范围/入参 FAIL；阈值与设备原样透传（口型门默认 CPU 不抢 GPU）；"
                        + "入参齐备→PASS 校验层（正对照：run/lipsync 进到脚本层）",
                r1 && c0ok && r2 && c1ok && r3 && c2ok && r4 && pos0ok && pos2ok,
                c1 + " | " + c2 + " | 正对照 script=" + pos0.data().get("script") + ","
                        + pos2.data().get("script"));
    }

    /** 供"正对照"用的空能力目录（存在即可；脚本不存在 ⇒ 走到脚本层后 FAIL，正是我们要的判据）。 */
    private static Path dir2() {
        try { return Files.createTempDirectory("prodline-scriptdir"); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    // ── T34 擦字与水印：detect 必挂开关；去水印无输入范围不许跑 ────────────────
    private static void t34_eraseAndWatermark() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t34");
        Path video = dir.resolve("v.mp4");
        Files.writeString(video, "x");
        Map<String, Object> a1 = new LinkedHashMap<>();
        a1.put("python", "py");
        a1.put("pluginsDir", "nosuchdir");
        boolean r1 = prodline.plugins.EraseTextPlugin.run(a1).status().equals(Capability.ActionResult.FAIL);
        a1.put("video", video.toString());
        a1.put("frames", "28-54");
        a1.put("pad", 12);
        String c1 = String.join(" ", prodline.plugins.EraseTextPlugin.command(a1));
        boolean c1ok = c1.contains("--video") && c1.contains("--frames 28-54") && c1.contains("--pad 12")
                && !c1.contains("--detect-only");
        Map<String, Object> a2 = new LinkedHashMap<>(a1);
        a2.put("detectOnly", true);
        boolean c2ok = String.join(" ", prodline.plugins.EraseTextPlugin.command(a2)).contains("--detect-only");

        Map<String, Object> a3 = new LinkedHashMap<>();
        a3.put("python", "py");
        a3.put("pluginsDir", "nosuchdir");
        boolean r2 = prodline.plugins.WatermarkPlugin.remove(a3).status().equals(Capability.ActionResult.FAIL);
        a3.put("image", java.util.List.of("a.png", "b.png"));
        a3.put("keep", true);
        a3.put("dryRun", true);
        String c3 = String.join(" ", prodline.plugins.WatermarkPlugin.removeCommand(a3));
        boolean c3ok = c3.contains("--image a.png") && c3.contains("--image b.png")
                && c3.contains("--keep") && c3.contains("--dry-run");
        // 正对照：入参齐备时必须过校验层进到脚本层（data 里带 script 字段）
        Map<String, Object> p1 = new LinkedHashMap<>();
        p1.put("python", "py");
        p1.put("pluginsDir", dir2().toString());
        p1.put("video", video.toString());
        var pos1 = prodline.plugins.EraseTextPlugin.run(p1);
        boolean pos1ok = "erase_text.py".equals(pos1.data().get("script"));
        check("T34 擦字/水印: 缺入参 FAIL；detect 必挂 --detect-only；去水印无输入范围 FAIL；"
                        + "入参齐备→进脚本层（正对照）",
                r1 && c1ok && c2ok && r2 && c3ok && pos1ok, c1 + " | " + c3 + " | 正对照=" + pos1.data());
    }

    // ── T35 参考图 / 漫剧形态扩展 ───────────────────────────────────────────
    private static void t35_refsAndDramaExt() {
        Map<String, Object> a1 = new LinkedHashMap<>();
        a1.put("python", "py");
        a1.put("pluginsDir", "nosuchdir");
        boolean r1 = prodline.plugins.DramaExtPlugin.parallax(a1).status().equals(Capability.ActionResult.FAIL);
        a1.put("layers", "layers.json");
        a1.put("out", "o.mp4");
        a1.put("dur", 5.0);
        a1.put("move", "pan_left");
        a1.put("fps", 25);
        a1.put("threads", 8);
        String c1 = String.join(" ", prodline.plugins.DramaExtPlugin.parallaxCommand(a1));
        boolean c1ok = c1.contains("--layers layers.json") && c1.contains("--out o.mp4")
                && c1.contains("--dur 5.000") && c1.contains("--move pan_left")
                && c1.contains("--fps 25") && c1.contains("--threads 8");

        // 无脸豁免是"先声明、后改判"两步：缺任一步都不许放行
        Map<String, Object> a2 = new LinkedHashMap<>();
        a2.put("python", "py");
        a2.put("pluginsDir", "nosuchdir");
        boolean r2 = prodline.plugins.DramaExtPlugin.faceless(a2).status().equals(Capability.ActionResult.FAIL);
        a2.put("ep", "1");
        boolean r3 = prodline.plugins.DramaExtPlugin.faceless(a2).status().equals(Capability.ActionResult.FAIL);

        Map<String, Object> a3 = new LinkedHashMap<>();
        a3.put("python", "py");
        a3.put("pluginsDir", "nosuchdir");
        boolean r4 = prodline.plugins.DramaExtPlugin.textShield(a3).status().equals(Capability.ActionResult.FAIL);
        Map<String, Object> a4 = new LinkedHashMap<>();
        a4.put("python", "py");
        a4.put("pluginsDir", "nosuchdir");
        boolean r5 = prodline.plugins.DramaExtPlugin.motionScan(a4).status().equals(Capability.ActionResult.FAIL);
        // 正对照：入参齐备时必须过校验层进到脚本层（缺一个都进不去 ⇒ 上面那些 FAIL 不是恒真）
        Map<String, Object> p1 = new LinkedHashMap<>();
        p1.put("python", "py");
        p1.put("pluginsDir", dir2().toString());
        p1.put("layers", "layers.json");
        p1.put("out", "o.mp4");
        p1.put("dryRun", true);          // 素材不存在也能过校验（dry-run 语义）
        var pos1 = prodline.plugins.DramaExtPlugin.parallax(p1);
        Map<String, Object> p2 = new LinkedHashMap<>();
        p2.put("python", "py");
        p2.put("pluginsDir", dir2().toString());
        p2.put("ep", "1");
        p2.put("declare", true);
        var pos2 = prodline.plugins.DramaExtPlugin.faceless(p2);
        boolean posOk = "parallax.py".equals(pos1.data().get("script"))
                && "faceless_rule.py".equals(pos2.data().get("script"));
        check("T35 漫剧扩展: 视差缺 layers/out FAIL + 参数透传；无脸豁免两步缺一 FAIL；文字保护/运动量缺入参 FAIL；"
                        + "入参齐备→进脚本层（正对照）",
                r1 && c1ok && r2 && r3 && r4 && r5 && posOk,
                c1 + " | 正对照=" + pos1.data().get("script") + "," + pos2.data().get("script"));
    }

    // ── T36 装机与托管运维：动词不串台（同一脚本靠互斥开关区分，最易写错）─────────
    private static void t36_bootstrapAndInfraOps() {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("python", "py");
        a.put("pluginsDir", "nosuchdir");
        a.put("verbose", true);
        String p = String.join(" ", prodline.plugins.BootstrapPlugin.command(a, "--probe"));
        String pl = String.join(" ", prodline.plugins.BootstrapPlugin.command(a, "--plan"));
        String v = String.join(" ", prodline.plugins.BootstrapPlugin.command(a, "--verify"));
        String co = String.join(" ", prodline.plugins.BootstrapPlugin.command(a, "--collect"));
        boolean bootOk = p.contains("--probe") && !p.contains("--plan") && !p.contains("--verify") && !p.contains("--collect")
                && pl.contains("--plan") && !pl.contains("--probe")
                && v.contains("--verify") && !v.contains("--probe")
                && co.contains("--collect") && !co.contains("--probe")
                && v.contains("--verbose");
        String st = String.join(" ", prodline.plugins.InfraOpsPlugin.command(a, "--status"));
        String en = String.join(" ", prodline.plugins.InfraOpsPlugin.command(a, "--ensure"));
        String dr = String.join(" ", prodline.plugins.InfraOpsPlugin.command(a, "--dry-run"));
        boolean infraOk = st.contains("--status") && !st.contains("--ensure") && !st.contains("--dry-run")
                && en.contains("--ensure") && !en.contains("--status")
                && dr.contains("--dry-run") && !dr.contains("--ensure");
        check("T36 装机/运维: 装机动词与运维动词各自只挂自己的开关（不串台）", bootOk && infraOk, p + " | " + st);
    }

    // ── T37 队列守护与全流程编排 ────────────────────────────────────────────
    private static void t37_queueAndFlowRun() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t37");
        Map<String, Object> a1 = new LinkedHashMap<>();
        a1.put("python", "py");
        a1.put("pluginsDir", "nosuchdir");
        boolean r1 = prodline.plugins.QueueRunnerPlugin.run(a1).status().equals(Capability.ActionResult.FAIL);
        a1.put("queue", dir.resolve("nope.json").toString());
        boolean r2 = prodline.plugins.QueueRunnerPlugin.run(a1).status().equals(Capability.ActionResult.FAIL);
        Path q = dir.resolve("q.json");
        Files.writeString(q, "[]");
        a1.put("queue", q.toString());
        a1.put("script", "s.md");
        a1.put("styleHint", "kw");
        a1.put("noQc", true);
        String c1 = String.join(" ", prodline.plugins.QueueRunnerPlugin.runCommand(a1));
        boolean c1ok = c1.contains("--queue") && c1.contains("--script s.md")
                && c1.contains("--style-hint kw") && c1.contains("--no-qc");

        Map<String, Object> a2 = new LinkedHashMap<>();
        a2.put("python", "py");
        a2.put("pluginsDir", "nosuchdir");
        a2.put("manifest", "wf.json");
        a2.put("from", "3");
        a2.put("only", "5");
        a2.put("dryRun", true);
        String c2 = String.join(" ", prodline.plugins.FlowRunPlugin.command(a2));
        boolean c2ok = c2.contains("--manifest wf.json") && c2.contains("--from 3")
                && c2.contains("--only 5") && c2.contains("--dry-run");
        // 正对照：队列 JSON 存在且合法时，必须过校验层进到脚本层
        Map<String, Object> p1 = new LinkedHashMap<>(a1);
        p1.put("pluginsDir", dir2().toString());   // 覆盖 "nosuchdir"，否则在 pluginsDir 校验处就 FAIL
        p1.put("script", "s.md");
        var pos1 = prodline.plugins.QueueRunnerPlugin.run(p1);
        boolean pos1ok = "run_queue.py".equals(pos1.data().get("script"));
        check("T37 队列守护/全流程编排: 队列 JSON 缺失或不存在 FAIL；断点续跑与演练参数透传；"
                        + "队列在位于→进脚本层（正对照）",
                r1 && r2 && c1ok && c2ok && pos1ok, c1 + " | " + c2 + " | 正对照=" + pos1.data().get("script"));
    }

    // ── T38 配音补齐（定角 / 音轨守卫 / 种子守卫 / 配乐 / 模型拉取）─────────────
    private static void t38_voiceExtras() {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("python", "py");   // 故意不给 pluginsDir：应 FAIL 且不起子进程
        boolean cast = prodline.plugins.VoicePlugin.cast(a).status().equals(Capability.ActionResult.FAIL);
        boolean audit = prodline.plugins.VoicePlugin.audit(a).status().equals(Capability.ActionResult.FAIL);
        boolean guard = prodline.plugins.VoicePlugin.seedGuard(a).status().equals(Capability.ActionResult.FAIL);
        boolean bgm = prodline.plugins.VoicePlugin.bgm(a).status().equals(Capability.ActionResult.FAIL);
        boolean models = prodline.plugins.VoicePlugin.ttsModels(a).status().equals(Capability.ActionResult.FAIL);
        // 正对照（本轮补）：入参齐备（有 pluginsDir）时，五个动作都必须过校验层进到脚本层。
        // 没有这条，上面五个 FAIL 在"run() 恒返回 FAIL"时也全部成立 ⇒ 空洞断言。
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("python", "py");
        p.put("pluginsDir", dir2().toString());
        boolean posCast = "cast_roles.py".equals(prodline.plugins.VoicePlugin.cast(p).data().get("script"));
        boolean posAudit = "audio_guard.py".equals(prodline.plugins.VoicePlugin.audit(p).data().get("script"));
        boolean posGuard = "seed_voice_guard.py".equals(prodline.plugins.VoicePlugin.seedGuard(p).data().get("script"));
        boolean posBgm = "fetch_bgm.py".equals(prodline.plugins.VoicePlugin.bgm(p).data().get("script"));
        boolean posModels = "fetch_tts_models.py".equals(prodline.plugins.VoicePlugin.ttsModels(p).data().get("script"));
        check("T38 配音补齐(定角/音轨守卫/种子守卫/配乐/模型): 缺能力目录一律 FAIL（不静默跳过）；"
                        + "齐备→进脚本层（正对照 5/5）",
                cast && audit && guard && bgm && models
                        && posCast && posAudit && posGuard && posBgm && posModels,
                "正对照=" + posCast + posAudit + posGuard + posBgm + posModels);
    }

    // ── T39 七阶段门禁补齐：缺必填 FAIL + 参数透传（含 nargs=2 的双值开关）──────
    private static void t39_stageGatesCoverage() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t39");
        Path script = dir.resolve("script.md");
        Files.writeString(script, "x");
        Map<String, Object> a1 = new LinkedHashMap<>();
        a1.put("python", "py");
        a1.put("pluginsDir", "nosuchdir");
        boolean r1 = prodline.plugins.GatesPlugin.gateByName("film", a1)
                .status().equals(Capability.ActionResult.FAIL);   // 缺 film
        a1.put("film", dir.resolve("none.mp4").toString());
        boolean r2 = prodline.plugins.GatesPlugin.gateByName("film", a1)
                .status().equals(Capability.ActionResult.FAIL);   // film 不存在
        boolean r3 = prodline.plugins.GatesPlugin.gateByName("delivery", new LinkedHashMap<>(Map.of(
                "python", "py", "pluginsDir", "nosuchdir")))
                .status().equals(Capability.ActionResult.FAIL);   // 缺 pack 与 ep

        Map<String, Object> a2 = new LinkedHashMap<>();
        a2.put("python", "py");
        a2.put("pluginsDir", "nosuchdir");
        a2.put("ep", 2);
        a2.put("shots", java.util.List.of("1-1", "1-2"));
        a2.put("out", "sheet.png");
        a2.put("cols", 3);
        String c2 = String.join(" ", prodline.plugins.GatesPlugin.gateCommandByName("styleSheet", a2));
        boolean c2ok = c2.contains("--ep 2") && c2.contains("--shots 1-1") && c2.contains("--shots 1-2")
                && c2.contains("--out sheet.png") && c2.contains("--cols 3") && c2.contains("--at 0.500");

        // --confirm 是「一个开关跟两个值」，不能拆成两个 --confirm
        Map<String, Object> a3 = new LinkedHashMap<>();
        a3.put("python", "py");
        a3.put("pluginsDir", "nosuchdir");
        a3.put("confirm", java.util.List.of("1-1", "ink"));
        String c3 = String.join(" ", prodline.plugins.GatesPlugin.gateCommandByName("style", a3));
        boolean c3ok = c3.contains("--confirm 1-1 ink");
        // 正对照：film 真存在时，必填校验必须放行而进到脚本层（否则上面 r1/r2 恒真无意义）
        Path realFilm = dir.resolve("real.mp4");
        Files.writeString(realFilm, "x");
        Map<String, Object> p1 = new LinkedHashMap<>();
        p1.put("python", "py");
        p1.put("pluginsDir", dir2().toString());
        p1.put("film", realFilm.toString());
        var pos1 = prodline.plugins.GatesPlugin.gateByName("film", p1);
        boolean pos1ok = "gate_film.py".equals(pos1.data().get("script"));
        check("T39 七阶段门禁: 缺必填 FAIL（含文件不存在）；画风基线参数透传；--confirm 双值不拆；"
                        + "必填齐备→进脚本层（正对照）",
                r1 && r2 && r3 && c2ok && c3ok && pos1ok,
                c2 + " | " + c3 + " | 正对照=" + pos1.data().get("script"));
    }

    // ── T40 交付与合规标识（AI 标识是硬要求，缺输入不许静默跳过）────────────────
    private static void t40_deliverCompliance() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t40");
        Path film = dir.resolve("film.mp4");
        Files.writeString(film, "x");
        Map<String, Object> a1 = new LinkedHashMap<>();
        a1.put("python", "py");
        a1.put("pluginsDir", "nosuchdir");
        boolean r1 = prodline.plugins.DeliverPlugin.pack(a1).status().equals(Capability.ActionResult.FAIL);
        a1.put("film", film.toString());
        boolean r2 = prodline.plugins.DeliverPlugin.pack(a1).status().equals(Capability.ActionResult.FAIL); // 缺 ep
        Map<String, Object> a2 = new LinkedHashMap<>();
        a2.put("python", "py");
        a2.put("pluginsDir", "nosuchdir");
        boolean r3 = prodline.plugins.DeliverPlugin.aiLabel(a2).status().equals(Capability.ActionResult.FAIL);
        a2.put("in", film.toString());
        a2.put("out", dir.resolve("o.mp4").toString());
        a2.put("headSec", 4.0);
        a2.put("noCorner", true);
        String c2 = String.join(" ", prodline.plugins.DeliverPlugin.labelCommand(a2));
        boolean c2ok = c2.contains("--in") && c2.contains("--out") && c2.contains("--head-sec 4.000")
                && c2.contains("--no-corner");
        // 正对照：film 与 ep 齐备时，校验层必须放行（进到脚本层才有 script 字段）
        Map<String, Object> p1 = new LinkedHashMap<>();
        p1.put("python", "py");
        p1.put("pluginsDir", dir2().toString());
        p1.put("film", film.toString());
        p1.put("ep", "1");
        var pos1 = prodline.plugins.DeliverPlugin.pack(p1);
        Map<String, Object> p2 = new LinkedHashMap<>();
        p2.put("python", "py");
        p2.put("pluginsDir", dir2().toString());
        p2.put("in", film.toString());
        p2.put("out", dir.resolve("o2.mp4").toString());
        var pos2 = prodline.plugins.DeliverPlugin.aiLabel(p2);
        boolean posOk = "deliver.py".equals(pos1.data().get("script"))
                && "ai_label.py".equals(pos2.data().get("script"));
        check("T40 交付与合规: 打包缺成片/集号 FAIL；AI 标识缺输入 FAIL + 参数透传；"
                        + "输入齐备→进脚本层（正对照）",
                r1 && r2 && r3 && c2ok && posOk,
                c2 + " | 正对照=" + pos1.data().get("script") + "," + pos2.data().get("script"));
    }

    // ── T41 搬迁覆盖总闸：旧协议全部命令必须已在新协议注册（防漏注册）─────────────
    private static void t41_migrationCoverage() {
        EventBus bus = new EventBus();
        try {
            CapabilityContext ctx = new CapabilityContext(io.cordis4j.core.Contexts.create(), bus,
                    Map.of(), Path.of("."));
            List<Capability> caps = List.<Capability>of(
                    new prodline.plugins.ExecPlugin(),
                    new prodline.plugins.QcGatePlugin(), new prodline.plugins.EraseTextPlugin(),
                    new prodline.plugins.WatermarkPlugin(), new prodline.plugins.RefsPlugin(),
                    new prodline.plugins.DramaExtPlugin(), new prodline.plugins.BootstrapPlugin(),
                    new prodline.plugins.InfraOpsPlugin(), new prodline.plugins.QueueRunnerPlugin(),
                    new prodline.plugins.FlowRunPlugin(), new prodline.plugins.DeliverPlugin(),
                    new prodline.plugins.VoicePlugin(), new prodline.plugins.GatesPlugin(),
                    new prodline.plugins.EditPlugin(), new prodline.plugins.StandardFlowPlugin());
            CapabilityLoader.install(caps, ctx);
            java.util.Set<String> acts = ctx.actions().keySet();
            List<String> need = List.of(
                    "qc.run", "qc.identity", "qc.beast", "qc.appearance", "qc.lipsync",
                    "erase.run", "erase.detect", "wm.check", "wm.remove",
                    "refs.build", "refs.probe",
                    "drama.gpuMem", "drama.motionScan", "drama.faceless", "drama.textShield",
                    "drama.styleState", "drama.parallax",
                    "bootstrap.probe", "bootstrap.plan", "bootstrap.verify", "bootstrap.collect",
                    "infra.status", "infra.ensure", "infra.dryRun",
                    "queue.run", "queue.whenIdle", "flowrun.run",
                    "deliver.pack", "deliver.aiLabel",
                    "voice.cast", "voice.audit", "voice.seedGuard", "voice.bgm", "voice.ttsModels",
                    "gates.aiFlavor", "gates.delivery", "gates.editing", "gates.film", "gates.originality",
                    "gates.prompt", "gates.refset", "gates.scene", "gates.seam", "gates.style",
                    "gates.text", "gates.styleSheet",
                    "edit.manifest", "flow.ready", "flow.log");
            List<String> miss = new ArrayList<>();
            for (String n : need) if (!acts.contains(n)) miss.add(n);
            check("T41 搬迁覆盖: 旧协议命令已在新协议注册（" + need.size() + " 个 action 全在表内）",
                    miss.isEmpty(), miss.isEmpty() ? null : "缺失=" + miss);
        } catch (Exception e) {
            check("T41 搬迁覆盖", false, prodline.util.Proc.stack(e));
        } finally {
            bus.close();
        }
    }

    // ── 共用前置与工具 ─────────────────────────────────────────────────────

    /**
     * cwd 前置断言（2026-10-04 立）。起因：在**盘符根目录**下用绝对 classpath 跑 selftest 时，
     * {@code Files.walk(Path.of("src"))} 抛 NoSuchFileException，被 runAll 的唯一 catch 兜住 ⇒
     * T21–T41 全部没跑，输出只有"22 通过, 2 失败"，**没有任何"本次只跑了 22 条"的信号**，
     * 而崩溃前那 22 个 ✓ 与正常次长得一模一样。
     * <p>现在：以 cwd 相对路径为真相源的哨兵（T19/T20/T30/T42/T43/T44）在入口**先断言目录存在且可读**，
     * 不存在就记 FAIL（而不是抛异常中断、也不是 isDirectory 不满足就静默 continue）。
     */
    private static void cwdPreconditions() {
        for (String d : new String[]{"src", "flows", "knowledge/tomato", "profiles"}) {
            Path p = Path.of(d);
            boolean ok = Files.isDirectory(p) && Files.isReadable(p);
            check("T00 前置：cwd 相对路径可读 " + d + "/（cwd=" + Path.of("").toAbsolutePath() + "）", ok,
                    ok ? null : "不存在或不可读 —— 自检必须以仓库根为 cwd 运行，否则后续哨兵会静默少跑");
        }
    }

    /** 字符串 MD5（稳定、跨进程可比；用于源码表哈希/action 清单哈希/构建戳）。 */
    private static String md5Of(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder h = new StringBuilder();
            for (byte b : d) h.append(String.format("%02x", b));
            return h.toString();
        } catch (Exception e) {
            return "md5-unavailable-" + s.length();
        }
    }

    private static void requireFile(String rel, String what) {
        Path p = Path.of(rel);
        boolean ok = Files.isRegularFile(p) && Files.isReadable(p);
        check(what + " 在位且可读（" + rel + "）", ok, ok ? null : "缺失：" + p.toAbsolutePath());
    }

    /** 配置外置哨兵共用的扫描：返回命中描述列表（空=干净）。 */
    private static List<String> scanForbidden(Path dir, List<String> bad, String label) {
        List<String> hits = new ArrayList<>();
        if (!Files.isDirectory(dir)) { hits.add(label + " 目录不存在: " + dir.toAbsolutePath()); return hits; }
        try (Stream<Path> w = Files.walk(dir)) {
            w.filter(Files::isRegularFile).forEach(f -> {
                try {
                    String t = Files.readString(f, StandardCharsets.UTF_8);
                    for (String b : bad) {
                        if (t.contains(b)) { hits.add(label + " " + f + " 含[" + b + "]"); return; }
                    }
                } catch (Exception ignore) { }
            });
        } catch (Exception e) {
            hits.add(label + " 扫描失败: " + e);
        }
        return hits;
    }

    // ── ffmpeg 就位实测（子进程唯一的允许项）──────────────────────────────
    /** ffmpeg 路径由 build 脚本以 -Dprodline.ffmpeg 注入（src/ 内零盘符：T20 洁净哨兵）。 */
    private static String ffmpegPath() {
        return System.getProperty("prodline.ffmpeg", "ffmpeg");
    }

    /**
     * ffmpeg 是否真的可用。**必须实测**，不能靠文件系统断言：
     * 旧哨兵是 {@code !Files.isRegularFile(Path.of(ffmpeg)) && !"ffmpeg".equals(ffmpeg)} ——
     * {@code Path.of("ffmpeg")} 是**相对 cwd 的路径**，不是 PATH 查找。仓库根只要恰好有个叫 ffmpeg
     * 的文件，哨兵就放行，后面 T27–T32 会真起 ffmpeg 子进程。
     * <p>现在改为 {@code Proc.run([ffmpeg, "-version"]).code() == 0} 才算就位（也顺带覆盖
     * "ffmpeg 在 PATH 里"这唯一正确的缺省语义）。结果缓存，只探一次。
     */
    private static Boolean ffmpegOk = null;

    private static boolean ffmpegAvailable() {
        if (ffmpegOk == null) {
            try {
                ffmpegOk = prodline.util.Proc.run(List.of(ffmpegPath(), "-version"), null, null, 20).code() == 0;
            } catch (Exception e) {
                ffmpegOk = false;
            }
        }
        return ffmpegOk;
    }

    /** 各 ffmpeg 用例的统一入口：不就位 → 记 FAIL 并返回 false（调用方直接 return，不静默跳过）。 */
    private static boolean requireFfmpeg(String what) {
        if (ffmpegAvailable()) return true;
        check(what + ": ffmpeg 就位（实测 " + ffmpegPath() + " -version 退出 0）", false,
                "实测不可用：" + ffmpegPath() + "（-Dprodline.ffmpeg 未指向可执行文件，且 PATH 里也没有）");
        return false;
    }

    /** ffmpeg 路径由 build 脚本以 -Dprodline.ffmpeg 注入（src/ 内零盘符：T20 洁净哨兵）。 */
    private static String systemFfmpeg() {
        return ffmpegPath();
    }

    // ── T42 构建新鲜度（封"假绿①：旧 class 跑过自检"的重演）────────────────
    /**
     * 2026-10-04 实撞事故：build.cmd 因 LF 换行导致 javac 根本没执行，结尾自检拿**旧 class** 跑过、
     * 退出码仍是 0，连骗三次（靠 javap 才发现新方法不在 class 里）。
     * <p>本哨兵四条判据：
     * <ol>
     *   <li>构建戳在位（时间 + 源码表哈希 + 已知 action 清单哈希）；</li>
     *   <li>每个 {@code src/**}{@code .java} 与它的 {@code .class} **逐对比 mtime**（class 必须 ≥ 自己的源码）；
     *       —— 不拿"戳时间"当基准：戳由自检写出，跑自检那刻 class 早编好了，用戳时间会把新鲜构建误判成旧 class；</li>
     *   <li>源码表哈希与戳一致（增/删/改名文件也会让哈希变，哪怕 mtime 侥幸没变）；</li>
     *   <li><b>抽查一条"只有最新源码才有"的字符串能在 class 字节里搜到</b>（这次抓出旧 class 就靠这招）；
     *       并且"改了源码没重编"时第 2 条必然红 —— 这就是"若你什么都没做，这条还成立吗？"的答案：不成立。</li>
     * </ol>
     * 戳由**自检自身**生成/更新（build.cmd/build.sh 不在本次写域，不能改它们）。
     * 缺失/越界/抽查搜不到 → FAIL 并打印"你跑的是旧 class，先重建"。
     */
    private static void t42_buildFreshness() throws Exception {
        String rebuild = "你跑的可能是旧 class：先重建（build.cmd / build.sh），确认 javac 退出码为 0。";
        // ① 源码树定位（cwd 优先，其次 classpath 根的上级）
        Path srcRoot = null;
        for (Path c : new Path[]{Path.of("src"), codeRoot().resolve("src"), codeRoot().getParent() == null
                ? null : codeRoot().getParent().resolve("src")}) {
            if (c != null && Files.isDirectory(c)) { srcRoot = c.toAbsolutePath().normalize(); break; }
        }
        if (srcRoot == null) {
            check("T42 构建新鲜度: 源码树可定位", false, "src/ 未找到，无法验证 class 是否新鲜。" + rebuild);
            return;
        }
        // ② 戳文件：<你的 out>/build.stamp.json
        Path stamp = codeRoot().resolve("build.stamp.json");
        long stampMs;
        String wantHash;
        try {
            if (Files.exists(stamp)) {
                Map<String, Object> m = Json.parseObj(Files.readString(stamp, StandardCharsets.UTF_8));
                stampMs = Json.longOr(m, "stampMs", 0L);
                wantHash = Json.strOr(m, "sourcesHash", "");
            } else {
                stampMs = 0L; wantHash = "";
            }
        } catch (Exception e) {
            stampMs = 0L; wantHash = "";
        }
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> w = Files.walk(srcRoot)) {
            w.filter(f -> f.toString().endsWith(".java")).sorted().forEach(sources::add);
        }
        String haveHash = listHash(sources);
        boolean stampOk = stampMs > 0 && haveHash.equals(wantHash);
        String stampMsg = stampOk ? null
                : "构建戳缺失/过期（" + stamp + "；stampMs=" + stampMs + " hash=" + haveHash + "≠" + wantHash + "）。";
        // ③ 新鲜度判定：**逐源文件比 mtime**（class 必须 ≥ 它自己的源码）。
        //    为什么不是"class ≥ 构建戳时间"：戳是自检自己写的，跑自检那一刻 class 早就编好了，
        //    拿"戳时间"当基准会把一份完全新鲜的构建误判成旧 class（本次实测踩到，40 个 class 全报旧）。
        //    只要每次改名/改内容都让源码比 class 新，下一次运行就必然红 —— 这才是"旧 class"的真判据。
        List<String> stale = new ArrayList<>();
        try {
            for (Path s : sources) {
                Path cls = classFor(s, srcRoot);
                if (cls == null) { stale.add("缺 class: " + srcRoot.relativize(s)); continue; }
                if (Files.getLastModifiedTime(cls).toMillis() < Files.getLastModifiedTime(s).toMillis()) {
                    stale.add("class 比源码旧: " + srcRoot.relativize(s) + " → " + classRootRel(cls));
                }
            }
        } catch (Exception e) {
            stale.add("mtime 检查异常: " + e);
        }
        // ④ 抽查字符串：本类的 MARK 常量只可能存在于"本次编译出来"的 SelfTest.class 里。
        //    直接在 classpath 根下递归找同名 class，避免自己拼路径拼歪（相对/绝对混用会抛 Path 类型错）。
        boolean markFound = false;
        Path selfCls = findClass(codeRoot(), "SelfTest.class");
        try {
            if (selfCls == null) throw new java.io.FileNotFoundException("classpath 根下找不到 SelfTest.class");
            byte[] b = Files.readAllBytes(selfCls);
            markFound = new String(b, StandardCharsets.ISO_8859_1).contains(BUILD_MARK);
        } catch (Exception e) {
            stale.add("抽查字符串读 class 失败: " + e);
        }
        boolean fresh = stampOk && stale.isEmpty() && markFound;
        if (!stampOk && stale.isEmpty() && markFound && canWrite(codeRoot())) {
            // 没有戳（或戳过期）但"逐对 mtime 无越界 + 抽查字符串命中" ⇒ class 与源码一致 → 生成/更新戳。
            // （build.cmd/build.sh 不在本次写域内，故戳由自检自身维护；第一次跑出一条 ✓，
            //   从第二次起按 mtime 判定，这时"改了源码没重编"才会真正变红。）
            try {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("_note", "由 prodline selftest 维护：构建戳缺失/源码表变化时自动更新。"
                        + "为什么不是 build 脚本写：build.cmd/build.sh 不在自检的写域内。");
                m.put("stampMs", System.currentTimeMillis());
                m.put("sourcesHash", haveHash);
                m.put("sources", sources.size());
                m.put("knownActionsHash", knownActionsHash());
                Files.writeString(stamp, Json.write(m) + "\n", StandardCharsets.UTF_8);
                check("T42 构建新鲜度: 首次生成构建戳（" + stamp + "），此后按 mtime + 抽查字符串判定", true, null);
                return;
            } catch (Exception e) {
                stale.add("写戳失败: " + e);
            }
        }
        check("T42 构建新鲜度: 戳在位（源码表哈希一致）且 每个 class 都不比自己的源码旧 且 抽查字符串命中", fresh,
                fresh ? null : stampMsg + " 越界=" + stale + " 抽查命中=" + markFound + "。" + rebuild);
    }

    /**
     * 抽查字符串：**每次改本文件都必须改这个值**（它是"最新源码已进 class"的证据）。
     * 判定方式：把 SelfTest.class 的字节按 ISO-8859-1 解成字符串后做 contains——
     * class 常量池里的 Modified-UTF8 对 ASCII 与本串一致，故可直接搜到。
     */
    private static final String BUILD_MARK = "fresh-mark-20261004-fix-batch-1";

    private static Path codeRoot() {
        try {
            Path code = Path.of(SelfTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isDirectory(code) ? code : code.getParent();
        } catch (Exception e) {
            return Path.of("out");
        }
    }

    /** class 相对 classpath 根的显示名（只用于打印，失败也不影响判定）。 */
    private static String classRootRel(Path cls) {
        try {
            return codeRoot().toAbsolutePath().normalize().relativize(cls.toAbsolutePath().normalize()).toString();
        } catch (Exception e) {
            return cls.toString();
        }
    }

    private static boolean canWrite(Path dir) {
        try { return Files.isWritable(dir); } catch (Exception e) { return false; }
    }

    // ── T43 编排死链哨兵（封 flow 里"等一个永远不会发生的事件"）──────────────
    /**
     * 2026-10-04 实锤：{@code drama-episode.v1} 的 audio 阶段 {@code waits:["gate.g1.recorded"]}，
     * 而全仓**没有任何 stage 声明过 emits**（实测 4 条流 emits=0）⇒ 该事件永远没人发，audio 永不唤醒，
     * 挂到 await 超时；而超时**不抛异常、不改 outcome**（WorkflowEngine.await 只打印"卡在哪"），
     * 最终成片缺混音却全程不见红灯。lint 的 R1–R6 查不出这种"事件没人发"的死链——本哨兵专治它。
     * <p>判据：对每条流、每个 stage 的每个 waits 元素——
     * <ul>
     *   <li>以 {@code stage.} 开头 ⇒ 拆掉 {@code .done}/{@code .failed} 后缀后，被等的 stage 必须存在；</li>
     *   <li>否则 ⇒ 必须有**某条 stage 在 emits 里声明过它**（自定义事件）。</li>
     * </ul>
     * 另断言每条流的 {@code required ⊆ stages}。
     */
    @SuppressWarnings("unchecked")
    private static void t43_flowDeadLinkSentinel() {
        Path dir = prodline.workflow.StandardFlows.dir();
        var flows = prodline.workflow.StandardFlows.all(dir);
        if (flows.isEmpty()) {
            check("T43 编排死链: flows/ 可被发现", false, "标准流目录为空或不可读: " + dir.toAbsolutePath());
            return;
        }
        List<String> issues = new ArrayList<>();
        int nWaits = 0;
        for (var t : flows) {
            Set<String> ids = new LinkedHashSet<>();
            Set<String> emitted = new LinkedHashSet<>();
            for (Object o : t.stages()) {
                Map<String, Object> m = (Map<String, Object>) o;
                ids.add(Json.str(m, "id"));
                for (Object e : Json.arrOr(m, "emits")) emitted.add(String.valueOf(e));
            }
            for (String r : t.required()) {
                if (!ids.contains(r)) issues.add(t.name() + ": R1 缺必经阶段 " + r);
            }
            for (Object o : t.stages()) {
                Map<String, Object> m = (Map<String, Object>) o;
                String sid = Json.str(m, "id");
                for (Object w0 : Json.arrOr(m, "waits")) {
                    String w = String.valueOf(w0);
                    nWaits++;
                    if (w.startsWith("stage.")) {
                        String ref = w.substring("stage.".length());
                        for (String suf : new String[]{".done", ".failed"}) {
                            if (ref.endsWith(suf)) { ref = ref.substring(0, ref.length() - suf.length()); break; }
                        }
                        if (!ids.contains(ref)) {
                            issues.add(t.name() + "/" + sid + ": waits 引用了不存在的 stage → " + w);
                        }
                    } else if (!emitted.contains(w)) {
                        issues.add(t.name() + "/" + sid + ": 等的事件没有任何 stage 声明 emits → " + w);
                    }
                }
            }
        }
        check("T43 编排死链: " + flows.size() + " 条流 / " + nWaits + " 个 waits 全部可被唤醒（stage 存在 或 有人 emits）",
                issues.isEmpty(), issues.isEmpty() ? null : String.join("; ", issues));
    }

    // ── T44 每条标准流都必须过完整 lint + resolve（action 集合从真实注册表装配）──
    /**
     * 起因：lint 的 R6（未注册 action）过去只在运行时由 {@code flow.lint} 阶段补验，
     * 静态无人查——一条流写了拼错的 action 也能长期躺在资产里。本哨兵把所有模板都跑一遍：
     * <ul>
     *   <li>{@code lint(tpl, null, 真实注册 action 集合, Set.of())} 必须 PASS（含 R6）；</li>
     *   <li>{@code resolve(tpl, 全键填值)} 必须 PASS（@paths 绑定键能扫全、齐备即通过）；</li>
     *   <li>顺带机械检查：flows 的 {@code @paths.*} 键名不得含中文/非 ASCII
     *       （封"项目内容（具体角色名）进系统侧资产"那类问题——T20 黑名单只有 5 个固定项目名、
     *       T30 只查方言词，角色名能合法躺在系统资产里而哨兵全绿）。</li>
     * </ul>
     * action 集合**从 Main.capabilities 实地装配取**，不手抄。
     */
    @SuppressWarnings("unchecked")
    private static void t44_standardFlowLintAll() {
        Path dir = prodline.workflow.StandardFlows.dir();
        var flows = prodline.workflow.StandardFlows.all(dir);
        if (flows.isEmpty()) {
            check("T44 全流 lint: flows/ 可被发现", false, "标准流目录为空或不可读: " + dir.toAbsolutePath());
            return;
        }
        Set<String> known = new LinkedHashSet<>();
        List<Capability> caps;
        try {
            // 走 Main 的**唯一真相源** capability 清单。它是包级可见（Main.capabilities），
            // 自检在另一个包 ⇒ 用反射取；取不到就**不装懂**（下方断言会红），绝不手抄一份假的注册表。
            java.lang.reflect.Method m = Class.forName("prodline.Main")
                    .getDeclaredMethod("capabilities", prodline.workflow.Ledger.class);
            m.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<Capability> got = (List<Capability>) m.invoke(null, new Ledger(Path.of("_t44_noio")));
            caps = got;
        } catch (Throwable t) {
            check("T44 全流 lint: 能取到 Main 的真实 action 清单（反射）", false, String.valueOf(t));
            return;
        }
        check("T44 全流 lint: 能取到 Main 的真实 action 清单（反射，共 " + caps.size() + " 个能力）",
                !caps.isEmpty(), caps.isEmpty() ? "capabilities() 返回空" : null);
        EventBus bus = new EventBus();
        try {
            CapabilityContext ctx = new CapabilityContext(io.cordis4j.core.Contexts.create(), bus,
                    Map.of(), Path.of("."));
            CapabilityLoader.install(caps, ctx);
            known.addAll(ctx.actions().keySet());
        } catch (Exception e) {
            check("T44 全流 lint: 真实 action 注册表可装配", false, prodline.util.Proc.stack(e));
            bus.close();
            return;
        } finally {
            bus.close();
        }
        List<String> issues = new ArrayList<>();
        for (var t : flows) {
            var lr = prodline.workflow.StandardFlows.lint(t, null, known, Set.of());
            if (!Capability.ActionResult.PASS.equals(lr.status())) {
                issues.add(t.name() + "/" + t.version() + " lint=" + lr.status() + " " + lr.data().get("issues"));
            }
            List<String> keys = prodline.workflow.StandardFlows.referencedPathKeys(t.stages());
            Map<String, Object> full = new LinkedHashMap<>();
            for (String k : keys) full.put(k, "v");
            var rr = prodline.workflow.StandardFlows.resolve(t, full);
            if (!Capability.ActionResult.PASS.equals(rr.status())) {
                issues.add(t.name() + "/" + t.version() + " resolve=" + rr.status() + " " + rr.data().get("missingPaths"));
            }
        }
        check("T44 全流 lint: " + flows.size() + " 条模板过 R1–R6（action 集合取自 " + known.size() + " 个真实注册项）"
                + " 且 resolve 全键 PASS", issues.isEmpty(), issues.isEmpty() ? null : String.join("; ", issues));

        // 备注不算引用：说明字段里的 `@paths.x` 会被收集器当真引用。**只要它在同一 stage 的 args 里已经绑定了**
        // 就无害（同一份绑定，不新增要求）；而"只出现在备注里、args 里没有"的占位符会让每个 profile 凭空多要
        // 一个绑定键（2026-10-04 实测：voice 流的 _note 写 "@paths.lipsyncMergedDir" ⇒ 该流必需键 +1）。
        // 后者必须转义成 `@@paths.x`（一条 @ 是转义标记）。本判据把这种"备注凭空加键"当场变红。
        List<String> noteOnly = new ArrayList<>();
        List<String> docFields = List.of("_note", "_note_lipsync", "_deprecated", "title");
        java.util.regex.Pattern bare = Pattern.compile("(?<!@)@paths\\.[A-Za-z0-9_]*");
        for (var t : flows) {
            for (Object o : t.stages()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> st = (Map<String, Object>) o;
                Set<String> bound = new LinkedHashSet<>(prodline.workflow.StandardFlows.referencedPathKeys(
                        List.of(st.get("args") == null ? Map.of() : st.get("args"))));
                for (String f : docFields) {
                    Object v = st.get(f);
                    if (v == null) continue;
                    var m = bare.matcher(String.valueOf(v));
                    while (m.find()) {
                        String key = m.group().substring("@paths.".length());
                        if (bound.contains(key)) continue;      // 同一 stage 的 args 已绑定 ⇒ 不新增要求
                        noteOnly.add(t.name() + "/" + st.get("id") + " 的 " + f + " 里有裸占位符 " + m.group()
                                + "（args 里没绑 ⇒ 每个 profile 都会凭空多要这个键；要写就转义成 @@）");
                    }
                }
            }
            String head;
            try { head = Files.readString(t.file(), StandardCharsets.UTF_8); }
            catch (Exception e) { noteOnly.add(t.name() + ": 读文件失败 " + e); continue; }
            Set<String> flowBound = new LinkedHashSet<>(prodline.workflow.StandardFlows.referencedPathKeys(t.stages()));
            for (String f : docFields) {
                int at = head.indexOf('"' + f + '"');
                if (at < 0) continue;
                int end = head.indexOf('\n', at);
                String seg = head.substring(at, end < 0 ? head.length() : end);
                var m = bare.matcher(seg);
                while (m.find()) {
                    String key = m.group().substring("@paths.".length());
                    if (flowBound.contains(key)) continue;
                    noteOnly.add(t.name() + " 的 " + f + " 里有裸占位符 " + m.group()
                            + "（全流没绑 ⇒ 凭空多要一个键；要写就转义成 @@）");
                }
            }
        }
        check("T44 flows 的说明字段不得引入绑定要求（备注里的占位符必须转义 @@）",
                noteOnly.isEmpty(), noteOnly.isEmpty() ? null : String.join("; ", noteOnly));

        List<String> badKeys = new ArrayList<>();
        for (var t : flows) {
            for (String k : prodline.workflow.StandardFlows.referencedPathKeys(t.stages())) {
                if (!k.matches("[A-Za-z0-9_]+")) badKeys.add(t.name() + ": @paths." + k);
            }
        }
        // 键名规则本身只吃 ASCII（WorkflowEngine.isKeyChar 白名单），故"@paths.角色A"会**静默截断**成
        // "@paths." 之后就被当成分隔符 —— 光看收集到的键名是抓不到项目内容的。
        // 所以再机械扫一遍：`@paths.` 之后**紧跟**的字符若为非 ASCII，就是"项目内容（角色名）进了系统资产"。
        for (var t : flows) {
            String s;
            try { s = Files.readString(t.file(), StandardCharsets.UTF_8); }
            catch (Exception e) { badKeys.add(t.name() + ": 读文件失败 " + e); continue; }
            int i = 0;
            while ((i = s.indexOf("@paths.", i)) >= 0) {
                int j = i + "@paths.".length();
                if (j < s.length() && s.charAt(j) > 127) {
                    badKeys.add(t.name() + ": @paths. 后紧跟非 ASCII 字符 '" + s.charAt(j) + "'（项目内容不得进系统资产）");
                    break;
                }
                i = j;
            }
        }
        check("T44 flows 的 @paths 键名/邻接字符不得含中文或非 ASCII（封项目内容进系统资产）",
                badKeys.isEmpty(), badKeys.isEmpty() ? null : String.join("; ", badKeys));
    }

    // ── T47 voice.synthRigid 参数透传规格（新增能力，白盒钉死接线）────────────
    // 不跑真实合成（需 GSV 服务 + ffmpeg 实测 + 能力仓库脚本，留待 capability 仓单测）；
    // 这里只钉死：① action 已注册；② 缺 pluginsDir 必 FAIL（fail-closed，不白跑）；
    // ③ 全输入齐时 ScriptBridge 把全部 CLI 旗标正确透传（cmd 组装不受执行成败影响）。
    private static void t47_synthRigidWiring() throws Exception {
        Path dir = Files.createTempDirectory("prodline-t47");
        Path lines = dir.resolve("lines.json");
        Files.writeString(lines, "[{\"who\":\"a\",\"text\":\"x\",\"shot\":1}]");
        Path shots = dir.resolve("shots.json");
        Files.writeString(shots, "[{\"shot_id\":1,\"start\":0.0,\"end\":5.0}]");
        Path vmap = dir.resolve("voice_map.json");
        Files.writeString(vmap, "{\"a\":{\"ref_audio\":\"r.wav\",\"prompt_text\":\"p\"}}");
        // ③ 用真参考音（预检 ref 文件必须存在才放行进刚性分支）
        Path ref = dir.resolve("ref.wav");
        Files.write(ref, prodline.plugins.VoicePlugin.silentWav(2.0, 16000));
        Path vmapValid = dir.resolve("voice_map_valid.json");
        Files.writeString(vmapValid, "{\"a\":{\"ref_audio\":" + Json.write(ref.toString())
                + ",\"prompt_text\":\"p\"}}");
        Path outDir = dir.resolve("_audio");
        Path tl = dir.resolve("timeline.json");

        var ctx = new CapabilityContext(null, new EventBus(), Map.of(), dir);
        new prodline.plugins.VoicePlugin().apply(ctx);
        Capability.Action a = ctx.actions().get("voice.synthRigid");
        check("T47 voice.synthRigid 已注册", a != null, a == null ? "voice.synthRigid 未在 VoicePlugin 注册" : null);
        if (a == null) return;

        // ① 缺 pluginsDir → FAIL（fail-closed：没能力脚本不白跑）
        var miss = a.run(Map.of("lines", lines.toString(), "shots", shots.toString(),
                "voiceMap", vmap.toString(), "outDir", outDir.toString(), "timelineOut", tl.toString()));
        check("T47 voice.synthRigid: 缺 pluginsDir → FAIL",
                Capability.ActionResult.FAIL.equals(miss.status())
                        && String.valueOf(miss.data().get("why")).contains("pluginsDir"),
                "status=" + miss.status() + " why=" + miss.data().get("why"));

        // ② 全输入齐 + 现有 pluginsDir → 即便脚本缺失/无 python，cmd 仍被正确组装（旗标透传钉死）
        Map<String, Object> args2 = new LinkedHashMap<>();
        args2.put("pluginsDir", dir.toString()); args2.put("python", "python");
        args2.put("apiUrl", "http://127.0.0.1:9/tts"); args2.put("ffmpeg", "ffmpeg");
        args2.put("lines", lines.toString()); args2.put("shots", shots.toString());
        args2.put("voiceMap", vmap.toString()); args2.put("outDir", outDir.toString());
        args2.put("timelineOut", tl.toString());
        args2.put("leadIn", 0.30); args2.put("intraGap", 0.20); args2.put("shotGap", 0.12);
        args2.put("maxLineSec", 4.85); args2.put("speedCap", 3.0); args2.put("speedHard", 3.5);
        args2.put("sampleSteps", 48); args2.put("prefix", "line_");
        args2.put("leadTol", 0.35); args2.put("overTol", 1.30); args2.put("timeoutSec", 30);
        var ran = a.run(args2);
        String cmd = String.valueOf(ran.data().get("cmd"));
        boolean wired = cmd.contains("synth_rigid.py")
                && cmd.contains("--lines") && cmd.contains("--shots") && cmd.contains("--voice-map")
                && cmd.contains("--out-dir") && cmd.contains("--timeline-out")
                && cmd.contains("--lead-in") && cmd.contains("--intra-gap") && cmd.contains("--shot-gap")
                && cmd.contains("--max-line-sec") && cmd.contains("--speed-cap") && cmd.contains("--speed-hard")
                && cmd.contains("--sample-steps") && cmd.contains("--prefix")
                && cmd.contains("--lead-tol") && cmd.contains("--over-tol")
                && cmd.contains("--api-url") && cmd.contains("--ffmpeg");
        check("T47 voice.synthRigid: 参数透传规格完整（cmd 含全部 CLI 旗标）", wired,
                cmd.length() > 500 ? cmd.substring(0, 500) : cmd);

        // ③ voice.synth 刚性分支：传了 shots 但缺 pluginsDir → 切到刚性路径并 FAIL（fail-closed，不白跑）
        Capability.Action synthA = ctx.actions().get("voice.synth");
        check("T47 voice.synth 已注册（刚性分支宿主）", synthA != null, synthA == null ? "voice.synth 未注册" : null);
        if (synthA != null) {
            var rb = synthA.run(Map.of("lines", lines.toString(), "voiceMap", vmapValid.toString(),
                    "outDir", outDir.toString(), "ffmpeg", "ffmpeg", "timelineOut", tl.toString(),
                    "shots", shots.toString()));
            check("T47 voice.synth: 传 shots 缺 pluginsDir → 刚性分支 FAIL（不白跑 GSV）",
                    Capability.ActionResult.FAIL.equals(rb.status())
                            && String.valueOf(rb.data().get("why")).contains("pluginsDir"),
                    "status=" + rb.status() + " why=" + rb.data().get("why"));
        }
    }

    private static Path classFor(Path java, Path srcRoot) {
        try {
            Path rel = srcRoot.toAbsolutePath().normalize().relativize(java.toAbsolutePath().normalize());
            String r = rel.toString().replace('\\', '/');
            if (r.endsWith(".java")) r = r.substring(0, r.length() - 5) + ".class";
            return findClass(codeRoot(), r);
        } catch (Exception e) {
            return null;
        }
    }

    /** 在 classpath 根下按相对路径找 class；精确路径不在就退化为"同名 class"（内部类 X$1.class 也算命中）。 */
    private static Path findClass(Path root, String rel) {
        Path direct = root.resolve(rel);
        if (Files.isRegularFile(direct)) return direct;
        Path parent = direct.getParent();
        String base = direct.getFileName() == null ? "" : direct.getFileName().toString();
        if (parent != null && Files.isDirectory(parent) && base.endsWith(".class")) {
            String stem = base.substring(0, base.length() - 6);
            try (Stream<Path> ls = Files.list(parent)) {
                var hit = ls.filter(p -> {
                    String n = p.getFileName().toString();
                    return n.equals(base) || (n.startsWith(stem + "$") && n.endsWith(".class"));
                }).findFirst();
                if (hit.isPresent()) return hit.get();
            } catch (Exception ignore) { }
        }
        // 退路：递归找同名 class（编译输出目录结构可能与源码目录不完全一致）
        try (Stream<Path> w = Files.walk(root)) {
            var hit = w.filter(p -> p.getFileName().toString().equals(base)).findFirst();
            if (hit.isPresent()) return hit.get();
        } catch (Exception ignore) { }
        return null;
    }

    private static String listHash(List<Path> files) {
        StringBuilder sb = new StringBuilder();
        for (Path f : files) sb.append(f.getFileName()).append('|').append(f.toAbsolutePath()).append('\n');
        return md5Of(sb.toString());
    }

    /** 已注册 action 清单的哈希：加/删能力却忘了重建时，这里也会不一致（第二次兜底）。 */
    private static String knownActionsHash() {
        try {
            java.lang.reflect.Method m = Class.forName("prodline.Main")
                    .getDeclaredMethod("capabilities", prodline.workflow.Ledger.class);
            m.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<Capability> caps = (List<Capability>) m.invoke(null, new Ledger(Path.of("_t42_noio")));
            EventBus bus = new EventBus();
            try {
                CapabilityContext ctx = new CapabilityContext(io.cordis4j.core.Contexts.create(), bus,
                        Map.of(), Path.of("."));
                CapabilityLoader.install(caps, ctx);
                List<String> acts = new ArrayList<>(ctx.actions().keySet());
                java.util.Collections.sort(acts);
                return md5Of(String.join("\n", acts));
            } finally {
                bus.close();
            }
        } catch (Throwable t) {
            return "actions-hash-failed:" + t;
        }
    }
}
