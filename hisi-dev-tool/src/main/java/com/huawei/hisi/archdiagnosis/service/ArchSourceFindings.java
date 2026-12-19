package com.huawei.hisi.archdiagnosis.service;

import com.huawei.hisi.archdiagnosis.ArchDiagnosisScorer;
import com.huawei.hisi.ram.kg.GraphFreshness;
import com.huawei.hisi.ram.nodes.ProjectFactsScanner;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 架构诊断里的「源码事实」（F15 / F11）：直接读源码得出的分层违规、循环依赖、超大类，
 * 外加图谱新鲜度（和合入分析、项目现状同一个口径）。
 *
 * <p>三件事各有计数、有扣分：{@link #registerIssues} 把它们登记成问题，和图谱那条链路的问题一起走
 * {@link ArchDiagnosisScorer} 的扣分制（class / module 维度，每维度封顶）。
 * 报告开头（{@link #reportHeader()}）写明图谱新鲜度和这三项的计数与举例。
 */
@Slf4j
final class ArchSourceFindings {

    /** 加进问题清单的上限：分层违规按控制器算，超大类、循环依赖按条数算；超出的只在计数里体现。 */
    static final int MAX_ISSUES_LAYER = 100;
    static final int MAX_ISSUES_OVERSIZED = 50;
    static final int MAX_ISSUES_CYCLES = 20;

    static final String LAYER_VIOLATION = "controller-layer-violation";
    static final String OVERSIZED_CLASS = "oversized-class";
    static final String PACKAGE_CYCLE = "package-cycle";
    static final String CLASS_CYCLE = "class-cycle";

    /** 登记问题的出口（报告服务的 ReportBuilder）。 */
    interface IssueSink {
        void add(String dimension, String sourceLevel, String severity, String source, String message,
                 Map<String, Object> location);
    }

    private final List<String> paths;
    private final GraphFreshness graphFreshness;
    private final SourceArchitectureScanner.Result scan;
    private final GraphItemRefresher refresher;
    /** 幽灵类里去掉的框架入口类：条数与举例（报告开头用） */
    private int frameworkEntryGhosts;
    private final List<String> frameworkEntryExamples = new ArrayList<>();

    private ArchSourceFindings(List<String> paths, GraphFreshness graphFreshness) {
        this.paths = paths;
        this.graphFreshness = graphFreshness;
        SourceArchitectureScanner.Result result;
        try {
            result = SourceArchitectureScanner.scan(paths);
        } catch (RuntimeException | StackOverflowError | LinkageError e) {
            log.warn("[ArchDiagnosis] 源码扫描失败，跳过分层违规 / 循环依赖 / 超大类: {}", e.toString());
            result = SourceArchitectureScanner.scan(List.of());
        }
        this.scan = result;
        this.refresher = new GraphItemRefresher(result);
    }

    /** 扫描给定的仓库；扫不起来时得到「不适用」的结果（不过滤、不登记问题，如实写没查）。 */
    static ArchSourceFindings collect(List<String> paths, GraphFreshness graphFreshness) {
        return new ArchSourceFindings(paths == null ? List.of() : paths, graphFreshness);
    }

    SourceArchitectureScanner.Result scan() {
        return scan;
    }

    /** 给图谱条目用：去掉已不存在的类、补包名。 */
    GraphItemRefresher refresher() {
        return refresher;
    }

    // ─────────────────────── 各章的数据 ───────────────────────

    /** 控制器直接依赖仓库 / Mapper / EntityManager / JDBC 模板 / 驱动 / 数据源。 */
    Map<String, Object> controllerLayerViolations() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (SourceArchitectureScanner.LayerViolation v : scan.layerViolations()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("className", v.className());
            item.put("packageName", v.packageName());
            item.put("filePath", v.filePath());
            // 和图谱那套分层违规同一个形状，图生成器和前端按 source / target / 层画
            item.put("source", v.className());
            item.put("target", v.dependsOnFqn() == null ? v.dependsOn() : v.dependsOnFqn());
            item.put("sourceLayer", "CONTROLLER");
            item.put("targetLayer", "REPOSITORY");
            item.put("sourceRole", "CONTROLLER");
            item.put("targetRole", "REPOSITORY");
            item.put("dependsOn", v.dependsOn());
            item.put("dependsOnFqn", v.dependsOnFqn());
            item.put("kind", v.kind());
            item.put("kindLabel", SourceArchitectureScanner.kindLabel(v.kind()));
            item.put("via", v.via());
            item.put("viaLabel", SourceArchitectureScanner.viaLabel(v.via()));
            item.put("member", v.member());
            item.put("line", v.line());
            item.put("message", messageOf(v));
            items.add(item);
        }
        int total = scan.violationsByKind().values().stream().mapToInt(Integer::intValue).sum();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("count", total);
        out.put("controllerCount", scan.violatingControllerCount());
        out.put("totalControllers", scan.controllerCount());
        out.put("byKind", new TreeMap<>(scan.violationsByKind()));
        out.put("truncated", total > items.size());
        out.put("source", "source-scan");
        return out;
    }

    private static String messageOf(SourceArchitectureScanner.LayerViolation v) {
        StringBuilder sb = new StringBuilder("控制器直接依赖")
                .append(SourceArchitectureScanner.kindLabel(v.kind())).append(' ').append(v.dependsOn());
        if (v.member() != null) {
            sb.append("（").append(SourceArchitectureScanner.viaLabel(v.via())).append(' ').append(v.member()).append('）');
        } else {
            sb.append("（").append(SourceArchitectureScanner.viaLabel(v.via())).append('）');
        }
        if (v.line() != null) {
            sb.append("第 ").append(v.line()).append(" 行");
        }
        return sb.toString();
    }

    /** 行数 ≥ 1500 或方法数 ≥ 60 的类。 */
    Map<String, Object> oversizedClasses() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (SourceArchitectureScanner.OversizedClass c : scan.oversizedClasses()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("className", c.className());
            item.put("packageName", c.packageName());
            item.put("filePath", c.filePath());
            item.put("lines", c.lines());
            item.put("methodCount", c.methodCount());
            item.put("reasons", c.reasons());
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("count", items.size());
        Map<String, Object> thresholds = new LinkedHashMap<>();
        thresholds.put("maxLines", SourceArchitectureScanner.GOD_CLASS_MAX_LINES);
        thresholds.put("maxMethods", SourceArchitectureScanner.GOD_CLASS_MAX_METHODS);
        out.put("thresholds", thresholds);
        out.put("source", "source-scan");
        return out;
    }

    /** 包级循环依赖：包与包互相依赖的强连通分量。 */
    Map<String, Object> packageCycles() {
        return cycles(scan.packageCycles(), scan.packageCyclesTruncated(), "PACKAGE", "包级循环依赖", "条类间依赖");
    }

    /** 类级循环依赖：类与类互相依赖的强连通分量。 */
    Map<String, Object> classCycles() {
        return cycles(scan.classCycles(), scan.classCyclesTruncated(), "CLASS", "类级循环依赖", "条类间调用");
    }

    private static Map<String, Object> cycles(List<SourceArchitectureScanner.Cycle> cycles, boolean truncated,
                                              String level, String title, String edgeUnit) {
        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> involved = new LinkedHashSet<>();
        for (SourceArchitectureScanner.Cycle c : cycles) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("nodes", c.members());
            item.put("level", level);
            item.put("size", c.size());
            item.put("edgeCount", c.edgeCount());
            item.put("message", title + "：" + String.join(" ⇄ ", c.members())
                    + "（组内 " + c.edgeCount() + " " + edgeUnit + "）");
            item.put("source", "source-scan");
            items.add(item);
            involved.addAll(c.members());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("count", items.size());
        out.put("truncated", truncated);
        out.put("involvedCount", involved.size());
        out.put("source", "source-scan");
        return out;
    }

    /**
     * 幽灵类里去掉框架入口类：启动类（main）、标了 {@code @Configuration} / {@code @Aspect} / 各类 Listener 等回调注解的类。
     * 它们由框架反射调用，调用图里本来就看不到调用方，不是死代码。2026-12-19 真机：Spring Boot 启动类被判成幽灵类，
     * 自动修复流据此把启动类删了。源码扫描不适用时不过滤（如实保留图谱口径）；去掉了几个写进信封的
     * {@code excludedFrameworkEntries}，报告开头也会说一声。
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> withoutFrameworkEntries(Map<String, Object> envelope) {
        if (envelope == null || !scan.applicable()) {
            return envelope;
        }
        List<Map<String, Object>> kept = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        if (envelope.get("items") instanceof List<?> items) {
            for (Object o : items) {
                if (!(o instanceof Map<?, ?> m)) {
                    continue;
                }
                String className = m.get("className") == null ? "" : String.valueOf(m.get("className")).trim();
                String reason = scan.frameworkEntryReason(className);
                if (reason == null) {
                    kept.add((Map<String, Object>) m);
                } else {
                    removed.add(SourceArchitectureScanner.shortName(className) + "（" + reason + "）");
                }
            }
        }
        if (removed.isEmpty()) {
            return envelope;
        }
        frameworkEntryGhosts += removed.size();
        for (String example : removed) {
            if (frameworkEntryExamples.size() < GraphFreshness.MAX_STALE_EXAMPLES) {
                frameworkEntryExamples.add(example);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>(envelope);
        out.put("items", kept);
        Map<String, Object> excluded = new LinkedHashMap<>();
        excluded.put("count", removed.size());
        excluded.put("examples", List.copyOf(removed));
        out.put("excludedFrameworkEntries", excluded);
        return out;
    }

    /** 幽灵类里因为「框架入口」去掉的条数。 */
    int frameworkEntryGhosts() {
        return frameworkEntryGhosts;
    }

    // ─────────────────────── 扣分 ───────────────────────

    /** 把三项登记成问题（每项有计数、有扣分）。扫描不适用时什么都不登记。 */
    void registerIssues(IssueSink sink) {
        if (!scan.applicable()) {
            return;
        }
        // 分层违规：一个控制器一条，列出它依赖的全部基础设施类型
        Map<String, List<SourceArchitectureScanner.LayerViolation>> byController = new LinkedHashMap<>();
        for (SourceArchitectureScanner.LayerViolation v : scan.layerViolations()) {
            byController.computeIfAbsent(v.className(), k -> new ArrayList<>()).add(v);
        }
        int n = 0;
        for (var entry : byController.entrySet()) {
            if (n++ >= MAX_ISSUES_LAYER) {
                break;
            }
            List<SourceArchitectureScanner.LayerViolation> deps = entry.getValue();
            // 这一类别的固定顺序：仓库 / Mapper / DAO / EntityManager / JDBC / 驱动 / 数据源
            Set<String> kinds = new TreeSet<>(Comparator.comparingInt(SourceArchitectureScanner.KIND_ORDER::indexOf));
            StringBuilder what = new StringBuilder();
            int shown = 0;
            for (SourceArchitectureScanner.LayerViolation v : deps) {
                kinds.add(v.kind());
                if (shown++ < 6) {
                    if (shown > 1) {
                        what.append("、");
                    }
                    what.append(v.dependsOn());
                    if (v.member() != null) {
                        what.append('(').append(v.member()).append(')');
                    }
                }
            }
            if (deps.size() > 6) {
                what.append(" 等 ").append(deps.size()).append(" 处");
            }
            SourceArchitectureScanner.LayerViolation first = deps.get(0);
            sink.add("class", LAYER_VIOLATION, "MEDIUM", entry.getKey(),
                    "控制器直接依赖" + kinds.stream().map(SourceArchitectureScanner::kindLabel)
                            .collect(java.util.stream.Collectors.joining(" / "))
                            + "：" + what, location(first.className(), first.filePath()));
        }

        // 超大类：超出一倍算 HIGH
        n = 0;
        for (SourceArchitectureScanner.OversizedClass c : scan.oversizedClasses()) {
            if (n++ >= MAX_ISSUES_OVERSIZED) {
                break;
            }
            boolean severe = c.lines() >= 2L * SourceArchitectureScanner.GOD_CLASS_MAX_LINES
                    || c.methodCount() >= 2 * SourceArchitectureScanner.GOD_CLASS_MAX_METHODS;
            sink.add("class", OVERSIZED_CLASS, severe ? "HIGH" : "MEDIUM", c.className(),
                    "超大类：" + c.lines() + " 行 / " + c.methodCount() + " 个方法（阈值 "
                            + SourceArchitectureScanner.GOD_CLASS_MAX_LINES + " 行 / "
                            + SourceArchitectureScanner.GOD_CLASS_MAX_METHODS + " 个方法）",
                    location(c.className(), c.filePath()));
        }

        // 循环依赖：包级进 module 维度，类级进 class 维度
        registerCycles(sink, scan.packageCycles(), "module", PACKAGE_CYCLE, "包级循环依赖");
        registerCycles(sink, scan.classCycles(), "class", CLASS_CYCLE, "类级循环依赖");
    }

    private static void registerCycles(IssueSink sink, List<SourceArchitectureScanner.Cycle> cycles, String dimension,
                                       String sourceLevel, String title) {
        int n = 0;
        for (SourceArchitectureScanner.Cycle c : cycles) {
            if (n++ >= MAX_ISSUES_CYCLES) {
                break;
            }
            String members = String.join(" ⇄ ", c.members());
            sink.add(dimension, sourceLevel, "MEDIUM", members, title + "：" + members + "（组内 " + c.edgeCount() + " 条依赖）", null);
        }
    }

    private static Map<String, Object> location(String className, String filePath) {
        Map<String, Object> loc = new LinkedHashMap<>();
        loc.put("className", className);
        if (filePath != null) {
            loc.put("filePath", filePath);
        }
        return loc;
    }

    /** 三项各自的条数和原始扣分（封顶之前），从最终的问题清单里数。 */
    static Map<String, Object> categoryDeductions(List<Map<String, Object>> issues) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("layerViolations", count(issues, LAYER_VIOLATION));
        out.put("oversizedClasses", count(issues, OVERSIZED_CLASS));
        out.put("packageCycles", count(issues, PACKAGE_CYCLE));
        out.put("classCycles", count(issues, CLASS_CYCLE));
        return out;
    }

    private static Map<String, Object> count(List<Map<String, Object>> issues, String sourceLevel) {
        int count = 0;
        int points = 0;
        for (Map<String, Object> issue : issues) {
            if (sourceLevel.equals(String.valueOf(issue.getOrDefault("sourceLevel", "")))) {
                count++;
                Object p = issue.get("points");
                points += p instanceof Number number ? number.intValue() : ArchDiagnosisScorer.points(String.valueOf(issue.get("severity")));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", count);
        out.put("points", points);
        return out;
    }

    // ─────────────────────── 新鲜度与报告开头 ───────────────────────

    ProjectFactsScanner.Freshness freshness() {
        boolean applicable = scan.applicable();
        List<String> examples = refresher.missingClasses().stream().limit(GraphFreshness.MAX_STALE_EXAMPLES).toList();
        if (graphFreshness == null) {
            // 没接入图库：图谱那一半如实写「读不到」，过滤掉几个照常带
            return GraphFreshness.withoutCheckpoint(paths.isEmpty() ? null : paths.get(0), applicable,
                    refresher.missingClassCount(), examples);
        }
        return graphFreshness.freshness(paths.isEmpty() ? null : paths.get(0), applicable,
                refresher.missingClassCount(), examples);
    }

    /**
     * 报告开头（不依赖模型）：数据新鲜度 → 已过滤的过期条目 → 分层违规 → 循环依赖 → 超大类。
     */
    List<String> reportHeader() {
        List<String> lines = new ArrayList<>();
        lines.add("数据新鲜度：" + freshness().summary());
        if (!scan.applicable()) {
            lines.add("源码扫描不适用（目录不可读，或者不是 Java 仓库）：分层违规、循环依赖、超大类三项没有查");
            return lines;
        }
        if (refresher.filtered() > 0) {
            lines.add("图谱过期：已过滤 " + refresher.filtered() + " 条来自已不存在的类的条目（涉及 "
                    + refresher.missingClassCount() + " 个类，举例：" + String.join("、", refresher.examples())
                    + "），没有为它们扣分");
        }
        if (frameworkEntryGhosts > 0) {
            lines.add("幽灵类：已排除 " + frameworkEntryGhosts + " 个框架入口类（启动类 / 框架回调，举例："
                    + String.join("、", frameworkEntryExamples) + "），它们由框架调用，不算死代码");
        }
        if (scan.parseFailures() > 0) {
            lines.add("有 " + scan.parseFailures() + " 个文件解析不了（语法太新或文件损坏），它们的依赖没有计入");
        }
        StringBuilder layer = new StringBuilder("分层违规：").append(totalViolations()).append(" 处（")
                .append(scan.violatingControllerCount()).append(" / ").append(scan.controllerCount())
                .append(" 个控制器直接依赖仓库 / Mapper / EntityManager / JDBC 模板 / 驱动 / 数据源");
        if (!scan.layerViolations().isEmpty()) {
            layer.append("；举例：");
            int shown = 0;
            for (SourceArchitectureScanner.LayerViolation v : scan.layerViolations()) {
                if (shown++ >= 4) {
                    break;
                }
                if (shown > 1) {
                    layer.append("、");
                }
                layer.append(SourceArchitectureScanner.shortName(v.className())).append(" → ").append(v.dependsOn());
                if (v.member() != null) {
                    layer.append("（").append(SourceArchitectureScanner.viaLabel(v.via())).append(' ').append(v.member()).append('）');
                }
            }
        }
        lines.add(layer.append("）").toString());
        lines.add("循环依赖：包级 " + scan.packageCycles().size() + " 组、类级 " + scan.classCycles().size() + " 组"
                + largestCycle(scan.packageCycles()));
        lines.add("超大类：" + scan.oversizedClasses().size() + " 个（行数 ≥ " + SourceArchitectureScanner.GOD_CLASS_MAX_LINES
                + " 或方法数 ≥ " + SourceArchitectureScanner.GOD_CLASS_MAX_METHODS + "）" + oversizedExamples());
        return lines;
    }

    private int totalViolations() {
        return scan.violationsByKind().values().stream().mapToInt(Integer::intValue).sum();
    }

    private static String largestCycle(List<SourceArchitectureScanner.Cycle> cycles) {
        if (cycles.isEmpty()) {
            return "";
        }
        List<String> members = cycles.get(0).members();
        return "；最大的一组：" + String.join(" ⇄ ", members.size() > 5 ? members.subList(0, 5) : members)
                + (members.size() > 5 ? " 等 " + members.size() + " 个" : "");
    }

    private String oversizedExamples() {
        if (scan.oversizedClasses().isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("；举例：");
        int shown = 0;
        for (SourceArchitectureScanner.OversizedClass c : scan.oversizedClasses()) {
            if (shown++ >= 3) {
                break;
            }
            if (shown > 1) {
                sb.append("、");
            }
            sb.append(SourceArchitectureScanner.shortName(c.className())).append(' ').append(c.lines()).append(" 行 / ")
                    .append(c.methodCount()).append(" 个方法");
        }
        return sb.toString();
    }

    /** 写进报告体顶层的新字段。 */
    Map<String, Object> reportFields() {
        Map<String, Object> out = new LinkedHashMap<>();
        ProjectFactsScanner.Freshness freshness = freshness();
        out.put("freshness", GraphFreshness.toMap(freshness));
        out.put("freshnessSummary", freshness.summary());
        out.put("staleGraphItemsFiltered", refresher.filtered());
        out.put("staleGraphExamples", refresher.examples());
        out.put("packageNamesBackfilled", refresher.backfilled());
        out.put("reportHeader", reportHeader());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("applicable", scan.applicable());
        summary.put("scannedFiles", scan.scannedFiles());
        summary.put("parseFailures", scan.parseFailures());
        summary.put("kotlinFilesSkipped", scan.kotlinFilesSkipped());
        summary.put("classCount", scan.classes().size());
        summary.put("controllerCount", scan.controllerCount());
        summary.put("violatingControllerCount", scan.violatingControllerCount());
        summary.put("layerViolationCount", totalViolations());
        summary.put("oversizedClassCount", scan.oversizedClasses().size());
        summary.put("packageCycleCount", scan.packageCycles().size());
        summary.put("classCycleCount", scan.classCycles().size());
        Map<String, Object> thresholds = new LinkedHashMap<>();
        thresholds.put("oversizedClassMaxLines", SourceArchitectureScanner.GOD_CLASS_MAX_LINES);
        thresholds.put("oversizedClassMaxMethods", SourceArchitectureScanner.GOD_CLASS_MAX_METHODS);
        summary.put("thresholds", thresholds);
        out.put("sourceScan", summary);
        return out;
    }
}
