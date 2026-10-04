package prodline.kernel;

import io.cordis4j.core.Context;
import prodline.util.Json;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 能力插件的装配上下文：cordis4j 内核（服务注册/注入）+ 事件总线 + 项目 profile + 本次运行目录。
 * 插件通过它：注册 action、取依赖服务、读配置、发事件。
 */
public final class CapabilityContext {

    private final Context cordis;
    private final EventBus bus;
    private final Map<String, Object> profile;
    private final Path runDir;
    private final Map<String, Capability.Action> actions = new LinkedHashMap<>();

    public CapabilityContext(Context cordis, EventBus bus, Map<String, Object> profile, Path runDir) {
        this.cordis = cordis;
        this.bus = bus;
        this.profile = profile;
        this.runDir = runDir;
    }

    /**
     * 向内核注册一个服务。重复注册同名服务 = 直接报错（静默覆盖 = 行为依赖装载顺序，禁止）。
     *
     * <p>⚠ 这条契约过去只写在注释里，而**它是假的**（清单第 10 条）：cordis4j 的
     * <code>provide(T)</code> 取 <code>service.getClass()</code> 作 ServiceKey 直接写入，
     * 重复时后写覆盖（javap 实证；<code>get(Class)</code> 返回第二个实例），没有任何报错。
     * 契约必须落在**能执行的地方**：先在同一个 key（<code>service.getClass()</code>，
     * 与 provide 的取 key 方式完全一致）上 find，命中即抛，不给覆盖的机会。
     */
    public <T> T provide(T service) {
        if (service == null) throw new IllegalArgumentException("provide(null)：服务实例不能为空");
        // find(Class) 内部就是 ServiceKey.of(service.getClass())，与 provide(T) 的键一致 ——
        // 换用别的键（如按接口）会漏判，那又变成"看起来查了"。
        java.util.Optional<?> existed = cordis.find(service.getClass());
        if (existed.isPresent()) {
            throw new IllegalStateException("重复注册服务: " + service.getClass().getName()
                    + "（cordis4j 会静默后写覆盖 ⇒ 行为依赖装载顺序，禁止）");
        }
        cordis.provide(service);
        return service;
    }

    /** 取依赖服务（requires() 已保证提供方先挂载）。 */
    public <T> T get(Class<T> type) {
        return cordis.get(type);
    }

    /** 注册本能力提供的 action（id 全局唯一，重复 = 报错）。 */
    public void registerAction(String id, Capability.Action a) {
        if (actions.putIfAbsent(id, a) != null) {
            throw new IllegalStateException("重复注册 action: " + id + "（静默覆盖=行为依赖装载顺序，禁止）");
        }
    }

    public Map<String, Capability.Action> actions() {
        return Collections.unmodifiableMap(actions);
    }

    public EventBus bus() { return bus; }
    public Map<String, Object> profile() { return profile; }
    public Path runDir() { return runDir; }

    // ── profile 快捷读取 ────────────────────────────────────────────────────
    public Map<String, Object> profileObj(String key) { return Json.obj(profile, key); }
    public String profileStr(String key) { return Json.str(profile, key); }
    public String profileStrOr(String key, String d) { return Json.strOr(profile, key, d); }
    public long profileLongOr(String key, long d) { return Json.longOr(profile, key, d); }
}
