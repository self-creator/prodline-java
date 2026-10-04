package prodline.plugins;

import prodline.kernel.Capability;
import prodline.kernel.CapabilityContext;
import prodline.util.Json;
import prodline.util.Proc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 剪辑单插件（59 号报告 §5-⑤，协议借鉴 oh-story-dsh /short-drama-edit）：
 *   拼接顺序不再硬编码在产线里，由项目侧《剪辑单.json》声明——
 *   镜头顺序 / 接镜匹配 / 未采用镜头交代（"没用上的镜头必须写明"，否则 FAIL）。
 *
 * actions:
 *   edit.validateEdl —— 只校验（引用完整性：文件存在 / 无重复 / 未采用镜头全交代）
 *   edit.assemble    —— 校验通过后按剪辑单重编码拼接 + 混音出成片
 *
 * ⚠ 本机 JDK 正则不可信（见 README）：文件名识别用 前缀+数字中缀+后缀 手工解析。
 * ⚠ concat 必须重编码（-c copy 丢时间戳——EP1 v1 实测教训），音频用已有混音轨 mux。
 */
public final class EditPlugin implements Capability {

    @Override public String name() { return "edit"; }

    @Override public void apply(CapabilityContext ctx) {
        ctx.registerAction("edit.validateEdl", EditPlugin::validateEdl);
        ctx.registerAction("edit.assemble", EditPlugin::assemble);
        // 2026-10-04 全量搬迁补齐：从队列生成 shots 清单（质检的身份/台词真值源）
        ctx.registerAction("edit.manifest", EditPlugin::manifest);
    }

    // ── edit.manifest：从队列生成 shots 清单 ──────────────────────────────
    // 身份门与台词门都要拿它当真值源——没有清单，门禁只能靠文件名猜，猜错就是假 PASS。
    // args: { python, pluginsDir, projectRoot?, queue, out?, timeoutSec? }
    public static Capability.ActionResult manifest(Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        String q = Json.strOr(args, "queue", null);
        if (q == null || q.isEmpty()) {
            d.put("why", "edit.manifest 需要 queue（队列 JSON）——清单是质检的真值源，不能靠猜");
            return Capability.ActionResult.fail(d);
        }
        if (!Files.isRegularFile(Path.of(q))) {
            d.put("why", "找不到队列 JSON：" + q);
            return Capability.ActionResult.fail(d);
        }
        return ScriptBridge.run(args, "_mk_manifest.py", new String[][]{
                {"queue", "--queue", "s"},
                {"out", "--out", "s"},
        }, 900, "清单生成失败");
    }

    // ── EDL 解析与校验 ──────────────────────────────────────────────────────
    // 剪辑单.json: { "clips": [{"shot":1,...}], "unusedShots": [int...], "接镜匹配": "无", ... }
    record Clip(int shot, Path file) {}

    /** 解析并校验剪辑单。返回错误清单（空=通过）与解析出的 clip 表。 */
    record EdlCheck(List<String> errors, List<Clip> clips) {}

    static EdlCheck validateInternal(Path edl, Path clipsDir, String prefix, String suffix) {
        List<String> errors = new ArrayList<>();
        List<Clip> clips = new ArrayList<>();
        Map<String, Object> doc;
        try {
            doc = Json.parseObj(Files.readString(edl));
        } catch (Exception e) {
            return new EdlCheck(List.of("剪辑单读取/解析失败: " + e), clips);
        }
        Set<Integer> seen = new HashSet<>();
        for (Object o : Json.arr(doc, "clips")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) o;
            int shot = (int) Json.longOr(m, "shot", -1);
            if (shot <= 0) { errors.add("clips 里有非法 shot 号: " + m); continue; }
            if (!seen.add(shot)) errors.add("镜头重复: shot " + shot + " 在剪辑单出现多次");
        }
        if (seen.isEmpty()) { errors.add("剪辑单 clips 为空"); return new EdlCheck(errors, clips); }

        // 目录实存镜头集合（前缀+数字中缀+后缀 手工解析，零正则）
        Map<Integer, Path> found = new LinkedHashMap<>();
        try (Stream<Path> ls = Files.list(clipsDir)) {
            ls.filter(Files::isRegularFile).forEach(f -> {
                String n = f.getFileName().toString();
                if (!n.startsWith(prefix) || !n.endsWith(suffix)) return;
                String mid = n.substring(prefix.length(), n.length() - suffix.length());
                int us = mid.indexOf('_');
                String num = us >= 0 ? mid.substring(0, us) : mid;
                if (num.isEmpty() || !num.chars().allMatch(Character::isDigit)) return;
                Path prev = found.putIfAbsent(Integer.parseInt(num), f);
                // ★ 2026-10-04：同号多文件（sr01_00001.mp4 与 sr01_00002.mp4 都解析成镜号 1）
                //   旧行为是 putIfAbsent 保留 **Files.list 枚举顺序里的第一个** —— 选择不确定，
                //   可能拿旧 take 出片而全链 PASS。同号多文件一律 FAIL，要求人工清理。
                if (prev != null) {
                    errors.add("镜号 " + num + " 在 clipsDir 里有多个候选文件："
                            + prev.getFileName() + " / " + f.getFileName()
                            + "（同号多文件会让选片不确定：可能拿旧 take 出片而全链 PASS）→ 请人工清理只留一个");
                }
            });
        } catch (Exception e) {
            errors.add("clipsDir 读取失败: " + e);
            return new EdlCheck(errors, clips);
        }

        // ① 每个用到的镜头必须存在
        for (Integer shot : seen) {
            Path f = found.get(shot);
            if (f == null) errors.add("剪辑单用到镜头 " + shot + "，但 clipsDir 里没有对应文件");
            else clips.add(new Clip(shot, f));
        }
        // ② 未采用镜头必须交代（协议借鉴 oh-story-dsh 0.1.7）：实存 − 已用 − 已交代未采用 = 空集
        List<Integer> declaredUnused = new ArrayList<>();
        for (Object o : Json.arrOr(doc, "unusedShots")) {
            if (o instanceof Number nn) declaredUnused.add(nn.intValue());
            else errors.add("unusedShots 里有非数字项: " + o);
        }
        for (Integer s : declaredUnused) {
            if (!found.containsKey(s)) errors.add("未采用镜头交代了不存在的镜头: " + s);
            if (seen.contains(s)) errors.add("镜头 " + s + " 既在 clips 又在 unusedShots");
        }
        for (Integer s : found.keySet()) {
            if (!seen.contains(s) && !declaredUnused.contains(s)) {
                errors.add("素材镜头 " + s + " 既未采用也未在 unusedShots 交代（借鉴 oh-story-dsh 规则：没用上的必须写明）");
            }
        }
        clips.sort((a, b) -> {
            // 按剪辑单出现顺序（clips 数组序）——重新按 doc 顺序排
            return Integer.compare(indexOfShot(doc, a.shot()), indexOfShot(doc, b.shot()));
        });
        return new EdlCheck(errors, clips);
    }

    private static int indexOfShot(Map<String, Object> doc, int shot) {
        List<Object> arr = Json.arr(doc, "clips");
        for (int i = 0; i < arr.size(); i++) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) arr.get(i);
            if ((int) Json.longOr(m, "shot", -1) == shot) return i;
        }
        return Integer.MAX_VALUE;
    }

    // ── actions ────────────────────────────────────────────────────────────
    // args: { edl, clipsDir, clipPrefix="sr", clipSuffix=".mp4" }
    public static Capability.ActionResult validateEdl(Map<String, Object> args) {
        Path edl = Path.of(Json.str(args, "edl"));
        Path dir = Path.of(Json.str(args, "clipsDir"));
        if (!Files.exists(edl)) return Capability.ActionResult.fail(Map.of("why", "剪辑单不存在: " + edl));
        if (!Files.isDirectory(dir)) return Capability.ActionResult.fail(Map.of("why", "clipsDir 不存在: " + dir));
        EdlCheck c = validateInternal(edl, dir,
                Json.strOr(args, "clipPrefix", "sr"), Json.strOr(args, "clipSuffix", ".mp4"));
        if (!c.errors().isEmpty()) {
            List<Object> errs = new ArrayList<>(c.errors());
            return Capability.ActionResult.fail(Map.of("why", "剪辑单校验失败", "errors", errs));
        }
        return Capability.ActionResult.pass(Map.of("clips", c.clips().size()));
    }

    // args: { edl, clipsDir, clipPrefix, clipSuffix, audio, ffmpeg, out }
    public static Capability.ActionResult assemble(Map<String, Object> args) {
        String ffmpeg = Json.strOr(args, "ffmpeg", "ffmpeg");
        Path edl = Path.of(Json.str(args, "edl"));
        Path dir = Path.of(Json.str(args, "clipsDir"));
        Path audio = Path.of(Json.str(args, "audio"));
        Path out = Path.of(Json.str(args, "out"));

        EdlCheck c = validateInternal(edl, dir,
                Json.strOr(args, "clipPrefix", "sr"), Json.strOr(args, "clipSuffix", ".mp4"));
        if (!c.errors().isEmpty()) {
            return Capability.ActionResult.fail(Map.of("why", "剪辑单校验失败", "errors", c.errors()));
        }
        if (!Files.exists(audio)) return Capability.ActionResult.fail(Map.of("why", "混音轨不存在: " + audio));
        List<Clip> clips = c.clips(); // 已按剪辑单顺序

        // ① 重编码拼接（concat 滤镜；-c copy 丢时间戳——实测教训，禁用）
        List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-y"));
        for (Clip clip : clips) cmd.addAll(List.of("-i", clip.file().toString()));
        StringBuilder fc = new StringBuilder();
        for (int i = 0; i < clips.size(); i++) fc.append('[').append(i).append(":v]");
        fc.append("concat=n=").append(clips.size()).append(":v=1:a=0[v]");
        Path nosound = out.resolveSibling(out.getFileName() + ".nosound.mp4");
        cmd.addAll(List.of("-filter_complex", fc.toString(), "-map", "[v]",
                "-c:v", "libx264", "-preset", "veryfast", "-crf", "19", "-an", nosound.toString()));
        Proc.Out o1 = Proc.run(cmd, null, null, 3600);
        if (o1.code() != 0 || !Files.exists(nosound)) {
            return Capability.ActionResult.fail(Map.of("why", "拼接失败 exit=" + o1.code(), "stderrTail", o1.errTail(12)));
        }
        // ② 混音
        // ★ 2026-10-04：旧命令带 `-shortest` —— 它的语义就是"以短的那路为准截断"，
        //   音轨短于画面时成片被砍尾，而退出码 0、文件存在、md5 照记 ⇒ 交付的是残片。
        //   现在去掉 -shortest，并显式断言成片时长与片段总时长一致
        //   （第 201 行早就把 videoSec 测出来了，却从没和谁比对过）。
        //   ⚠ 试过 `-af apad`（"把音轨补到与画面同长"），**实测跑飞**：与 `-c:v copy` 同用时
        //     apad 拿不到画面长度，会无限生成静音——15 秒写了 1.8MB 仍未结束（探针实证）。
        //     故不加 apad；音轨短于画面时尾段没有声音（画面完整），音轨长于画面时由下面的
        //     时长断言当场 FAIL。
        double sumClipSec = 0;
        List<String> clipDurs = new ArrayList<>();
        for (Clip clip : clips) {
            double cd = Proc.durationSec(ffmpeg, clip.file());
            sumClipSec += Math.max(0, cd);
            clipDurs.add(clip.shot() + "=" + round2(cd));
        }
        Proc.Out o2 = Proc.run(List.of(ffmpeg, "-y", "-i", nosound.toString(), "-i", audio.toString(),
                "-map", "0:v", "-map", "1:a", "-c:v", "copy", "-c:a", "aac", out.toString()),
                null, null, 1200);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("clips", clips.size());
        d.put("exit", o2.code());
        d.put("clipSec", clipDurs);
        d.put("sumClipSec", round2(sumClipSec));
        d.put("stderrTail", o2.errTail(10));
        if (o2.code() != 0 || !Files.exists(out)) {
            d.put("why", "混音/封装失败 exit=" + o2.code());
            return Capability.ActionResult.fail(d);
        }
        double videoSec = Proc.durationSec(ffmpeg, out);
        double tol = VoicePlugin.num(args.get("durationToleranceSec"), 0.5);
        d.put("final", out.toString());
        d.put("md5", Proc.md5(out));
        d.put("videoSec", round2(videoSec));
        if (sumClipSec > 0 && videoSec > 0 && Math.abs(videoSec - sumClipSec) > tol) {
            d.put("why", "成片时长 " + round2(videoSec) + "s 与片段总时长 " + round2(sumClipSec)
                    + "s 差 " + round2(Math.abs(videoSec - sumClipSec)) + "s > 容差 " + tol
                    + "s（音轨与画面长度不一致，交付的可能是被截断的残片）");
            return Capability.ActionResult.fail(d);
        }
        if (videoSec <= 0) {
            d.put("why", "成片时长测不出（ffmpeg 读不到 Duration）：" + out
                    + " —— 时长是判断「交付的是不是残片」的唯一依据，测不出不许放行");
            return Capability.ActionResult.fail(d);
        }
        Files0.deleteQuietly(nosound);
        return Capability.ActionResult.pass(d);
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }

    /** 尽力而为清理（只捕文件系统异常——宽捕获豁免的精确形态）。 */
    static final class Files0 {
        static void deleteQuietly(Path p) {
            try { Files.deleteIfExists(p); } catch (java.io.IOException ignored) { }
        }
        private Files0() {}
    }
}
