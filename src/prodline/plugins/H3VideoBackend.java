package prodline.plugins;

import prodline.backend.BackendContracts.VideoBackend;
import prodline.kernel.Capability;
import prodline.util.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * H3 视频后端适配器（阶段 0 · B1）：把 h3native 单镜出片能力包装为 {@link VideoBackend}。
 *
 * <p>设计要点：
 * <ul>
 *   <li>直接复用 {@link H3NativePlugin#generate(Map)} 这条已验证的单镜路径（含变量替换、
 *       占位符校验、autogrow 展平、旧产物守卫、mtime 新鲜度校验），不重复实现、不改动其行为。</li>
 *   <li>ComfyUI 单 GPU 串行，submit 在此为「同步提交并执行」，执行完才返回 runId；
 *       poll 据此直接回报 succeeded / failed；download 把已落盘的主产物拷到 targetDir。</li>
 *   <li>真正的异步 + 跨后端容灾（Wan / LTX）留待阶段 3/4；此处先把「可插拔」地基打好，
 *       使 profile 可用 {@code videoBackend: "h3"} 显式选后端、未来可一键切 Wan 或双跑比对。</li>
 * </ul>
 *
 * <p>submit 的 request 字段与 {@code h3native.generate} 对齐：
 * {@code comfyUrl, templatePath, vars{PROMPT,SEED,REF_IMAGE,PREFIX,...}, timeoutSec, pollSec,
 * outputDir|comfyuiOutputDir, mainProduct, zombieSec}。
 */
public final class H3VideoBackend implements VideoBackend {

    /** runId(prompt_id) → 主产物绝对路径（download 用）。 */
    private static final ConcurrentHashMap<String, String> MAIN_PATH = new ConcurrentHashMap<>();

    @Override public String name() { return "h3"; }

    @Override public String submit(Map<String, Object> request) throws Exception {
        Map<String, Object> args = new LinkedHashMap<>(request);
        Capability.ActionResult res = H3NativePlugin.generate(args);
        if (!Capability.ActionResult.PASS.equals(res.status())) {
            Map<String, Object> o = res.data();
            throw new IllegalStateException("H3 后端提交失败："
                    + o.getOrDefault("why", "未知原因") + " | " + o);
        }
        Map<String, Object> o = res.data();
        String pid = String.valueOf(o.get("prompt_id"));
        Object mp = o.get("mainProductPath");
        if (mp != null) MAIN_PATH.put(pid, String.valueOf(mp));
        return pid;
    }

    @Override public String poll(String runId) throws Exception {
        return MAIN_PATH.containsKey(runId) ? "succeeded" : "running";
    }

    @Override public Path download(String runId, Path targetDir) throws Exception {
        String src = MAIN_PATH.get(runId);
        if (src == null) return null;
        Path s = Path.of(src);
        if (!Files.isRegularFile(s)) return null;
        Files.createDirectories(targetDir);
        Path dst = targetDir.resolve(s.getFileName());
        Files.copy(s, dst, StandardCopyOption.REPLACE_EXISTING);
        return dst;
    }
}
