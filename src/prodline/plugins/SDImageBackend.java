package prodline.plugins;

import prodline.backend.BackendContracts.ImageBackend;
import prodline.kernel.Capability;
import prodline.util.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SD 图像后端适配器（阶段 0 延伸 · B1 对称）：把 sd.txt2img 单张出图能力包装为 {@link ImageBackend}。
 *
 * <p>设计要点（与 H3VideoBackend 对齐）：
 * <ul>
 *   <li>直接复用 {@link SDTxt2ImgPlugin#generate(Map)} 这条已验证的单张路径（含变量替换、
 *       占位符校验、旧产物 mtime 守卫、僵尸检测、产物收集），不重复实现、不改动其行为。</li>
 *   <li>ComfyUI 单 GPU 串行，submit 在此为「同步提交并执行」，执行完才返回 runId；
 *       poll 据此直接回报 succeeded / failed；download 把已落盘的主产物拷到 targetDir。</li>
 *   <li>真正的异步 + 跨后端容灾（FLUX.1-schnell / Qwen-Image）留待阶段 3/4；此处先把「可插拔」地基打好，
 *       使 profile 可用 {@code imageBackend: "sdxl"} 显式选后端、未来可一键切 FLUX 或双跑比对。</li>
 * </ul>
 *
 * <p>submit 的 request 字段与 {@code sd.txt2img} 对齐：
 * {@code comfyUrl, templatePath, outputDir, prompt, width, height, seed, steps, cfg,
 * ckpt, negative, prefix, timeoutSec, pollSec, zombieSec}。
 */
public final class SDImageBackend implements ImageBackend {

    /** runId(prompt_id) → 主产物绝对路径（download 用）。 */
    private static final ConcurrentHashMap<String, String> MAIN_PATH = new ConcurrentHashMap<>();

    @Override public String name() { return "sdxl"; }

    @Override public String submit(Map<String, Object> request) throws Exception {
        Map<String, Object> args = new LinkedHashMap<>(request);
        Capability.ActionResult res = SDTxt2ImgPlugin.generate(args);
        if (!Capability.ActionResult.PASS.equals(res.status())) {
            Map<String, Object> o = res.data();
            throw new IllegalStateException("SD 后端提交失败："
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
