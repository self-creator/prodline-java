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
            String from = Json.str(args, "from");
            String toDir = Json.str(args, "toDir");
            String name = Json.str(args, "name");
            Path src = Path.of(from);
            if (!Files.exists(src)) return Capability.ActionResult.fail(Map.of("why", "待归档文件不存在: " + from));
            try {
                Path dst = Path.of(toDir, name);
                Files.createDirectories(dst.getParent());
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
