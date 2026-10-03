import prodline.kernel.Capability;
import prodline.plugins.GatesPlugin;
import prodline.plugins.StoryboardGate;
import prodline.plugins.ReferenceGraph;
import prodline.util.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 临时验收脚本（验证 B3/B4/B5/B8/B9/B13/B14 的实际行为，不属于 src/，不进 build）。 */
public class VerifyGP2 {
    static int bad = 0;

    static void ok(String name, boolean cond, String detail) {
        System.out.println((cond ? "  [OK] " : "  [NO] ") + name + (detail == null ? "" : "  «" + detail + "»"));
        if (!cond) bad++;
    }

    public static void main(String[] a) throws Exception {
        Path dir = Files.createTempDirectory("gp2");

        // ── B3 引号外叙述层必须拦 ──────────────────────────────────────────
        Path text = dir.resolve("正文"); Files.createDirectories(text);
        Files.writeString(text.resolve("01.md"),
                "# 第一章 试刀\n\n他对读者说：\u201c这是钩子\u201d\n");
        var r3 = prodline.plugins.TomatoPlugin.pollution(Map.of("textDir", text.toString()));
        String v3 = String.valueOf(r3.data().get("violations"));
        ok("B3 引号外喊话不再漏检", Capability.ActionResult.FAIL.equals(r3.status())
                && v3.contains("对读者喊话"), v3);
        // 引号内台词仍豁免（不误报）
        Files.writeString(text.resolve("01.md"),
                "# 第一章 试刀\n\n\u201c我埋了个伏笔，各位主角都别急。\u201d\n");
        var r3b = prodline.plugins.TomatoPlugin.pollution(Map.of("textDir", text.toString()));
        ok("B3 引号内台词仍豁免", Capability.ActionResult.PASS.equals(r3b.status()),
                String.valueOf(r3b.data()));
        // 跨行台词续行不误报（行首即在引号内）
        Files.writeString(text.resolve("01.md"),
                "# 第一章 试刀\n\n\u201c这一章要埋伏笔，\n他接着说：各位主角别急。\u201d\n");
        var r3c = prodline.plugins.TomatoPlugin.pollution(Map.of("textDir", text.toString()));
        ok("B3 跨行台词续行不误报", Capability.ActionResult.PASS.equals(r3c.status()),
                String.valueOf(r3c.data()));

        // ── B4 〇 映射 ────────────────────────────────────────────────────
        String cn = "〇=" + prodline.plugins.TomatoPlugin.cnToInt("〇")
                + " 零=" + prodline.plugins.TomatoPlugin.cnToInt("零")
                + " 五=" + prodline.plugins.TomatoPlugin.cnToInt("五")
                + " 〇五=" + prodline.plugins.TomatoPlugin.cnToInt("〇五");
        ok("B4 〇→0（不是 1）、零/五不受影响",
                prodline.plugins.TomatoPlugin.cnToInt("〇") == 0
                        && prodline.plugins.TomatoPlugin.cnToInt("零") == 0
                        && prodline.plugins.TomatoPlugin.cnToInt("五") == 5, cn);

        // ── B5 镜号前缀碰撞 ───────────────────────────────────────────────
        Path shots = dir.resolve("shots"); Files.createDirectories(shots);
        Files.writeString(shots.resolve("sr1.mp4"), "x");
        Files.writeString(shots.resolve("sr1_extra.mp4"), "y");
        Path sb = dir.resolve("sb.json");
        Files.writeString(sb, "{\"shots\":[{\"id\":1,\"frames\":96}]}");
        var r5 = GatesPlugin.shotDurations(Map.of("shotsDir", shots.toString(),
                "storyboard", sb.toString(), "fps", 16L));
        ok("B5 sr1 vs sr1_extra 冲突 → FAIL 且点名", Capability.ActionResult.FAIL.equals(r5.status())
                && String.valueOf(r5.data().get("why")).contains("sr1_extra"), String.valueOf(r5.data()));

        // ── B13 fps<=0 ───────────────────────────────────────────────────
        Files.delete(shots.resolve("sr1_extra.mp4"));
        var r13 = GatesPlugin.shotDurations(Map.of("shotsDir", shots.toString(),
                "storyboard", sb.toString(), "fps", 0L));
        ok("B13 fps=0 → 显式 FAIL", Capability.ActionResult.FAIL.equals(r13.status())
                && String.valueOf(r13.data().get("why")).contains("fps"), String.valueOf(r13.data()));

        // ── B8 非法数值带上下文 ───────────────────────────────────────────
        String msg = "";
        try { Json.parse("{\"a\":1.2.3}"); } catch (Exception e) { msg = String.valueOf(e.getMessage()); }
        ok("B8 1.2.3 → 非法数值(带位置上下文)", msg.contains("非法数值") && msg.contains("1.2.3"), msg);

        // ── B9 素材戳不可读 → FAIL ────────────────────────────────────────
        Path sb2 = dir.resolve("sb2.json");
        Files.writeString(sb2, "{\"chars\":{\"甲\":\"锚\"},\"shots\":[{\"id\":1,\"visual\":\"v\",\"frames\":96,\"visualBasis\":\"x\"}]}");
        var r9 = StoryboardGate.check(Map.of("storyboard", sb2.toString()));
        ok("B9 正常表仍 PASS 且戳非 unreadable",
                Capability.ActionResult.PASS.equals(r9.status())
                        && String.valueOf(r9.data().get("storyboardStamp")).length() == 32,
                String.valueOf(r9.data()));
        // 戳不可读（Windows 独占锁模拟读失败）→ 必须 FAIL，不许拿占位串当已验收
        try (var ch = java.nio.channels.FileChannel.open(sb2, java.nio.file.StandardOpenOption.WRITE);
             var lock = ch.lock()) {
            var r9b = StoryboardGate.check(Map.of("storyboard", sb2.toString()));
            ok("B9 戳不可读 → FAIL（不是 unreadable 占位串）",
                    Capability.ActionResult.FAIL.equals(r9b.status())
                            && !String.valueOf(r9b.data()).contains("unreadable"),
                    String.valueOf(r9b.data()));
        } catch (Exception e) {
            System.out.println("  [跳过] B9 不可读分支：本机造不出读失败 (" + e + ")");
        }

        // ── B14 非对象元素 ────────────────────────────────────────────────
        Path sb3 = dir.resolve("sb3.json");
        Files.writeString(sb3, "{\"chars\":{\"甲\":\"锚\"},\"shots\":[\"我不是对象\"]}");
        var r14 = StoryboardGate.check(Map.of("storyboard", sb3.toString()));
        ok("B14 shots 非对象元素 → 明确报错(非 CCE)", Capability.ActionResult.FAIL.equals(r14.status())
                && String.valueOf(r14.data().get("errors")).contains("不是对象"), String.valueOf(r14.data()));

        Path sb4 = dir.resolve("sb4.json");
        Files.writeString(sb4, "{\"chars\":{},\"scenes\":[\"S1\"],\"shots\":[42]}");
        var r14b = ReferenceGraph.check(Map.of("storyboard", sb4.toString()));
        ok("B14 ReferenceGraph shots 非对象 → 明确报错(非 CCE)",
                Capability.ActionResult.FAIL.equals(r14b.status())
                        && String.valueOf(r14b.data().get("errors")).contains("不是对象"),
                String.valueOf(r14b.data()));

        Path edl = dir.resolve("edl.json");
        Files.writeString(edl, "{\"clips\":[7]}");
        Files.writeString(sb4, "{\"chars\":{},\"scenes\":[\"S1\"],\"shots\":[{\"id\":1}]}");
        var r14c = ReferenceGraph.check(Map.of("storyboard", sb4.toString(), "edl", edl.toString()));
        ok("B14 clips 非对象 → 明确报错(非 CCE)", Capability.ActionResult.FAIL.equals(r14c.status())
                && String.valueOf(r14c.data().get("errors")).contains("不是对象"), String.valueOf(r14c.data()));

        // ── B6 大输出不被截断 ─────────────────────────────────────────────
        Path big = dir.resolve("big.txt");
        StringBuilder sbBig = new StringBuilder();
        for (int i = 0; i < 60000; i++) sbBig.append("line-").append(i).append("-0123456789012345678901234567890123456789\n");
        Files.writeString(big, sbBig.toString());
        var out6 = prodline.util.Proc.run(List.of("cmd", "/c", "type", big.toString()), null, null, 60);
        long expect = Files.readString(big).replace("\r\n", "\n").length();
        ok("B6 子进程大输出不被截断", out6.code() == 0 && Math.abs(out6.out().length() - expect) < 4096,
                "code=" + out6.code() + " outLen=" + out6.out().length() + " expect≈" + expect);

        // ── B11 外来线程先调 dispatch 也必抛（且不污染后续合法分发） ──────
        prodline.kernel.EventBus bus = new prodline.kernel.EventBus();
        try {
            final boolean[] threw = {false};
            Thread foreign = new Thread(() -> {
                try { bus.dispatch(prodline.kernel.EventBus.Event.of("x", "r", Map.of())); }
                catch (IllegalStateException e) { threw[0] = true; }
            });
            foreign.start();
            foreign.join(3000);
            boolean[] got = {false};
            java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
            bus.on("t", e -> { got[0] = true; l.countDown(); });
            bus.publish(prodline.kernel.EventBus.Event.of("t", "r", Map.of()));
            boolean delivered = l.await(5, java.util.concurrent.TimeUnit.SECONDS) && got[0];
            ok("B11 外来线程先 dispatch 必抛，且合法 publish 仍能分发", threw[0] && delivered,
                    "threw=" + threw[0] + " delivered=" + delivered);
        } finally {
            bus.close();
        }

        System.out.println(bad == 0 ? "全部通过" : bad + " 项不符");
        if (bad != 0) System.exit(1);
    }
}
