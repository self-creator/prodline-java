package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;
import prodline.util.Proc;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * tomato 插件的"专家知识库"能力（2026-10-03 用户指令：专家打包进插件，写小说自动调用）。
 *
 * 知识库 vendored 在插件目录 knowledge/tomato/（SKILL.md + 52 份 references 七大组 + 22 个诊断脚本）。
 *
 *   tomato.knowledge —— 知识库在位校验 + 资源地图输出（A~G 组→文件清单 + 脚本清单）。
 *                        工作流里挂一个 stage，写作 agent 照单读对应组（B 组开书前/C 组写正文前）。
 *   tomato.tool      —— 白名单调用 scripts/ 下的诊断脚本（name 必须实存且纯 ASCII 标识符，
 *                        零正则手校；退出码非 0 即 FAIL，证据进台账）。
 *
 * 设计边界：方法论（怎么写好）是 LLM 侧的事——插件只负责"知识库在不在、工具跑没跑过"，
 * 不假装引擎会写作；写作 agent 读 references 的约定写进 README/61 号。
 */
public final class TomatoKnowledge {

    /** 插件内知识库根（相对仓库根；profile 可用 kbDir 覆盖）。 */
    static Path kbRoot(Map<String, Object> args) {
        String override = Json.strOr(args, "kbDir", null);
        if (override != null && !override.isBlank()) return Path.of(override);
        // 从本类位置回推仓库根：out/prodline/plugins → 仓库根（构建后）；源码态 src/prodline/plugins。
        // 旧实现只按**进程 CWD** 相对查找，与注释说的"从本类位置回推"不符：
        // 从别的目录启动（计划任务/keeper/别的 CWD）就找不到知识库，报"知识库缺失"其实是找错了地方。
        // 同款写法见 workflow/StandardFlows.java 的 CodeSource 定位。
        try {
            Path code = Path.of(TomatoKnowledge.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path base = Files.isDirectory(code) ? code : code.getParent();
            Path near = base.resolve("knowledge").resolve("tomato");
            if (Files.exists(near.resolve("SKILL.md"))) return near.toAbsolutePath().normalize();
            Path parent = base.getParent();
            if (parent != null) {
                Path up = parent.resolve("knowledge").resolve("tomato");
                if (Files.exists(up.resolve("SKILL.md"))) return up.toAbsolutePath().normalize();
            }
        } catch (Exception ignore) {
            // CodeSource 拿不到（非常规装载）：退回 CWD 相对查找，不在这里报错——路径非法由调用方 FAIL
        }
        for (Path candidate : List.of(Path.of("knowledge/tomato"), Path.of("../knowledge/tomato"))) {
            if (Files.exists(candidate.resolve("SKILL.md"))) return candidate.toAbsolutePath().normalize();
        }
        return Path.of("knowledge/tomato").toAbsolutePath().normalize();
    }

    /** kbDir 入参守卫：类型不符或路径非法 → FAIL+可读 why（不让 InvalidPathException 冒成 ERROR 栈）。 */
    private static Capability.ActionResult kbDirBad(Map<String, Object> args, Exception e) {
        return Capability.ActionResult.fail(Map.of("why",
                "kbDir 入参非法（应为字符串路径）: " + args.get("kbDir") + (e == null ? "" : " — " + e)));
    }

    // ── tomato.knowledge：在位校验 + 资源地图 ────────────────────────────────
    public static Capability.ActionResult knowledge(Map<String, Object> args) {
        Object kbArg = args.get("kbDir");
        if (kbArg != null && !(kbArg instanceof String)) return kbDirBad(args, null);
        Path root;
        try {
            root = kbRoot(args);
        } catch (RuntimeException e) {
            return kbDirBad(args, e);
        }
        if (!Files.exists(root.resolve("SKILL.md")))
            return Capability.ActionResult.fail(Map.of("why", "知识库缺失: " + root + "/SKILL.md 不存在"));
        int refs = 0, scripts = 0;
        List<String> groups = new ArrayList<>();
        Path refDir = root.resolve("references");
        if (Files.isDirectory(refDir)) {
            try (DirectoryStream<Path> ls = Files.newDirectoryStream(refDir)) {
                for (Path p : ls) {
                    if (p.toString().endsWith(".md")) refs++;
                    else if (Files.isDirectory(p)) {
                        // 分组目录（A组/B组…）：计组名与组内文件数
                        int n = 0;
                        try (DirectoryStream<Path> g = Files.newDirectoryStream(p)) {
                            for (Path g1 : g) if (g1.toString().endsWith(".md")) n++;
                        } catch (Exception ignore) { }
                        if (n > 0) { groups.add(p.getFileName() + "(" + n + ")"); refs += n; }
                    }
                }
            } catch (Exception e) {
                return Capability.ActionResult.fail(Map.of("why", "references 读取失败: " + e));
            }
        }
        Path scDir = root.resolve("scripts");
        List<String> tools = new ArrayList<>();
        if (Files.isDirectory(scDir)) {
            try (DirectoryStream<Path> ls = Files.newDirectoryStream(scDir, "*.py")) {
                for (Path p : ls) tools.add(p.getFileName().toString());
            } catch (Exception ignore) { }
        }
        scripts = tools.size();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kbRoot", root.toString());
        out.put("references", refs);
        out.put("refGroups", groups);
        out.put("scripts", scripts);
        out.put("readingConvention", "开书前读 B 组(爆款基因/选题)、写正文前读 C 组(开篇工艺)、长篇续航读 D 组；运营/合规问题查 F/G 组");
        if (refs == 0) return Capability.ActionResult.fail(Map.of("why", "知识库 references 为空: " + root));
        return Capability.ActionResult.pass(out);
    }

    // ── tomato.tool：白名单调用诊断脚本 ──────────────────────────────────────
    // args: { tool, args?(字符串列表), python?, timeoutSec?, kbDir? }
    public static Capability.ActionResult tool(Map<String, Object> args) {
        String name = Json.strOr(args, "tool", null);
        if (name == null || name.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺 tool 名"));
        Object kbArg = args.get("kbDir");
        if (kbArg != null && !(kbArg instanceof String)) return kbDirBad(args, null);
        // 白名单双保险：① 纯 ASCII 标识符手校（本机 GBK/正则坑）；② 文件必须实存于 scripts/
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean okChar = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!okChar) return Capability.ActionResult.fail(Map.of("why", "tool 名含非法字符: " + name));
        }
        Path root;
        try {
            root = kbRoot(args);
        } catch (RuntimeException e) {
            return kbDirBad(args, e);
        }
        Path script = root.resolve("scripts").resolve(name.endsWith(".py") ? name : name + ".py");
        if (!Files.exists(script)) return Capability.ActionResult.fail(Map.of("why", "脚本不存在: " + script));
        // 符号链接逃逸防护（V1 复检 DeepSeek）：规范化后必须仍在 scripts/ 真实目录内
        try {
            Path realScript = script.toRealPath();
            Path realScripts = root.resolve("scripts").toRealPath();
            if (!realScript.startsWith(realScripts))
                return Capability.ActionResult.fail(Map.of("why", "脚本规范化后越出 scripts/（疑似符号链接）: " + realScript));
        } catch (java.io.IOException e) {
            return Capability.ActionResult.fail(Map.of("why", "路径规范化失败: " + e));
        }
        String python = Json.strOr(args, "python", "python");
        List<String> cmd = new ArrayList<>();
        cmd.add(python);
        cmd.add(script.toString());
        for (Object o : Json.arrOr(args, "toolArgs")) cmd.add(String.valueOf(o));
        long timeout = Json.longOr(args, "timeoutSec", 300);
        Proc.Out o = Proc.run(cmd, root.resolve("scripts").toAbsolutePath(), null, timeout);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tool", name);
        out.put("exit", o.code());
        out.put("stdoutTail", o.tail(12));
        if (o.code() != 0) {
            out.put("why", "诊断脚本退出码 " + o.code());
            return Capability.ActionResult.fail(out);
        }
        return Capability.ActionResult.pass(out);
    }
}
