package prodline.util;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 子进程执行 + 媒体实测（ffmpeg/ffprobe）+ MD5。全部"实测，不猜"。 */
public final class Proc {
    private Proc() {}

    public record Out(int code, String out, String err) {
        public String tail(int lines) {
            String s = err.isBlank() ? out : err;
            String[] ls = s.split("\r?\n");
            StringBuilder b = new StringBuilder();
            for (int i = Math.max(0, ls.length - lines); i < ls.length; i++) b.append(ls[i]).append('\n');
            return b.toString().trim();
        }
    }

    public static Out run(List<String> cmd, Path cwd, Map<String, String> env, long timeoutSec) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (cwd != null) pb.directory(cwd.toFile());
            if (env != null) pb.environment().putAll(env);
            pb.redirectErrorStream(false);
            Process p = pb.start();
            StringBuilder so = new StringBuilder(), se = new StringBuilder();
            Thread t1 = pump(p.getInputStream(), so), t2 = pump(p.getErrorStream(), se);
            boolean fin = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!fin) {
                p.destroyForcibly();
                p.waitFor();
                t1.join(1000);
                t2.join(1000);
                return new Out(-999, so.toString(), se + "\n[prodline] 超时(" + timeoutSec + "s)已强杀");
            }
            // B6：进程已退出、流已 EOF，pump 会自然读完 —— 固定 2s 上限会在输出量大时
            // 截断（stderrTail 看不全、ffmpeg 解析拿不到 Duration 行）。
            joinPump(t1);
            joinPump(t2);
            return new Out(p.exitValue(), so.toString(), se.toString());
        } catch (Exception e) {
            return new Out(-998, "", stack(e));
        }
    }

    /** 等 pump 线程把流读完（带 10s 上限兜底：宁可截断也不hang死调用方）。 */
    private static void joinPump(Thread t) {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (t.isAlive() && System.currentTimeMillis() < deadline) {
            try { t.join(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
    }

    private static Thread pump(InputStream in, StringBuilder sb) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String l;
                while ((l = r.readLine()) != null) {
                    synchronized (sb) { sb.append(l).append('\n'); }
                }
            } catch (Exception ignored) { }
        });
        t.setDaemon(true);
        t.start();
        return t;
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
