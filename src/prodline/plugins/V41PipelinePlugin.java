package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;
import prodline.util.Proc;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 现有 Python 产线（v41_drama.py）的包装插件 —— 只包装，不改动（不动现有产线）。
 * gen（T2I→I2V→超分）/ audio（EdgeTTS 混音）/ final（拼接）三个 action，
 * 通过子进程 + V41_SB 环境变量把项目分镜表交给现有脚本；ComfyUI 探活失败即 FAIL（fail-closed）。
 */
public final class V41PipelinePlugin implements Capability {

    @Override public String name() { return "v41"; }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("v41.gen", args -> v41(ctx, "gen",
                List.of(String.valueOf(Json.longOr(args, "start", 1)))));
        ctx.registerAction("v41.audio", args -> v41(ctx, "audio", List.of()));
        ctx.registerAction("v41.final", args -> v41(ctx, "final", List.of()));
    }

    private Capability.ActionResult v41(CapabilityContext ctx, String sub, List<String> extra) {
        Map<String, Object> paths = ctx.profileObj("paths");
        String python = Json.str(paths, "python");
        String comfyuiDir = Json.str(paths, "comfyuiDir");
        String script = Json.str(paths, "v41Script");
        String storyboard = Json.str(paths, "storyboard");
        String url = Json.strOr(paths, "comfyuiUrl", "http://127.0.0.1:8188");
        String ffmpeg = Json.strOr(paths, "ffmpeg", "ffmpeg");

        // ① ComfyUI 探活（fail-closed：服务不在就别白等 30 分钟）
        try {
            HttpClient hc = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            HttpResponse<String> resp = hc.send(HttpRequest.newBuilder(URI.create(url + "/system_stats"))
                            .timeout(Duration.ofSeconds(4)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return Capability.ActionResult.fail(Map.of("why", "ComfyUI 不健康: HTTP " + resp.statusCode(), "url", url));
            }
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "ComfyUI 探活失败（服务未启动?）", "url", url,
                    "detail", String.valueOf(e.getMessage())));
        }

        // ② 子进程调现有产线（不动它，只传环境变量）
        List<String> cmd = new ArrayList<>(List.of(python, script, sub));
        cmd.addAll(extra);
        Path cwd = Path.of(comfyuiDir);
        long timeout = ctx.profileLongOr("timeoutSec", 14400);
        Proc.Out o = Proc.run(cmd, cwd, Map.of("V41_SB", storyboard), timeout);

        Map<String, Object> d = new LinkedHashMap<>();
        d.put("cmd", cmd.toString());
        d.put("exit", o.code());
        d.put("stderrTail", o.tail(15));
        if (o.code() != 0) {
            d.put("why", "v41 " + sub + " 退出码 " + o.code());
            return Capability.ActionResult.fail(d);
        }

        // ③ final：核验产物存在并实测时长/哈希（给 G3 用）
        String ef = Json.strOr(paths, "expectedFinal", null);
        if ("final".equals(sub) && ef != null) {
            Path f = Path.of(ef);
            if (!Files.exists(f)) {
                d.put("why", "final 声称成功但产物不存在: " + ef);
                return Capability.ActionResult.fail(d);
            }
            d.put("final", ef);
            d.put("md5", Proc.md5(f));
            d.put("durationSec", Proc.durationSec(ffmpeg, f));
        }
        return Capability.ActionResult.pass(d);
    }
}
