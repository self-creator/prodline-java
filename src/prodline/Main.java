package prodline;

import io.cordis4j.core.Contexts;
import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.kernel.CapabilityLoader;
import prodline.kernel.EventBus;
import prodline.plugins.ArchivePlugin;
import prodline.plugins.EditPlugin;
import prodline.plugins.ExecPlugin;
import prodline.plugins.GatesPlugin;
import prodline.plugins.LedgerPlugin;
import prodline.plugins.ScaffoldPlugin;
import prodline.plugins.TomatoPlugin;
import prodline.plugins.V41PipelinePlugin;
import prodline.selftest.SelfTest;
import prodline.util.Json;
import prodline.util.Proc;
import prodline.workflow.Ledger;
import prodline.workflow.WorkflowEngine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/** CLI 入口：list / doctor / run / verify / selftest。 */
public final class Main {

    public static void main(String[] args) {
        try {
            int rc = dispatch(args);
            System.exit(rc);
        } catch (Exception e) {
            System.err.println("[prodline] " + e);
            e.printStackTrace();
            System.exit(2);
        }
    }

    private static int dispatch(String[] a) throws Exception {
        if (a.length == 0) { help(); return 0; }
        return switch (a[0]) {
            case "list" -> list();
            case "selftest" -> SelfTest.runAll();
            case "doctor" -> doctor(argValue(a, "--profile"));
            case "run" -> runCmd(a);
            case "verify" -> verifyCmd(argValue(a, "--profile"), argValue(a, "--runDir"));
            case "board" -> boardCmd(argValue(a, "--profile"), argValue(a, "--runDir"));
            case "init" -> initCmd(a);
            default -> { help(); yield 0; }
        };
    }

    private static String argValue(String[] a, String flag) {
        for (int i = 0; i < a.length - 1; i++) if (flag.equals(a[i])) return a[i + 1];
        return null;
    }

    private static boolean hasFlag(String[] a, String flag) {
        for (String x : a) if (flag.equals(x)) return true;
        return false;
    }

    /** 装配：内核(cordis4j) + 能力插件清单。清单失败 = 整体不开工（fail-closed）。 */
    static CapabilityContext boot(Map<String, Object> profile, EventBus bus, Ledger ledger, Path runDir) {
        CapabilityContext ctx = new CapabilityContext(Contexts.create(), bus, profile, runDir);
        List<Capability> caps = List.of(
                new LedgerPlugin(ledger),
                new ExecPlugin(),
                new V41PipelinePlugin(),
                new GatesPlugin(),
                new EditPlugin(),
                new TomatoPlugin(),
                new ScaffoldPlugin(),
                new ArchivePlugin());
        var results = CapabilityLoader.install(caps, ctx);
        boolean bad = false;
        System.out.println("── 能力装配 ──────────────────────────");
        for (var r : results) {
            System.out.printf("  %-8s %-9s %s%n", r.name(), r.status(), r.note());
            if (!CapabilityLoader.InstallResult.INSTALLED.equals(r.status())) bad = true;
        }
        System.out.println("  actions: " + ctx.actions().keySet());
        if (bad) throw new IllegalStateException("能力装配存在失败/跳过，拒绝开工（fail-closed）");
        return ctx;
    }

    private static int list() {
        EventBus bus = new EventBus();
        try {
            Map<String, Object> emptyProfile = Map.of();
            Ledger tmp = new Ledger(Path.of(System.getProperty("java.io.tmpdir"), "prodline-list-ledger.jsonl"));
            CapabilityContext ctx = new CapabilityContext(Contexts.create(), bus, emptyProfile, Path.of("."));
            var results = CapabilityLoader.install(List.of(
                    new LedgerPlugin(tmp), new ExecPlugin(), new V41PipelinePlugin(),
                    new GatesPlugin(), new EditPlugin(), new TomatoPlugin(), new ScaffoldPlugin(), new ArchivePlugin()), ctx);
            System.out.println("已装配能力与 action：");
            for (var r : results) System.out.printf("  %-8s %-9s %s%n", r.name(), r.status(), r.note());
            System.out.println("  actions: " + ctx.actions().keySet());
            return 0;
        } finally {
            bus.close();
        }
    }

    private static int doctor(String profilePath) throws Exception {
        if (profilePath == null) { System.err.println("用法: doctor --profile <profile.json>"); return 2; }
        Map<String, Object> profile = Json.parseObj(Files.readString(Path.of(profilePath), StandardCharsets.UTF_8));
        int bad = 0;
        System.out.println("── doctor ────────────────────────────");
        Map<String, Object> paths = Json.obj(profile, "paths");
        for (var e : paths.entrySet()) {
            String v = String.valueOf(e.getValue());
            if (v.startsWith("http")) { // URL 不是文件路径
                System.out.printf("  %-14s %-5s %s%n", e.getKey(), "URL", v);
                continue;
            }
            Path p = Path.of(v);
            boolean ok = Files.exists(p);
            System.out.printf("  %-14s %-5s %s%n", e.getKey(), ok ? "OK" : "MISS", p);
            if (!ok) bad++;
        }
        String url = Json.strOr(paths, "comfyuiUrl", "http://127.0.0.1:8188");
        try {
            var hc = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3)).build();
            var resp = hc.send(java.net.http.HttpRequest.newBuilder(URI(url)).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            System.out.printf("  %-14s %-5s HTTP %d%n", "comfyui", resp.statusCode() == 200 ? "OK" : "BAD", resp.statusCode());
        } catch (Exception e) {
            System.out.printf("  %-14s %-5s %s%n", "comfyui", "DOWN", "服务未启动（gen/audio/final 会 FAIL）");
        }
        System.out.println("── 结论: " + (bad == 0 ? "路径配置完整" : "有 " + bad + " 项路径缺失"));
        return bad == 0 ? 0 : 1;
    }

    private static java.net.URI URI(String u) { return java.net.URI.create(u); }

    private static int runCmd(String[] a) throws Exception {
        String profilePath = argValue(a, "--profile");
        if (profilePath == null) { System.err.println("用法: run --profile <profile.json> [--fromStage id] [--only id] [--skip a,b] [--dry-run]"); return 2; }
        Map<String, Object> profile = Json.parseObj(Files.readString(Path.of(profilePath), StandardCharsets.UTF_8));
        List<String> skip = new ArrayList<>();
        String from = argValue(a, "--fromStage");
        String skipArg = argValue(a, "--skip");
        if (skipArg != null) for (String s : skipArg.split(",")) skip.add(s.trim());
        // --resume <runDir>：从台账重建已完成集合（只信 result），替代人工 --skip 记忆（V1 复检 DeepSeek 高危项）
        String resumeDir = argValue(a, "--resume");
        String resumeRunId = null;
        if (resumeDir != null) {
            Path rl = Path.of(resumeDir, "ledger.jsonl");
            if (!Files.exists(rl)) { System.err.println("--resume 台账不存在: " + rl); return 2; }
            resumeRunId = Path.of(resumeDir).getFileName().toString();
            Ledger rl2 = new Ledger(rl);
            int doneCnt = 0;
            List<String> rerunStages = new ArrayList<>();
            // V2 复检（三家一致）：只有 PASS 才算已完成——ERROR/SKIP(blocked)/FAIL 一律重跑
            for (var e : rl2.lastStatuses(resumeRunId).entrySet()) {
                if ("PASS".equals(e.getValue())) { skip.add(e.getKey()); doneCnt++; }
                else rerunStages.add(e.getKey() + "=" + e.getValue());
            }
            System.out.println("[resume] " + resumeDir + "：已完成 " + doneCnt + " 个 stage（仅 PASS；"
                    + "重跑: " + rerunStages + "）");
        }
        List<prodline.workflow.WorkflowEngine.StageDef> stages = WorkflowEngine.parseStages(profile);
        if (from != null) {
            boolean seen = false;
            for (var s : stages) {
                if (s.id().equals(from)) { seen = true; break; }
                skip.add(s.id());
            }
            if (!seen) { System.err.println("--fromStage 不存在: " + from); return 2; }
        }
        // --only <id>：只跑该阶段（其余以 SKIP 让路，waits 链不断——flow-run 取优移植）
        String only = argValue(a, "--only");
        if (only != null) {
            boolean seen = false;
            for (var s : stages) if (s.id().equals(only)) { seen = true; break; }
            if (!seen) { System.err.println("--only 指定的阶段不存在: " + only); return 2; }
            for (var s : stages) if (!s.id().equals(only)) skip.add(s.id());
        }
        // --dry-run：零副作用演练（flow-run 取优移植）——必须在建 runDir 之前做：
        // 不碰 runsDir、不建 runDir、不写台账，只验证动作已注册 + waits 引用存在，并打印计划。
        if (hasFlag(a, "--dry-run")) {
            EventBus dryBus = new EventBus();
            CapabilityContext dryCtx = boot(profile, dryBus, new Ledger(Path.of("_dryrun_noio")), Path.of("_dryrun_noio"));
            java.util.Set<String> ids = new java.util.LinkedHashSet<>();
            for (var s : stages) ids.add(s.id());
            List<String> errs = new ArrayList<>();
            for (var s : stages) {
                if (!dryCtx.actions().containsKey(s.action())) errs.add("动作未注册: " + s.id() + " → " + s.action());
                for (String w : s.waits()) {
                    if (!w.startsWith("stage.")) continue;  // 自定义事件无法静态验证（由动作运行时发出）
                    String ref = w.substring("stage.".length());
                    for (String suf : new String[]{".done", ".failed"})
                        if (ref.endsWith(suf)) { ref = ref.substring(0, ref.length() - suf.length()); break; }
                    if (!ids.contains(ref)) errs.add("waits 引用不存在的阶段: " + s.id() + " → " + w);
                }
            }
            if (!errs.isEmpty()) { for (String e : errs) System.err.println("[dry-run] " + e); return 4; }
            System.out.println("── dry-run 计划（" + stages.size() + " 阶段，零副作用） ──────");
            for (var s : stages) {
                String skipMark = skip.contains(s.id()) ? " [SKIP(--only/--fromStage/--resume)]" : "";
                System.out.printf("  %-10s %-22s waits=%s%s%n", s.id(), s.action(), s.waits(), skipMark);
            }
            System.out.println("dry-run 通过：拓扑/动作/waits 均有效。去掉 --dry-run 实跑。");
            return 0;
        }

        String runId = TimeStamp() + "-" + Integer.toHexString(ThreadLocalRandom.current().nextInt(0xFFFF));
        if (resumeRunId != null) runId = resumeRunId;  // resume 复用原 runId（台账连续，verify 聚合不断裂）
        Path runsRoot = Path.of(Json.strOr(profile, "runsDir", "runs"));
        Path runDir = Path.of(resumeDir != null ? resumeDir : runsRoot.resolve(runId).toString());
        Files.createDirectories(runDir);
        // run 级锁（V2 复检 GLM：双开并发追加会交错损坏 JSONL）——进程存活期间持有，结束释放
        java.nio.channels.FileLock runLock;
        java.nio.channels.FileChannel lockCh = java.nio.channels.FileChannel.open(
                runDir.resolve("run.lock"), java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE);
        runLock = lockCh.tryLock();
        if (runLock == null) { System.err.println("[lock] 该 runDir 已有进程在跑（run.lock 被持有）: " + runDir); return 3; }

        EventBus bus = new EventBus();
        WorkflowEngine eng = null;
        try {
            Ledger ledger = new Ledger(runDir.resolve("ledger.jsonl"));
            CapabilityContext ctx = boot(profile, bus, ledger, runDir);
            eng = new WorkflowEngine(stages, ctx.actions(), bus, ledger, runId, skip);
            long timeout = ctx.profileLongOr("timeoutSec", 14400) + 600;
            System.out.println("── 工作流启动 runId=" + runId + " runDir=" + runDir);
            eng.start();
            String outcome = eng.await(timeout);
            System.out.println("── 工作流结束: " + outcome);
            for (var e : eng.state().entrySet()) System.out.printf("  %-10s %s%n", e.getKey(), e.getValue());
            List<String> anomalies = ledger.anomalies(180);
            List<String> pending = ledger.pending(180);
            if (!pending.isEmpty()) System.out.println("  进行中(未超宽限): " + pending);
            if (!anomalies.isEmpty()) {
                System.out.println("  台账异常: " + anomalies);
                return 1;
            }
            return "DONE".equals(outcome) ? 0 : 1;
        } finally {
            if (eng != null) eng.close();
            bus.close();
        }
    }

    /** 一条命令接入新项目：标准目录树 + 守护三件套（62号约定 §四 的通用实现）。 */
    private static int initCmd(String[] a) {
        String root = argValue(a, "--projectRoot");
        String slug = argValue(a, "--slug");
        String repo = argValue(a, "--repo");
        if (root == null || slug == null) {
            System.err.println("用法: init --projectRoot <项目根> --slug <ascii名> --repo <守护启动器仓库目录>");
            return 2;
        }
        var r1 = prodline.plugins.ScaffoldPlugin.dirs(Map.of("projectRoot", root));
        System.out.println("── 目录树: " + r1.status());
        var r2 = prodline.plugins.ScaffoldPlugin.keeper(Map.of("projectRoot", root, "repo", repo, "slug", slug));
        System.out.println("── 守护三件套: " + r2.status());
        for (var e : r2.data().entrySet()) System.out.println("    " + e.getKey() + " = " + e.getValue());
        return Capability.ActionResult.PASS.equals(r1.status()) && Capability.ActionResult.PASS.equals(r2.status()) ? 0 : 1;
    }

    private static int boardCmd(String profilePath, String runDirStr) throws Exception {
        if (profilePath == null || runDirStr == null) {
            System.err.println("用法: board --profile <p.json> --runDir <runs/<runId>>");
            return 2;
        }
        Map<String, Object> profile = Json.parseObj(Files.readString(Path.of(profilePath), StandardCharsets.UTF_8));
        Path runDir = Path.of(runDirStr);
        Ledger ledger = new Ledger(runDir.resolve("ledger.jsonl"));
        String runId = runDir.getFileName().toString();
        Map<String, String> byStage = new java.util.LinkedHashMap<>();
        for (var st : WorkflowEngine.parseStages(profile)) byStage.put(st.id(), null);
        for (var row : ledger.read().rows()) {
            if (!"result".equals(String.valueOf(row.get("kind")))) continue;
            byStage.put(String.valueOf(row.get("stage")), String.valueOf(row.get("status")));
        }
        var dataByStage = prodline.workflow.Limitations.dataByStage(ledger, runId);
        List<String> lims = prodline.workflow.Limitations.of(profile, byStage, dataByStage);
        List<String> anomalies = ledger.anomalies(180);
        Path out = runDir.resolve("看板.html");
        prodline.workflow.Board.write(out, runId, byStage, dataByStage, lims, anomalies);
        System.out.println("看板已生成: " + out);
        return 0;
    }

    private static int verifyCmd(String profilePath, String runDirStr) throws Exception {
        if (profilePath == null || runDirStr == null) {
            System.err.println("用法: verify --profile <profile.json> --runDir <runs/<runId>>");
            return 2;
        }
        Map<String, Object> profile = Json.parseObj(Files.readString(Path.of(profilePath), StandardCharsets.UTF_8));
        Path runDir = Path.of(runDirStr);
        Ledger ledger = new Ledger(runDir.resolve("ledger.jsonl"));
        List<String> anomalies = ledger.anomalies(180);
        Map<String, String> byStage = new java.util.LinkedHashMap<>();
        // 逐 stage 取该 run 最新结论（可能多 run 混一个台账？不会：每 run 一个 runDir）
        for (var st : WorkflowEngine.parseStages(profile)) byStage.put(st.id(), null);
        for (var row : ledger.read().rows()) {
            if (!"result".equals(String.valueOf(row.get("kind")))) continue;
            byStage.put(String.valueOf(row.get("stage")), String.valueOf(row.get("status")));
        }
        System.out.println("── verify " + runDir);
        for (var e : byStage.entrySet()) System.out.printf("  %-10s %s%n", e.getKey(), e.getValue() == null ? "MISSING" : e.getValue());
        if (!anomalies.isEmpty()) { System.out.println("  台账异常: " + anomalies); return 1; }
        // V1 复检（三家一致）：SKIP（assumed-pass/blocked）≠ 验过——不计入可交付，进 limitations
        // V3 复检 GLM 残留面：optional stage 失败=SKIP，若一并判不可交付则 optional 语义自相矛盾
        //   → 豁免判据：SKIP 且该 stage 在 profile 里 optional=true 且 why 含"optional=true"
        Map<String, Object> wfP = Json.obj(profile, "workflow");
        java.util.Set<String> optionalStages = new java.util.HashSet<>();
        for (Object o2 : Json.arrOr(wfP, "stages")) {
            if (o2 instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("optional")))
                optionalStages.add(String.valueOf(m.get("id")));
        }
        Map<String, Map<String, Object>> dataByStage = prodline.workflow.Limitations.dataByStage(ledger, runDir.getFileName().toString());
        boolean allPass = byStage.entrySet().stream().allMatch(e -> {
            String st = e.getValue();
            if ("PASS".equals(st)) return true;
            if ("SKIP".equals(st) && optionalStages.contains(e.getKey())) {
                Map<String, Object> dd = dataByStage.getOrDefault(e.getKey(), Map.of());
                return String.valueOf(dd.getOrDefault("why", "")).contains("optional=true");
            }
            return false;
        });
        System.out.println("  结论: " + (allPass ? "全部通过（可交付）" : "存在未通过/缺失结论（不得交付）"));
        List<String> lims = prodline.workflow.Limitations.of(profile, byStage, dataByStage);
        List<String> fo = prodline.workflow.Limitations.failOverridden(ledger, runDir.getFileName().toString());
        // V3 复检 DeepSeek 高：曾FAIL重跑PASS 不能只列举——直接降级为不可交付（待人工确认）
        boolean overridden = !fo.isEmpty();
        if (overridden) {
            lims.add("曾有 stage FAIL 后被重跑覆盖为 PASS（需人工确认修复真实成立后才可交付）: " + fo);
            allPass = false;
        }
        System.out.println("  本次没证明什么:");
        if (lims.isEmpty()) System.out.println("    （无——所有可验项均已验）");
        else for (String l : lims) System.out.println("    - " + l);
        return allPass ? 0 : 1;
    }

    private static String TimeStamp() {
        return java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(java.time.ZonedDateTime.now());
    }

    private static void help() {
        System.out.println("""
                prodline-java —— 事件驱动产线工作流（能力插件化，包装现有产线，不动它）

                用法:
                  prodline list                                   查看已装配能力与 action
                  prodline selftest                               内置自检（零 GPU/零网络）
                  prodline doctor --profile <p.json>              项目配置体检
                  prodline run --profile <p.json> [--fromStage id|--only id|--skip a,b|--dry-run]
                                                                  跑一次工作流（会触发真实生产；--dry-run 零副作用演练）
                  prodline init --projectRoot <根> --slug <ascii名> --repo <守护启动器仓库>
                                                                  新项目一键接入（目录树+守护三件套）
                  prodline board --profile <p.json> --runDir <runs/<runId>>
                                                                  生成静态 HTML 看板（台账投影）
                                                                  交付前总闸：台账+门禁结论复核
                """);
    }
}
