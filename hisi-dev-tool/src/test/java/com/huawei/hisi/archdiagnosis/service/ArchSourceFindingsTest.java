package com.huawei.hisi.archdiagnosis.service;

import com.huawei.hisi.ram.kg.GraphFreshness;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 架构诊断里的源码事实（F15 / F11）：三项各自的计数、扣分和报告开头；图谱条目的过滤与包名回填。
 */
@DisplayName("架构诊断：源码事实与图谱条目刷新")
class ArchSourceFindingsTest {

    @TempDir
    Path tempDir;

    private String repo;

    @BeforeEach
    void setUp() throws IOException {
        repo = ArchSourceFixture.build(tempDir.resolve("repo")).toString();
    }

    private static Map<String, Object> item(String className, String packageName, String method) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("className", className);
        m.put("packageName", packageName);
        m.put("methodName", method);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> block) {
        return (List<Map<String, Object>>) block.get("items");
    }

    @Test
    @DisplayName("分层违规：计数、控制器数、按类别计数；每条带类型、类别、出现位置、成员、行号")
    void controllerLayerViolations() {
        ArchSourceFindings findings = ArchSourceFindings.collect(List.of(repo), null);

        Map<String, Object> chapter = findings.controllerLayerViolations();
        assertThat(chapter.get("count")).isEqualTo(6);
        assertThat(chapter.get("controllerCount")).isEqualTo(2);
        assertThat(chapter.get("totalControllers")).isEqualTo(4);
        assertThat(chapter.get("byKind")).isEqualTo(Map.of("REPOSITORY", 1, "MAPPER", 1, "ENTITY_MANAGER", 1,
                "JDBC", 1, "DATASOURCE", 1, "DRIVER", 1));
        assertThat(chapter.get("truncated")).isEqualTo(false);

        Map<String, Object> first = items(chapter).get(0);
        assertThat(first).containsEntry("className", "com.x.web.AnnotatedEndpoint")
                .containsEntry("dependsOn", "Neo4jClient")
                .containsEntry("kind", "DRIVER")
                .containsEntry("kindLabel", "数据库驱动")
                .containsEntry("via", "FIELD")
                .containsEntry("viaLabel", "字段")
                .containsEntry("member", "neo4j")
                .containsEntry("line", 7)
                .containsEntry("source", "com.x.web.AnnotatedEndpoint")
                .containsEntry("target", "org.springframework.data.neo4j.core.Neo4jClient")
                .containsEntry("sourceLayer", "CONTROLLER")
                .containsEntry("targetLayer", "REPOSITORY")
                .containsEntry("packageName", "com.x.web");
        assertThat(first.get("message")).isEqualTo("控制器直接依赖数据库驱动 Neo4jClient（字段 neo4j）第 7 行");
    }

    @Test
    @DisplayName("超大类与循环依赖的数据块：阈值、成员、条数、是否截断")
    void oversizedAndCycles() {
        ArchSourceFindings findings = ArchSourceFindings.collect(List.of(repo), null);

        Map<String, Object> oversized = findings.oversizedClasses();
        assertThat(oversized.get("count")).isEqualTo(2);
        assertThat(oversized.get("thresholds")).isEqualTo(Map.of("maxLines", 1500, "maxMethods", 60));
        assertThat(items(oversized).get(0)).containsEntry("className", "com.x.big.HugeService")
                .containsEntry("lines", ArchSourceFixture.HUGE_SERVICE_LINES)
                .containsEntry("packageName", "com.x.big");

        Map<String, Object> packages = findings.packageCycles();
        assertThat(packages.get("count")).isEqualTo(1);
        assertThat(packages.get("truncated")).isEqualTo(false);
        assertThat(items(packages).get(0)).containsEntry("nodes", List.of("com.x.a", "com.x.b", "com.x.c"))
                .containsEntry("level", "PACKAGE").containsEntry("edgeCount", 4);
        assertThat(items(packages).get(0).get("message")).isEqualTo("包级循环依赖：com.x.a ⇄ com.x.b ⇄ com.x.c（组内 4 条类间依赖）");

        Map<String, Object> classes = findings.classCycles();
        assertThat(classes.get("count")).isEqualTo(1);
        assertThat(items(classes).get(0).get("message")).isEqualTo("类级循环依赖：com.x.a.A2 ⇄ com.x.c.C1（组内 2 条类间调用）");
    }

    @Test
    @DisplayName("三项登记成问题：分层违规一个控制器一条、超大类一条一个、循环依赖各一条；各有扣分")
    void issuesAreRegisteredWithPoints() {
        ArchSourceFindings findings = ArchSourceFindings.collect(List.of(repo), null);
        List<Map<String, Object>> issues = new ArrayList<>();
        ArchSourceFindings.IssueSink sink = (dimension, sourceLevel, severity, source, message, location) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("dimension", dimension);
            m.put("sourceLevel", sourceLevel);
            m.put("severity", severity);
            m.put("source", source);
            m.put("message", message);
            issues.add(m);
        };

        findings.registerIssues(sink);

        assertThat(issues.stream().filter(i -> "controller-layer-violation".equals(i.get("sourceLevel"))).count()).isEqualTo(2);
        assertThat(issues.stream().filter(i -> "oversized-class".equals(i.get("sourceLevel"))).count()).isEqualTo(2);
        assertThat(issues.stream().filter(i -> "package-cycle".equals(i.get("sourceLevel"))).count()).isEqualTo(1);
        assertThat(issues.stream().filter(i -> "class-cycle".equals(i.get("sourceLevel"))).count()).isEqualTo(1);

        Map<String, Object> layerIssue = issues.stream()
                .filter(i -> "controller-layer-violation".equals(i.get("sourceLevel")))
                .filter(i -> "com.x.web.OrderController".equals(i.get("source"))).findFirst().orElseThrow();
        assertThat(layerIssue.get("dimension")).isEqualTo("class");
        assertThat(layerIssue.get("severity")).isEqualTo("MEDIUM");
        assertThat(layerIssue.get("message")).isEqualTo(
                "控制器直接依赖仓库 / Mapper / EntityManager / JDBC 模板 / 连接 / 数据源："
                        + "DataSource(ds)、EntityManager(em)、JdbcTemplate(jdbc)、OrderMapper(mapper)、OrderRepository(repository)");

        Map<String, Object> cycleIssue = issues.stream().filter(i -> "package-cycle".equals(i.get("sourceLevel")))
                .findFirst().orElseThrow();
        assertThat(cycleIssue.get("dimension")).isEqualTo("module");
        assertThat(cycleIssue.get("source")).isEqualTo("com.x.a ⇄ com.x.b ⇄ com.x.c");

        // 原始扣分：2×5 + 2×5 + 5 + 5 = 30
        Map<String, Object> deductions = ArchSourceFindings.categoryDeductions(issues);
        assertThat(deductions.get("layerViolations")).isEqualTo(Map.of("count", 2, "points", 10));
        assertThat(deductions.get("oversizedClasses")).isEqualTo(Map.of("count", 2, "points", 10));
        assertThat(deductions.get("packageCycles")).isEqualTo(Map.of("count", 1, "points", 5));
        assertThat(deductions.get("classCycles")).isEqualTo(Map.of("count", 1, "points", 5));
    }

    @Test
    @DisplayName("超出一倍阈值的超大类记 HIGH，其余 MEDIUM")
    void oversizedSeverityDoublesTheThreshold() throws IOException {
        ArchSourceFixture.write(tempDir.resolve("repo"), "src/main/java/com/x/big/Giant.java",
                "package com.x.big; public class Giant {\n" + "    int x() { return 1; }\n".repeat(125) + "}\n");
        List<Map<String, Object>> issues = new ArrayList<>();

        ArchSourceFindings.collect(List.of(repo), null).registerIssues((dimension, sourceLevel, severity, source, message, location) -> {
            Map<String, Object> m = new HashMap<>();
            m.put("sourceLevel", sourceLevel);
            m.put("severity", severity);
            m.put("source", source);
            issues.add(m);
        });

        assertThat(issues.stream().filter(i -> "com.x.big.Giant".equals(i.get("source"))).findFirst().orElseThrow().get("severity"))
                .isEqualTo("HIGH");
        assertThat(issues.stream().filter(i -> "com.x.big.ManyMethods".equals(i.get("source"))).findFirst().orElseThrow().get("severity"))
                .isEqualTo("MEDIUM");
    }

    @Test
    @DisplayName("报告开头：数据新鲜度、分层违规、循环依赖、超大类各有计数和举例")
    void reportHeader() {
        ArchSourceFindings findings = ArchSourceFindings.collect(List.of(repo), null);

        List<String> header = findings.reportHeader();

        assertThat(header).hasSize(4);
        // 那句话的措辞来自 BE-1 的 Freshness.summary()：图库没有记录时它不提代码当前提交
        assertThat(header.get(0)).isEqualTo("数据新鲜度：图谱没有记录构建时间与对应的提交；抽查的类在源码里都还存在");
        assertThat(header.get(1)).isEqualTo("分层违规：6 处（2 / 4 个控制器直接依赖仓库 / Mapper / EntityManager / JDBC 模板 / 驱动 / 数据源；"
                + "举例：AnnotatedEndpoint → Neo4jClient（字段 neo4j）、OrderController → DataSource（局部变量 ds）、"
                + "OrderController → EntityManager（方法参数 em）、OrderController → JdbcTemplate（字段 jdbc））");
        assertThat(header.get(2)).isEqualTo("循环依赖：包级 1 组、类级 1 组；最大的一组：com.x.a ⇄ com.x.b ⇄ com.x.c");
        assertThat(header.get(3)).startsWith("超大类：2 个（行数 ≥ 1500 或方法数 ≥ 60）；举例：HugeService 1600 行 / 0 个方法、"
                + "ManyMethods ").endsWith(" 行 / 60 个方法");
    }

    @Test
    @DisplayName("解析不了的文件：报告开头写明有多少个，它们的依赖没有计入")
    void reportHeaderMentionsParseFailures() throws IOException {
        ArchSourceFixture.write(tempDir.resolve("repo"), "src/main/java/com/x/web/Broken.java",
                "package com.x.web; public class Broken { this is not java }");

        List<String> header = ArchSourceFindings.collect(List.of(repo), null).reportHeader();

        assertThat(header.get(1)).isEqualTo("有 1 个文件解析不了（语法太新或文件损坏），它们的依赖没有计入");
    }

    @Test
    @DisplayName("报告体顶层的新字段：freshness、sourceScan、过期条目计数、回填的包名数")
    void reportFields() {
        ArchSourceFindings findings = ArchSourceFindings.collect(List.of(repo), new GraphFreshness(null));
        findings.refresher().items(List.of(item("com.x.web.OrderController", "", "find"),
                item("com.x.web.GoneController", "", "old")), "className");

        Map<String, Object> fields = findings.reportFields();

        assertThat(fields).containsKeys("freshness", "freshnessSummary", "staleGraphItemsFiltered", "staleGraphExamples",
                "packageNamesBackfilled", "reportHeader", "sourceScan");
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) fields.get("sourceScan");
        assertThat(summary.get("applicable")).isEqualTo(true);
        assertThat(summary.get("layerViolationCount")).isEqualTo(6);
        assertThat(summary.get("violatingControllerCount")).isEqualTo(2);
        assertThat(summary.get("oversizedClassCount")).isEqualTo(2);
        assertThat(summary.get("packageCycleCount")).isEqualTo(1);
        assertThat(summary.get("classCycleCount")).isEqualTo(1);
        assertThat(summary.get("thresholds")).isEqualTo(Map.of("oversizedClassMaxLines", 1500, "oversizedClassMaxMethods", 60));
        assertThat(fields.get("staleGraphItemsFiltered")).isEqualTo(1);
        assertThat(fields.get("staleGraphExamples")).isEqualTo(List.of("com.x.web.GoneController.old"));
        assertThat(fields.get("packageNamesBackfilled")).isEqualTo(1);
        assertThat(String.valueOf(fields.get("freshnessSummary"))).startsWith("图谱没有记录构建时间与对应的提交")
                .contains("图谱里有 1 个类在源码里已经不存在，已过滤");
        @SuppressWarnings("unchecked")
        Map<String, Object> freshness = (Map<String, Object>) fields.get("freshness");
        assertThat(freshness).containsKeys("summary", "graph_commit", "graph_branch", "graph_generated_at", "code_commit",
                "code_commit_time", "stale_classes", "stale_examples", "source_scan_applicable");
        assertThat(freshness.get("stale_classes")).isEqualTo(1);
    }

    @Test
    @DisplayName("图谱条目：所属的类已经不存在的去掉并计数、留举例；包名是空的从源码补上；说不准的不动")
    void graphItemsAreRefreshed() {
        ArchSourceFindings findings = ArchSourceFindings.collect(List.of(repo), new GraphFreshness(null));
        GraphItemRefresher refresher = findings.refresher();
        Map<String, Object> ambiguous = new LinkedHashMap<>();
        ambiguous.put("className", "Same");
        ambiguous.put("methodName", "x");
        Map<String, Object> noClass = new LinkedHashMap<>(Map.of("methodName", "noClass"));
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("thresholds", Map.of("locMin", 50));
        envelope.put("items", List.of(
                item("com.x.web.OrderController", "", "find"),
                item("com.x.web.GoneController", "", "old"),
                item("com.x.web.OrderController$Inner", "", "run"),
                ambiguous, noClass));

        Map<String, Object> refreshed = refresher.envelope(envelope);

        assertThat(refreshed.get("thresholds")).isEqualTo(Map.of("locMin", 50));
        List<Map<String, Object>> items = items(refreshed);
        assertThat(items).extracting(m -> m.get("className"))
                .containsExactly("com.x.web.OrderController", "com.x.web.OrderController$Inner", "Same", null);
        assertThat(items.get(0).get("packageName")).isEqualTo("com.x.web");
        assertThat(items.get(1).get("packageName")).isEqualTo("com.x.web");
        assertThat(items.get(2)).doesNotContainKey("packageName"); // 同名类不止一个：补不了，但也不删
        assertThat(refresher.filtered()).isEqualTo(1);
        assertThat(refresher.missingClassCount()).isEqualTo(1);
        assertThat(refresher.examples()).containsExactly("com.x.web.GoneController.old");
        assertThat(refresher.backfilled()).isEqualTo(2);

        assertThat(findings.freshness().summary()).contains("图谱里有 1 个类在源码里已经不存在，已过滤");
        assertThat(findings.reportHeader().get(1))
                .isEqualTo("图谱过期：已过滤 1 条来自已不存在的类的条目（涉及 1 个类，举例：com.x.web.GoneController.old），没有为它们扣分");
    }

    @Test
    @DisplayName("类调用图：去掉的节点连着的边也去掉；类级度量同理")
    void callGraphAndMetricsAreRefreshed() {
        GraphItemRefresher refresher = ArchSourceFindings.collect(List.of(repo), null).refresher();
        Map<String, Object> graph = new LinkedHashMap<>();
        graph.put("nodes", List.of(item("com.x.a.A1", "", null), item("com.x.gone.X", "", null)));
        graph.put("edges", List.of(
                new LinkedHashMap<>(Map.of("source", "com.x.a.A1", "target", "com.x.gone.X", "weight", 3)),
                new LinkedHashMap<>(Map.of("source", "com.x.gone.X", "target", "com.x.a.A1", "weight", 4)),
                new LinkedHashMap<>(Map.of("source", "com.x.a.A1", "target", "com.x.a.A1", "weight", 5))));
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("godClasses", List.of(item("com.x.a.A1", "", null), item("com.x.gone.X", "", null)));
        metrics.put("hubClasses", List.of(item("com.x.gone.X", "", null)));
        metrics.put("thresholds", Map.of("wmc95", 7));

        Map<String, Object> refreshedGraph = refresher.callGraph(graph);
        Map<String, Object> refreshedMetrics = refresher.classMetrics(metrics);

        assertThat((List<?>) refreshedGraph.get("nodes")).hasSize(1);
        assertThat((List<?>) refreshedGraph.get("edges")).hasSize(1);
        assertThat(refreshedMetrics.get("thresholds")).isEqualTo(Map.of("wmc95", 7));
        assertThat((List<?>) refreshedMetrics.get("godClasses")).hasSize(1);
        assertThat((List<?>) refreshedMetrics.get("hubClasses")).isEmpty();
        assertThat(refresher.filtered()).isEqualTo(3);
    }

    @Test
    @DisplayName("源码扫描不适用：不过滤、不登记问题，报告开头如实写没查")
    void notApplicable() {
        ArchSourceFindings findings = ArchSourceFindings.collect(List.of(tempDir.resolve("nope").toString()), null);

        List<String> issues = new ArrayList<>();
        findings.registerIssues((dimension, sourceLevel, severity, source, message, location) -> issues.add(sourceLevel));

        assertThat(issues).isEmpty();
        assertThat(findings.controllerLayerViolations().get("count")).isEqualTo(0);
        assertThat(findings.reportHeader()).hasSize(2);
        assertThat(findings.reportHeader().get(1)).startsWith("源码扫描不适用");
        // 不适用时图谱条目原样保留：说不清类在不在，就不能删；包名能从全限定名切出来的照补，只有简单名的没办法
        GraphItemRefresher refresher = findings.refresher();
        List<Map<String, Object>> kept = refresher.items(List.of(item("no.such.Clazz", "", null), item("OnlyName", "", null)),
                "className");
        assertThat(kept).hasSize(2);
        assertThat(kept.get(0).get("packageName")).isEqualTo("no.such");
        assertThat(kept.get(1).get("packageName")).isEqualTo(""); // 只有简单名：切不出包名，源码也问不了，留空
        assertThat(refresher.backfilled()).isEqualTo(1);
        assertThat(findings.freshness().summary()).contains("源码扫描不适用");
        assertThat(findings.reportFields().get("staleGraphItemsFiltered")).isEqualTo(0);
    }

    @Test
    @DisplayName("幽灵类：框架入口（启动类、配置类）从条目里去掉，记数并在报告开头说明；普通类保留")
    void ghostClassesLoseFrameworkEntries() throws IOException {
        Path entries = tempDir.resolve("entries");
        ArchSourceFixture.write(entries, "src/main/java/com/x/App.java", """
                package com.x;
                import org.springframework.boot.autoconfigure.SpringBootApplication;
                @SpringBootApplication
                public class App {
                    public static void main(String[] args) {}
                }
                """);
        ArchSourceFixture.write(entries, "src/main/java/com/x/Plain.java",
                "package com.x;\npublic class Plain { public int f() { return 1; } }\n");
        ArchSourceFindings findings = ArchSourceFindings.collect(List.of(entries.toString()), null);
        Map<String, Object> ghosts = new java.util.LinkedHashMap<>();
        ghosts.put("items", new ArrayList<>(List.of(
                item("com.x.App", "com.x", null),
                item("com.x.Plain", "com.x", null))));

        Map<String, Object> kept = findings.withoutFrameworkEntries(ghosts);
        findings.withoutFrameworkEntries(null);

        assertThat(items(kept)).extracting(m -> m.get("className")).containsExactly("com.x.Plain");
        @SuppressWarnings("unchecked")
        Map<String, Object> excluded = (Map<String, Object>) kept.get("excludedFrameworkEntries");
        assertThat(excluded.get("count")).isEqualTo(1);
        assertThat(String.valueOf(excluded.get("examples"))).contains("App（main 方法）");
        assertThat(findings.frameworkEntryGhosts()).isEqualTo(1);
        assertThat(String.join("\n", findings.reportHeader())).contains("已排除 1 个框架入口类");
        // 入参不被改动
        assertThat(items(ghosts)).hasSize(2);
        // 源码扫描不适用时不动条目
        ArchSourceFindings off = ArchSourceFindings.collect(List.of(tempDir.resolve("nope").toString()), null);
        Map<String, Object> same = new java.util.LinkedHashMap<>();
        same.put("items", List.of(item("com.x.App", "com.x", null)));
        assertThat(off.withoutFrameworkEntries(same)).isSameAs(same);
    }
}
