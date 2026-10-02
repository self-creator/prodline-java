package prodline.kernel;

import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

/**
 * 产线能力插件接口。一个能力 = 一个目录 = 一个实现。
 * 契约：
 *  - name() 全局唯一（重复 = 装配失败，绝不静默覆盖——行为不得依赖装载顺序）；
 *  - requires() 声明插件级依赖（顺序 + 必须存在），循环依赖直接报错；
 *  - apply() 里向 ctx 注册本能力提供的 action（id 全局唯一）与/或向 cordis 提供服务。
 */
public interface Capability {

    String name();

    default List<String> requires() { return List.of(); }

    void apply(CapabilityContext ctx);

    /** 工作流 stage 可调用的最小执行单元。 */
    interface Action {
        ActionResult run(Map<String, Object> args) throws Exception;
    }

    /** 执行结论。status ∈ PASS / FAIL / SKIP / ERROR —— 四态互异，缺一不可（fail-closed）。 */
    record ActionResult(String status, Map<String, Object> data) {
        public static final String PASS = "PASS";
        public static final String FAIL = "FAIL";
        public static final String SKIP = "SKIP";
        public static final String ERROR = "ERROR";

        public static ActionResult pass() { return new ActionResult(PASS, new LinkedHashMap<>()); }
        public static ActionResult pass(Map<String, Object> data) { return new ActionResult(PASS, data); }
        public static ActionResult fail(Map<String, Object> data) { return new ActionResult(FAIL, data); }
        public static ActionResult error(String why) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("why", why);
            return new ActionResult(ERROR, d);
        }
    }
}
