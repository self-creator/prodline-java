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
        return Capability.ActionResult.pass(d);
    }
}
