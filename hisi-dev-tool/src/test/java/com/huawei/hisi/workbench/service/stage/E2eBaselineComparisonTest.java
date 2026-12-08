package com.huawei.hisi.workbench.service.stage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.apm.service.TargetProcessManager;
import com.huawei.hisi.mergeanalysis.service.DiffExtractService;
import com.huawei.hisi.mergeanalysis.service.ImpactAnalysisService;
import com.huawei.hisi.mergeanalysis.service.TestScopeService;
import com.huawei.hisi.piagent.PiFlowClient;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import com.huawei.hisi.workbench.service.InMemoryAgentEvents;
import com.huawei.hisi.workbench.service.StageContext;
import com.huawei.hisi.workbench.service.WorkbenchEventSink;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * E2E 修复前基线对照单测：
 * <ul>
 *   <li>Spec 目标用例（FIXED / ALREADY_PASSED / STILL_FAILING / REGRESSION）判定准确；</li>
 *   <li>合入分析非 Spec 入口：修复前即 500 的既有故障判 PRE_EXISTING_FAILURE（不阻断），
 *       修复前通过修复后 500 的判 REGRESSION（阻断）；</li>
 *   <li>合入分析全部通过时不触发懒基线核验；出现失败入口时按需核验一次并回写 baseline checkpoint 供重试复用；</li>
 *   <li>修复单例 bug：遇到无 @SpringBootApplication 启动类的项目后，不会污染同实例 serviceE2e 字段。</li>
 * </ul>
 */
@DisplayName("E2eStage baseline comparison and singleton isolation")
class E2eBaselineComparisonTest {

    @Test
    @DisplayName("Spec 用例与合入分析用例的七种基线对照裁决")
    void comparisonVerdictsCoverSpecAndMergeCases() {
        Map<String, Map<String, Object>> baseline = new LinkedHashMap<>();
        baseline.put("POST /api/users", result("修复 createUser 空指针", "POST /api/users", "spec", 500, false));
        baseline.put("GET /api/health", result("健康接口", "GET /api/health", "spec", 200, true));
        baseline.put("GET /api/users/1", result("合入分析 · UserController.getUser", "GET /api/users/1", "merge-analysis", 500, false));
        baseline.put("GET /api/orders/1", result("合入分析 · OrderController.get", "GET /api/orders/1", "merge-analysis", 200, true));

        List<Map<String, Object>> after = List.of(
                // 500 -> 200：Spec 已修复
                result("修复 createUser 空指针", "POST /api/users", "spec", 200, true),
                // 200 -> 200：基线已通过
                result("健康接口", "GET /api/health", "spec", 200, true),
                // 500 -> 500（合入分析）：既有故障，不阻断！
                result("合入分析 · UserController.getUser", "GET /api/users/1", "merge-analysis", 500, false),
                // 无基线 -> 200：新增通过
                result("合入分析 · UserController.list", "GET /api/users", "merge-analysis", 200, true)
        );

        E2eBaselineComparison.Report report = E2eBaselineComparison.compare(
                after, baseline, Set.of("POST /api/users", "GET /api/health"), "CAPTURED", null);

        assertThat(report.allNonBlockingPassed()).isTrue();
        assertThat(report.blockingRows()).isEmpty();
        assertThat(report.summary())
                .containsEntry("fixed", 1)
                .containsEntry("alreadyPassed", 1)
                .containsEntry("preExistingFailure", 1)
                .containsEntry("newPassed", 1)
                .containsEntry("regression", 0)
                .containsEntry("blockingFailures", 0);
        assertThat(report.rows().get(0)).containsEntry("verdict", E2eBaselineComparison.VERDICT_FIXED)
                .containsEntry("beforeStatus", 500).containsEntry("afterStatus", 200);
        assertThat(report.rows().get(2)).containsEntry("verdict", E2eBaselineComparison.VERDICT_PRE_EXISTING_FAILURE)
                .containsEntry("blocking", false);
        assertThat(report.summaryLine()).contains("已修复 1").contains("既有故障 1（不阻断）");
    }

    @Test
    @DisplayName("同接口多用例（3 条 POST /users 不同请求体）：各自独立匹配基线，不互相覆盖")
    void multipleSpecCasesOnSameEndpointDoNotOverwriteEachOtherInBaseline() {
        Map<String, Object> baselineArtifact = Map.of("apiResults", List.of(
                result("createUserMissingEmailShouldReturn400", "POST /users", "spec", 500, false),
                result("createUserBlankEmailShouldReturn400", "POST /users", "spec", 200, false),
                result("createUserValidEmailShouldReturn200", "POST /users", "spec", 200, true)
        ));
        Map<String, Map<String, Object>> baselineByKey = E2eBaselineComparison.indexBaselineResults(baselineArtifact);
        assertThat(baselineByKey).hasSize(3);

        List<Map<String, Object>> after = List.of(
                result("createUserMissingEmailShouldReturn400", "POST /users", "spec", 400, true),
                result("createUserBlankEmailShouldReturn400", "POST /users", "spec", 400, true),
                result("createUserValidEmailShouldReturn200", "POST /users", "spec", 200, true)
        );
        E2eBaselineComparison.Report report = E2eBaselineComparison.compare(
                after, baselineByKey, Set.of("POST /users"), "CAPTURED", null);

        assertThat(report.allNonBlockingPassed()).isTrue();
        assertThat(report.summary()).containsEntry("fixed", 2).containsEntry("alreadyPassed", 1);
        assertThat(report.rows().get(0))
                .containsEntry("beforeStatus", 500).containsEntry("afterStatus", 400)
                .containsEntry("verdict", E2eBaselineComparison.VERDICT_FIXED);
        assertThat(report.rows().get(1))
                .containsEntry("beforeStatus", 200).containsEntry("afterStatus", 400)
                .containsEntry("verdict", E2eBaselineComparison.VERDICT_FIXED);
        assertThat(report.rows().get(2))
                .containsEntry("beforeStatus", 200).containsEntry("afterStatus", 200)
                .containsEntry("verdict", E2eBaselineComparison.VERDICT_ALREADY_PASSED);
    }

    @Test
    @DisplayName("Spec 用例修复后仍失败（STILL_FAILING）与合入分析原本通过修复后变坏（REGRESSION）都必须阻断")
    void stillFailingSpecAndRegressedMergeCaseBlock() {
        Map<String, Map<String, Object>> baseline = new LinkedHashMap<>();
        baseline.put("POST /api/users", result("修复 createUser", "POST /api/users", "spec", 500, false));
        baseline.put("GET /api/orders/1", result("合入分析 · OrderController.get", "GET /api/orders/1", "merge-analysis", 200, true));

        List<Map<String, Object>> after = List.of(
                result("修复 createUser", "POST /api/users", "spec", 500, false),
                result("合入分析 · OrderController.get", "GET /api/orders/1", "merge-analysis", 500, false),
                // 无法取到基线且失败：保守阻断（fail-closed）
                result("合入分析 · MissingBase", "GET /api/unknown", "merge-analysis", 500, false)
        );

        E2eBaselineComparison.Report report = E2eBaselineComparison.compare(
                after, baseline, Set.of("POST /api/users"), "CAPTURED", null);

        assertThat(report.allNonBlockingPassed()).isFalse();
        assertThat(report.blockingRows()).hasSize(3);
        assertThat(report.rows().get(0)).containsEntry("verdict", E2eBaselineComparison.VERDICT_STILL_FAILING);
        assertThat(report.rows().get(1)).containsEntry("verdict", E2eBaselineComparison.VERDICT_REGRESSION);
        assertThat(report.rows().get(2)).containsEntry("verdict", E2eBaselineComparison.VERDICT_FAILED_NO_BASELINE);
    }

    @Test
    @DisplayName("合入分析懒基线核验：失败入口按需探测一次并回写 baseline 供后续复用；全过时零探测")
    void lazyBaselineProbesOnlyMissingFailedMergeCasesAndCaches() {
        AtomicInteger probeCalls = new AtomicInteger();
        E2eStage stage = new E2eStage(
                mock(TargetProcessManager.class), mock(DiffExtractService.class),
                mock(ImpactAnalysisService.class), mock(TestScopeService.class),
                mock(PiFlowClient.class), new ObjectMapper()) {
            @Override
            BaselineProbe probeLazyBaseline(Path repoRoot, String baseRef,
                                            List<Map<String, Object>> casesToProbe, StageContext ctx) {
                probeCalls.incrementAndGet();
                List<Map<String, Object>> probed = new ArrayList<>();
                for (Map<String, Object> tc : casesToProbe) {
                    probed.add(result(String.valueOf(tc.get("name")),
                            E2eBaselineComparison.requestKey(tc), "merge-analysis", 500, false));
                }
                return new BaselineProbe(true, "CAPTURED", probed, null);
            }
        };

        InMemoryAgentEvents events = new InMemoryAgentEvents();
        WorkbenchFixRun run = WorkbenchFixRun.builder().id(9L).itemKey("k1").sessionId(100L)
                .baseBranch("feature-b").build();
        WorkbenchItem item = WorkbenchItem.builder().itemKey("k1").projectPath("/repo").title("修复 NPE").build();
        Map<String, Object> artifacts = new HashMap<>();
        artifacts.put("baseline", new LinkedHashMap<>(Map.of(
                "status", "CAPTURED",
                "baseBranch", "feature-b",
                "baseCommit", "abc123",
                "apiResults", List.of(result("修复 createUser", "POST /api/users", "spec", 500, false))
        )));
        StageContext ctx = new StageContext(run, item, new WorkbenchEventSink(events, new ObjectMapper()), artifacts, null);

        List<Map<String, Object>> specCases = List.of(Map.of("name", "修复 createUser", "target", "POST /api/users", "verify", "200"));
        List<Map<String, Object>> mergeCases = List.of(Map.of("name", "合入分析 · getUser", "target", "GET /api/users/{id}", "verify", "2xx/4xx"));
        List<Map<String, Object>> allCases = E2eStage.unionApiCases(specCases, mergeCases);

        // 1) 修复后 Spec 通过、合入分析 getUser 仍 500 → 懒核验触发 1 次，确认是既有故障，整体通过！
        List<Map<String, Object>> afterWithPreExisting = List.of(
                result("修复 createUser", "POST /api/users", "spec", 200, true),
                result("合入分析 · getUser", "GET /api/users/1", "merge-analysis", 500, false)
        );
        E2eBaselineComparison.Report first = stage.evaluateWithBaseline(ctx, specCases, allCases, afterWithPreExisting);
        assertThat(probeCalls.get()).isEqualTo(1);
        assertThat(first.allNonBlockingPassed()).isTrue();
        assertThat(first.summary()).containsEntry("fixed", 1).containsEntry("preExistingFailure", 1);

        // 2) 重试轮再次评估同一入口：已缓存进 baseline checkpoint，不再重复触发懒核验
        E2eBaselineComparison.Report second = stage.evaluateWithBaseline(ctx, specCases, allCases, afterWithPreExisting);
        assertThat(probeCalls.get()).isEqualTo(1);
        assertThat(second.allNonBlockingPassed()).isTrue();
    }

    @Test
    @DisplayName("单例隔离回归：无 @SpringBootApplication 启动类的项目不改写 E2eStage.serviceE2e 单例字段")
    void nonStartableProjectDoesNotMutateSingletonServiceE2eFlag(@TempDir Path plainDir) throws Exception {
        // 放一个纯 Python 占位文件，没有 @SpringBootApplication，构建步直接跳过
        Files.writeString(plainDir.resolve("app.py"), "print('hi')\n");

        E2eStage stage = new E2eStage(
                mock(TargetProcessManager.class), mock(DiffExtractService.class),
                mock(ImpactAnalysisService.class), mock(TestScopeService.class),
                mock(PiFlowClient.class), new ObjectMapper());
        stage.serviceE2e = true;

        InMemoryAgentEvents events = new InMemoryAgentEvents();
        WorkbenchFixRun run = WorkbenchFixRun.builder().id(11L).itemKey("k-py").sessionId(200L)
                .worktreePath(plainDir.toString()).build();
        WorkbenchItem item = WorkbenchItem.builder().itemKey("k-py").projectPath(plainDir.toString()).title("t").build();
        StageContext ctx = new StageContext(run, item, new WorkbenchEventSink(events, new ObjectMapper()),
                new HashMap<>(Map.of("spec", Map.of("testCases", List.of()))), null);

        StageHandler.StageOutcome outcome = stage.execute(ctx);

        assertThat(outcome.kind()).isEqualTo(StageHandler.StageOutcome.DONE);
        assertThat(stage.serviceE2e).as("单例字段不能被非启动类项目永久改成 false").isTrue();
    }

    private static Map<String, Object> result(String name, String request, String source, int status, boolean passed) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("request", request);
        m.put("source", source);
        m.put("expected", "spec".equals(source) ? "200" : "2xx/4xx");
        m.put("status", status);
        m.put("passed", passed);
        return m;
    }
}
