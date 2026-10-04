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
import prodline.plugins.H3NativePlugin;
import prodline.plugins.LedgerPlugin;
import prodline.plugins.ScaffoldPlugin;
import prodline.plugins.StandardFlowPlugin;
import prodline.plugins.VoicePlugin;
import prodline.plugins.SubtitlePlugin;
import prodline.plugins.LipsyncPlugin;
import prodline.plugins.UpscalePlugin;
import prodline.plugins.TomatoPlugin;
import prodline.plugins.V41PipelinePlugin;
// 2026-10-04 全量搬迁新增
import prodline.plugins.QcGatePlugin;
import prodline.plugins.EraseTextPlugin;
import prodline.plugins.WatermarkPlugin;
import prodline.plugins.RefsPlugin;
import prodline.plugins.DramaExtPlugin;
import prodline.plugins.BootstrapPlugin;
import prodline.plugins.InfraOpsPlugin;
import prodline.plugins.QueueRunnerPlugin;
import prodline.plugins.FlowRunPlugin;
import prodline.plugins.DeliverPlugin;
import prodline.selftest.SelfTest;
import prodline.util.Json;
import prodline.util.Proc;
import prodline.workflow.Ledger;
import prodline.workflow.StandardFlows;
import prodline.workflow.WorkflowEngine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
            case "flows" -> { printAvailableFlows("  "); yield 0; }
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

    /**
     * 能力插件清单——**唯一真相源**。boot 与 list 必须都走这里。
     * <p>2026-10-03 教训：清单原先在两处各写一遍，新插件只加进其中一处 →
     * <code>list</code> 显示已装配、<code>run</code> 却装不到（action 不存在却不报错）。
     * 与「标准编排只有一份资产」同理：同一份数据只有一处。
     */
    static List<Capability> capabilities(Ledger ledger) {
        return List.of(
                new LedgerPlugin(ledger),
                new ExecPlugin(),
                new V41PipelinePlugin(),
                new GatesPlugin(),
                new EditPlugin(),
                new TomatoPlugin(),
                new H3NativePlugin(),
                new ScaffoldPlugin(),
                new VoicePlugin(),
                new SubtitlePlugin(),
                new LipsyncPlugin(),
                new UpscalePlugin(),
                // 2026-10-04 全量搬迁（旧协议剩余能力）：质检 / 擦字 / 水印 / 参考图 / 漫剧扩展
                new QcGatePlugin(),
                new EraseTextPlugin(),
                new WatermarkPlugin(),
                new RefsPlugin(),
                new DramaExtPlugin(),
                // 工程化：装机 / 托管运维 / 队列守护 / 全流程编排
                new BootstrapPlugin(),
                new InfraOpsPlugin(),
                new QueueRunnerPlugin(),
                new FlowRunPlugin(),
                // 交付与合规标识
                new DeliverPlugin(),
                new StandardFlowPlugin(),
                new ArchivePlugin());
    }

    /** 装配：内核(cordis4j) + 能力插件清单。清单失败 = 整体不开工（fail-closed）。 */
    static CapabilityContext boot(Map<String, Object> profile, EventBus bus, Ledger ledger, Path runDir) {
        CapabilityContext ctx = new CapabilityContext(Contexts.create(), bus, profile, runDir);
        var results = CapabilityLoader.install(capabilities(ledger), ctx);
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
            var results = CapabilityLoader.install(capabilities(tmp), ctx);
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

    /** 列出可用标准编排（守门拒绝时给人看的出路）。 */
    private static void printAvailableFlows(String indent) {
        for (var t : StandardFlows.all(StandardFlows.dir()))
            System.err.println(indent + t.name() + "/" + t.version() + "  " + t.title());
    }

    /**
     * 编排守门：结构属于系统资产。返回 false = 拒绝开工。
     * <p>注：此处校验 R1–R5（结构层）；R6「action 是否注册」需引擎上下文，由工作流内的
     * <code>flow.lint</code> 阶段在运行时补验。
     */
    @SuppressWarnings("unchecked")
    private static boolean guardFlow(Map<String, Object> profile, String[] a) {
        // flow 是唯一缺省合法的字段（缺省 = adhoc 路径）——必须宽容取值；
        // 用必填 obj() 会让 --allow-adhoc 分支成为死代码（ISS-1，2026-10-03 首跑实证）。
        Map<String, Object> flowDecl = profile.get("flow") instanceof Map<?, ?> f0
                ? (Map<String, Object>) f0 : Map.of();
        Map<String, Object> wfDecl = profile.get("workflow") instanceof Map<?, ?> w0
                ? (Map<String, Object>) w0 : Map.of();
        boolean hasAdhoc = !Json.arrOr(wfDecl, "stages").isEmpty();
        boolean allowAdhoc = hasFlag(a, "--allow-adhoc");

        if (flowDecl.isEmpty()) {
            if (allowAdhoc) {
            System.out.println("[GUARD] ACCEPT mode=adhoc warning=未经标准流校验");
            System.out.println("[编排守门] ⚠ --allow-adhoc：本次用项目自带编排，未经标准流校验（已在台账记入限制）");
            return true;
        }
        System.err.println("[GUARD] REJECT reason=no-flow-declared hint=在 profile 声明 flow 或显式 --allow-adhoc");
        System.err.println("[编排守门] profile 未声明 flow（系统标准编排）——拒绝开工。");
            System.err.println("  修法：在 profile 加 {\"flow\":{\"name\":\"<标准流>\",\"version\":\"v1\"}}，删掉自带 workflow.stages，");
            System.err.println("        只保留 paths 数据与 flow.args 参数微调；确需临时 adhoc 请追加 --allow-adhoc。");
            System.err.println("  可用标准流：");
            printAvailableFlows("    ");
            return false;
        }

        String name = Json.str(flowDecl, "name");
        String ver = Json.strOr(flowDecl, "version", "");
        var tplOpt = StandardFlows.find(StandardFlows.dir(), name, ver);
        if (tplOpt.isEmpty()) {
            System.err.println("[GUARD] REJECT reason=unknown-flow name=" + name + (ver.isEmpty() ? "" : "/" + ver));
            System.err.println("[编排守门] 未找到标准流: " + name + (ver.isEmpty() ? "" : "/" + ver));
            System.err.println("  可用标准流：");
            printAvailableFlows("    ");
            return false;
        }
        var tpl = tplOpt.get();
        Map<String, Object> argOverrides = flowDecl.get("args") instanceof Map<?, ?> ao
                ? (Map<String, Object>) ao : Map.of();

        if (hasAdhoc) {
            var r = StandardFlows.lint(tpl, new ArrayList<>(Json.arrOr(wfDecl, "stages")), null, Set.of());
            if (prodline.kernel.Capability.ActionResult.FAIL.equals(r.status())) {
                System.err.println("[GUARD] REJECT reason=flow-drift flow=" + name + "/" + tpl.version()
                        + " nIssues=" + (r.data().get("issues") instanceof List<?> li2 ? li2.size() : 0));
                System.err.println("[编排守门] 自带 workflow.stages 与标准流 " + name + "/" + tpl.version() + " 不一致，拒绝开工：");
                Object iss = r.data().get("issues");
                if (iss instanceof List<?> li) for (Object x : li) System.err.println("  - " + x);
                System.err.println("  修法：删掉 profile 里的 workflow.stages（结构由标准流供给，参数微调走 flow.args）。");
                return false;
            }
            System.out.println("[GUARD] ACCEPT mode=adopted-stages-verified flow=" + name + "/" + tpl.version());
            System.out.println("[编排守门] 自带编排已通过标准流结构校验 " + name + "/" + tpl.version()
                    + "（R1–R5；R6 action 注册校验由运行时 flow.lint 阶段补）");
            return true;
        }

        Map<String, Object> wf = profile.get("workflow") instanceof Map<?, ?> w0
                ? new LinkedHashMap<>((Map<String, Object>) w0) : new LinkedHashMap<>();
        wf.put("stages", StandardFlows.inject(tpl, argOverrides));
        profile.put("workflow", wf);
        System.out.println("[GUARD] ACCEPT mode=standard-flow flow=" + name + "/" + tpl.version()
                + " stages=" + StandardFlows.inject(tpl, Map.of()).size());
        System.out.println("[编排守门] 采用标准流 " + name + "/" + tpl.version() + "（"
                + StandardFlows.inject(tpl, Map.of()).size() + " 阶段）——改结构请改 flows/ 资产，不在 profile 改");
        return true;
    }

    /**
     * 读 profile，并按**与编排守门同一套逻辑**把标准流 stages 注入进去。
     *
     * ⚠ 为什么必须有这个方法（B1 / 2026-10-03 缺陷）：
     * verify / board 原先直接 `WorkflowEngine.parseStages(profile)`，但标准流 profile 里
     * **本来就没有** workflow.stages —— 编排是系统资产（flows/）由守门注入的。
     * 于是官方推荐的写法在两条只读命令上直接崩：
     *     IllegalArgumentException: 缺对象字段: workflow
     * 即「run 能跑、verify 却崩」，**交付总闸在标准用法下不可用**（verify 是上线前的总闸）。
     *
     * 现在 verify / board 与 run 共用同一个 profile 准备逻辑：同一份 profile 必然得到同一份 stages，
     * 不会再出现"能跑不能验"的割裂。只读命令不做 lint 拒绝（那里不该拦），只负责把结构还原出来。
     *
     * @return 注入后的 profile；无法确定编排结构时返回 null（调用方据此返回退出码 2）
     */
    private static Map<String, Object> loadProfileWithFlow(String profilePath) throws Exception {
        Map<String, Object> profile =
                Json.parseObj(Files.readString(Path.of(profilePath), StandardCharsets.UTF_8));
        Map<String, Object> flowDecl = profile.get("flow") instanceof Map<?, ?> f0
                ? (Map<String, Object>) f0 : Map.of();
        Map<String, Object> wfDecl = profile.get("workflow") instanceof Map<?, ?> w0
                ? (Map<String, Object>) w0 : Map.of();
        boolean hasAdhoc = !Json.arrOr(wfDecl, "stages").isEmpty();

        if (flowDecl.isEmpty()) {
            if (hasAdhoc) return profile;               // 自带编排：直接用
            System.err.println("该 profile 未声明 flow，也没有自带 workflow.stages —— 无法确定它的编排结构。");
            System.err.println("  修法：在 profile 加 {\"flow\":{\"name\":\"<标准流>\",\"version\":\"v1\"}}。可用标准流：");
            printAvailableFlows("    ");
            return null;
        }
        String name = Json.strOr(flowDecl, "name", "");
        String ver = Json.strOr(flowDecl, "version", "");
        var tplOpt = StandardFlows.find(StandardFlows.dir(), name, ver);
        if (tplOpt.isEmpty()) {
            System.err.println("未找到标准流: " + name + (ver.isEmpty() ? "" : "/" + ver) + "；可用：");
            printAvailableFlows("    ");
            return null;
        }
        var tpl = tplOpt.get();
        Map<String, Object> argOverrides = flowDecl.get("args") instanceof Map<?, ?> ao
                ? (Map<String, Object>) ao : Map.of();
        Map<String, Object> wf = profile.get("workflow") instanceof Map<?, ?> w0
                ? new LinkedHashMap<>((Map<String, Object>) w0) : new LinkedHashMap<>();
        wf.put("stages", StandardFlows.inject(tpl, argOverrides));
        profile.put("workflow", wf);
        return profile;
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
        // --resume <runDir|runId>：从台账重建已完成集合（只信 result），替代人工 --skip 记忆（V1 复检 DeepSeek 高危项）
        // ISS-10（2026-10-03 首跑实证）：两种形态都收——传 runId 时自动拼 runsDir 前缀
        String resumeDir = argValue(a, "--resume");
        String resumeRunId = null;
        if (resumeDir != null) {
            Path rl = Path.of(resumeDir, "ledger.jsonl");
            if (!Files.exists(rl)) {
                Path runsRoot0 = Path.of(Json.strOr(profile, "runsDir", "runs"));
                Path rl2 = runsRoot0.resolve(resumeDir).resolve("ledger.jsonl");
                if (Files.exists(rl2)) {
                    resumeDir = rl2.getParent().toString();
                    rl = rl2;
                } else {
                    System.err.println("--resume 台账不存在（两种形态均未命中）: ");
                    System.err.println("  runDir 形态: " + Path.of(resumeDir, "ledger.jsonl"));
                    System.err.println("  runId  形态: " + rl2);
                    return 2;
                }
            }
            if (resumeRunId == null) resumeRunId = Path.of(resumeDir).getFileName().toString();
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
        // ── 编排守门（2026-10-03 立）───────────────────────────────────────────────
        // 编排结构（stage DAG）是系统资产：flows/<name>.v<n>.json，受仓库管控。
        // 项目只能「声明用哪条流 + 填 paths/args」，不得自带 DAG 改写结构：
        //   声明 flow 且不自带 stages   → 采用标准流 DAG（推荐，天然合规）
        //   声明 flow 且自带 stages     → 必须与标准流 lint(R1-R5) 一致，不一致即拒跑
        //   未声明 flow 且自带 stages   → 默认拒跑（fail-closed），除非显式 --allow-adhoc
        if (!guardFlow(profile, a)) return 2;
        List<prodline.workflow.WorkflowEngine.StageDef> stages = WorkflowEngine.parseStages(profile);
        if (from != null) {
            boolean seen = false;
            for (var s : stages) {
                if (s.id().equals(from)) { seen = true; break; }
                skip.add(s.id());
            }
            if (!seen) { System.err.println("--fromStage 不存在: " + from); return 2; }
        }
        // --only <id>[,<id>]：只跑指定阶段（其余以 SKIP 让路，waits 链不断——flow-run 取优移植）
        // 2026-10-04：支持逗号分隔——上游被 skip 时 waits 不满足会导致目标阶段连带 SKIP，
        // 想跑下游必须把上游一起列进来（--skip 早已支持逗号，此处原为不一致）
        String only = argValue(a, "--only");
        if (only != null) {
            java.util.Set<String> onlyIds = new java.util.LinkedHashSet<>();
            for (String s : only.split(",")) if (!s.trim().isEmpty()) onlyIds.add(s.trim());
            java.util.Set<String> known = new java.util.LinkedHashSet<>();
            for (var s : stages) known.add(s.id());
            for (String id : onlyIds) {
                if (!known.contains(id)) {
                    System.err.println("--only 指定的阶段不存在: " + id + "（已有阶段: " + String.join(",", known) + "）");
                    return 2;
                }
            }
            for (var s : stages) if (!onlyIds.contains(s.id())) skip.add(s.id());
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
        if (runLock == null) {
            System.err.println("[lock] 该 runDir 已有进程在跑（run.lock 被持有）: " + runDir);
            // B12：双开分支返回前也要关掉文件通道 —— 进程退出时 OS 会兜底回收，
            // 但长驻进程内这是实打实的资源泄漏，且会让锁文件句柄一直被占着。
            try { lockCh.close(); } catch (Exception ignore) { /* 已拿不到锁，关不上就算了 */ }
            return 3;
        }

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
        // ⚠ 必须走 loadProfileWithFlow：标准流 profile 没有 workflow.stages，
        //   直接 parseStages 会崩（B1）。这道修复就是为了让「能跑」⇒「能验」。
        Map<String, Object> profile = loadProfileWithFlow(profilePath);
        if (profile == null) return 2;
        Path runDir = Path.of(runDirStr);
        Ledger ledger = new Ledger(runDir.resolve("ledger.jsonl"));
        String runId = runDir.getFileName().toString();
        Map<String, String> byStage = new java.util.LinkedHashMap<>();
        for (var st : WorkflowEngine.parseStages(profile)) byStage.put(st.id(), null);
        for (var row : ledger.read().rows()) {
            if (!"result".equals(String.valueOf(row.get("kind")))) continue;
            // B15：台账若混入别的 runId（异常写入/手工拼接），不得污染本次结论
            Object rid = row.get("runId");
            if (rid != null && !String.valueOf(rid).equals(runId)) continue;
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
        // ⚠ 同 B1：走 loadProfileWithFlow 而不是裸 parseStages，否则标准流 profile 直接崩
        Map<String, Object> profile = loadProfileWithFlow(profilePath);
        if (profile == null) return 2;
        Path runDir = Path.of(runDirStr);
        Ledger ledger = new Ledger(runDir.resolve("ledger.jsonl"));
        List<String> anomalies = new java.util.ArrayList<>(ledger.anomalies(180));
        // V3 复核（DeepSeek）：verify 是交付总闸，"注入标准流"可以宽松，
        // 但**自带 workflow.stages 的 profile 必须照样过结构 lint** ——
        // 否则"字段存在但语义非法"的结构问题会被推迟到运行期才爆，总闸形同虚设。
        Map<String, Object> flowDecl0 = profile.get("flow") instanceof Map<?, ?> f0
                ? (Map<String, Object>) f0 : Map.of();
        if (!flowDecl0.isEmpty() && profile.get("workflow") instanceof Map<?, ?> wf0raw) {
            @SuppressWarnings("unchecked")
            Map<String, Object> wf0 = (Map<String, Object>) wf0raw;
            if (!Json.arrOr(wf0, "stages").isEmpty()) {
                var tplOpt = StandardFlows.find(StandardFlows.dir(),
                        Json.strOr(flowDecl0, "name", ""), Json.strOr(flowDecl0, "version", ""));
                if (tplOpt.isPresent()) {
                    var lr = StandardFlows.lint(tplOpt.get(),
                            new ArrayList<>(Json.arrOr(wf0, "stages")), null, java.util.Set.of());
                    if (prodline.kernel.Capability.ActionResult.FAIL.equals(lr.status())) {
                        System.out.println("  结构漂移: 自带 workflow.stages 与标准流不一致");
                        anomalies.add("profile 自带 stages 与标准流 "
                                + Json.strOr(flowDecl0, "name", "") + " 不一致（flow-drift）");
                    }
                }
            }
        }
        Map<String, String> byStage = new java.util.LinkedHashMap<>();
        String runId = runDir.getFileName().toString();
        // 逐 stage 取该 run 最新结论（B15：按 runId 过滤，防止别的 run 混进同一份台账）
        for (var st : WorkflowEngine.parseStages(profile)) byStage.put(st.id(), null);
        for (var row : ledger.read().rows()) {
            if (!"result".equals(String.valueOf(row.get("kind")))) continue;
            Object rid = row.get("runId");
            if (rid != null && !String.valueOf(rid).equals(runId)) continue;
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
