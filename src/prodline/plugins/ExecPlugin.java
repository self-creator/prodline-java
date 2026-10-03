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
            Map<String, Object> sp = (Map<String, Object>) gm;
            String dir = Json.strOr(sp, "dir", "");
            String glob = Json.strOr(sp, "glob", "");
            long min = Json.longOr(sp, "min", 1);
            // min<=0 一律判非法：否则「统计出错返回 0」会被 0 阈值静默放行（GLM 复核指出）
            if (min < 1) {
                shortfall.add(String.format("dir=%s glob=%s 的 min=%d 非法（必须 ≥1）", dir, glob, min));
                continue;
            }
            Cnt cnt = countGlob(dir, glob);
            if (cnt.n < min) {
                shortfall.add(String.format("dir=%s glob=%s 实到 %d < 要求 %d%s",
                        dir, glob, cnt.n, min,
                        cnt.why.isEmpty() ? "" : "  〔统计异常：" + cnt.why + "〕"));
            }
        }
        if (!shortfall.isEmpty()) {
            d.put("why", "批量产出数量不足: " + shortfall);
            return Capability.ActionResult.fail(d);
        }
        return Capability.ActionResult.pass(d);
    }

    /** 一次目录清点结果：n = 命中条数，why = 为什么没清到（空串表示清点正常完成）。 */
    private record Cnt(long n, String why) {}

    /**
     * 统计目录下匹配 glob 的条目数。
     *
     * ⚠ 为什么连「为什么没清到」也要返回（2026-10-03 UAT 三家一致指出）：
     * 初版把权限不足 / IO 失败 / glob 模式非法 / 目录不存在**统一吞成 0**，
     * 于是失败原因只剩「数量不足」四个字 —— 是目录压根没生成、还是没权限读、
     * 还是通配写错了，完全不可分辨，而这三者的修法完全不同。fail-closed 的方向
     * 没错（判失败是对的），但**吞掉原因等于销毁现场** —— 与本轮「失败即删中间产物
     * 导致查无可查」是同一种反模式。
     */
    private static Cnt countGlob(String dir, String glob) {
        if (dir.isEmpty()) return new Cnt(0, "dir 为空");
        if (glob.isEmpty()) return new Cnt(0, "glob 为空");
        java.nio.file.PathMatcher pm;
        try {   // 显式校验模式的合法性，不再靠「抛异常→计 0」这种副作用
            pm = java.nio.file.FileSystems.getDefault().getPathMatcher("glob:" + glob);
        } catch (Exception e) {
            return new Cnt(0, "glob 模式非法: " + e.getClass().getSimpleName());
        }
        try {
            Path d = Path.of(dir);
            if (!Files.isDirectory(d)) return new Cnt(0, "目录不存在或不是目录");
            try (var stream = Files.newDirectoryStream(d)) {
                long n = 0;
                for (Path p : stream) if (pm.matches(p.getFileName())) n++;
                return new Cnt(n, "");
            }
        } catch (Exception e) {
            return new Cnt(0, "目录不可读/IO 失败: " + e.getClass().getSimpleName());
        }
    }
}
