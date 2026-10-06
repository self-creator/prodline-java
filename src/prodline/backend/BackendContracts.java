package prodline.backend;

import java.nio.file.Path;
import java.util.Map;

/**
 * 模型后端抽象契约（v2 立项 · 阶段 0 脚手架）。
 *
 * 目的：解耦 prodline 与具体视觉/图像模型，使 H3(Wan2.2/LTX-2.3/FLUX.1-schnell/Qwen-Image)
 * 等都能以可插拔的 Provider 形式接入，profile.json 通过 videoBackend/imageBackend 选择。
 * 参考：小云雀生态能力借鉴与系统补强规划 §5(B1) / 研发规划 §1。
 *
 * 设计约定（与现有引擎对齐）：
 *  - submit 返回后端 runId；poll 返回 queued/running/succeeded/failed；download 取产物到本地。
 *  - request 为通用 Map（具体 Provider 负责从 storyboard 的 Json 翻译：prompt / refs / seed / 尺寸）。
 *  - 本文件为纯新增契约，不修改任何在跑代码（H3NativePlugin 后续再包装实现本接口）。
 */
public final class BackendContracts {

    /** 视频后端（I2V / T2V）契约。 */
    public interface VideoBackend {
        /** 后端标识，用于 profile 选择，如 "h3" / "wan22" / "ltx23"。 */
        String name();

        /** 提交单镜生成任务，返回后端 runId。 */
        String submit(Map<String, Object> request) throws Exception;

        /** 轮询状态：queued / running / succeeded / failed。 */
        String poll(String runId) throws Exception;

        /** 成功后把产物下载/定位到 targetDir，返回产物文件绝对路径。 */
        Path download(String runId, Path targetDir) throws Exception;
    }

    /** 图像后端（T2I：角色定妆 / 场景 / 道具）契约。 */
    public interface ImageBackend {
        String name();

        /** 提交文生图任务，返回 runId。request 含 prompt / 类别(role|scene|prop) / 尺寸 / seed。 */
        String submit(Map<String, Object> request) throws Exception;

        String poll(String runId) throws Exception;

        Path download(String runId, Path targetDir) throws Exception;
    }

    /** 后端注册表（轻量内存注册，供 profile 按名取用）。持久化/恢复见规划 B2。 */
    public static final class Registry {
        private static final java.util.concurrent.ConcurrentHashMap<String, VideoBackend> VIDEO =
                new java.util.concurrent.ConcurrentHashMap<>();
        private static final java.util.concurrent.ConcurrentHashMap<String, ImageBackend> IMAGE =
                new java.util.concurrent.ConcurrentHashMap<>();

        public static void registerVideo(VideoBackend b) { VIDEO.put(b.name(), b); }
        public static void registerImage(ImageBackend b) { IMAGE.put(b.name(), b); }
        public static VideoBackend video(String name) { return VIDEO.get(name); }
        public static ImageBackend image(String name) { return IMAGE.get(name); }
    }

    private BackendContracts() {}
}
