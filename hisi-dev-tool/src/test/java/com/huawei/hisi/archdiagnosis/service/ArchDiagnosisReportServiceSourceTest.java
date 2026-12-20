package com.huawei.hisi.archdiagnosis.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.archdiagnosis.ArchDiagnosisScorer;
import com.huawei.hisi.archdiagnosis.domain.VerticalDomainAggregator;
import com.huawei.hisi.archdiagnosis.domain.VerticalDomainNamer;
import com.huawei.hisi.archdiagnosis.model.ArchDiagnosisSnapshot;
import com.huawei.hisi.archdiagnosis.repository.ArchDiagnosisSnapshotRepository;
import com.huawei.hisi.knowledgegraph.controller.KnowledgeGraphController;
import com.huawei.hisi.ram.kg.GraphFreshness;
import com.huawei.hisi.model.ApiResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 架构诊断报告接上源码事实之后的整体表现（F15 / F11）：三项进报告、进扣分；图谱条目先过滤再扣分；包名补齐；
 * 报告开头有新鲜度。图谱那边的查询全部用假的，源码是临时目录里的小仓库。
 */
@ExtendWith(MockitoExtension.class)
class ArchDiagnosisReportServiceSourceTest {

    @TempDir
    Path tempDir;

    @Mock
    private KnowledgeGraphController v1;
    @Mock
    private MethodClassMetricsService metricsService;
    @Mock
    private ArchSmellDetectorService smellDetector;
    @Mock
    private VerticalDomainAggregator verticalDomainAggregator;
    @Mock
    private VerticalDomainNamer verticalDomainNamer;
    @Mock
    private ArchDiagnosisSnapshotRepository snapshotRepository;

    private String repo;

    @BeforeEach
    void setUp() throws IOException {
        repo = ArchSourceFixture.build(tempDir.resolve("repo")).toString();
    }

    private ArchDiagnosisReportService service() {
        return new ArchDiagnosisReportService(v1, metricsService, smellDetector,
                verticalDomainAggregator, verticalDomainNamer, snapshotRepository, new ObjectMapper(),
                new GraphFreshness(null));
    }

    /** 所有底层查询默认返回空成功响应，避免 NPE；单个用例再覆盖关注项。 */
    private void stubEmptyGraph() {
        lenient().when(v1.getDashboard(isNull(), anyList(), any())).thenReturn(ApiResponse.success(new LinkedHashMap<>()));
        lenient().when(v1.getServiceTopology(isNull(), anyList(), any())).thenReturn(ApiResponse.success(new LinkedHashMap<>()));
        lenient().when(v1.getDsm(isNull(), anyList(), any(), any())).thenReturn(ApiResponse.success(new LinkedHashMap<>()));
        lenient().when(v1.getPackageCycles(isNull(), anyList())).thenReturn(ApiResponse.success(Map.of("cycles", List.of())));
        lenient().when(v1.getModuleCycles(isNull(), anyList())).thenReturn(ApiResponse.success(Map.of("cycles", List.of())));
        lenient().when(v1.getBuildModuleLayerViolations(isNull(), anyList())).thenReturn(ApiResponse.success(new LinkedHashMap<>()));
        lenient().when(v1.getClassLayerViolations(isNull(), anyList())).thenReturn(ApiResponse.success(new LinkedHashMap<>()));
        lenient().when(v1.getClassDependencies(isNull(), anyList(), any())).thenReturn(ApiResponse.success(new LinkedHashMap<>()));
        lenient().when(metricsService.classMetrics(anyList())).thenReturn(new LinkedHashMap<>());
        lenient().when(metricsService.classCallGraph(anyList())).thenReturn(new LinkedHashMap<>());
        lenient().when(metricsService.methodHotspots(anyList(), anyInt())).thenReturn(List.of());
        lenient().when(smellDetector.bloatedPackages(anyList())).thenReturn(Map.of("items", List.of()));
        lenient().when(smellDetector.implementationLeaks(anyList())).thenReturn(Map.of("items", List.of()));
        lenient().when(smellDetector.ghostClasses(anyList())).thenReturn(Map.of("items", List.of()));
        lenient().when(smellDetector.anemicDataClasses(anyList())).thenReturn(Map.of("items", List.of()));
        lenient().when(smellDetector.longMethods(anyList())).thenReturn(Map.of("items", List.of()));
        lenient().when(smellDetector.tooManyParams(anyList())).thenReturn(Map.of("items", List.of()));
        lenient().when(smellDetector.deepCallChains(anyList())).thenReturn(Map.of("items", List.of()));
        lenient().when(verticalDomainAggregator.loadClassRoles(anyList())).thenReturn(List.of());
        lenient().when(verticalDomainNamer.nameDomains(anyList(), any())).thenReturn(List.of());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> chapter(Map<String, Object> report, String name) {
        return (Map<String, Object>) ((Map<String, Object>) report.get("chapters")).get(name);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> issues(Map<String, Object> report) {
        return (List<Map<String, Object>>) report.get("issues");
    }

    @Test
    @DisplayName("分层违规、循环依赖、超大类进报告并计入扣分；报告开头写明新鲜度和三项的计数")
    void sourceFindingsAreInTheReportAndTheScore() {
        stubEmptyGraph();

        Map<String, Object> report = service().generate(List.of(repo), "java", false);

        Map<String, Object> classChapter = chapter(report, "class");
        assertThat(((Map<String, Object>) classChapter.get("controllerLayerViolations")).get("count")).isEqualTo(6);
        assertThat(((Map<String, Object>) classChapter.get("oversizedClasses")).get("count")).isEqualTo(2);
        assertThat(((Map<String, Object>) classChapter.get("sourceClassCycles")).get("count")).isEqualTo(1);
        Map<String, Object> moduleChapter = chapter(report, "module");
        assertThat(((Map<String, Object>) moduleChapter.get("sourcePackageCycles")).get("count")).isEqualTo(1);
        // 图谱一个环都没给：源码扫出来的并进原来的 cycles 清单，页面和图生成器照常能显示
        assertThat((List<?>) moduleChapter.get("cycles")).hasSize(1);
        Map<String, Object> projectChapter = chapter(report, "project");
        assertThat(((Map<String, Object>) projectChapter.get("globalCycles")).get("packageCycles")).isEqualTo(1);

        List<String> sourceLevels = issues(report).stream().map(i -> String.valueOf(i.get("sourceLevel"))).toList();
        assertThat(sourceLevels).filteredOn("controller-layer-violation"::equals).hasSize(2);
        assertThat(sourceLevels).filteredOn("oversized-class"::equals).hasSize(2);
        assertThat(sourceLevels).filteredOn("package-cycle"::equals).hasSize(1);
        assertThat(sourceLevels).filteredOn("class-cycle"::equals).hasSize(1);

        // class 维度：2×5 + 2×5 + 5 = 25（封顶）；module：5；project / method：0 → 100 - 30
        assertThat(report.get("healthScore")).isEqualTo(70);
        assertThat(report.get("grade")).isEqualTo(ArchDiagnosisScorer.grade(70));
        @SuppressWarnings("unchecked")
        Map<String, Object> deductions = (Map<String, Object>) report.get("categoryDeductions");
        assertThat(deductions.get("layerViolations")).isEqualTo(Map.of("count", 2, "points", 10));
        assertThat(deductions.get("oversizedClasses")).isEqualTo(Map.of("count", 2, "points", 10));
        assertThat(deductions.get("packageCycles")).isEqualTo(Map.of("count", 1, "points", 5));
        assertThat(deductions.get("classCycles")).isEqualTo(Map.of("count", 1, "points", 5));

        assertThat(report).containsKeys("freshness", "freshnessSummary", "staleGraphItemsFiltered", "staleGraphExamples",
                "packageNamesBackfilled", "reportHeader", "sourceScan", "categoryDeductions");
        List<?> header = (List<?>) report.get("reportHeader");
        assertThat(header).hasSize(4);
        assertThat(String.valueOf(header.get(0))).startsWith("数据新鲜度：图谱没有记录构建时间与对应的提交");
        assertThat(String.valueOf(header.get(1))).startsWith("分层违规：6 处（2 / 4 个控制器直接依赖");
        assertThat(String.valueOf(header.get(2))).startsWith("循环依赖：包级 1 组、类级 1 组");
        assertThat(String.valueOf(header.get(3))).startsWith("超大类：2 个");
        @SuppressWarnings("unchecked")
        Map<String, Object> sourceScan = (Map<String, Object>) report.get("sourceScan");
        assertThat(sourceScan.get("applicable")).isEqualTo(true);
        assertThat(sourceScan.get("layerViolationCount")).isEqualTo(6);

        // 导出的 Markdown 里也有：开头的引用块、三项的扣分、分层违规和超大类的表格
        String markdown = new ArchReportMarkdownExporter(new ObjectMapper()).toMarkdown(report);
        assertThat(markdown).contains("> 数据新鲜度：图谱没有记录构建时间与对应的提交")
                .contains("> 分层违规：6 处")
                .contains("- 分层违规: 2 项，扣 -10")
                .contains("- 超大类: 2 项，扣 -10")
                .contains("- 循环依赖（包级）: 1 项，扣 -5")
                .contains("| AnnotatedEndpoint | com.x.web | Neo4jClient | 数据库驱动 | 字段 | neo4j |")
                .contains("| HugeService | com.x.big | 1600 | 0 |")
                .contains("| com.x.a ⇄ com.x.b ⇄ com.x.c | 4 |");
        verify(snapshotRepository, never()).save(any());
    }

    @Test
    @DisplayName("图谱里已不存在的类：先过滤再扣分；包名是空的从源码补上；报告开头写明过滤了多少")
    void staleGraphItemsAreFilteredBeforeScoring() {
        stubEmptyGraph();
        when(metricsService.methodHotspots(anyList(), anyInt())).thenReturn(new ArrayList<>(List.of(
                hotspot("com.x.web.GoneController", "old", 0.9),
                hotspot("com.x.web.OrderController", "find", 0.1))));
        when(smellDetector.longMethods(anyList())).thenReturn(new LinkedHashMap<>(Map.of("items", new ArrayList<>(List.of(
                methodItem("com.x.web.GoneController", "old", 80),
                methodItem("com.x.web.OrderController", "find", 60))))));
        when(smellDetector.ghostClasses(anyList())).thenReturn(new LinkedHashMap<>(Map.of("items", new ArrayList<>(List.of(
                ghost("com.x.web.GoneController"),
                ghost("com.x.service.OrderService"))))));

        Map<String, Object> report = service().generate(List.of(repo), "java", false);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hotspots = (List<Map<String, Object>>) chapter(report, "method").get("hotspots");
        assertThat(hotspots).extracting(h -> h.get("className")).containsExactly("com.x.web.OrderController");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> longMethods = (List<Map<String, Object>>)
                ((Map<String, Object>) chapter(report, "method").get("longMethods")).get("items");
        assertThat(longMethods).extracting(h -> h.get("className")).containsExactly("com.x.web.OrderController");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ghosts = (List<Map<String, Object>>)
                ((Map<String, Object>) chapter(report, "class").get("ghostClasses")).get("items");
        // 幽灵类这条用普通类：控制器是框架入口，会被源码这层去掉（见下一个用例）
        assertThat(ghosts).extracting(h -> h.get("className")).containsExactly("com.x.service.OrderService");
        // 图谱没给包名：从源码的 package 声明补上
        assertThat(ghosts.get(0).get("packageName")).isEqualTo("com.x.service");

        assertThat(issues(report)).noneMatch(i -> String.valueOf(i.get("source")).contains("GoneController"));
        assertThat(issues(report)).anyMatch(i -> "method-hotspot".equals(i.get("sourceLevel"))
                && "com.x.web.OrderController.find".equals(i.get("source")));
        assertThat(report.get("staleGraphItemsFiltered")).isEqualTo(3);
        assertThat(report.get("staleGraphExamples")).isEqualTo(List.of("com.x.web.GoneController.old"));
        // 保留下来的三类条目（热点、超长方法、幽灵类）都没带包名：都从源码补上了
        assertThat(report.get("packageNamesBackfilled")).isEqualTo(3);
        assertThat(String.valueOf(report.get("freshnessSummary"))).contains("图谱里有 1 个类在源码里已经不存在，已过滤");
        List<?> header = (List<?>) report.get("reportHeader");
        assertThat(String.valueOf(header.get(1))).startsWith("图谱过期：已过滤 3 条来自已不存在的类的条目（涉及 1 个类，举例：com.x.web.GoneController.old）");
        // method 维度只剩保留下来的那一条：超长方法 MEDIUM（-5）+ LOW 热点（-2）；总分 100 - (25 + 5 + 7)。
        // 过期的那条要是没过滤掉，这里会再多扣 7 分
        assertThat(report.get("healthScore")).isEqualTo(63);
    }

    @Test
    @DisplayName("幽灵类：控制器这类框架入口不算——图谱硬报上来也在源码这层去掉，不扣分，报告开头说明")
    void ghostClassesThatAreFrameworkEntriesAreDropped() {
        stubEmptyGraph();
        when(smellDetector.ghostClasses(anyList())).thenReturn(new LinkedHashMap<>(Map.of("items", new ArrayList<>(List.of(
                ghost("com.x.web.OrderController"),
                ghost("com.x.web.AnnotatedEndpoint"))))));

        Map<String, Object> report = service().generate(List.of(repo), "java", false);

        @SuppressWarnings("unchecked")
        Map<String, Object> ghosts = (Map<String, Object>) chapter(report, "class").get("ghostClasses");
        assertThat((List<?>) ghosts.get("items")).isEmpty();
        assertThat(((Map<String, Object>) ghosts.get("excludedFrameworkEntries")).get("count")).isEqualTo(2);
        assertThat(issues(report)).noneMatch(i -> "ghost-class".equals(i.get("sourceLevel")));
        List<?> header = (List<?>) report.get("reportHeader");
        assertThat(header.stream().map(String::valueOf).toList()).anyMatch(line -> line.startsWith("幽灵类：已排除 2 个框架入口类"));
    }

    @Test
    @DisplayName("图谱自己给了环：cycles 清单只放图谱的，源码扫出来的单独放，不重复记")
    void graphCyclesAreNotDuplicated() {
        stubEmptyGraph();
        when(v1.getPackageCycles(isNull(), anyList())).thenReturn(ApiResponse.success(Map.of("cycles", List.of(
                Map.of("level", "CROSS_LAYER", "message", "controller → service → repository", "nodes", List.of("x", "y", "z"))))));

        Map<String, Object> report = service().generate(List.of(repo), "java", false);

        Map<String, Object> moduleChapter = chapter(report, "module");
        assertThat((List<?>) moduleChapter.get("cycles")).hasSize(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cycles = (List<Map<String, Object>>) moduleChapter.get("cycles");
        assertThat(cycles.get(0).get("level")).isEqualTo("CROSS_LAYER");
        assertThat(((Map<String, Object>) moduleChapter.get("sourcePackageCycles")).get("count")).isEqualTo(1);
    }

    @Test
    @DisplayName("图谱条目不带类名：判不了在不在，原样保留；带了类名但对不上的才过滤")
    void graphItemsWithoutClassNameAreKept() {
        stubEmptyGraph();
        when(metricsService.methodHotspots(anyList(), anyInt())).thenReturn(new ArrayList<>(List.of(
                hotspot("NoPackageHint", "run", 0.1),
                hotspot(null, "noname", 0.1))));

        Map<String, Object> report = service().generate(List.of(repo), "java", false);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hotspots = (List<Map<String, Object>>) chapter(report, "method").get("hotspots");
        assertThat(hotspots).hasSize(1);
        assertThat(hotspots.get(0).get("className")).isNull(); // 图谱没给类名的那条：判不了在不在，原样保留
        assertThat(report.get("staleGraphItemsFiltered")).isEqualTo(1);
    }

    @Test
    @DisplayName("不是 Java 仓库：三项如实写没查，不扣分，图谱条目照旧")
    void notApplicableProject() {
        stubEmptyGraph();
        when(metricsService.methodHotspots(anyList(), anyInt())).thenReturn(new ArrayList<>(List.of(
                hotspot("no.such.Clazz", "run", 0.1))));

        Map<String, Object> report = service().generate(List.of(tempDir.resolve("nope").toString()), "java", false);

        @SuppressWarnings("unchecked")
        Map<String, Object> sourceScan = (Map<String, Object>) report.get("sourceScan");
        assertThat(sourceScan.get("applicable")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hotspots = (List<Map<String, Object>>) chapter(report, "method").get("hotspots");
        assertThat(hotspots).hasSize(1);
        // 源码扫描不适用也补包名：类名是全限定名，包名直接从类名切
        assertThat(hotspots.get(0).get("packageName")).isEqualTo("no.such");
        assertThat(report.get("packageNamesBackfilled")).isEqualTo(1);
        List<?> header = (List<?>) report.get("reportHeader");
        assertThat(header).hasSize(2);
        assertThat(String.valueOf(header.get(1))).startsWith("源码扫描不适用");
        assertThat(issues(report)).noneMatch(i -> String.valueOf(i.get("sourceLevel")).startsWith("controller-"));
        assertThat(report.get("healthScore")).isEqualTo(98);
        assertThat(report.get("staleGraphItemsFiltered")).isEqualTo(0);
    }

    @Test
    @DisplayName("落快照时报告体带着新字段")
    void snapshotCarriesNewFields() {
        stubEmptyGraph();
        ObjectMapper mapper = new ObjectMapper();
        List<String> saved = new ArrayList<>();
        lenient().when(snapshotRepository.save(any())).thenAnswer(inv -> {
            saved.add(((ArchDiagnosisSnapshot) inv.getArgument(0)).getReportJson());
            return null;
        });

        service().generate(List.of(repo), "java", true);

        assertThat(saved).hasSize(1);
        assertThat(saved.get(0)).contains("\"freshnessSummary\"").contains("\"sourceScan\"").contains("\"controllerLayerViolations\"");
    }

    private static Map<String, Object> hotspot(String className, String method, double risk) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("nodeId", "n-" + method);
        m.put("className", className);
        m.put("methodName", method);
        m.put("complexity", 3);
        m.put("riskScore", risk);
        return m;
    }

    private static Map<String, Object> methodItem(String className, String method, int loc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("className", className);
        m.put("methodName", method);
        m.put("loc", loc);
        return m;
    }

    private static Map<String, Object> ghost(String className) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("className", className);
        m.put("packageName", "");
        m.put("methodCount", 0);
        m.put("reason", "no_method");
        return m;
    }
}
