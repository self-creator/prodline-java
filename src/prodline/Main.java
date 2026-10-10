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
import prodline.plugins.SDTxt2ImgPlugin;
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
import prodline.workflow.RunRegistry;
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

    /**
     * 命令行用法错误（重复 flag、取值缺失）——**一律退出码 2**，绝不静默取第一个。
     * 独立成类型是为了让 main 能干净地报错，而不是被当成"程序崩了"打整串堆栈。
     */
    private static final class UsageError extends RuntimeException {
        UsageError(String msg) { super(msg); }
    }

    public static void main(String[] args) {
        try {
            int rc = dispatch(args);
            System.exit(rc);
        } catch (UsageError e) {
            System.err.println("[用法错误] " + e.getMessage());
            System.exit(2);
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
            case "template" -> templateCmd(a);
            case "check" -> checkCmd(a);
            case "flows" -> { printAvailableFlows("  "); yield 0; }
            case "watch" -> watchCmd(a);
            // help/--help/-h 是**显式**索要帮助 → 0；未知子命令 → 2（清单第 1 条）。
            // 原先 default 返回 0：实测 `prodline run2` / `runs` / `foobar` 退出码全是 0，
            // 脚本/CI 收到的信号是"成功"，而实际上**一件事都没发生**（本项目的头号病）。
            case "help", "--help", "-h" -> { help(); yield 0; }
            default -> {
                System.err.println("[用法错误] 未知子命令: " + a[0]
                        + "（可用: list / selftest / doctor / run / verify / board / init / flows / watch / help）");
                System.err.println("  未知子命令一律退出码 2 —— 不做「看起来成功了」的默认动作。");
                help();
                yield 2;
            }
        };
    }

    /**
     * 取 flag 的取值（紧跟其后的那个 token）。
     *
     * ⚠ 为什么必须报错而不是"取第一个"（清单第 5 条）：
     *  - `--only a --only b` 实测只返回 a，b 被静默丢弃 → 那个 stage 被 SKIP → 退出码 0，
     *    用户以为两个都跑了（命令成功，但那件事没发生）；
     *  - `--skip --only`（漏写 skip 的值）会把 `--only` 当成 stage id 吃进去。
     * 两种形态都是"命令行与真实执行不一致且零信号"，因此：重复 flag → 报错；取值以 '-' 开头 → 报错。
     */
    private static String argValue(String[] a, String flag) {
        String val = null;
        for (int i = 0; i < a.length; i++) {
            if (!flag.equals(a[i])) continue;
            if (val != null) {
                throw new UsageError("参数 " + flag + " 重复出现（后面的值不会生效；静默丢弃第一个/后一个都是禁止的，请只写一次）");
            }
            if (i + 1 >= a.length) {
                throw new UsageError("参数 " + flag + " 缺少取值（它出现在命令行末尾）");
            }
            String v = a[i + 1];
            if (v.startsWith("-")) {
                throw new UsageError("参数 " + flag + " 缺少取值：后面跟的是 " + v + "（看起来是另一个参数）");
            }
            val = v;
        }
        return val;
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
                // 2026-10-06 补装配：SDXL／FLUX 文生图（角色定妆／场景／道具）。
                // 本类自「阶段 0 延伸」起就已存在，却始终没进这份清单 ——
                // 症状正是上面注释里那类坑：sd.txt2img 不在 action 表里，flow 调不到、还不报错。
                new SDTxt2ImgPlugin(),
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
            boolean bad = false;
            for (var r : results) {
                System.out.printf("  %-8s %-9s %s%n", r.name(), r.status(), r.note());
                if (!CapabilityLoader.InstallResult.INSTALLED.equals(r.status())) bad = true;
            }
            System.out.println("  actions: " + ctx.actions().keySet());
            // 清单不完整就必须非 0（清单第 3 条）：与 boot 的 fail-closed 同一判据。
            // 原先无论 FAILED/SKIPPED 都返回 0 —— 「清单能打印」被当成了「能力可用」，
            // 于是装配坏掉时调用方拿到的仍是"成功"。
            if (bad) {
                System.err.println("[list] 装配存在失败/跳过（清单不完整，不得当作可用）——退出码 2");
                return 2;
            }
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
        // _outputs：本次 run 结束才会产生的产物路径清单（fail-closed 只约束"输入"，
        // 输出在开跑前不存在是正常状态，不能计入不健康——否则 doctor 永远过不了首跑）。
        java.util.Set<String> outputs = new java.util.HashSet<>();
        Object outList = paths.get("_outputs");
        if (outList instanceof Iterable<?> it) for (Object o : it) outputs.add(String.valueOf(o));
        for (var e : paths.entrySet()) {
            if ("_outputs".equals(e.getKey())) continue;
            String v = String.valueOf(e.getValue());
            if (v.startsWith("http")) { // URL 不是文件路径
                System.out.printf("  %-14s %-5s %s%n", e.getKey(), "URL", v);
                continue;
            }
            if (outputs.contains(e.getKey())) { // 声明过的 run 产物：开跑前缺失是预期
                System.out.printf("  %-14s %-5s %s%n", e.getKey(), "PENDING", v);
                continue;
            }
            // 非路径标量（如 clipSuffix=_00001.mp4、expectResolution=1080x1920）：没有路径分隔符
            if (!v.contains("/") && !v.contains("\\") && !v.matches("[A-Za-z]:.*")) {
                System.out.printf("  %-14s %-5s %s%n", e.getKey(), "VAL", v);
                continue;
            }
            Path p = Path.of(v);
            boolean ok = Files.exists(p);
            System.out.printf("  %-14s %-5s %s%n", e.getKey(), ok ? "OK" : "MISS", p);
            if (!ok) bad++;
        }
        String url = Json.strOr(paths, "comfyuiUrl", "http://127.0.0.1:8188");
        // 服务探针必须三态且可分辨（清单第 4 条）：有(OK) / 没有(DOWN) / 查不了(异常)。
        // 三者都算"不健康"并计入 bad；"查不了"的原因必须能分辨（连不上？被拒绝？超时？DNS？），
        // 原先一律打印"服务未启动"并把异常 e 丢掉 —— 那是把"没查"说成"查过了没有"。
        try {
            var hc = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3)).build();
            var resp = hc.send(java.net.http.HttpRequest.newBuilder(URI(url)).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            boolean ok = resp.statusCode() == 200;
            System.out.printf("  %-14s %-5s HTTP %d%n", "comfyui", ok ? "OK" : "BAD", resp.statusCode());
            if (!ok) bad++;   // 非 200 原先不计数 ⇒ 服务坏着也报"配置完整"
        } catch (java.net.ConnectException e) {
            System.out.printf("  %-14s %-5s %s%n", "comfyui", "DOWN",
                    "连接被拒绝（端口上没人监听；gen/audio/final 会 FAIL）: " + e);
            bad++;
        } catch (java.net.http.HttpTimeoutException e) {
            System.out.printf("  %-14s %-5s %s%n", "comfyui", "DOWN",
                    "连接/读取超时（地址在但无响应）: " + e);
            bad++;
        } catch (java.net.UnknownHostException e) {
            System.out.printf("  %-14s %-5s %s%n", "comfyui", "DOWN",
                    "域名解析失败（DNS：配置的 comfyuiUrl 主机名不存在）: " + e);
            bad++;
        } catch (Exception e) {
            System.out.printf("  %-14s %-5s %s%n", "comfyui", "DOWN",
                    "探测失败（未归入上面三类，按不健康计）: " + e);
            bad++;
        }
        System.out.println("── 结论: " + (bad == 0 ? "路径配置完整、服务健康"
                : "有 " + bad + " 项不健康（路径缺失与/或服务不可用）"));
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
        java.util.Set<String> mount = readMount(flowDecl);
        wf.put("stages", StandardFlows.inject(tpl, argOverrides, mount));
        profile.put("workflow", wf);
        System.out.println("[GUARD] ACCEPT mode=standard-flow flow=" + name + "/" + tpl.version()
                + " stages=" + StandardFlows.inject(tpl, Map.of(), mount).size());
        System.out.println("[编排守门] 采用标准流 " + name + "/" + tpl.version() + "（"
                + StandardFlows.inject(tpl, Map.of(), mount).size() + " 阶段"
                + (mount == null ? "" : "，flow.mount 已挂载扩展位: " + mount) + "）——改结构请改 flows/ 资产，不在 profile 改");
        return true;
    }

    /**
     * 读 profile.flow.mount（扩展阶段挂载声明，2026-10-09 加）。
     * 缺省（未声明）返回 null = 全注入（旧行为不变）；声明了就只注入 required ∪ mount。
     * 见 StandardFlows.inject(Template, Map, Collection) 的注释。
     */
    private static java.util.Set<String> readMount(Map<String, Object> flowDecl) {
        if (flowDecl == null || !(flowDecl.get("mount") instanceof List<?> l)) return null;
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (Object x : l) out.add(String.valueOf(x));
        return out;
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
        wf.put("stages", StandardFlows.inject(tpl, argOverrides, readMount(flowDecl)));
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
        // ── 运行治理层（引擎之上，2026-10-04 定稿）：登记/发现/续跑 ─────────────
        // run.json 是 run 级状态的唯一真相源：进程死了它停在 RUNNING —— 这就是「未完成」的证据。
        // --continue = 自动发现「同配置（profileSha 相同）」的最新未完成 run 并接上台账续跑；
        // 配置变过（指纹不同）绝不自动接（防新旧输入混跑），只提示显式 --resume。
        boolean contFlag = hasFlag(a, "--continue");
        boolean freshFlag = hasFlag(a, "--fresh");
        if (contFlag && freshFlag) {
            throw new UsageError("--continue 与 --fresh 互斥：续跑与声明全新跑只能选一个");
        }
        String profileSha = RunRegistry.profileSha(profile);
        Path contRunsRoot = Path.of(Json.strOr(profile, "runsDir", "runs"));
        if (contFlag) {
            var scan = RunRegistry.scan(contRunsRoot, profileSha);
            if (scan.continuableRuns().isEmpty()) {
                System.out.println("[continue] 没有同配置的可续跑 run（无未完成登记）——全新开跑");
            } else {
                var pick = scan.continuableRuns().get(0);
                if (!Files.exists(pick.dir().resolve("ledger.jsonl"))) {
                    System.out.println("[continue] 命中未完成登记但台账缺失（第一段没跑完就中断）——按全新跑处理: " + pick.dir());
                } else if (resumeDir != null) {
                    throw new UsageError("--continue 与 --resume 互斥（--continue 本身就是自动找断点的 --resume）");
                } else {
                    resumeDir = pick.dir().toString();
                    System.out.println("[continue] 续跑同配置未完成 run: " + pick.dir() + "（status=" + pick.status() + "）");
                }
            }
        } else if (!freshFlag && resumeDir == null) {
            var scan = RunRegistry.scan(contRunsRoot, profileSha);
            if (!scan.continuableRuns().isEmpty()) {
                var top = scan.continuableRuns().get(0);
                System.out.println("[registry] ⚠ 发现同配置未完成 run: " + top.dir() + "（status=" + top.status() + "）");
                System.out.println("[registry]    续跑: 加 --continue   确认全新跑: 加 --fresh");
            }
        }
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
        // --skip 的 stage 名必须先校验存在性（清单第 9 条 c）：原先只有 --only/--fromStage 校验，
        // 写错的 --skip id 会被静默丢掉（用户以为"跳过了"，其实照跑）；而 --resume 带进来的
        // 不存在 id 会让引擎 worker 抛异常（轻则静默挂满 timeout）。两者都从这里 return 2 挡掉。
        {
            java.util.Set<String> knownIds = new java.util.LinkedHashSet<>();
            for (var s : stages) knownIds.add(s.id());
            for (String id : skip) {
                if (!knownIds.contains(id)) {
                    System.err.println("--skip/--resume 指定的阶段在当前编排里不存在: " + id
                            + "（已有阶段: " + String.join(",", knownIds) + "）");
                    return 2;
                }
            }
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
            // --only 是「必须跑」的权威声明（清单第 8 条）：若该 id 已在 skip 集合里
            // （--skip 显式写了 / --resume 台账里是 PASS / --fromStage 之前的阶段），
            // 引擎仍会把它写成 SKIP{why:assumed-pass(resume)}，工作流 DONE、退出码 0，
            // 而**实际一件事都没发生**。以 only 为准移出跳过集合，并显式告知（不静默）。
            for (String id : onlyIds) {
                boolean removed = false;
                while (skip.remove(id)) removed = true;
                if (removed) {
                    System.out.println("[--only] " + id + " 原本在跳过集合里（--skip/--resume/--fromStage）——"
                            + "按「必须跑」的声明移除该跳过项，本次会真跑");
                }
            }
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
        // 运行登记（治理层）：run.json 落盘即「在跑」的证据。进程被杀不会走到收尾 → 留在 RUNNING → --continue 可发现。
        // resume 场景不覆盖原 startedAt（本次续跑时间记 resumedAt），保住 run 的原始起点。
        Map<String, Object> regPatch = new LinkedHashMap<>();
        regPatch.put("runId", runId);
        regPatch.put("flow", flowLabel(profile));
        regPatch.put("profileSha", profileSha);
        regPatch.put("status", RunRegistry.RUNNING);
        regPatch.put("pid", ProcessHandle.current().pid());
        if (resumeDir == null) regPatch.put("startedAt", Instant.now().toString());
        else regPatch.put("resumedAt", Instant.now().toString());
        RunRegistry.write(runDir, regPatch);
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
            int rc;
            if (!anomalies.isEmpty()) {
                System.out.println("  台账异常: " + anomalies);
                rc = 1;
            } else {
                rc = "DONE".equals(outcome) ? 0 : 1;
            }
            // 运行收尾（治理层）：写终态 DONE/FAILED。异常/被杀走不到这里 = 留 RUNNING = 可续跑。
            RunRegistry.finish(runDir, rc, outcome);
            return rc;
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
        String python = argValue(a, "--python");
        if (root == null || slug == null || repo == null) {
            System.err.println("用法: init --projectRoot <项目根> --slug <ascii名> --repo <守护启动器仓库目录>"
                    + " [--python <python.exe 绝对路径 —— 给了才生成巡检任务安装脚本>]");
            return 2;
        }
        var r1 = prodline.plugins.ScaffoldPlugin.dirs(Map.of("projectRoot", root));
        System.out.println("── 目录树: " + r1.status());
        // python 路径由调用方注入：协议面零盘符，引擎不硬编码机器路径（T20 机判）
        var kargs = new java.util.LinkedHashMap<String, Object>();
        kargs.put("projectRoot", root);
        kargs.put("repo", repo);
        kargs.put("slug", slug);
        kargs.put("python", python == null ? "" : python);
        var r2 = prodline.plugins.ScaffoldPlugin.keeper(kargs);
        System.out.println("── 守护件: " + r2.status());
        for (var e : r2.data().entrySet()) System.out.println("    " + e.getKey() + " = " + e.getValue());
        return Capability.ActionResult.PASS.equals(r1.status()) && Capability.ActionResult.PASS.equals(r2.status()) ? 0 : 1;
    }

    /**
     * template 命令：从标准 profile 模板生成新项目配置副本（2026-10-09，用户指令
     * 「引擎中增加标准工作流配置模板，固定的都默认配置上，新项目按标准模板配置即可」）。
     *
     * <p>模板放 profiles/templates/<flow>.v1.profile.json（构建拷进 out/profiles/templates，
     * 与 flows/ 同一套 codeSource 定位法）。生成时解析 JSON 校验合法，然后**扫描并列出全部
     * 待填占位**（&lt;必填:...&gt; / &lt;按本机改:...&gt;）——不扫就是「模板给了但没人知道要填什么」，
     * 接入人漏填一个路径就得到一个跑到一半才炸的 run。
     *
     * <p>防覆盖：--out 已存在直接报错退出（绝不静默盖掉项目侧已填好的配置）。
     */
    /**
     * prodline check —— 分镜/事件自校验 CLI（2026-10-09，为 web 小说直通前台开的系统契约）。
     *
     * <p>外部创作层（ai-drama 前台）LLM 产出 novel-events.json + storyboard JSON 后，
     * 在给用户确认清单之前先跑本命令：结构/锚点/视觉依据/事件溯源全过才允许给用户看。
     * 预设两档：
     * <ul>
     *   <li>{@code --preset creative}（默认）：创作前置阶段——素材未产，requireVisualBasis/
     *       requirePictureRefs=false、assetCheck=false（显式 SKIPPED，不冒充已核验）；</li>
     *   <li>{@code --preset full}：进素材环节后的全量 G0（等价 gates.storyboard 原语义）。</li>
     * </ul>
     * 显式传 --require-visual-basis/--require-picture-refs/--asset-check 可逐项覆盖预设。
     * 退出码：全过=0，有 FAIL/ERROR=1，参数错=2。
     */
    private static int checkCmd(String[] a) throws Exception {
        String sb = argValue(a, "--storyboard");
        if (sb == null || sb.isBlank()) {
            System.err.println("用法: prodline check --storyboard <分镜.json> [--events <事件图谱.json>] "
                    + "[--preset creative|full] [--chars-dir D] [--scenes-dir D]");
            return 2;
        }
        String preset = argValue(a, "--preset") == null ? "creative" : argValue(a, "--preset");
        boolean full = "full".equalsIgnoreCase(preset);
        String basis = argValue(a, "--require-visual-basis");
        String picRefs = argValue(a, "--require-picture-refs");
        String asset = argValue(a, "--asset-check");
        java.util.Map<String, Object> args = new java.util.LinkedHashMap<>();
        args.put("storyboard", sb);
        args.put("requireVisualBasis", basis != null ? Boolean.parseBoolean(basis) : full);
        args.put("requirePictureRefs", picRefs != null ? Boolean.parseBoolean(picRefs) : full);
        args.put("assetCheck", asset != null ? Boolean.parseBoolean(asset) : full);
        String charsDir = argValue(a, "--chars-dir");
        String scenesDir = argValue(a, "--scenes-dir");
        if (charsDir != null) args.put("charsDir", charsDir);
        if (scenesDir != null) args.put("scenesDir", scenesDir);
        var sbResult = prodline.plugins.StoryboardGate.check(args);
        Map<String, Object> report = new java.util.LinkedHashMap<>();
        report.put("storyboard", sbResult.data());
        report.put("storyboardStatus", sbResult.status());
        if (argValue(a, "--events") != null) {
            java.util.Map<String, Object> evArgs = new java.util.LinkedHashMap<>();
            evArgs.put("eventsFile", argValue(a, "--events"));
            if (!sb.isBlank()) evArgs.put("storyboard", sb);
            var evResult = prodline.plugins.EventGraph.check(evArgs);
            report.put("events", evResult.data());
            report.put("eventsStatus", evResult.status());
        }
        boolean allPass = prodline.kernel.Capability.ActionResult.PASS.equals(sbResult.status())
                && (!report.containsKey("eventsStatus")
                        || prodline.kernel.Capability.ActionResult.PASS.equals(report.get("eventsStatus")));
        report.put("overall", allPass ? "PASS" : "FAIL");
        System.out.println(prodline.util.Json.write(report));
        return allPass ? 0 : 1;
    }

    private static int templateCmd(String[] a) throws Exception {
        String flow = argValue(a, "--flow");
        String out = argValue(a, "--out");
        if (flow == null || out == null) {
            System.err.println("用法: template --flow <novel-adapt|...> --out <项目侧profile路径>.json");
            System.err.println("  模板清单: profiles/templates/；用法说明: profiles/templates/README.md");
            return 2;
        }
        Path tpl = findTemplate(flow + ".v1.profile.json");
        if (tpl == null) {
            System.err.println("[template] 找不到模板 " + flow + ".v1.profile.json"
                    + "（查过 PRODLINE_TEMPLATES / 引擎 profiles/templates / ./profiles/templates）"
                    + "——可用模板看 profiles/templates/ 目录");
            return 2;
        }
        Path outPath = Path.of(out);
        if (Files.exists(outPath)) {
            System.err.println("[template] 目标已存在，拒绝覆盖（防盖掉已填好的配置）：" + outPath.toAbsolutePath());
            return 2;
        }
        String text = Files.readString(tpl, StandardCharsets.UTF_8);
        // 模板必须是合法 JSON（占位符在值里，不影响解析）——防模板本身腐烂
        Json.parseObj(text);
        Files.createDirectories(outPath.toAbsolutePath().getParent());
        Files.writeString(outPath, text, StandardCharsets.UTF_8);
        System.out.println("[template] 已生成: " + outPath.toAbsolutePath());
        System.out.println("[template] 模板来源: " + tpl);
        List<String> must = placeholders(text, "<必填:");
        List<String> machine = placeholders(text, "<按本机改:");
        System.out.println("── 待填占位 " + must.size() + " 项（必填）:");
        for (String s : must) System.out.println("    " + s);
        if (!machine.isEmpty()) {
            System.out.println("── 本机确认 " + machine.size() + " 项（有默认值，换机器时核对）:");
            for (String s : machine) System.out.println("    " + s);
        }
        System.out.println("[template] 填完后: prodline doctor --profile <此文件> 逐项体检（MISS=没填/路径不对）");
        System.out.println("[template] 用法说明: profiles/templates/README.md");
        return 0;
    }

    /** 模板定位：env PRODLINE_TEMPLATES → 引擎 codeSource 相对 profiles/templates → cwd 相对。 */
    static Path findTemplate(String fileName) {
        String env = System.getenv("PRODLINE_TEMPLATES");
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env).resolve(fileName);
            if (Files.isRegularFile(p)) return p;
        }
        try {
            Path code = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path base = Files.isDirectory(code) ? code : code.getParent();
            Path p = base.resolve("profiles").resolve("templates").resolve(fileName);
            if (Files.isRegularFile(p)) return p;
        } catch (Exception ignore) { }
        Path cwd = Path.of("profiles").resolve("templates").resolve(fileName);
        return Files.isRegularFile(cwd) ? cwd : null;
    }

    /** 提取模板里「键: 占位」清单——占位符必须挂在 JSON 键名后（正则找 "xxx": "<标记:...>"）。 */
    static List<String> placeholders(String text, String marker) {
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"([A-Za-z0-9_.]+)\"\\s*:\\s*\"(" + java.util.regex.Pattern.quote(marker) + "[^\"]*)\"")
                .matcher(text);
        while (m.find()) out.add(m.group(1) + " = " + m.group(2));
        return out;
    }

    private static int boardCmd(String profilePath, String runDirStr) throws Exception {        if (profilePath == null || runDirStr == null) {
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
        // 结论聚合与 verify 共用同一口径（Ledger.lastStatuses：assumed-pass 不得覆盖真实 PASS）。
        // B15：台账若混入别的 runId（异常写入/手工拼接），不得污染本次结论——聚合方法自带 runId 过滤。
        Map<String, String> byStage = stageStatuses(ledger, WorkflowEngine.parseStages(profile), runId);
        var dataByStage = prodline.workflow.Limitations.dataByStage(ledger, runId);
        List<String> lims = prodline.workflow.Limitations.of(profile, byStage, dataByStage);
        List<String> anomalies = ledger.anomalies(180);
        List<String> fo = prodline.workflow.Limitations.failOverridden(ledger, runId);
        Path out = runDir.resolve("看板.html");
        prodline.workflow.Board.write(out, runId, byStage, dataByStage, lims, anomalies);
        System.out.println("看板已生成: " + out);
        // 看板生成成功 ≠ 结论通过（清单第 2 条 a）：原先无论台账有多少异常、stage 是不是 PASS，
        // 一律返回 0 —— 于是脚本里 board 永远绿，"交付前总闸"只管生成、不管结论。
        // 现在：台账异常 / 非 PASS / 无结论 / 覆盖式通过 → 1；只有全绿才 0（口径与 verify 完全一致）。
        if (!anomalies.isEmpty()) System.out.println("  台账异常: " + anomalies);
        for (var e : byStage.entrySet()) {
            if (e.getValue() == null) System.out.println("  无结论(MISSING): " + e.getKey());
        }
        if (!fo.isEmpty()) System.out.println("  曾有 stage FAIL/ERROR 后被重跑覆盖为 PASS: " + fo);
        boolean ok = anomalies.isEmpty() && fo.isEmpty() && deliveryOk(profile, byStage, dataByStage);
        System.out.println("  结论: " + (ok ? "全部通过（可交付）" : "存在异常/未通过/无结论（不得交付）"));
        return ok ? 0 : 1;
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
        String runId = runDir.getFileName().toString();
        // 逐 stage 取该 run 的最新结论（B15：按 runId 过滤，防止别的 run 混进同一份台账）。
        // ⚠ 必须走 Ledger.lastStatuses（清单第 6 条）：它带「assumed-pass 重述不得覆盖真实 PASS」的特判。
        // 原先这里按文件顺序取最后一条 result，于是 resume 之后真实 PASS 被重述行
        // SKIP{why:assumed-pass} 覆盖 ⇒ verify 必然判「不得交付」，与 --resume 的判定方向相反。
        Map<String, String> byStage = stageStatuses(ledger, WorkflowEngine.parseStages(profile), runId);
        System.out.println("── verify " + runDir);
        for (var e : byStage.entrySet()) System.out.printf("  %-10s %s%n", e.getKey(), e.getValue() == null ? "MISSING" : e.getValue());
        if (!anomalies.isEmpty()) { System.out.println("  台账异常: " + anomalies); return 1; }
        // V1 复检（三家一致）：SKIP（assumed-pass/blocked）≠ 验过——不计入可交付，进 limitations
        // V3 复检 GLM 残留面：optional stage 失败=SKIP，若一并判不可交付则 optional 语义自相矛盾
        //   → 豁免判据由 deliveryOk 统一实现（board 用同一份，避免"看板绿、总闸红"）
        Map<String, Map<String, Object>> dataByStage = prodline.workflow.Limitations.dataByStage(ledger, runId);
        boolean allPass = deliveryOk(profile, byStage, dataByStage);
        List<String> lims = prodline.workflow.Limitations.of(profile, byStage, dataByStage);
        List<String> fo = prodline.workflow.Limitations.failOverridden(ledger, runId);
        // V3 复检 DeepSeek 高：曾FAIL重跑PASS 不能只列举——直接降级为不可交付（待人工确认）
        // 清单第 7 条：ERROR（抛异常/未注册）与 FAIL 同罪且更可疑，一并计入覆盖式通过（在 Limitations 内实现）
        boolean overridden = !fo.isEmpty();
        if (overridden) {
            lims.add("曾有 stage FAIL/ERROR 后被重跑覆盖为 PASS（需人工确认修复真实成立后才可交付）: " + fo);
            allPass = false;
        }
        // 结论行必须与退出码同一判据（清单第 6 条顺带修）：原先先打印"全部通过（可交付）"、
        // 再因覆盖式通过把 allPass 改回 false，于是**日志说绿、退出码说红** ——
        // 恰是最容易被误读成"过了"的那种不一致。
        System.out.println("  结论: " + (allPass ? "全部通过（可交付）"
                : (overridden ? "存在覆盖式通过（曾 FAIL/ERROR 后重跑 PASS，不得交付）"
                              : "存在未通过/缺失结论（不得交付）")));
        System.out.println("  本次没证明什么:");
        if (lims.isEmpty()) System.out.println("    （无——所有可验项均已验）");
        else for (String l : lims) System.out.println("    - " + l);
        return allPass ? 0 : 1;
    }

    /**
     * 逐 stage 的最终结论——<code>--resume</code> 重建已完成集合、<code>verify</code>、<code>board</code>
     * **共用同一份口径**。
     *
     * <p>⚠ 为什么必须收口（清单第 6 条）：<code>Ledger.lastStatuses</code> 里有
     * 「assumed-pass 重述不得覆盖真实 PASS」的特判（下一次 resume 若被毒化，代价实测 3.5h GPU），
     * 而 verify/board 原先各自按文件顺序取最后一条 result —— 一次 resume 之后真实 PASS 被
     * SKIP{why:assumed-pass} 覆盖，verify 必然判「不得交付」，与 resume 的判定方向相反。
     * 同一份判据只能有一处实现，否则两边迟早互相打脸。
     *
     * <p>无 result 的 stage 记为 <code>null</code>（MISSING）：「读不到结论」绝不当成「通过」。
     */
    private static Map<String, String> stageStatuses(Ledger ledger, List<WorkflowEngine.StageDef> stages, String runId) {
        Map<String, String> byStage = new java.util.LinkedHashMap<>();
        for (var st : stages) byStage.put(st.id(), null);
        byStage.putAll(ledger.lastStatuses(runId));
        return byStage;
    }

    /**
     * 交付判据（verify 与 board 必须是同一份）：每个 stage 都要有结论且为 PASS；
     * 唯一豁免是「optional=true 且 why 里写明 optional=true 的 SKIP」。
     * 覆盖式通过（曾 FAIL/ERROR 后重跑 PASS）由 <code>Limitations.failOverridden</code> 单独判，
     * 由调用方自行降级为不可交付。
     */
    private static boolean deliveryOk(Map<String, Object> profile, Map<String, String> byStage,
                                      Map<String, Map<String, Object>> dataByStage) {
        Map<String, Object> wfP = Json.obj(profile, "workflow");
        java.util.Set<String> optionalStages = new java.util.HashSet<>();
        for (Object o2 : Json.arrOr(wfP, "stages")) {
            if (o2 instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("optional")))
                optionalStages.add(String.valueOf(m.get("id")));
        }
        return byStage.entrySet().stream().allMatch(e -> {
            String st = e.getValue();
            if ("PASS".equals(st)) return true;
            if ("SKIP".equals(st) && optionalStages.contains(e.getKey())) {
                Map<String, Object> dd = dataByStage.getOrDefault(e.getKey(), Map.of());
                return String.valueOf(dd.getOrDefault("why", "")).contains("optional=true");
            }
            return false;
        });
    }

    private static String TimeStamp() {
        return java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(java.time.ZonedDateTime.now());
    }

    /**
     * 运行治理层 · 进程守护（watch）：以子进程拉起 {@code run --continue}，崩溃自动续跑重启。
     * <p>设计参照（GitHub 调研 2026-10-04）：conductor-oss（32.2k★，Apache-2.0——状态在盘上、
     * 进程可丢弃）、PowerJob（7.8k★，Apache-2.0——DAG 失败节点重跑）、xxl-job（30.6k★，GPL——
     * 心跳/故障转移思想参考，代码不可采）。决策表钉在 {@link RunRegistry#watchDecision}（T45 自测）。
     *
     * <p>两种形态（2026-10-04 全自动托管定稿）：
     * <ul>
     *   <li><b>陪跑</b> {@code watch --profile X}：前台陪一个 run 到终态（手工/交互用）；</li>
     *   <li><b>哨兵</b> {@code watch --ensure --plan watch-plan.local.txt}：短命进程——扫工单里每个
     *       profile 的未完成 run：有且锁空闲才拉起，处理完即退出。配合 Windows 计划任务每 10 分钟
     *       触发一次 → 宿主 svchost(Task Scheduler)，独立于 agent 沙箱进程树（Job 对象管不着，
     *       关掉会话照跑）；没任务时秒退（自动销毁，绝不空转常驻）。挂新任务 = 改 plan 文件即可，
     *       哨兵下轮自取——全程无人工按钮。plan 文件用 {@code watch-plan.local.txt}（运行时挂单，
     *       git-ignored）：模板与运行时数据分离，挂单里的盘符/项目名不得污染版本化模板。</li>
     * </ul>
     * 红灯（FAILED）哨兵不自动重跑：红灯=修输入的人工领域，自动重跑=白烧 GPU（与
     * {@link RunRegistry#watchDecision} rc=1「转人工」同一哲学）。
     */
    private static int watchCmd(String[] a) throws Exception {
        String profilePath = argValue(a, "--profile");
        String planPath = argValue(a, "--plan");
        boolean ensure = hasFlag(a, "--ensure");
        int maxRestarts = intFlag(a, "--maxRestarts", 3);
        long intervalSec = longFlag(a, "--intervalSec", 30);
        if (maxRestarts < 0 || intervalSec < 0) {
            System.err.println("[watch] --maxRestarts/--intervalSec 不能为负");
            return 2;
        }
        List<String> profiles;
        if (profilePath != null) {
            profiles = List.of(profilePath);
        } else if (planPath != null) {
            profiles = RunRegistry.readPlanFile(Path.of(planPath));
        } else {
            System.err.println("用法: watch --profile <p.json> [--maxRestarts 3] [--intervalSec 30]");
            System.err.println("      watch --ensure --plan <工单.txt>   # 哨兵模式（计划任务托管用）");
            return 2;
        }
        if (ensure) {
            // ── 哨兵模式：短命进程，扫工单 → 有活才干 → 干完即退出（自动销毁） ──
            long gpuIdleLimit = longFlag(a, "--gpuIdleLimit", 30);   // 红灯超时限（分钟）；0=禁用守卫
            java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
            // 守卫先于扫描：清掉红灯遗留的队列垃圾后，同轮就能把死残留续跑拉起（反序会让
            // 续跑的新任务排在遗留垃圾后面，多空转一轮）
            if (gpuIdleLimit > 0) {
                java.util.LinkedHashSet<String> targets = new java.util.LinkedHashSet<>();
                for (String pp : profiles) {
                    try {
                        Map<String, Object> prof = Json.parseObj(Files.readString(Path.of(pp), StandardCharsets.UTF_8));
                        targets.add(Path.of(Json.strOr(prof, "runsDir", "runs")) + "|"
                                + Json.strOr(prof, "comfyUrl", ""));
                    } catch (Exception e) {
                        System.err.println("[watch] ensure: " + pp + " 读取失败（守卫跳过该目标）: " + e.getMessage());
                    }
                }
                for (String t : targets) {
                    String[] parts = t.split("\\|", 2);
                    var v = RunRegistry.gpuIdleGuard(Path.of(parts[0]), parts[1], gpuIdleLimit, http);
                    System.out.println("[watch] ensure: GPU空转守卫 → " + (v.triggered() ? "已动手：" : "不动：") + v.reason());
                }
            }
            for (String pp : profiles) {
                try {
                    Map<String, Object> prof = Json.parseObj(Files.readString(Path.of(pp), StandardCharsets.UTF_8));
                    String sha = RunRegistry.profileSha(prof);
                    Path runsRoot = Path.of(Json.strOr(prof, "runsDir", "runs"));
                    var scan = RunRegistry.scan(runsRoot, sha);
                    if (scan.continuableRuns().isEmpty()) {
                        System.out.println("[watch] ensure: " + pp + " 无未完成 run → 跳过");
                        continue;
                    }
                    var pick = scan.continuableRuns().get(0);
                    Boolean free = RunRegistry.probeLockFree(pick.dir());
                    int gate = RunRegistry.ensureGate(pick.status(), free);
                    switch (gate) {
                        case 0 -> System.out.println("[watch] ensure: " + pick.dir() + " 无任务 → 跳过");
                        case 1 -> System.out.println("[watch] ensure: " + pick.dir()
                                + " 实例在跑/锁判不了 → 跳过（防叠加）");
                        case 3 -> System.out.println("[watch] ensure: " + pick.dir()
                                + " 红灯待人工修输入 → 跳过（不自动重烧 GPU）");
                        default -> {
                            System.out.println("[watch] ensure: 拉起续跑 " + pick.dir()
                                    + "（status=" + pick.status() + "）");
                            watchOne(pp, maxRestarts, intervalSec, true);
                        }
                    }
                } catch (Exception e) {
                    System.err.println("[watch] ensure: " + pp + " 处理失败（跳过，下一轮再试）: " + e.getMessage());
                }
            }
            System.out.println("[watch] ensure: 本轮工单处理完毕 → 哨兵退出（短命进程，自动销毁）");
            return 0;
        }
        if (profiles.size() != 1) {
            System.err.println("[watch] 陪跑模式一次只带一个 --profile（多任务请用 --ensure --plan）");
            return 2;
        }
        return watchOne(profiles.get(0), maxRestarts, intervalSec, false);
    }

    /**
     * 陪跑单元：前台坐进一个 run 里，按决策表重启直到终态/额度耗尽。任何分支都有终点，不空转。
     * logToFile=true（哨兵 ensure 拉起）：子进程 stdout/stderr 合流落盘
     * runsDir/_watch_&lt;profile名&gt;_&lt;时间戳&gt;.log —— 修复排查盲区：此前 inheritIO 把 run
     * 输出吞进哨兵自己的控制台，计划任务宿主下无人可见（2026-10-05 排查 v41 死因时实证：
     * gen 阶段 exit 1 的细节彻底丢失）。落盘初始化失败自动回退 inheritIO，不影响守护。
     * logToFile=false（前台陪跑）：维持 inheritIO，终端直接可见。
     */
    private static int watchOne(String profilePath, int maxRestarts, long intervalSec, boolean logToFile) throws Exception {
        System.out.println("── watch 守护启动：最多重启 " + maxRestarts + " 次，重启间隔 " + intervalSec + "s ──");
        System.out.println("  策略: 完成→收工 | 门禁红灯→转人工(修输入) | 配置错误→放弃 | 崩溃/锁占用→自动续跑重启");
        java.nio.file.Path runLog = null;
        if (logToFile) {
            try {
                Map<String, Object> prof = Json.parseObj(Files.readString(Path.of(profilePath), StandardCharsets.UTF_8));
                java.nio.file.Path runsDir = Path.of(Json.strOr(prof, "runsDir", "runs"));
                Files.createDirectories(runsDir);
                String base = Path.of(profilePath).getFileName().toString().replaceFirst("\\.json$", "");
                runLog = runsDir.resolve("_watch_" + base + "_"
                        + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                        + ".log");
                System.out.println("[watch] 本轮 run 输出落盘: " + runLog);
            } catch (Exception e) {
                System.out.println("[watch] 日志落盘初始化失败（回退 inheritIO）: " + e.getMessage());
                runLog = null;
            }
        }
        int attempt = 0;
        while (true) {
            attempt++;
            int restartsLeft = maxRestarts - (attempt - 1);
            List<String> cmd = RunRegistry.childRunCommand(profilePath);
            System.out.println("[watch] 第 " + attempt + " 次尝试（剩余重启额度 " + Math.max(restartsLeft, 0) + "）: "
                    + String.join(" ", cmd));
            Process p = (runLog != null)
                    ? new ProcessBuilder(cmd).redirectErrorStream(true)
                            .redirectOutput(ProcessBuilder.Redirect.appendTo(runLog.toFile())).start()
                    : new ProcessBuilder(cmd).inheritIO().start();
            int rc = p.waitFor();
            int d = RunRegistry.watchDecision(rc, restartsLeft);
            String verdict = switch (d) {
                case 0 -> "收工";
                case 1 -> "间隔后重启";
                case 2 -> "转人工";
                default -> "配置错误，放弃";
            };
            System.out.println("[watch] 子进程退出码 " + rc + " → " + verdict);
            switch (d) {
                case 0 -> {
                    System.out.println("[watch] run 完成，守护结束。");
                    return 0;
                }
                case 1 -> {
                    Thread.sleep(intervalSec * 1000);
                }
                case 2 -> {
                    System.err.println("[watch] 需人工介入：修完输入后 `prodline run --profile " + profilePath
                            + " --continue` 从断点续跑（PASS 阶段不重出）。");
                    return 1;
                }
                default -> {
                    System.err.println("[watch] 用法/配置错误（退出码 " + rc + "），重启无意义——修好 profile 再启动 watch。");
                    return 2;
                }
            }
        }
    }

    /** profile 的 flow 声明标签（run.json 登记/横幅展示用；未声明 = adhoc）。 */
    private static String flowLabel(Map<String, Object> profile) {
        if (profile.get("flow") instanceof Map<?, ?> fm) {
            Object nObj = fm.get("name");
            String n = nObj == null ? "adhoc" : String.valueOf(nObj);
            Object vObj = fm.get("version");
            String v = vObj == null ? "" : String.valueOf(vObj);
            return v.isEmpty() ? n : n + "/" + v;
        }
        return "adhoc";
    }

    /** 整数 flag（治理层参数），非法值显式报错，不静默取默认。 */
    private static int intFlag(String[] a, String flag, int dflt) {
        String v = argValue(a, flag);
        if (v == null) return dflt;
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new UsageError("参数 " + flag + " 需要整数: " + v);
        }
    }

    private static long longFlag(String[] a, String flag, long dflt) {
        String v = argValue(a, flag);
        if (v == null) return dflt;
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            throw new UsageError("参数 " + flag + " 需要整数: " + v);
        }
    }

    private static void help() {
        System.out.println("""
                prodline-java —— 事件驱动产线工作流（能力插件化，包装现有产线，不动它）

                用法:
                  prodline list                                   查看已装配能力与 action（装配有失败/跳过 = 退出码 2）
                  prodline selftest                               内置自检（零 GPU/零网络）
                  prodline doctor --profile <p.json>              项目配置体检 + 服务探活（不健康 = 退出码 1）
                  prodline run --profile <p.json> [--fromStage id|--only id|--skip a,b|--dry-run]
                                                 [--resume <runDir|runId>]
                                                                  跑一次工作流（会触发真实生产；--dry-run 零副作用演练）
                                                                  --only 是「必须跑」的声明：即使它在 --skip/--resume/
                                                                    --fromStage 的跳过集合里，也会被移除并真跑
                                                                  --resume 按台账重建已完成集合（只信真实 PASS；
                                                                    被 assumed-pass 重述覆盖过的真实 PASS 依然算完成）
                                                                  --skip 的阶段名先校验存在性，写错即退出码 2（不静默忽略）
                                                                  --continue 自动续跑同配置未完成 run（profileSha 指纹匹配）
                                                                  --fresh 声明确认全新跑（存在未完成 run 时不打横幅）
                  prodline template --flow <novel-adapt|...> --out <项目侧profile>.json
                                                 从标准模板生成项目配置副本（固定项已默认配好，
                                                                    占位项自动列成待填清单；目标已存在则拒绝覆盖）
                  prodline verify --profile <p.json> --runDir <runs/<runId>>
                                                                  交付前总闸：台账证据链 + 逐 stage 结论 + 门禁结论复核
                                                                  全部通过=0；有异常/非 PASS/无结论/覆盖式通过=1
                  prodline board --profile <p.json> --runDir <runs/<runId>>
                                                                  生成静态 HTML 看板（台账投影）
                                                                  结论口径与 verify 一致：生成成功 ≠ 结论通过，
                                                                  有异常/非 PASS/无结论 = 退出码 1
                  prodline flows                                  列出可用标准编排（flows/ 资产）
                  prodline watch --profile <p.json> [--maxRestarts 3] [--intervalSec 30]
                                                                  进程守护（陪跑）：子进程拉起 run --continue，崩溃自动续跑重启
                                                                  （完成→收工；门禁红灯→转人工；配置错误→放弃）
                  prodline watch --ensure --plan <工单.txt>       进程守护（哨兵）：短命进程——扫工单里每个 profile，
                                                                  有未完成 run 且锁空闲才拉起，处理完即退出（自动销毁）；
                                                                  配合计划任务每 10 分钟触发 → 独立于 agent 沙箱，
                                                                  没任务不空转；红灯(FAILED)不自动重跑（修输入是人工领域）
                  prodline init --projectRoot <根> --slug <ascii名> --repo <守护启动器仓库>
                                                                  新项目一键接入（目录树+守护三件套）
                  prodline help | --help | -h                     显示本帮助
                  未知子命令一律退出码 2。
                """);
    }
}
