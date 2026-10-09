package prodline.plugins;

import prodline.kernel.Capability;
import prodline.util.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 事件图谱门禁（2026-10-09，借鉴 Toonflow「章节事件图谱」：改编按事件调上下文，而不是重读长文本）。
 *
 * novel-events.json 约定（模块一「创意→小说」的收官交接物）：
 *   { "novel": "书名", "events": [ { "id": "ev01", "chapter": 3, "title": "...", "summary": "...", "chars": ["角色名"] } ] }
 *
 * 三种用法（按传入的可选参数自动组合）：
 *   ① 只传 eventsFile：图谱本体结构校验（模块一收官阶段用）——
 *      events 非空 / 事件是对象 / id 非空且唯一 / chapter 为正整数 / chars 全是合法字符串。
 *   ② 传 storyboard（模块二每集开工前用）：分镜溯源核验——每镜必须声明 events（事件 id 清单），
 *      且引用必须落在图谱内。缺声明或引到不存在的 id 都 FAIL（fail-closed：「改编自哪段」不许悬空）。
 *      没被任何镜头引用的事件记入 uncovered（分集产线每集只覆盖一个子集，属正常，只记账不拦）。
 *   ③ 传 episodePlan（分集地图模式）：{ "episodes": [ { "ep": 1, "events": ["ev01"], "dropped": ["ev09"] } ] }——
 *      每个事件要么分给某集、要么显式 drop，两者都没交代 = uncovered → FAIL（「没用的必须交代」，与剪辑单同哲学）。
 *      同一事件分给两集也 FAIL（重复改编）。
 *
 * 关系数据模型：校验通过的引用关系以 relations 边表落入台账（shot→event / episode→event），
 * 供后续关系级查询与断链检测——这是借鉴 Toonflow 的「关系模型」落地件之一。
 * 纯静态解析，零正则（本机 JDK 正则不可信，见 README）。
 */
public final class EventGraph {

    private EventGraph() {}

    /** args: { eventsFile, storyboard?, episodePlan? } */
    public static Capability.ActionResult check(Map<String, Object> args) {
        String efArg = Json.strOr(args, "eventsFile", null);
        if (efArg == null || efArg.isBlank()) return Capability.ActionResult.fail(Map.of("why", "缺少必填参数 eventsFile"));
        Path ef = Path.of(efArg);
        if (!Files.exists(ef)) return Capability.ActionResult.fail(Map.of("why", "事件图谱文件不存在: " + efArg));
        Map<String, Object> doc;
        try {
            doc = Json.parseObj(Files.readString(ef));
        } catch (Exception e) {
            return Capability.ActionResult.fail(Map.of("why", "事件图谱解析失败: " + efArg + " → " + e));
        }

        List<String> errors = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> relations = new ArrayList<>();

        // ① 图谱本体：events 非空 + 事件结构合法 + id 唯一
        List<Object> events = Json.arr(doc, "events");
        if (events.isEmpty()) {
            return Capability.ActionResult.fail(Map.of("why", "事件图谱为空（events 缺失或 0 条）——模块一必须先产出章节事件，模块二才有上下文可调"));
        }
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < events.size(); i++) {
            Object o = events.get(i);
            if (!(o instanceof Map<?, ?>)) {
                errors.add("events[" + i + "] 不是对象（图谱结构非法）: " + clip(o));
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> ev = (Map<String, Object>) o;
            Object id = ev.get("id");
            if (id == null || String.valueOf(id).isBlank()) {
                errors.add("events[" + i + "] 缺 id（图谱结构非法）");
                continue;
            }
            String idStr = String.valueOf(id);
            if (!ids.add(idStr)) errors.add("事件 id 重复: " + idStr);
            Object ch = ev.get("chapter");
            if (!(ch instanceof Number cn) || cn.longValue() < 1) {
                errors.add("事件 " + idStr + " 缺 chapter 或不是正整数（结构非法）");
            }
            if (ev.get("chars") instanceof List<?> cs) {
                for (Object c : cs) {
                    if (c == null || String.valueOf(c).isBlank()) {
                        errors.add("事件 " + idStr + " 的 chars 含空元素（结构非法）");
                        break;
                    }
                }
            }
        }
        out.put("events", ids.size());
        if (doc.get("novel") != null) out.put("novel", String.valueOf(doc.get("novel")));

        // ② 分镜溯源：每镜必须声明 events，且引用必须落在图谱内
        String sbArg = Json.strOr(args, "storyboard", null);
        Set<String> referenced = new HashSet<>();
        if (sbArg != null && !sbArg.isBlank()) {
            Path sb = Path.of(sbArg);
            if (!Files.exists(sb)) {
                errors.add("分镜表不存在: " + sbArg);
            } else {
                Map<String, Object> sdoc;
                try {
                    sdoc = Json.parseObj(Files.readString(sb));
                } catch (Exception e) {
                    errors.add("分镜表解析失败: " + e);
                    sdoc = null;
                }
                if (sdoc != null) {
                    List<Object> shots = Json.arr(sdoc, "shots");
                    out.put("shots", shots.size());
                    for (int i = 0; i < shots.size(); i++) {
                        Object o = shots.get(i);
                        if (!(o instanceof Map<?, ?>)) continue;   // 结构非法由 G4/G0 记账，这里不重复报
                        @SuppressWarnings("unchecked")
                        Map<String, Object> shot = (Map<String, Object>) o;
                        Object sid = shot.get("id") == null ? ("#" + (i + 1)) : shot.get("id");
                        if (!(shot.get("events") instanceof List<?> els) || els.isEmpty()) {
                            errors.add("镜头 " + sid + " 缺 events 溯源（模块二约定：每镜必须声明改编自哪些事件）");
                            continue;
                        }
                        List<String> hit = new ArrayList<>();
                        for (Object e : els) {
                            String eid = String.valueOf(e);
                            if (!ids.contains(eid)) {
                                errors.add("镜头 " + sid + " 引用不存在的事件: " + eid + "（图谱里没有这个 id）");
                            } else {
                                hit.add(eid);
                                referenced.add(eid);
                            }
                        }
                        if (!hit.isEmpty()) {
                            Map<String, Object> edge = new LinkedHashMap<>();
                            edge.put("type", "shot-event");
                            edge.put("from", String.valueOf(sid));
                            edge.put("to", hit);
                            relations.add(edge);
                        }
                    }
                }
            }
            Set<String> uncovered = new HashSet<>(ids);
            uncovered.removeAll(referenced);
            out.put("uncovered", uncovered);
        }

        // ③ 分集地图：每个事件要么分给某集、要么显式 drop，不许悬空
        String planArg = Json.strOr(args, "episodePlan", null);
        if (planArg != null && !planArg.isBlank()) {
            Path pp = Path.of(planArg);
            if (!Files.exists(pp)) {
                errors.add("分集地图不存在: " + planArg);
            } else {
                Map<String, Object> pdoc;
                try {
                    pdoc = Json.parseObj(Files.readString(pp));
                } catch (Exception e) {
                    errors.add("分集地图解析失败: " + e);
                    pdoc = null;
                }
                if (pdoc != null) {
                    List<Object> eps = Json.arr(pdoc, "episodes");
                    if (eps.isEmpty()) errors.add("分集地图为空（episodes 缺失或 0 条）");
                    Set<String> assigned = new HashSet<>();
                    for (int i = 0; i < eps.size(); i++) {
                        Object o = eps.get(i);
                        if (!(o instanceof Map<?, ?>)) {
                            errors.add("episodes[" + i + "] 不是对象（地图结构非法）: " + clip(o));
                            continue;
                        }
                        @SuppressWarnings("unchecked")
                        Map<String, Object> ep = (Map<String, Object>) o;
                        String epName = ep.get("ep") == null ? ("#" + (i + 1)) : String.valueOf(ep.get("ep"));
                        List<String> refs = validIds(ep.get("events"), "第" + epName + "集", ids, errors);
                        for (String r : refs) {
                            if (!assigned.add(r)) errors.add("事件 " + r + " 被分给多集（重复改编）: 含第" + epName + "集");
                            Map<String, Object> edge = new LinkedHashMap<>();
                            edge.put("type", "episode-event");
                            edge.put("from", epName);
                            edge.put("to", r);
                            relations.add(edge);
                        }
                        for (String d : validIds(ep.get("dropped"), "第" + epName + "集(drop)", ids, errors)) {
                            assigned.add(d);   // 显式交代（drop）也算覆盖
                        }
                    }
                    Set<String> uncovered = new HashSet<>(ids);
                    uncovered.removeAll(assigned);
                    if (!uncovered.isEmpty()) {
                        errors.add("分集地图有悬空事件（未分配也未显式 drop）: " + uncovered);
                    }
                    out.put("episodes", eps.size());
                }
            }
        }

        out.put("relations", relations);
        if (!errors.isEmpty()) {
            out.put("why", "事件图谱校验失败");
            out.put("errors", errors);
            return Capability.ActionResult.fail(out);
        }
        return Capability.ActionResult.pass(out);
    }

    /** 事件 id 清单字段的通用校验：必须是字符串数组且都落在图谱内（不存在即记账）。 */
    private static List<String> validIds(Object v, String owner, Set<String> ids, List<String> errors) {
        List<String> ok = new ArrayList<>();
        if (!(v instanceof List<?> els)) return ok;   // 允许缺省（无引用/无 drop）
        for (Object e : els) {
            String s = e == null ? "" : String.valueOf(e);
            if (s.isBlank()) {
                errors.add(owner + " 的事件清单含空元素（结构非法）");
                continue;
            }
            if (!ids.contains(s)) errors.add(owner + " 引用不存在的事件: " + s);
            else ok.add(s);
        }
        return ok;
    }

    private static String clip(Object o) {
        String s = String.valueOf(o);
        return s.length() > 50 ? s.substring(0, 50) + "…" : s;
    }
}
