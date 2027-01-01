package com.huawei.hisi.ram.nodes;

import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.knowledgegraph.model.BridgeStats;
import com.huawei.hisi.neo4j.model.GenerationCheckpointNode;
import com.huawei.hisi.neo4j.repository.Neo4jGenerationCheckpointRepository;
import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.dto.Entry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 项目现状节点：先做确定性扫描，把图谱里已不存在的类从入口清单里过滤掉并计数，
 * 新鲜度与扫描结果写进提示词和报告开头。仓库用临时目录搭（{@link SourceRepoFixture}），图谱与模型是假的。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ProjectOverviewNode 确定性扫描与图谱新鲜度")
class ProjectOverviewNodeFreshnessTest {

    @TempDir
    Path repo;

    @TempDir
    Path otherRepo;

    @Mock
    KgMcpClient kg;
    @Mock
    AgentLlmClient llm;
    @Mock
    ObjectProvider<Neo4jGenerationCheckpointRepository> checkpointProvider;
    @Mock
    Neo4jGenerationCheckpointRepository checkpointRepository;

    private ProjectOverviewNode node() {
        return new ProjectOverviewNode(kg, new ProjectOverviewLlmClient(llm), checkpointProvider);
    }

    private void graphReturns(List<Entry> entries) {
        when(kg.entryPoints(anyList(), anyString())).thenReturn(entries);
        when(kg.bridgeStats(anyList())).thenReturn(BridgeStats.builder().build());
        when(kg.classSearch(anyString(), anyList(), anyInt())).thenReturn(List.of());
        when(kg.hybridSearch(anyString(), anyList(), anyInt())).thenReturn(List.of());
        when(kg.rootEntries(any(), any(), anyList())).thenReturn(List.of());
    }

    private void modelAnswers(String markdown) {
        when(llm.isAvailable()).thenReturn(true);
        when(llm.completeJson(anyString(), anyString(), anyInt())).thenReturn(Map.of("markdown_report", markdown));
    }

    @Test
    @DisplayName("图谱里所属的类已不存在的入口被过滤并计数；扫描结果与新鲜度写进提示词；报告开头是新鲜度说明")
    void staleEntriesAreFilteredAndFactsGoIntoThePrompt() throws Exception {
        SourceRepoFixture.build(repo);
        graphReturns(List.of(
                new Entry("e1", "com.x.web.OrderController", "list", "HTTP"),
                new Entry("e2", "com.x.web.GoneController", "gone", "HTTP"),
                new Entry("e3", "com.x.web.Outer$Inner", "run", "SCHEDULED"),
                new Entry("e4", "com.x.svc.BigController", "serve", "HTTP")));
        modelAnswers("## 模型写的报告\n\n正文。");
        when(checkpointProvider.getIfAvailable()).thenReturn(checkpointRepository);
        when(checkpointRepository.findByProjectPath(anyString())).thenReturn(Optional.of(
                GenerationCheckpointNode.builder()
                        .lastCommit("abc12345").lastBranch("feature-x")
                        .generatedAt(Instant.parse("2026-12-13T02:00:00Z"))
                        .build()));

        Map<String, Object> out = node().execute(Map.of("projectPath", repo.toString()));

        // 入口清单：已不存在的类被过滤，嵌套类与 Kotlin 类都在
        @SuppressWarnings("unchecked")
        List<Entry> entries = (List<Entry>) out.get("entry_points");
        assertThat(entries).extracting(Entry::className)
                .containsExactly("com.x.web.OrderController", "com.x.web.Outer$Inner", "com.x.svc.BigController");
        assertThat(out.get("stale_entry_points_filtered")).isEqualTo(1);
        assertThat(out.get("stale_entry_examples")).isEqualTo(List.of("com.x.web.GoneController"));

        // 提示词：确定性扫描结果在前，入口清单是过滤后的
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).completeJson(anyString(), prompt.capture(), anyInt());
        String text = prompt.getValue();
        assertThat(text)
                .contains("## 确定性扫描结果（以此为准）")
                .contains("OrderController[OrderRepository]")
                .contains("GoodsController[EntityManager]")
                .contains("控制器：4 个")
                .contains("lib/src/main com.x.svc：1 个文件 / 320 行")
                .contains("图谱构建于").contains("abc12345").contains("feature-x")
                .contains("1 个类在源码里已经不存在，已过滤")
                .contains("com.x.web.GoneController")
                .contains("HTTP: com.x.web.OrderController#list");
        assertThat(text)
                .doesNotContain("HTTP: com.x.web.GoneController#gone")
                .doesNotContain("TestController");

        // 报告开头：新鲜度与确定性扫描的结论不依赖模型
        String report = (String) out.get("markdown_report");
        assertThat(report)
                .startsWith("> **数据新鲜度**：")
                .contains("1 个类在源码里已经不存在，已过滤")
                .contains("> **确定性扫描**：主源码 7 个文件")
                .contains("直接持有仓库 / Mapper / EntityManager / 数据库驱动的控制器 4 个")
                .contains("## 模型写的报告");

        @SuppressWarnings("unchecked")
        Map<String, Object> freshness = (Map<String, Object>) out.get("freshness");
        assertThat(freshness).containsEntry("graph_commit", "abc12345").containsEntry("stale_classes", 1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> holders = (List<Map<String, Object>>)
                ((Map<String, Object>) out.get("deterministic_scan")).get("controllers_holding_infra");
        assertThat(holders).extracting(h -> h.get("className")).contains("com.x.web.OrderController", "com.x.svc.BigController");
    }

    @Test
    @DisplayName("图库读不到构建时间时如实写「没有记录」，过滤与扫描照常")
    void missingGraphCheckpointIsReportedHonestly() throws Exception {
        SourceRepoFixture.build(repo);
        graphReturns(List.of(new Entry("e1", "com.x.web.OrderController", "list", "HTTP")));
        modelAnswers("报告");
        when(checkpointProvider.getIfAvailable()).thenReturn(null);

        Map<String, Object> out = node().execute(Map.of("projectPath", repo.toString()));

        String report = (String) out.get("markdown_report");
        assertThat(report).contains("图谱没有记录构建时间与对应的提交");
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).completeJson(anyString(), prompt.capture(), anyInt());
        assertThat(prompt.getValue()).contains("图谱没有记录构建时间与对应的提交");
        assertThat(out.get("stale_entry_points_filtered")).isEqualTo(0);
    }

    @Test
    @DisplayName("模型不可用时：报告就是确定性扫描结果，不再只说「数据不足」")
    void withoutTheModelTheReportIsTheDeterministicScan() throws Exception {
        SourceRepoFixture.build(repo);
        graphReturns(List.of(new Entry("e1", "com.x.web.OrderController", "list", "HTTP")));
        when(llm.isAvailable()).thenReturn(false);

        Map<String, Object> out = node().execute(Map.of("projectPath", repo.toString()));

        String report = (String) out.get("markdown_report");
        assertThat(report)
                .contains("确定性扫描，模型不可用")
                .contains("| `com.x.web.OrderController` | OrderRepository |")
                .contains("| lib/src/main | `com.x.svc` | 1 | 320 |")
                .contains("| `com.x.svc.BigController` |")
                .doesNotContain("请先生成知识图谱");
    }

    @Test
    @DisplayName("多仓：每个仓库按自身源码过滤入口和扫描，不把主仓源码套到其它仓库")
    void multiRepoScansAndFiltersEachRepoAgainstItsOwnSource() throws Exception {
        SourceRepoFixture.build(repo);
        Path diag = otherRepo.resolve("src/main/java/com/y/web/DiagController.java");
        Files.createDirectories(diag.getParent());
        Files.writeString(diag, "package com.y.web;\npublic class DiagController {}\n", StandardCharsets.UTF_8);
        String pathA = repo.toString();
        String pathB = otherRepo.toString();
        when(kg.entryPoints(anyList(), anyString())).thenReturn(List.of(
                new Entry("e1", "com.x.web.OrderController", "list", "HTTP", pathA, null, null, null, null),
                new Entry("e2", "com.x.web.GoneController", "gone", "HTTP", pathA, null, null, null, null),
                new Entry("e3", "com.y.web.DiagController", "diagnose", "HTTP", pathB, null, null, null, null),
                new Entry("e4", "com.y.web.MissingController", "missing", "HTTP", pathB, null, null, null, null)));
        when(kg.bridgeStats(anyList())).thenReturn(BridgeStats.builder().build());
        when(kg.classSearch(anyString(), anyList(), anyInt())).thenReturn(List.of());
        when(kg.hybridSearch(anyString(), anyList(), anyInt())).thenReturn(List.of());
        when(kg.rootEntries(any(), any(), anyList())).thenReturn(List.of());
        modelAnswers("多仓模型报告");
        when(checkpointProvider.getIfAvailable()).thenReturn(null);

        Map<String, Object> out = node().execute(Map.of("projectPaths", List.of(pathA, pathB)));

        @SuppressWarnings("unchecked")
        List<Entry> entries = (List<Entry>) out.get("entry_points");
        assertThat(entries).extracting(Entry::className)
                .containsExactly("com.x.web.OrderController", "com.y.web.DiagController");
        assertThat(out.get("stale_entry_points_filtered")).isEqualTo(2);
        @SuppressWarnings("unchecked")
        List<String> examples = (List<String>) out.get("stale_entry_examples");
        assertThat(examples).anyMatch(s -> s.endsWith("com.x.web.GoneController"))
                .anyMatch(s -> s.endsWith("com.y.web.MissingController"));

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).completeJson(anyString(), prompt.capture(), anyInt());
        String text = prompt.getValue();
        assertThat(text)
                .contains("多仓 2 个仓库")
                .contains("### 仓库 ")
                .contains(pathA).contains(pathB)
                .contains("com.y.web.DiagController")
                .contains("HTTP: com.y.web.DiagController#diagnose")
                .doesNotContain("HTTP: com.x.web.GoneController#gone")
                .doesNotContain("HTTP: com.y.web.MissingController#missing");
        String report = (String) out.get("markdown_report");
        assertThat(report)
                .contains("数据新鲜度（多仓 2 个仓库）")
                .contains(pathA).contains(pathB)
                .contains("多仓模型报告");
        @SuppressWarnings("unchecked")
        Map<String, Object> freshness = (Map<String, Object>) out.get("freshness");
        assertThat(freshness).containsKey("repos");
        assertThat((List<?>) freshness.get("repos")).hasSize(2);
    }

    @Test
    @DisplayName("项目路径不是 Java / Kotlin 仓库：不过滤入口，如实写「扫描不适用」")
    void nonJvmProjectIsNotFiltered() {
        graphReturns(List.of(new Entry("e1", "com.x.web.OrderController", "list", "HTTP")));
        modelAnswers("报告");

        Map<String, Object> out = node().execute(Map.of("projectPath", repo.toString()));

        assertThat(out.get("stale_entry_points_filtered")).isEqualTo(0);
        @SuppressWarnings("unchecked")
        List<Entry> entries = (List<Entry>) out.get("entry_points");
        assertThat(entries).hasSize(1);
        assertThat((String) out.get("markdown_report")).contains("源码扫描不适用");
    }
}
