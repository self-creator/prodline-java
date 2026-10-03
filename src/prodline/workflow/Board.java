package prodline.workflow;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 静态 HTML 看板：读台账投影 stage/门禁状态（无常驻服务——沙箱里常驻=静默死）。 */
public final class Board {

    private Board() {}

    public static String render(String runId, Map<String, String> statusByStage,
                                Map<String, Map<String, Object>> dataByStage,
                                List<String> limitations, List<String> anomalies) {
        StringBuilder b = new StringBuilder();
        b.append("<!DOCTYPE html><html><head><meta charset='utf-8'>")
         .append("<title>prodline 看板 ").append(esc(runId)).append("</title><style>")
         .append("body{font-family:'Microsoft YaHei',sans-serif;background:#14161a;color:#d8d5cc;margin:24px}")
         .append("h1{font-size:20px}h2{font-size:15px;margin:18px 0 8px}")
         .append("table{border-collapse:collapse;width:100%;font-size:13px}")
         .append("td,th{border:1px solid #2c2f36;padding:6px 10px;text-align:left}")
         .append(".PASS{color:#7fd67f}.FAIL{color:#ff7b72}.SKIP{color:#d3d36a}.RUNNING{color:#79b8ff}")
         .append(".warn{color:#e0b359}.mono{font-family:Consolas,monospace;font-size:12px}")
         .append("</style></head><body>");
        b.append("<h1>产线看板 · ").append(esc(runId)).append("</h1>");

        b.append("<h2>阶段状态</h2><table><tr><th>stage</th><th>status</th><th>数据</th></tr>");
        for (var e : statusByStage.entrySet()) {
            String st = e.getValue() == null ? "MISSING" : e.getValue();
            b.append("<tr><td class='mono'>").append(esc(e.getKey()))
             .append("</td><td class='").append(esc(st)).append("'>").append(esc(st))
             .append("</td><td class='mono'>");
            Map<String, Object> d = dataByStage.get(e.getKey());
            if (d != null) {
                for (var de : d.entrySet()) {
                    if ("status".equals(de.getKey())) continue;
                    String v = String.valueOf(de.getValue());
                    String cls = v.contains("UNVERIFIED") || de.getKey().toLowerCase().contains("warn")
                            ? "warn" : "mono";
                    b.append("<span class='").append(cls).append("'>").append(esc(de.getKey()))
                     .append("=").append(esc(trim(v, 160))).append("</span> ");
                }
            }
            b.append("</td></tr>");
        }
        b.append("</table>");

        b.append("<h2>本次没证明什么（limitations）</h2>");
        if (limitations.isEmpty()) b.append("<p>（无——所有可验项均已验）</p>");
        else {
            b.append("<ul>");
            for (String l : limitations) b.append("<li>").append(esc(l)).append("</li>");
            b.append("</ul>");
        }

        b.append("<h2>台账异常</h2>");
        if (anomalies.isEmpty()) b.append("<p>无</p>");
        else {
            b.append("<ul class='FAIL'>");
            for (String a : anomalies) b.append("<li>").append(esc(a)).append("</li>");
            b.append("</ul>");
        }
        b.append("</body></html>");
        return b.toString();
    }

    /** 渲染并落盘。返回输出路径。 */
    public static Path write(Path outHtml, String runId, Map<String, String> statusByStage,
                             Map<String, Map<String, Object>> dataByStage,
                             List<String> limitations, List<String> anomalies) throws Exception {
        if (outHtml.getParent() != null) Files.createDirectories(outHtml.getParent());
        Files.writeString(outHtml, render(runId, statusByStage, dataByStage, limitations, anomalies));
        // 写后读回校验
        if (!Files.readString(outHtml).contains(esc(runId))) {
            throw new IllegalStateException("看板写后读回不一致: " + outHtml);
        }
        return outHtml;
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static String trim(String s, int n) { return s.length() <= n ? s : s.substring(0, n) + "…"; }

}
