package com.huawei.hisi.archdiagnosis.service;

import com.huawei.hisi.ram.kg.GraphFreshness;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把图谱给的条目过一遍源码（F11 / F15）：
 * <ul>
 *   <li>所属的类在当前源码里已经不存在的，去掉并计数、留举例——图谱过期时，架构诊断以前会拿已删除的类扣分；</li>
 *   <li>包名是空的补上——图库里 Method / Class 节点的 packageName 没有填，查询里又 coalesce 成了空串，
 *       报告里「包」一列是空的。类名是全限定名的直接从类名切；只有简单名的从源码的 package 声明补。</li>
 * </ul>
 * 源码扫描不适用（不是 Java 仓库、目录不可读）时不过滤；包名能从全限定名切出来的照补。
 */
final class GraphItemRefresher {

    private final SourceArchitectureScanner.Result scan;
    private int filtered;
    private int backfilled;
    /** 去掉的条目涉及的类（外层类名）→ 举例用的标签；同一个类只举一次，优先带方法名的（更具体） */
    private final Map<String, String> exampleByClass = new LinkedHashMap<>();
    private final Set<String> missingClasses = new LinkedHashSet<>();
    private final Set<String> removedNames = new LinkedHashSet<>();

    GraphItemRefresher(SourceArchitectureScanner.Result scan) {
        this.scan = scan;
    }

    /** 一个 {@code {items: [...], thresholds: ...}} 信封：只动 items，其余原样。 */
    Map<String, Object> envelope(Map<String, Object> envelope) {
        if (envelope == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>(envelope);
        out.put("items", items(envelope.get("items"), "className"));
        return out;
    }

    /** 一串条目；{@code classKey} 是类名所在的键（一般是 className，分层违规里是 source）。 */
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> items(Object raw, String classKey) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                Map<String, Object> kept = refresh((Map<String, Object>) m, classKey);
                if (kept != null) {
                    out.add(kept);
                }
            }
        }
        return out;
    }

    /** 类级度量 {@code {godClasses: [...], hubClasses: [...], thresholds: {...}}}。 */
    Map<String, Object> classMetrics(Map<String, Object> metrics) {
        if (metrics == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>(metrics);
        out.put("godClasses", items(metrics.get("godClasses"), "className"));
        out.put("hubClasses", items(metrics.get("hubClasses"), "className"));
        return out;
    }

    /**
     * 类调用图 {@code {nodes: [{className, packageName}], edges: [{source, target, weight}}}：
     * 去掉的节点，连着它的边也去掉。节点本来就对不上边的端点的情况（图谱自己就不一致）原样保留，不在这里修。
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> callGraph(Map<String, Object> graph) {
        if (graph == null) {
            return null;
        }
        List<Map<String, Object>> nodes = items(graph.get("nodes"), "className");
        List<Map<String, Object>> edges = new ArrayList<>();
        if (graph.get("edges") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> e = (Map<String, Object>) m;
                    if (removedNames.contains(String.valueOf(e.get("source")))
                            || removedNames.contains(String.valueOf(e.get("target")))) {
                        continue;
                    }
                    edges.add(e);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>(graph);
        out.put("nodes", nodes);
        out.put("edges", edges);
        return out;
    }

    private Map<String, Object> refresh(Map<String, Object> item, String classKey) {
        if (item == null) {
            return null;
        }
        String className = item.get(classKey) == null ? null : String.valueOf(item.get(classKey)).trim();
        boolean hasClass = className != null && !className.isEmpty();
        if (hasClass && scan.applicable() && !scan.classExists(className)) {
            filtered++;
            String outer = SourceArchitectureScanner.outerName(className);
            missingClasses.add(outer);
            removedNames.add(className);
            Object method = item.get("methodName");
            String label = method == null || String.valueOf(method).isBlank() ? className : className + "." + method;
            // 同一个类被去掉好几条（类本身一条、方法各一条）：举一次，留最具体的那条
            exampleByClass.merge(outer, label, (old, now) -> now.length() > old.length() ? now : old);
            return null;
        }
        Map<String, Object> copy = new LinkedHashMap<>(item);
        if (hasClass && blank(copy.get("packageName"))) {
            // 先从全限定名切：图库里方法 / 类节点的 className 是全限定名（com.x.Outer$Inner），
            // 包名就是最后一个点之前的那段，不依赖源码也补得上；只有简单名的再问源码的 package 声明
            String pkg = packageOfQualified(className);
            if (pkg == null && scan.applicable()) {
                pkg = scan.packageOf(className);
            }
            if (pkg != null && !pkg.isBlank()) {
                copy.put("packageName", pkg);
                backfilled++;
            }
        }
        return copy;
    }

    /** 全限定名 {@code com.x.Outer$Inner} 的包名 {@code com.x}；没有包段（只有简单名）时为 null。 */
    static String packageOfQualified(String className) {
        if (className == null) {
            return null;
        }
        int dot = className.lastIndexOf('.');
        return dot > 0 ? className.substring(0, dot) : null;
    }

    private static boolean blank(Object value) {
        return value == null || String.valueOf(value).isBlank();
    }

    /** 因为所属的类已经不存在而去掉的条目数。 */
    int filtered() {
        return filtered;
    }

    /** 被去掉的条目涉及多少个不同的类。 */
    int missingClassCount() {
        return missingClasses.size();
    }

    /** 举例：每个类一条，最多 {@link GraphFreshness#MAX_STALE_EXAMPLES} 条。 */
    List<String> examples() {
        return exampleByClass.values().stream().limit(GraphFreshness.MAX_STALE_EXAMPLES).toList();
    }

    List<String> missingClasses() {
        return List.copyOf(new ArrayList<>(missingClasses));
    }

    int backfilled() {
        return backfilled;
    }
}
