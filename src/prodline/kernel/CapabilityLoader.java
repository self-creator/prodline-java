package prodline.kernel;

import prodline.util.Proc;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 能力装载器：拓扑排序 → 按序挂载 → 单插件失败被隔离（依赖者连带跳过，其余照常）。
 * 装配清单本身坏掉（重名 / 循环依赖 / 依赖不存在）→ 整体报错（fail-closed）。
 */
public final class CapabilityLoader {
    private CapabilityLoader() {}

    public record InstallResult(String name, String status, String note) {
        public static final String INSTALLED = "INSTALLED";
        public static final String FAILED = "FAILED";
        public static final String SKIPPED = "SKIPPED";
    }

    /** 拓扑排序。重名 / 循环 / 依赖不存在 → IllegalStateException。 */
    public static List<Capability> topo(List<Capability> caps) {
        Map<String, Capability> byName = new LinkedHashMap<>();
        for (Capability c : caps) {
            if (byName.putIfAbsent(c.name(), c) != null) {
                throw new IllegalStateException("重复能力名: " + c.name() + "（静默覆盖=行为依赖装载顺序，禁止）");
            }
        }
        Map<String, Integer> mark = new HashMap<>();
        List<Capability> out = new ArrayList<>();
        for (Capability c : caps) visit(c, byName, mark, out, new ArrayDeque<>());
        return out;
    }

    private static void visit(Capability c, Map<String, Capability> byName,
                              Map<String, Integer> mark, List<Capability> out, Deque<String> path) {
        Integer m = mark.get(c.name());
        if (m != null) {
            if (m == 1) throw new IllegalStateException("循环依赖: " + String.join(" -> ", path) + " -> " + c.name());
            return;
        }
        path.addLast(c.name());
        mark.put(c.name(), 1);
        for (String r : c.requires()) {
            Capability d = byName.get(r);
            if (d == null) throw new IllegalStateException("能力 " + c.name() + " 依赖不存在的插件: " + r);
            visit(d, byName, mark, out, path);
        }
        mark.put(c.name(), 2);
        path.removeLast();
        out.add(c);
    }

    /** 按拓扑序挂载。返回逐个结果；FAILED 的能力其依赖者连带 SKIPPED。 */
    public static List<InstallResult> install(List<Capability> caps, CapabilityContext ctx) {
        List<Capability> ordered = topo(caps);
        Set<String> failed = new HashSet<>();
        List<InstallResult> res = new ArrayList<>();
        for (Capability c : ordered) {
            List<String> badDeps = c.requires().stream().filter(failed::contains).toList();
            if (!badDeps.isEmpty()) {
                failed.add(c.name());
                res.add(new InstallResult(c.name(), InstallResult.SKIPPED, "依赖失败: " + badDeps));
                continue;
            }
            try {
                c.apply(ctx);
                res.add(new InstallResult(c.name(), InstallResult.INSTALLED, ""));
            } catch (Exception e) {
                failed.add(c.name());
                res.add(new InstallResult(c.name(), InstallResult.FAILED, Proc.stack(e)));
            }
        }
        return res;
    }
}
