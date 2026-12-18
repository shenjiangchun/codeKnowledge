package com.huawei.hisi.mergeanalysis.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.ram.kg.GraphFreshness;
import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.mergeanalysis.model.ImpactResult;
import com.huawei.hisi.mergeanalysis.model.TestScopeResult;
import com.huawei.hisi.neo4j.model.GenerationCheckpointNode;
import com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jGenerationCheckpointRepository;
import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.dto.Entry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 影响分析里的三类入口（F09 / F11）：这次合并删掉的类 → 「将被移除的接口」；所属的类在当前源码里已经不存在的 → 过滤；
 * 其余照旧进影响面和测试范围。报告开头写明新鲜度、冲突结论、移除的接口。
 *
 * <p>图谱那边的模拟口径：{@code entriesAffectingClass(变更的类)} 返回「调用链会经过这个类的入口」，
 * 入口自己的类通常不是变更的类（被删的类是例外——它自己的方法就是它的入口）。
 */
@DisplayName("合入分析：删除的入口单列与图谱新鲜度")
class ImpactAnalysisServiceFreshnessTest {

    @TempDir
    Path tempDir;

    private KgMcpClient kg;
    private Neo4jApiClientNodeRepository apiClientRepo;
    private RecordingLlm llm;
    private String projectPath;

    /** 记下每次提示词的假模型：固定回一份空 JSON，不测模型生成的内容，只看提示词里带了哪些确定性结论。 */
    static class RecordingLlm implements AgentLlmClient {
        final List<String> prompts = new CopyOnWriteArrayList<>();

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public String completeText(String systemPrompt, String userPrompt, int maxTokens) {
            prompts.add(userPrompt);
            return "";
        }

        @Override
        public Map<String, Object> completeJson(String systemPrompt, String userPrompt, int maxTokens) {
            prompts.add(userPrompt);
            return new HashMap<>();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        kg = mock(KgMcpClient.class);
        apiClientRepo = mock(Neo4jApiClientNodeRepository.class);
        when(apiClientRepo.findFrontendCallersByEntryIds(anyList())).thenReturn(List.of());
        llm = new RecordingLlm();
        projectPath = tempDir.resolve("repo").toString();
        // 当前检出的源码里：Keep 在；Gone（图谱过期）不在；Added 这次才新增，检出里还没有；Deleted 这次被删
        write("repo/src/main/java/app/KeepController.java", "package app; public class KeepController {}");
        when(kg.entriesAffectingClass(anyString(), anyList(), anyBoolean())).thenReturn(List.of());
        when(kg.callersOfClass(anyString(), any(), anyInt(), anyBoolean())).thenReturn(List.of());
    }

    private void write(String relative, String content) throws Exception {
        Path file = tempDir.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static Entry entry(String spec) {
        int dot = spec.lastIndexOf('.');
        String className = spec.substring(0, dot);
        String method = spec.substring(dot + 1);
        return new Entry("/p:" + spec + ".x", className, method, "HTTP",
                "/p", "demo", "GET /api/" + method, "GET", "/api/" + method);
    }

    /** 变更 {@code changedClass} 时，图谱返回这些入口（{@code 类.方法}）。 */
    private void affecting(String changedClass, String... entrySpecs) {
        List<Entry> entries = new ArrayList<>();
        for (String spec : entrySpecs) {
            entries.add(entry(spec));
        }
        when(kg.entriesAffectingClass(eq(changedClass), anyList(), anyBoolean())).thenReturn(entries);
    }

    private void callersOf(String changedClass, String... callerSpecs) {
        List<Entry> callers = new ArrayList<>();
        for (String spec : callerSpecs) {
            int dot = spec.lastIndexOf('.');
            callers.add(new Entry("/p:" + spec + ".x", spec.substring(0, dot), spec.substring(dot + 1), "HTTP",
                    "/p", "demo", null, null, null));
        }
        when(kg.callersOfClass(eq(changedClass), any(), anyInt(), anyBoolean())).thenReturn(callers);
    }

    private static DiffResult.FileDiff file(String path, String type) {
        return DiffResult.FileDiff.builder().filePath(path).changeType(type).additions(1).deletions(1).patch("").build();
    }

    private static DiffResult diff(DiffResult.FileDiff... files) {
        return DiffResult.builder().sourceBranch("feature").targetBranch("master").files(List.of(files))
                .totalFiles(files.length).totalAdditions(files.length).totalDeletions(files.length).build();
    }

    private ImpactAnalysisService service() {
        return new ImpactAnalysisService(kg, llm, apiClientRepo, false, null);
    }

    private static List<String> methods(List<ImpactResult.AffectedEntryPoint> entries) {
        return entries.stream().map(ImpactResult.AffectedEntryPoint::getMethodName).toList();
    }

    @Test
    @DisplayName("这次合并删掉的类：它的入口单列成「将被移除的接口」，不进受影响入口、不生成回归用例")
    void deletedClassesAreListedAsRemoved() {
        affecting("app.DeletedController", "app.DeletedController.list", "app.DeletedController.get");
        affecting("app.KeepController", "app.KeepController.save");
        DiffResult diff = diff(file("src/main/java/app/DeletedController.java", "DELETE"),
                file("src/main/java/app/KeepController.java", "MODIFY"));

        ImpactResult result = service().analyze(projectPath, diff, null);

        assertThat(methods(result.getAffectedEntryPoints())).containsExactly("save");
        assertThat(methods(result.getRemovedEntryPoints())).containsExactly("list", "get");
        assertThat(result.getRemovedEntryCount()).isEqualTo(2);
        assertThat(result.getRemovedEntryNote()).isEqualTo(ImpactResult.REMOVED_ENTRY_NOTE);
        assertThat(result.getStaleEntryPointsFiltered()).isZero();
        assertThat(result.getReportHeader()).hasSize(3);
        assertThat(result.getReportHeader().get(2)).startsWith("将被移除的接口：2 个").contains("app.DeletedController")
                .endsWith(ImpactResult.REMOVED_ENTRY_NOTE);

        // 测试范围只为留下的入口出用例：模型看到的入口里没有被删掉的那两个
        TestScopeResult scope = new TestScopeService(llm, 25, 2).generateTestScope(result, diff);
        String prompts = String.join("\n", llm.prompts);
        assertThat(prompts).contains("app.KeepController.save");
        assertThat(prompts).doesNotContain("DeletedController.list").doesNotContain("DeletedController.get");
        assertThat(scope.getTotalEntryCount()).isEqualTo(1);
        assertThat(scope.getCoveredEntryCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("所属的类在当前源码里已经不存在（图谱过期）：过滤掉、计数、举例，报告开头写明")
    void staleEntriesAreFilteredAndReported() {
        affecting("app.Other", "app.GoneController.old1", "app.GoneController.old2", "app.KeepController.save");
        DiffResult diff = diff(file("src/main/java/app/Other.java", "MODIFY"));

        ImpactResult result = service().analyze(projectPath, diff, null);

        assertThat(methods(result.getAffectedEntryPoints())).containsExactly("save");
        assertThat(result.getStaleEntryPointsFiltered()).isEqualTo(2);
        assertThat(result.getStaleEntryPointExamples()).containsExactly("GoneController.old1 (GET /api/old1)",
                "GoneController.old2 (GET /api/old2)");
        assertThat(result.getStaleClassExamples()).containsExactly("app.GoneController");
        assertThat(result.getFreshnessSummary()).contains("图谱里有 1 个类在源码里已经不存在，已过滤");
        assertThat(result.getReportHeader().get(0)).startsWith("数据新鲜度：");
        assertThat(result.getReportHeader().get(3)).startsWith("图谱过期：图谱里有 1 个类在源码里已经不存在，2 个受影响入口因此被过滤")
                .contains("GoneController.old1");
        assertThat(result.getFreshness()).containsKeys("summary", "graph_commit", "code_commit", "stale_classes",
                "stale_examples", "source_scan_applicable");
        assertThat(result.getFreshness().get("source_scan_applicable")).isEqualTo(true);
        assertThat(result.getRemovedEntryPoints()).isEmpty();
    }

    @Test
    @DisplayName("这次合并新增的类，当前检出里还没有：不算过期，不过滤")
    void classesAddedByThisMergeAreNotFiltered() {
        affecting("app.AddedController", "app.AddedController.fresh");
        affecting("app.Other", "app.GoneController.old");
        DiffResult diff = diff(file("src/main/java/app/AddedController.java", "ADD"),
                file("src/main/java/app/Other.java", "MODIFY"));

        ImpactResult result = service().analyze(projectPath, diff, null);

        assertThat(methods(result.getAffectedEntryPoints())).containsExactly("fresh");
        assertThat(result.getStaleEntryPointsFiltered()).isEqualTo(1);
        assertThat(result.getStaleClassExamples()).containsExactly("app.GoneController");
    }

    @Test
    @DisplayName("源码扫描不适用（目录不可读 / 不是 Java 仓库）：不过滤，如实写扫描不适用")
    void noFilteringWhenSourceScanNotApplicable() {
        affecting("app.Other", "app.GoneController.old");
        DiffResult diff = diff(file("src/main/java/app/Other.java", "MODIFY"));

        ImpactResult result = service().analyze(tempDir.resolve("no-such-dir").toString(), diff, null);

        assertThat(result.getAffectedEntryPoints()).hasSize(1);
        assertThat(result.getStaleEntryPointsFiltered()).isZero();
        assertThat(result.getFreshnessSummary()).contains("源码扫描不适用");
        assertThat(result.getReportHeader()).noneMatch(line -> line.startsWith("图谱过期："));
    }

    @Test
    @DisplayName("旧构造器（不接图库）：照旧过滤过期入口，图谱 / 代码的提交如实写读不到")
    void oldConstructorFiltersButReportsUnknownGraph() {
        affecting("app.Other", "app.GoneController.old", "app.KeepController.save");
        ImpactResult result = new ImpactAnalysisService(kg, llm, apiClientRepo, false)
                .analyze(projectPath, diff(file("src/main/java/app/Other.java", "MODIFY")), null);

        assertThat(methods(result.getAffectedEntryPoints())).containsExactly("save");
        assertThat(result.getStaleEntryPointsFiltered()).isEqualTo(1);
        assertThat(result.getFreshnessSummary()).contains("图谱没有记录构建时间与对应的提交")
                .contains("图谱里有 1 个类在源码里已经不存在，已过滤");
    }

    @Test
    @DisplayName("冲突结论带进影响分析结果和报告开头；没有判定时如实写没有判定")
    void mergeConflictIsCarriedIntoResult() {
        affecting("app.KeepController", "app.KeepController.save");
        DiffResult.FileDiff changed = file("src/main/java/app/KeepController.java", "MODIFY");
        DiffResult withConflict = DiffResult.builder().sourceBranch("feature").targetBranch("master")
                .files(List.of(changed)).totalFiles(1)
                .mergeConflict(DiffResult.MergeConflict.conflict(List.of("x.java"), "abc12345", 3, 1, 1)).build();

        ImpactResult result = service().analyze(projectPath, withConflict, null);

        assertThat(result.getMergeConflict().getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_CONFLICT);
        assertThat(result.getMergeConflict().getConflictFiles()).containsExactly("x.java");
        assertThat(result.getReportHeader().get(1)).startsWith("合并冲突：有 1 个文件冲突：x.java");

        ImpactResult noVerdict = service().analyze(projectPath, diff(changed), null);
        assertThat(noVerdict.getMergeConflict()).isNull();
        assertThat(noVerdict.getReportHeader().get(1)).isEqualTo("合并冲突：没有判定（这次分析没有做冲突判定）");
        assertThat(noVerdict.getReportHeader().get(2)).isEqualTo("将被移除的接口：0 个（这次合并没有删除带入口的类或入口方法）");
    }

    @Test
    @DisplayName("模型的提示词里带上冲突结论、将被移除的接口、图谱过期这三段确定性事实")
    void promptCarriesDeterministicFacts() {
        affecting("app.DeletedController", "app.DeletedController.gone");
        affecting("app.KeepController", "app.GoneController.old", "app.KeepController.save");
        DiffResult diff = DiffResult.builder().sourceBranch("feature").targetBranch("master")
                .files(List.of(file("src/main/java/app/DeletedController.java", "DELETE"),
                        file("src/main/java/app/KeepController.java", "MODIFY")))
                .totalFiles(2)
                .mergeConflict(DiffResult.MergeConflict.undeterminable("两条分支没有共同祖先")).build();

        service().analyze(projectPath, diff, null);

        String prompt = String.join("\n", llm.prompts);
        assertThat(prompt).contains("合并冲突判定").contains("无法判定：两条分支没有共同祖先");
        assertThat(prompt).contains("将被移除的接口 1 个");
        assertThat(prompt).contains("图谱是过期的");
        assertThat(prompt).contains("受影响的入口点共 1 个");
    }

    @Test
    @DisplayName("调用链上游：调用方所在的类被删或已不存在的，一并去掉")
    void staleCallersAreDroppedFromCallChains() {
        affecting("app.KeepController", "app.KeepController.save");
        callersOf("app.KeepController", "app.DeletedController.call", "app.GoneController.call", "app.KeepController.call");
        DiffResult diff = diff(file("src/main/java/app/DeletedController.java", "DELETE"),
                file("src/main/java/app/KeepController.java", "MODIFY"));

        ImpactResult result = service().analyze(projectPath, diff, null);

        assertThat(result.getCallChainEdges()).extracting(ImpactResult.CallChainEdge::getCallerName)
                .containsExactly("app.KeepController.call");
    }

    @Test
    @DisplayName("嵌套类：Outer$Inner 跟着 Outer 走——Outer 被删就算移除，Outer 在就算在")
    void nestedClassesFollowTheOuterClass() {
        assertThat(ImpactAnalysisService.classDeleted("app.Foo$Bar", Set.of("app.Foo"))).isTrue();
        assertThat(ImpactAnalysisService.classDeleted("app.Foo$1", Set.of("app.Foo"))).isTrue();
        assertThat(ImpactAnalysisService.classDeleted("app.Foo", Set.of("app.Foo$Bar"))).isFalse();
        assertThat(ImpactAnalysisService.classDeleted("app.Other", Set.of("app.Foo"))).isFalse();
        assertThat(ImpactAnalysisService.classDeleted(null, Set.of("app.Foo"))).isFalse();
        assertThat(ImpactAnalysisService.classDeleted("app.Foo", Set.of())).isFalse();
    }

    @Test
    @DisplayName("Kotlin 主源码也能对上类名：这次改过的 Kotlin 类不算过期，被删的单列")
    void kotlinPathsResolveToClassNames() {
        affecting("app.KtController", "app.KtController.kt");
        affecting("app.DeletedController", "app.DeletedController.gone");
        DiffResult diff = diff(file("src/main/kotlin/app/KtController.kt", "MODIFY"),
                file("src/main/kotlin/app/DeletedController.kt", "DELETE"));

        ImpactResult result = service().analyze(projectPath, diff, null);

        assertThat(methods(result.getAffectedEntryPoints())).containsExactly("kt");
        assertThat(methods(result.getRemovedEntryPoints())).containsExactly("gone");
        assertThat(result.getStaleEntryPointsFiltered()).isZero();
    }

    @Test
    @DisplayName("接上图库的构建记录：新鲜度那句话写明图谱构建于某提交、代码当前提交")
    void summaryIncludesGraphCheckpointWhenWired() throws Exception {
        try (GitFixture repo = GitFixture.init(tempDir.resolve("repo"))) {
            repo.write("src/main/java/app/Other.java", "package app; public class Other {}").commit("base");
            affecting("app.Other", "app.KeepController.save");
            @SuppressWarnings("unchecked")
            ObjectProvider<Neo4jGenerationCheckpointRepository> provider = mock(ObjectProvider.class);
            Neo4jGenerationCheckpointRepository checkpointRepo = mock(Neo4jGenerationCheckpointRepository.class);
            GenerationCheckpointNode checkpoint = new GenerationCheckpointNode();
            checkpoint.setLastCommit("deadbeef");
            when(provider.getIfAvailable()).thenReturn(checkpointRepo);
            when(checkpointRepo.findByProjectPath(anyString())).thenReturn(Optional.of(checkpoint));
            ImpactAnalysisService service = new ImpactAnalysisService(kg, llm, apiClientRepo, false,
                    new GraphFreshness(provider));

            ImpactResult result = service.analyze(projectPath, diff(file("src/main/java/app/Other.java", "MODIFY")), null);

            assertThat(result.getFreshnessSummary()).startsWith("图谱构建于 ").contains("对应提交 deadbeef")
                    .contains("图谱落后于代码");
            assertThat(result.getFreshness().get("code_commit")).isNotNull();
        }
    }

    @Test
    @DisplayName("结果能整体序列化再读回（节点重跑时从事件表读回）；旧事件缺的字段是 null / 0")
    void resultSurvivesJacksonRoundTrip() {
        affecting("app.DeletedController", "app.DeletedController.gone");
        affecting("app.KeepController", "app.GoneController.old", "app.KeepController.save");
        DiffResult diff = DiffResult.builder().sourceBranch("feature").targetBranch("master")
                .files(List.of(file("src/main/java/app/DeletedController.java", "DELETE"),
                        file("src/main/java/app/KeepController.java", "MODIFY")))
                .totalFiles(2)
                .mergeConflict(DiffResult.MergeConflict.none("无冲突", "abc", false, 1, 0, 0)).build();
        ImpactResult result = service().analyze(projectPath, diff, null);

        ObjectMapper mapper = new ObjectMapper();
        ImpactResult back = mapper.convertValue(mapper.convertValue(result, Map.class), ImpactResult.class);

        assertThat(back.getRemovedEntryCount()).isEqualTo(1);
        assertThat(back.getStaleEntryPointsFiltered()).isEqualTo(1);
        assertThat(back.getMergeConflict().getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_NONE);
        assertThat(back.getReportHeader()).hasSameSizeAs(result.getReportHeader());
        assertThat(back.getFreshness()).containsKey("summary");

        ImpactResult legacy = mapper.convertValue(Map.of("affectedEntryPoints", List.of(), "riskLevel", "LOW"), ImpactResult.class);
        assertThat(legacy.getRemovedEntryPoints()).isNull();
        assertThat(legacy.getRemovedEntryCount()).isZero();
        assertThat(legacy.getReportHeader()).isNull();
        assertThat(legacy.getMergeConflict()).isNull();
    }

    private static DiffResult.FileDiff fileWithPatch(String path, String type, String patch) {
        return DiffResult.FileDiff.builder().filePath(path).changeType(type).additions(1).deletions(1).patch(patch).build();
    }

    @Test
    @DisplayName("类还在、入口方法被这次合并删掉：同样进「将被移除的接口」，不进受影响入口、不生成回归用例")
    void deletedEntryMethodIsListedAsRemoved() {
        affecting("app.KeepController", "app.KeepController.list", "app.KeepController.save");
        String patch = """
                @@ -10,8 +10,5 @@
                     @GetMapping("/api/list")
                -    public ApiResponse<List<Item>> list() {
                -        return ApiResponse.success(items);
                -    }
                     public void save() { }
                """;
        DiffResult diff = diff(fileWithPatch("src/main/java/app/KeepController.java", "MODIFY", patch));

        ImpactResult result = service().analyze(projectPath, diff, null);

        assertThat(methods(result.getRemovedEntryPoints())).containsExactly("list");
        assertThat(methods(result.getAffectedEntryPoints())).containsExactly("save");
        assertThat(result.getRemovedEntryCount()).isEqualTo(1);
        assertThat(result.getReportHeader().get(2)).startsWith("将被移除的接口：1 个")
                .contains("app.KeepController");

        // 测试范围只为留下的入口出用例
        TestScopeResult scope = new TestScopeService(llm, 25, 2).generateTestScope(result, diff);
        assertThat(scope.getTotalEntryCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("被删行是调用语句 / 控制流：不算入口方法被删；别的类里删了同名方法不影响本类")
    void deletedMethodSignaturesAreParsedCarefully() {
        String patch = """
                @@ -1,5 +1,3 @@
                -        helper.list();
                -        if (x.list()) { }
                -        for (int i = 0; i < n; i++) { }
                """;
        assertThat(ImpactAnalysisService.deletedMethodsByClass(
                diff(fileWithPatch("src/main/java/app/KeepController.java", "MODIFY", patch))))
                .isEmpty();

        // 别的类里删了 list()，本类的 list 入口不受影响；被删的那个类里 list 进「将被移除的接口」
        affecting("app.KeepController", "app.KeepController.list");
        affecting("app.OtherController", "app.OtherController.list");
        DiffResult d2 = diff(
                fileWithPatch("src/main/java/app/KeepController.java", "MODIFY", ""),
                fileWithPatch("src/main/java/app/OtherController.java", "MODIFY",
                        "@@ -1,4 +1,2 @@\n-    public void list() {\n-    }\n"));
        ImpactResult r2 = service().analyze(projectPath, d2, null);
        assertThat(methods(r2.getRemovedEntryPoints())).containsExactly("list");
        assertThat(r2.getRemovedEntryPoints().get(0).getClassName()).isEqualTo("app.OtherController");
        assertThat(methods(r2.getAffectedEntryPoints())).containsExactly("list");
        assertThat(r2.getAffectedEntryPoints().get(0).getClassName()).isEqualTo("app.KeepController");
    }
}
