package com.huawei.hisi.workbench.service.stage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.apm.service.TargetProcessManager;
import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.mergeanalysis.model.ImpactResult;
import com.huawei.hisi.mergeanalysis.model.TestScopeResult;
import com.huawei.hisi.mergeanalysis.service.DiffExtractService;
import com.huawei.hisi.mergeanalysis.service.ImpactAnalysisService;
import com.huawei.hisi.mergeanalysis.service.TestScopeService;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import com.huawei.hisi.workbench.service.InMemoryAgentEvents;
import com.huawei.hisi.workbench.service.StageContext;
import com.huawei.hisi.workbench.service.WorkbenchEventSink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * E2E 阶段的合入分析测试点：受影响入口 → api 用例的转换、与 Spec 用例的并集、
 * 基线分支缺失 / 分析失败时的回落。执行语义（启动服务、跑用例）由真机全链路验证覆盖。
 */
class E2eMergeAnalysisTest {

    @TempDir
    Path temp;

    // ──────────────────────────── 入口 → 测试点转换 ────────────────────────────

    @Test
    void mergePointsKeepOnlySameServiceHttpEntries() {
        ImpactResult impact = ImpactResult.builder()
                .affectedEntryPoints(List.of(
                        entry("n1", "HTTP", "GET", "/api/orders", "com.a.OrderController", "create", false),
                        entry("n2", "HTTP", "GET", "/api/orders", "com.a.OrderController", "create", false),
                        entry("n3", "HTTP", "POST", "/api/legacy", "com.other.LegacyController", "save", true),
                        entry("n4", "MQ", null, null, "com.a.MqHandler", "onMessage", false)))
                .riskLevel("MEDIUM")
                .build();
        TestScopeResult scope = TestScopeResult.builder()
                .groups(List.of(TestScopeResult.TestCaseGroup.builder()
                        .entryPointName("OrderController.create")
                        .riskLevel("HIGH")
                        .testCases(List.of(TestScopeResult.TestCase.builder().description("d").build()))
                        .build()))
                .build();
        DiffResult diff = diff("fix/wb-r1-x", "main");

        E2eStage.MergePoints points = E2eStage.toMergePoints(diff, impact, scope, "main");

        // 同「动词 + 路径」只留一条；跨服务与非 HTTP 只记录不执行
        assertEquals(1, points.cases().size());
        Map<String, Object> testCase = points.cases().get(0);
        assertEquals("合入分析 · OrderController.create", testCase.get("name"));
        assertEquals("GET /api/orders", testCase.get("target"));
        assertEquals("2xx/4xx", testCase.get("verify"));

        Map<String, Object> info = points.info();
        assertEquals(4, info.get("affectedEntryCount"));
        assertEquals(1, info.get("pointCount"));
        assertEquals(2, info.get("skippedCount"));
        assertEquals("main", info.get("baseBranch"));
        assertEquals("fix/wb-r1-x", info.get("sourceBranch"));
        assertEquals(1, info.get("diffFiles"));
        List<?> groups = (List<?>) info.get("groups");
        assertEquals(1, groups.size());
        assertEquals(1, ((Map<?, ?>) groups.get(0)).get("testCaseCount"));
    }

    @Test
    void mergePointsSkipEntriesWithoutNodeOrUrl() {
        ImpactResult impact = ImpactResult.builder()
                .affectedEntryPoints(List.of(
                        entry(null, "HTTP", "GET", "/api/x", "com.a.X", "x", false),
                        entry("n2", "HTTP", "GET", null, "com.a.Y", "y", false)))
                .build();

        E2eStage.MergePoints points = E2eStage.toMergePoints(diff("b", "main"), impact,
                TestScopeResult.builder().build(), "main");

        assertTrue(points.cases().isEmpty());
        Map<String, Object> info = points.info();
        assertEquals(1, info.get("affectedEntryCount"));   // 没有 nodeId 的不算受影响入口，也不进跳过清单
        assertEquals(1, info.get("skippedCount"));         // 有 nodeId 但没有 URL 模式 → 记录跳过
    }

    @Test
    void mergePointsDefaultHttpMethodToGet() {
        ImpactResult impact = ImpactResult.builder()
                .affectedEntryPoints(List.of(entry("n1", "HTTP", null, "/api/ping", "com.a.Ping", "ping", false)))
                .build();

        E2eStage.MergePoints points = E2eStage.toMergePoints(diff("b", "main"), impact,
                TestScopeResult.builder().build(), "main");

        assertEquals("GET /api/ping", points.cases().get(0).get("target"));
    }

    // ──────────────────────────── 与 Spec 用例的并集 ────────────────────────────

    @Test
    void unionKeepsSpecCaseForTheSameVerbAndPath() {
        Map<String, Object> specCase = new LinkedHashMap<>(Map.of(
                "name", "查询订单", "target", "GET /api/orders/{id}", "verify", "返回 200"));
        Map<String, Object> mergeCase = new LinkedHashMap<>(Map.of(
                "name", "合入分析 · OrderController.create", "target", "GET /api/orders/{id}", "verify", "2xx"));
        Map<String, Object> mergeCaseOther = new LinkedHashMap<>(Map.of(
                "name", "合入分析 · StockController.inc", "target", "POST /api/stock", "verify", "2xx"));

        List<Map<String, Object>> merged = E2eStage.unionApiCases(
                List.of(specCase), List.of(mergeCase, mergeCaseOther));

        assertEquals(2, merged.size());
        assertEquals("查询订单", merged.get(0).get("name"));
        assertEquals("合入分析 · StockController.inc", merged.get(1).get("name"));
    }

    // ──────────────────────────── 回落路径 ────────────────────────────

    @Test
    void skipsWithoutBaseBranch() {
        E2eStage stage = stage(mock(DiffExtractService.class), mock(ImpactAnalysisService.class),
                mock(TestScopeService.class));
        StageContext ctx = context(null);

        E2eStage.MergePoints points = stage.mergeAnalysisTestPoints(ctx, temp);

        assertTrue(points.cases().isEmpty());
        assertTrue(points.info().isEmpty());
        verifyNoInteractions(stage.diffExtract, stage.impactAnalysis, stage.testScope);
    }

    @Test
    void fallsBackWhenAnalysisThrows() {
        DiffExtractService diffExtract = mock(DiffExtractService.class);
        when(diffExtract.extractWorktreeDiff(anyString(), anyString()))
                .thenThrow(new IllegalStateException("git 打开失败"));
        E2eStage stage = stage(diffExtract, mock(ImpactAnalysisService.class), mock(TestScopeService.class));

        E2eStage.MergePoints points = stage.mergeAnalysisTestPoints(context("main"), temp);

        assertTrue(points.cases().isEmpty());
        assertNotNull(points.info().get("error"));
        verify(stage.impactAnalysis, never()).analyze(any(), any());
    }

    // ──────────────────────────── 执行流里的门禁 ────────────────────────────

    @Test
    void executeProceedsWithMergePointsWhenSpecHasNoApiCases() throws Exception {
        // 项目有启动类、Spec 只有 unit 用例：旧门禁会以「Spec 未定义 api/e2e 用例」判失败；
        // 现在合入分析算出测试点就能继续（走到启动服务那一步——没有可执行 jar，以启动失败收尾，但不是「未定义」）
        writeBootableSource();

        DiffExtractService diffExtract = mock(DiffExtractService.class);
        when(diffExtract.extractWorktreeDiff(anyString(), anyString())).thenReturn(diff("fix/wb-r1-x", "main"));
        ImpactAnalysisService impact = mock(ImpactAnalysisService.class);
        when(impact.analyze(anyString(), any())).thenReturn(ImpactResult.builder()
                .affectedEntryPoints(List.of(entry("n1", "HTTP", "GET", "/api/orders", "com.a.OrderController", "create", false)))
                .build());
        TestScopeService testScope = mock(TestScopeService.class);
        when(testScope.generateTestScope(any(), any(), any())).thenReturn(TestScopeResult.builder().build());

        E2eStage stage = stage(diffExtract, impact, testScope);
        InMemoryAgentEvents events = new InMemoryAgentEvents();
        StageContext ctx = context(events, "main", specWithUnitOnly());

        StageHandler.StageOutcome outcome = stage.execute(ctx);

        assertFalse(outcome.kind().equals(StageHandler.StageOutcome.FAILED) && outcome.message().contains("未定义"),
                "合入分析有测试点时不应以「未定义用例」判失败，实际：" + outcome.message());
        String checkpoint = events.findBySessionId(77L).stream()
                .filter(e -> e.getType() == EventType.CHECKPOINT)
                .map(e -> e.getPayload()).reduce((first, second) -> second).orElse("");
        assertTrue(checkpoint.contains("合入分析测试点：1 条"), "产物应记录合入分析测试点，实际：" + checkpoint);
        assertTrue(checkpoint.contains("mergeAnalysis"));
    }

    @Test
    void disabledSwitchSkipsMergeAnalysisEntirely() throws Exception {
        writeBootableSource();

        DiffExtractService diffExtract = mock(DiffExtractService.class);
        ImpactAnalysisService impact = mock(ImpactAnalysisService.class);
        TestScopeService testScope = mock(TestScopeService.class);
        E2eStage stage = stage(diffExtract, impact, testScope);
        stage.mergeAnalysis = false;

        StageHandler.StageOutcome outcome = stage.execute(context("main"));

        assertEquals(StageHandler.StageOutcome.FAILED, outcome.kind());
        assertTrue(outcome.message().contains("未定义"));
        verifyNoInteractions(diffExtract, impact, testScope);
    }

    // ──────────────────────────── 工具 ────────────────────────────

    private static ImpactResult.AffectedEntryPoint entry(String nodeId, String entryType, String httpMethod,
                                                         String urlPattern, String className, String methodName,
                                                         boolean crossService) {
        return ImpactResult.AffectedEntryPoint.builder()
                .nodeId(nodeId)
                .entryType(entryType)
                .httpMethod(httpMethod)
                .urlPattern(urlPattern)
                .className(className)
                .methodName(methodName)
                .crossService(crossService)
                .build();
    }

    private static DiffResult diff(String sourceBranch, String targetBranch) {
        return DiffResult.builder()
                .sourceBranch(sourceBranch)
                .targetBranch(targetBranch)
                .totalFiles(1)
                .files(List.of())
                .build();
    }

    private static E2eStage stage(DiffExtractService diffExtract, ImpactAnalysisService impact,
                                  TestScopeService testScope) {
        return new E2eStage(mock(TargetProcessManager.class), diffExtract, impact, testScope);
    }

    private static Map<String, Object> specWithUnitOnly() {
        Map<String, Object> testCase = new LinkedHashMap<>();
        testCase.put("type", "unit");
        testCase.put("name", "空服务时返回 503");
        testCase.put("target", "com.a.UserControllerTest#a");
        testCase.put("verify", "断言 503");
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("goal", "修复空指针");
        spec.put("testCases", List.of(testCase));
        return spec;
    }

    private StageContext context(String baseBranch) {
        return context(new InMemoryAgentEvents(), baseBranch, specWithUnitOnly());
    }

    /** worktree 用临时目录：执行流的测试会在里面放启动类源码，让 E2E 阶段把它当可启动项目。 */
    private StageContext context(InMemoryAgentEvents events, String baseBranch, Map<String, Object> spec) {
        WorkbenchFixRun run = WorkbenchFixRun.builder().id(5L).itemKey("k1").sessionId(77L)
                .worktreePath(temp.toString()).baseBranch(baseBranch).build();
        WorkbenchItem item = WorkbenchItem.builder().itemKey("k1").projectPath(temp.toString()).title("t").build();
        Map<String, Object> artifacts = new HashMap<>();
        artifacts.put("spec", spec);
        return new StageContext(run, item, new WorkbenchEventSink(events, new ObjectMapper()), artifacts, null);
    }

    /** 让 {@code hasSpringBootApplication} 认出启动类（只写源码，不编译）。 */
    private void writeBootableSource() throws Exception {
        java.nio.file.Path app = temp.resolve("src/main/java/demo/DemoApplication.java");
        java.nio.file.Files.createDirectories(app.getParent());
        java.nio.file.Files.writeString(app,
                "package demo;\nimport org.springframework.boot.autoconfigure.SpringBootApplication;\n"
                + "@SpringBootApplication\npublic class DemoApplication {}\n");
    }
}
