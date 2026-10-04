package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;
import prodline.util.Proc;
import prodline.workflow.Ledger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/** 归档插件：成片复制进项目侧目录，并写一条台账附注（产物流转留痕）。 */
public final class ArchivePlugin implements Capability {

    @Override public String name() { return "archive"; }

    @Override public java.util.List<String> requires() { return java.util.List.of("ledger"); }

    @Override public void apply(CapabilityContext ctx) {
        Ledger ledger = LedgerPlugin.get(ctx); // requires() 已保证 ledger 先挂载
        ctx.registerAction("archive.copy", args -> {
            String from = Json.strOr(args, "from", null);
            String toDir = Json.strOr(args, "toDir", null);
            String name = Json.strOr(args, "name", null);
            if (from == null || from.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 from"));
            if (toDir == null || toDir.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 toDir"));
            if (name == null || name.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 name"));
            Path src = Path.of(from);
            // 目录也能 exists()：不校验"是普通文件"的话，复制目录要么崩要么造出个半拉归档
            if (!Files.isRegularFile(src)) {
                return Capability.ActionResult.fail(Map.of("why", "待归档项不是已存在的普通文件: " + from));
            }
            try {
                // 归档目录是唯一出口：name 里带 ..\ 就能把文件写到归档目录之外（项目根/上层目录）。
                // 规范化后必须仍落在 toDir 之内才允许（dst 为绝对路径时 startsWith 同样会挡住）。
                Path root = Path.of(toDir).normalize();
                Path dst = root.resolve(name).normalize();
                if (!dst.startsWith(root)) {
                    return Capability.ActionResult.fail(Map.of("why",
                            "归档目标越出归档目录（name 含 .. 或绝对路径）: " + name + " → " + dst + "（必须落在 " + root + " 内）"));
                }
                // 同名归档默认拒绝：REPLACE_EXISTING 会**静默覆盖**旧产物且不留备份（旧产物直接没了）
                if (Files.exists(dst) && !Json.boolOr(args, "force", false)) {
                    return Capability.ActionResult.fail(Map.of("why",
                            "归档目标已存在，拒绝静默覆盖（旧产物会无备份消失）: " + dst + " —— 确实要覆盖请显式传 force=true"));
                }
                if (dst.getParent() != null) Files.createDirectories(dst.getParent());
                Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("to", dst.toString());
                d.put("md5", Proc.md5(dst));
                ledger.write(new LinkedHashMap<>(Map.of(
                        "kind", "note", "runId", String.valueOf(args.getOrDefault("runId", "")),
                        "stage", "archive", "note", "归档 " + dst)));
                return Capability.ActionResult.pass(d);
            } catch (Exception e) {
                return Capability.ActionResult.fail(Map.of("why", Proc.stack(e)));
            }
        });
    }
}
