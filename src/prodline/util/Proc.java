package prodline.util;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 子进程执行 + 媒体实测（ffmpeg/ffprobe）+ MD5。全部"实测，不猜"。 */
public final class Proc {
    private Proc() {}

    /**
     * 子进程输出保存上限（字符）。
     *
     * <p>★ 2026-10-04：旧写法把两个流**无上限**攒进 StringBuilder —— `ffmpeg -v debug`
     * 或逐帧打印的脚本单段能攒几十 MB，而 99% 的消费方只要 {@code tail(12)} 那十几行。
     * 改成环形缓冲只留尾部；丢弃量会写进文本，免得"输出凭空少了"又成一桩幽灵缺陷。
     * 上限取 1MB：媒体实测（durationSec / videoResolution）读的是 ffmpeg `-i` 的短输出，
     * 关键行（Duration/Video:）不会因为截断而丢。
     */
    private static final int MAX_CAPTURE_CHARS = 1 << 20;

    /**
     * 子进程结果。
     *
     * <p>★ 2026-10-04：{@code tail()} 旧实现是 {@code err.isBlank() ? out : err} ——
     * 只要脚本往 stderr 写一行，名为 stdoutTail 的字段就变成 stderr 的复制品。
     * 而多数门禁把结论打在 **stdout** ⇒ 台账里"为什么 FAIL"缺失，制造不可诊断的幽灵缺陷。
     * 新代码请明确用 {@link #outTail} / {@link #errTail}；{@code tail()} 只为兼容旧调用保留。
     */
    public record Out(int code, String out, String err) {
        /** stdout 的尾部 N 行（判据证据在 stdout 时用它）。 */
        public String outTail(int lines) { return lastLines(out, lines); }
        /** stderr 的尾部 N 行（异常/报错在 stderr 时用它）。 */
        public String errTail(int lines) { return lastLines(err, lines); }
        /** 旧语义的"混合尾巴"（err 非空取 err，否则取 out）——留作兼容，勿在新代码里用。 */
        public String tail(int lines) { return err.isBlank() ? lastLines(out, lines) : lastLines(err, lines); }
    }

    private static String lastLines(String s, int lines) {
        if (s == null || s.isEmpty()) return "";
        String[] ls = s.split("\r?\n");
        StringBuilder b = new StringBuilder();
        for (int i = Math.max(0, ls.length - lines); i < ls.length; i++) b.append(ls[i]).append('\n');
        return b.toString().trim();
    }

    /**
     * 停滞判据的观测目标（可选，{@code null} = 关闭，与旧行为完全一致）。
     *
     * <p>★ 2026-10-04：全链路超时都是"绝对耗时"，而长任务耗时浮动 2 倍是已知事实
     * （H3 单镜实测 992s 量级）⇒ 跑得慢但一直在推进的正常任务会被绝对阈值杀掉并记 FAIL。
     * 现在把「绝对上限」保留为**硬兜底**（超时仍是 -999），另加「停滞」这一更早的失败信号：
     * 连续 {@code stallSec} 秒观测不到任何推进（产物 mtime/size、目录条目变化）才杀，
     * 退出码 -997 并单独标注，与"跑太久"区分开。
     *
     * @param paths  观测路径（文件看 mtime+size，目录看 mtime+条目数+总大小）
     * @param stallSec 无推进多久算停滞；&le;0 表示不启用
     * @param label  写进 stderr 尾巴的说明（便于台账定位是哪条命令）
     */
    public record StallWatch(List<Path> paths, long stallSec, String label) {
        public static StallWatch of(long stallSec, String label, Path... paths) {
            return new StallWatch(List.of(paths), stallSec, label);
        }
    }

    public static Out run(List<String> cmd, Path cwd, Map<String, String> env, long timeoutSec) {
        return run(cmd, cwd, env, timeoutSec, null);
    }

    public static Out run(List<String> cmd, Path cwd, Map<String, String> env, long timeoutSec, StallWatch watch) {
        Process p = null;
        TailBuffer so = new TailBuffer(), se = new TailBuffer();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (cwd != null) pb.directory(cwd.toFile());
            if (env != null) pb.environment().putAll(env);
            pb.redirectErrorStream(false);
            p = pb.start();
            Thread t1 = pump(p.getInputStream(), so), t2 = pump(p.getErrorStream(), se);
            boolean fin;
            boolean stalled = false;
            if (watch != null && watch.stallSec() > 0) {
                long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
                long lastMove = System.currentTimeMillis();
                String sig = signature(watch.paths());
                while (true) {
                    fin = p.waitFor(1, TimeUnit.SECONDS);
                    if (fin) break;
                    long now = System.currentTimeMillis();
                    String cur = signature(watch.paths());
                    if (!cur.equals(sig)) { sig = cur; lastMove = now; }
                    else if (now - lastMove >= watch.stallSec() * 1000L) { stalled = true; break; }
                    if (now >= deadline) break;   // 硬兜底：落到下面的 !fin 分支
                }
            } else {
                fin = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            }
            if (!fin) {
                killTree(p);
                t1.join(1000);
                t2.join(1000);
                if (stalled) {
                    return new Out(-997, so.text(), se.text() + "\n[prodline] 停滞(" + watch.stallSec()
                            + "s 内观测不到任何推进)已杀进程树：" + watch.label());
                }
                return new Out(-999, so.text(), se.text() + "\n[prodline] 超时(" + timeoutSec + "s，绝对上限兜底)已杀进程树");
            }
            // B6：进程已退出、流已 EOF，pump 会自然读完 —— 固定 2s 上限会在输出量大时
            // 截断（stderrTail 看不全、ffmpeg 解析拿不到 Duration 行）。
            joinPump(t1);
            joinPump(t2);
            return new Out(p.exitValue(), so.text(), se.text());
        } catch (Exception e) {
            return new Out(-998, so.text(), stack(e));
        } finally {
            // ★ 2026-10-04：旧写法从不 close 两个流（泄漏文件句柄，长跑会攒住）
            if (p != null) {
                closeQuietly(p.getInputStream());
                closeQuietly(p.getErrorStream());
                closeQuietly(p.getOutputStream());
            }
        }
    }

    private static void closeQuietly(Closeable c) {
        try { if (c != null) c.close(); } catch (Exception ignore) { }
    }

    /**
     * 杀整棵进程树。
     *
     * <p>★ 2026-10-04：{@code destroyForcibly} 在 Windows 只做 TerminateProcess **直接子进程**，
     * 而本项目大量"python 脚本再起 ffmpeg/torch 子进程"的形态 ⇒ 孙进程活下来继续占
     * GPU/显存（"白烧 GPU"的成因之一）。超时/停滞一律先 taskkill /T /F /PID。
     */
    private static void killTree(Process p) {
        try {
            String os = String.valueOf(System.getProperty("os.name", ""));
            if (os.toLowerCase().contains("win")) {
                Process k = new ProcessBuilder("taskkill", "/T", "/F", "/PID", String.valueOf(p.pid()))
                        .redirectErrorStream(true).start();
                k.waitFor(10, TimeUnit.SECONDS);
            }
        } catch (Exception ignore) {
            // taskkill 不可用（非 Windows / 被策略拦）时退回直接杀，绝不因此不杀
        }
        try { p.destroyForcibly(); } catch (Exception ignore) { }
        try { p.waitFor(10, TimeUnit.SECONDS); } catch (Exception ignore) { }
    }

    /**
     * 观测目标的"推进签名"：文件 = mtime+size；目录 = mtime+条目数+总大小+**条目里的最新 mtime**。
     *
     * <p>⚠ 加上"条目里的最新 mtime"是实测逼出来的：只算"目录 mtime+总大小"时，
     * <b>原地重写同一个文件</b>（内容长度不变，如逐段覆盖同一个产物）在签名里完全看不出来，
     * 会被误判成停滞（本轮自检就复现了：写同一个文件 12 次 → 判 -997）。
     * 只扫顶层并设上限，避免每秒遍历大目录的代价。
     */
    private static String signature(List<Path> paths) {
        StringBuilder b = new StringBuilder();
        for (Path p : paths) {
            if (p == null) continue;
            try {
                if (Files.isDirectory(p)) {
                    long n = 0, size = 0, maxMtime = 0;
                    try (var ds = Files.newDirectoryStream(p)) {
                        for (Path c : ds) {
                            if (++n > 2000) break;      // 上限：日记级目录也不每秒全扫
                            try {
                                size += Files.size(c);
                                maxMtime = Math.max(maxMtime, Files.getLastModifiedTime(c).toMillis());
                            } catch (Exception ignore) { }
                        }
                    }
                    b.append(p).append('|').append(Files.getLastModifiedTime(p).toMillis())
                     .append('|').append(n).append('|').append(size).append('|').append(maxMtime).append(';');
                } else if (Files.exists(p)) {
                    b.append(p).append('|').append(Files.getLastModifiedTime(p).toMillis())
                     .append('|').append(Files.size(p)).append(';');
                } else {
                    // 观测目标还不存在（脚本尚未产出）：用父目录状态代替，避免"还没开始"被误当停滞
                    Path par = p.getParent();
                    if (par != null && Files.isDirectory(par)) {
                        b.append(par).append('|').append(Files.getLastModifiedTime(par).toMillis()).append(";(缺)");
                    }
                }
            } catch (Exception ignore) { }
        }
        return b.toString();
    }

    /** 等 pump 线程把流读完（带 10s 上限兜底：宁可截断也不hang死调用方）。 */
    private static void joinPump(Thread t) {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (t.isAlive() && System.currentTimeMillis() < deadline) {
            try { t.join(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
    }

    private static Thread pump(InputStream in, TailBuffer sb) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String l;
                while ((l = r.readLine()) != null) sb.append(l);
            } catch (Exception ignored) { }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** 只留尾部的输出缓冲（见 MAX_CAPTURE_CHARS）；丢弃量计入文本，便于解释"输出为什么少了"。 */
    private static final class TailBuffer {
        private final StringBuilder sb = new StringBuilder();
        private long dropped = 0;

        synchronized void append(String line) {
            sb.append(line).append('\n');
            if (sb.length() > MAX_CAPTURE_CHARS) {
                int cut = sb.length() - MAX_CAPTURE_CHARS / 2;
                int nl = sb.indexOf("\n", cut);
                if (nl < 0) nl = cut - 1;
                dropped += nl + 1;
                sb.delete(0, nl + 1);
            }
        }

        synchronized String text() {
            if (dropped == 0) return sb.toString();
            return "[prodline] 前 " + dropped + " 字符输出已丢弃（只留尾部 " + (MAX_CAPTURE_CHARS / 1024)
                    + "KB，防无上限攒内存）\n" + sb;
        }
    }

    /**
     * 媒体时长（秒）。⚠ 本机 JDK 被魔改：含捕获组的正则一律匹配失败 → 全程手工解析，零正则。
     * ffmpeg 对无输出文件的 -i 调用返回码非 0 属正常；读不到返回 -1（调用方必须当失败处理）。
     */
    public static double durationSec(String ffmpeg, Path f) {
        Out o = run(List.of(ffmpeg, "-hide_banner", "-i", f.toString()), null, null, 60);
        String s = o.err() + o.out();
        int i = s.indexOf("Duration:");
        if (i < 0) return -1;
        int a = i + "Duration:".length();
        while (a < s.length() && s.charAt(a) == ' ') a++;
        int e = a;
        while (e < s.length() && s.charAt(e) != '\n' && s.charAt(e) != ',') e++;
        String[] parts = s.substring(a, e).trim().split(":");
        if (parts.length != 3) return -1;
        try {
            // ⚠ 2026-10-04 修：分钟漏乘 60（00:01:15.97 被算成 16.97s）。
            // 影响面极大：G3 音画对齐门禁、subtitle 对齐守卫、voice.mix 实测都读这个值——
            // 成片 75.97s 曾被判成 16.97s，等于门禁一直在拿错数做判定。
            return Integer.parseInt(parts[0].trim()) * 3600
                    + Integer.parseInt(parts[1].trim()) * 60
                    + Double.parseDouble(parts[2].trim());
        } catch (Exception x) {
            return -1;
        }
    }

    /**
     * 第一个视频流的分辨率 "WxH"（手工扫描，禁正则——见 durationSec 注）；读不到返回 null。
     * <p>⚠ 2026-10-04 修：旧实现抓到的是 codec tag 的十六进制（如 avc1 / 0x31637661）而不是分辨率。
     * 现要求：左侧数字 ≥2 位（排除 "0x…"），且尺寸后面紧跟分隔符（, 空格 [ 或行尾）。
     */
    public static String videoResolution(String ffmpeg, Path f) {
        Out o = run(List.of(ffmpeg, "-hide_banner", "-i", f.toString()), null, null, 60);
        String s = o.err();
        int v = s.indexOf("Video:");
        if (v < 0) return null;
        int end = s.indexOf('\n', v);
        if (end < 0) end = s.length();
        int i = v;
        while (i < end) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                int j = i;
                while (j < end && s.charAt(j) >= '0' && s.charAt(j) <= '9') j++;
                if (j - i >= 2 && j < end && s.charAt(j) == 'x' && j + 1 < end && s.charAt(j + 1) >= '0' && s.charAt(j + 1) <= '9') {
                    int k = j + 1;
                    while (k < end && s.charAt(k) >= '0' && s.charAt(k) <= '9') k++;
                    char after = k < end ? s.charAt(k) : ',';
                    if (after == ',' || after == ' ' || after == '[' || after == '\r') {
                        return s.substring(i, k);
                    }
                }
                i = j;
            } else i++;
        }
        return null;
    }

    public static String md5(Path f) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            try (InputStream in = Files.newInputStream(f)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            StringBuilder b = new StringBuilder();
            for (byte x : md.digest()) b.append(String.format("%02x", x));
            return b.toString();
        } catch (Exception e) {
            return null;
        }
    }

    public static String stack(Exception e) {
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }
}
