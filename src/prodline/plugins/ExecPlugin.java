package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;
import prodline.util.Proc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通用自定义命令插件 —— 工作流"支持自定义"的官方出口。
 * 任何外部脚本/命令都能作为一个 stage 接进事件驱动工作流，不需要改引擎、不需要写 Java。
 */
public final class ExecPlugin implements Capability {

    @Override public String name() { return "exec"; }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("exec.run", ExecPlugin::runCmd);
    }

    /**
     * args:
     *   cmd          [必需] 命令列表
     *   cwd          [可选] 工作目录
     *   timeoutSec   [可选] 默认 600
     *   expectExists [可选] 命令成功后必须存在的文件/目录清单（缺一即 FAIL）
     *   expectGlobMin [可选] 「最少产出几个」断言，形如
     *                 [{"dir":"...", "glob":"*_deliver.mp4", "min":"21"}]
     *                 目录下匹配 glob 的条目少于 min 即 FAIL。
     *
     * ⚠ 为什么要有 expectGlobMin（2026-10-03 事故固化）：
     * 只靠 expectExists 查「目录在不在」会造出**假绿**——一个批次跑了 21 段、
     * 段段失败时目标目录照样存在，于是阶段判定 PASS，跑完才发现零交付，
     * 而 GPU 已经空烧了 75 分钟。批量产出必须断言**数量**，只断言存在是形同虚设。
     */
    static Capability.ActionResult runCmd(Map<String, Object> args) {
        List<String> cmd = new ArrayList<>();
        for (Object o : Json.arrOr(args, "cmd")) cmd.add(String.valueOf(o));
        if (cmd.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "exec.run 缺 cmd"));
        String cwd = Json.strOr(args, "cwd", null);
        long timeout = Json.longOr(args, "timeoutSec", 600);
        Path cwdPath = cwd == null ? null : Path.of(cwd);
        // per-stage 环境变量（如 UPSCALE_PROVIDER/UPSCALE_BIN/UPSCALE_MODEL），叠加在继承环境之上
        java.util.Map<String, String> envOverride = new java.util.LinkedHashMap<>();
        for (Object o2 : Json.arrOr(args, "env")) {
            String kv = String.valueOf(o2);
            int eq = kv.indexOf('=');
            if (eq > 0) envOverride.put(kv.substring(0, eq), kv.substring(eq + 1));
        }

        Proc.Out o = Proc.run(cmd, cwdPath, envOverride.isEmpty() ? null : envOverride, timeout);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("exit", o.code());
        d.put("stderrTail", o.tail(12));
        if (o.code() != 0) {
            d.put("why", "命令退出码 " + o.code());
            return Capability.ActionResult.fail(d);
        }
        List<String> missing = new ArrayList<>();
        for (Object f : Json.arrOr(args, "expectExists")) {
            if (!Files.exists(Path.of(String.valueOf(f)))) missing.add(String.valueOf(f));
        }
        if (!missing.isEmpty()) {
            d.put("why", "期望产物缺失: " + missing);
            return Capability.ActionResult.fail(d);
        }
        // 数量断言：批量阶段严禁「只对目录存在与否」放行（见头注事故说明）
        List<String> shortfall = new ArrayList<>();
        for (Object g : Json.arrOr(args, "expectGlobMin")) {
            if (!(g instanceof Map<?, ?> gm)) {
                shortfall.add("expectGlobMin 元素必须是对象: " + g);
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> spec = (Map<String, Object>) gm;
            String dir = Json.strOr(spec, "dir", "");
            String glob = Json.strOr(spec, "glob", "");
            long min = Json.longOr(spec, "min", 1);
            long cnt = countGlob(dir, glob);
            if (cnt < min) {
                shortfall.add(String.format("dir=%s glob=%s 实到 %d < 要求 %d", dir, glob, cnt, min));
            }
        }
        if (!shortfall.isEmpty()) {
            d.put("why", "批量产出数量不足: " + shortfall);
            return Capability.ActionResult.fail(d);
        }
        return Capability.ActionResult.pass(d);
    }

    /** 统计目录下匹配 glob 的条目数；目录不存在或不可读返回 0（fail-closed：宁可判少也不猜）。 */
    private static long countGlob(String dir, String glob) {
        if (dir.isEmpty() || glob.isEmpty()) return 0;
        try {
            Path d = Path.of(dir);
            if (!Files.isDirectory(d)) return 0;
            java.nio.file.PathMatcher pm =
                    java.nio.file.FileSystems.getDefault().getPathMatcher("glob:" + glob);
            try (var stream = Files.newDirectoryStream(d)) {
                long n = 0;
                for (Path p : stream) if (pm.matches(p.getFileName())) n++;
                return n;
            }
        } catch (Exception e) {
            return 0;
        }
    }
}
