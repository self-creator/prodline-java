package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * h3native 插件 —— H3 原生 ComfyUI 线（2026-10-03 基准验证后接入引擎）。
 *
 * 背景（63 号报告）：本机 ONNX 分片流式管线 11.1 分钟/秒视频；H3 原生 ComfyUI
 * （int8_convrot + Turbo LoRA + EasyCache + --lowvram --disable-mmap）实测
 * 992s/124f@1344x768（10 步）/ 4 步阶梯更快 —— 单段 3~6 倍。
 *
 * action:
 *   h3native.generate —— 读项目侧 API 格式工作流模板（含 $TOKEN 占位），
 *     变量替换后 POST /prompt，轮询 /history 至完成，返回产物文件清单。
 *
 * args: {
 *   comfyUrl     ComfyUI 根（如 http://127.0.0.1:8188）
 *   templatePath API 字典式工作流 JSON（{"1":{"class_type":..,"inputs":{..}}, ...}，
 *                输入值里可含 $PROMPT / $SEED / $REF_IMAGE / $WIDTH / $HEIGHT /
 *                $LENGTH / $PREFIX 占位符）
 *   vars         { "PROMPT": "...", "SEED": 123, ... }（值转字符串后替换 $KEY）
 *   timeoutSec   总超时（默认 3600）
 *   pollSec      轮询间隔（默认 20，最小 1）
 * }
 * fail-closed：模板不存在 / HTTP 非 2xx / 执行 error / 超时 → FAIL。
 * 全程零正则（本机 JDK 正则引擎不可信，见 README）。
 */
public final class H3NativePlugin implements Capability {

    @Override public String name() { return "h3native"; }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("h3native.generate", H3NativePlugin::generate);
    }

    // ── h3native.generate ───────────────────────────────────────────────────
    public static Capability.ActionResult generate(Map<String, Object> args) {
        String url = Json.str(args, "comfyUrl");
        String tpl = Json.str(args, "templatePath");
        if (url.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "comfyUrl 缺失"));
        if (tpl.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "templatePath 缺失"));
        Path t = Path.of(tpl);
        if (!Files.isRegularFile(t)) return Capability.ActionResult.fail(Map.of("why", "工作流模板不存在: " + tpl));
        long timeout = Json.longOr(args, "timeoutSec", 3600);
        long poll = Math.max(1, Json.longOr(args, "pollSec", 20));

        // 变量替换（$KEY → 字符串值；纯文本替换，零正则）
        String text;
        try {
            text = Files.readString(t, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "模板读取失败: " + e));
        }
        List<String> applied = new ArrayList<>();
        if (args.get("vars") instanceof Map<?, ?> vars) {
            for (Map.Entry<?, ?> e : vars.entrySet()) {
                String k = "$" + e.getKey();
                if (text.contains(k)) applied.add(k);
                text = text.replace(k, String.valueOf(e.getValue()));
            }
        }
        Map<String, Object> workflow;
        try {
            workflow = Json.parseObj(text);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "替换后模板不是合法 JSON 对象: " + e));
        }
        if (workflow.isEmpty()) return Capability.ActionResult.fail(Map.of("why", "工作流模板为空"));
        // ISS-4（2026-10-03 首跑实证）：模板里的 `_` 前缀元数据键（如 _note）若混进 /prompt，
        // ComfyUI validate_prompt 遍历到字符串值直接 500 且报错不指向真因。fail-fast 点名 + 剥离。
        List<String> meta = new ArrayList<>();
        for (String k : new ArrayList<>(workflow.keySet())) {
            if (k.startsWith("_")) { meta.add(k); workflow.remove(k); }
        }
        for (var e : workflow.entrySet()) {
            if (!(e.getValue() instanceof Map)) {
                return Capability.ActionResult.fail(Map.of("why",
                        "模板节点 \"" + e.getKey() + "\" 不是对象（缺 class_type/inputs 结构）"));
            }
        }
        if (!meta.isEmpty()) System.out.println("[h3native] 模板元数据键已剥离（不进 /prompt）: " + meta);

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        try {
            // ① 提交
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("prompt", workflow);
            body.put("client_id", "prodline");
            HttpResponse<String> r1 = client.send(
                    HttpRequest.newBuilder(URI.create(url + "/prompt"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r1.statusCode() != 200) {
                return Capability.ActionResult.fail(Map.of("why",
                        "ComfyUI /prompt 返回 " + r1.statusCode() + ": " + clip(r1.body())));
            }
            String pid = String.valueOf(Json.parseObj(r1.body()).get("prompt_id"));
            if (pid == null || pid.isEmpty() || "null".equals(pid)) {
                return Capability.ActionResult.fail(Map.of("why", "ComfyUI 未返回 prompt_id: " + clip(r1.body())));
            }
            // ② 轮询 /history/{id} 至 completed/error
            long t0 = System.currentTimeMillis();
            Map<String, Object> entry = null;
            while (System.currentTimeMillis() - t0 < timeout * 1000) {
                Thread.sleep(poll * 1000);
                HttpResponse<String> r2 = client.send(
                        HttpRequest.newBuilder(URI.create(url + "/history/" + pid)).GET().build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (r2.statusCode() != 200) continue;
                Map<String, Object> h = Json.parseObj(r2.body());
                if (!(h.get(pid) instanceof Map)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> e = (Map<String, Object>) h.get(pid);
                Map<String, Object> st = e.get("status") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                boolean completed = Boolean.TRUE.equals(st.get("completed"));
                String str = String.valueOf(st.getOrDefault("status_str", ""));
                if (completed || "error".equals(str)) { entry = e; break; }
            }
            if (entry == null) {
                return Capability.ActionResult.fail(Map.of("why",
                        "超时（" + timeout + "s）未完成：prompt_id=" + pid));
            }
            Map<String, Object> st = entry.get("status") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            String str = String.valueOf(st.getOrDefault("status_str", ""));
            if (!Boolean.TRUE.equals(st.get("completed")) || "error".equals(str)) {
                return Capability.ActionResult.fail(Map.of("why",
                        "ComfyUI 执行失败（status=" + str + "）prompt_id=" + pid));
            }
            // ③ 收产物（outputs 里各节点的 gifs/images/video/audio 文件）
            List<String> files = new ArrayList<>();
            if (entry.get("outputs") instanceof Map<?, ?> outs) {
                for (Object ov : outs.values()) {
                    if (!(ov instanceof Map)) continue;
                    Map<?, ?> o = (Map<?, ?>) ov;
                    for (String key : new String[]{"gifs", "images", "video", "audio"}) {
                        if (!(o.get(key) instanceof List)) continue;
                        for (Object fv : (List<?>) o.get(key)) {
                            if (fv instanceof Map) {
                                Object fn = ((Map<?, ?>) fv).get("filename");
                                Object sub = ((Map<?, ?>) fv).get("subfolder");
                                if (fn != null) files.add((sub == null || String.valueOf(sub).isEmpty())
                                        ? String.valueOf(fn) : sub + "/" + fn);
                            }
                        }
                    }
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("prompt_id", pid);
            out.put("varsApplied", applied);
            out.put("files", files);
            if (files.isEmpty()) {
                out.put("why", "执行成功但未收集到产物文件");
                return Capability.ActionResult.fail(out);
            }
            return Capability.ActionResult.pass(out);
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "h3native 执行异常: " + e));
        }
    }

    private static String clip(String s) {
        return s == null ? "" : (s.length() > 300 ? s.substring(0, 300) + "…" : s);
    }
}
