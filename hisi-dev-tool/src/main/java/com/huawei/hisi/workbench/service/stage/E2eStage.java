package com.huawei.hisi.workbench.service.stage;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.apm.model.TargetProcessInfo;
import com.huawei.hisi.apm.service.TargetProcessManager;
import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.mergeanalysis.model.ImpactResult;
import com.huawei.hisi.mergeanalysis.model.TestScopeResult;
import com.huawei.hisi.mergeanalysis.service.DiffExtractService;
import com.huawei.hisi.mergeanalysis.service.ImpactAnalysisService;
import com.huawei.hisi.mergeanalysis.service.MergeAnalysisIndex;
import com.huawei.hisi.mergeanalysis.service.TestScopeService;
import com.huawei.hisi.piagent.FlowToolManifest;
import com.huawei.hisi.piagent.PiFlowClient;
import com.huawei.hisi.service.UnifiedTextService;
import com.huawei.hisi.workbench.service.StageContext;
import com.huawei.hisi.workbench.service.exec.CommandRunner;
import com.huawei.hisi.workbench.service.exec.HttpMappingScanner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import jakarta.annotation.PreDestroy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 阶段 7 · 全链路 E2E：构建 → 合入分析测试点（修复 diff 的影响面）→ 本地启动 → HTTP 健康检查 →
 * 逐条执行 Spec 里的 api 用例 ∪ 合入分析测试点 → 项目带前端套件时跑它的 Playwright。任一步不过都回到开发（retry）。
 *
 * <p>用例取自 Spec 产物与合入分析测试点：后者对修复分支的工作区改动跑 diff→影响面→测试范围，
 * 受影响的本服务 HTTP 入口作为测试点（{@code workbench.fix.e2e.merge-analysis}，默认开；无图谱数据或
 * 任何异常时回落 Spec-only）。Spec 与合入分析都没有任何 api / e2e 用例时明确失败——只启动不验证不能算通过。
 * 每条 api 用例的路径先和代码里的接口映射核对：路径写错导致的 404 不是通过。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class E2eStage implements StageHandler {

    private static final int HTTP_READY_WAIT_SECONDS = 60;
    private static final Pattern STATUS_IN_TEXT = Pattern.compile("\\b([2-5]\\d{2})\\b");
    private static final Pattern PATH_PARAM = Pattern.compile("\\{[^/}]+}");

    private final TargetProcessManager processManager;
    /** 合入分析测试点的三个服务：diff（工作区口径）→ 影响面 → 测试范围 */
    final DiffExtractService diffExtract;
    final ImpactAnalysisService impactAnalysis;
    final TestScopeService testScope;
    /** 合入分析失败/超时时的模型兜底：pi 带只读工具自己完成影响分析 */
    final PiFlowClient piClient;
    /** 合入分析索引归档用（mergeAnalysis/<runId>.json） */
    private final ObjectMapper objectMapper;
    private final CommandRunner runner = new CommandRunner();
    /** 内联合入分析管道跑在守护线程上：超时只放弃结果，线程不阻塞运行收尾。 */
    private final ExecutorService maExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "wb-ma-pipeline");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * 被测服务用独立的 user.home。很多应用把数据库、日志写在 ~/.xxx 下——被测的甚至可能就是本工具自己
     * 的另一个版本，共用一个库会直接读写开发者的真实数据。项目启动依赖真实 home 下的凭据时可以关掉。
     */
    @Value("${workbench.fix.e2e.isolate-home:true}")
    private boolean isolateHome = true;

    /**
     * 全链路 E2E 是否启动被测服务。默认启动（构建 → 启动 → 健康检查 → 接口用例）；
     * 被分析的项目不适合在本机拉起来时关掉，这一阶段退为「构建 + 前端 E2E」，并在产物里写明没有启动服务。
     */
    @Value("${workbench.fix.e2e.start-service:true}")
    boolean serviceE2e = true;

    /**
     * 是否对修复分支的改动跑合入分析、把受影响的本服务 HTTP 入口作为 E2E 测试点（与 Spec 用例并集执行）。
     * 项目没有图谱数据时影响面为空，自然回落 Spec-only；失败/超时交模型兜底，绝不拖垮运行。
     */
    @Value("${workbench.fix.e2e.merge-analysis:true}")
    boolean mergeAnalysis = true;

    /** 内联合入分析管道的超时预算（秒）：超过就按失败走模型兜底，防止测试范围批次等待把 E2E 阶段挂死。 */
    @Value("${workbench.fix.e2e.merge-analysis.timeout-seconds:240}")
    int maTimeoutSeconds = 240;

    /**
     * 是否启用修复前基线对照（Spec 用例修复前预采 + 合入分析失败入口按需基线核验）。
     * 避免被分析项目本身的既有 500 接口误杀本次修复，并在报告里明确给出修复前→修复后状态对照。
     */
    @Value("${workbench.fix.e2e.baseline:true}")
    boolean baselineEnabled = true;

    @Override
    public String key() {
        return "e2e";
    }

    @Override
    public StageOutcome execute(StageContext ctx) {
        Path worktree = Path.of(ctx.run().getWorktreePath());
        Map<String, Object> spec = ctx.artifact("spec");
        List<Map<String, Object>> apiCases = TestsStage.testCases(spec, "api");
        List<Map<String, Object>> e2eCases = TestsStage.testCases(spec, "e2e");
        // 项目里没有 @SpringBootApplication 启动类时，「启动服务做接口验证」物理上无法执行：
        // 用局部变量而非改写单例字段 serviceE2e，避免污染同进程后续修复运行！
        boolean projectStartable = CommandRunner.hasSpringBootApplication(worktree);
        boolean runServiceE2e = this.serviceE2e && projectStartable;
        if (this.serviceE2e && !projectStartable) {
            ctx.log("项目没有 @SpringBootApplication 启动类，E2E 阶段只验证构建，不启动服务");
        }

        Map<String, Object> output = new LinkedHashMap<>();
        List<String> steps = new ArrayList<>();

        // 1. 构建
        CommandRunner.Result build = build(worktree, ctx);
        steps.add("构建：" + (build.ok() ? "通过" : "失败"));
        if (!build.ok()) {
            output.put("steps", steps);
            output.put("passed", false);
            output.put("buildTail", tail(build.output(), 4000));
            ctx.publish("e2e", output);
            return StageOutcome.retry(output, "构建失败");
        }
        ctx.log("构建通过");

        // 1.5 合入分析测试点：对修复分支的工作区改动跑 diff→影响面→测试范围，
        // 受影响的本服务 HTTP 入口作为 E2E 测试点，与 Spec 用例并集执行（开关可关；
        // 失败/超时交模型兜底做影响分析，任何情况都不拖垮运行）
        List<Map<String, Object>> mergeCases = List.of();
        Map<String, Object> mergeInfo = Map.of();
        if (runServiceE2e && mergeAnalysis) {
            MergePoints merge = mergeAnalysisTestPoints(ctx, worktree);
            mergeCases = merge.cases();
            mergeInfo = merge.info();
            if (!mergeInfo.isEmpty()) {
                output.put("mergeAnalysis", mergeInfo);
                if (!Boolean.TRUE.equals(mergeInfo.get("failed"))) {
                    steps.add("合入分析测试点：" + mergeInfo.get("pointCount") + " 条（受影响入口 "
                            + mergeInfo.get("affectedEntryCount") + "，跳过 " + mergeInfo.get("skippedCount") + "）");
                } else if ("model".equals(mergeInfo.get("fallback"))) {
                    steps.add("合入分析失败：" + mergeInfo.get("rootCause") + "；已由模型完成影响分析，产出 "
                            + mergeInfo.get("pointCount") + " 条测试点");
                } else {
                    steps.add("合入分析失败：" + mergeInfo.get("rootCause") + "；模型兜底也失败（"
                            + mergeInfo.get("fallbackError") + "），按 Spec 用例执行");
                }
            }
        }
        List<Map<String, Object>> apiCasesAll = unionApiCases(apiCases, mergeCases);
        steps.add("用例：api " + apiCasesAll.size() + " 条，e2e " + e2eCases.size() + " 条");

        // 双空才失败：Spec 与合入分析都没有可执行的测试点（关闭服务启动时 Spec 本来就不要求用例，见 SpecStage）
        if (runServiceE2e && apiCasesAll.isEmpty() && e2eCases.isEmpty()) {
            output.put("steps", steps);
            output.put("passed", false);
            output.put("reason", "Spec 未定义 api/e2e 用例，合入分析也没有算出可执行的测试点");
            ctx.publish("e2e", output);
            ctx.log("Spec 未定义 api/e2e 用例且合入分析没有可执行测试点，全链路 E2E 无从执行");
            return StageOutcome.failed("Spec 未定义 api/e2e 用例且合入分析没有可执行测试点，全链路 E2E 无从执行");
        }

        if (!runServiceE2e) {
            // 不启动服务做接口验证（配置关闭，或项目没有 @SpringBootApplication 启动类）：这一阶段只验证构建与前端 E2E，
            // 并如实写明没有启动服务
            steps.add(projectStartable
                    ? "启动服务：已在配置中关闭（workbench.fix.e2e.start-service=false），未执行接口用例"
                    : "启动服务：项目没有 @SpringBootApplication 启动类，无法启动，未执行接口用例");
            ctx.log(steps.get(steps.size() - 1));
            Map<String, Object> frontend = e2eCases.isEmpty() ? null : runFrontendE2e(worktree, e2eCases, ctx);
            boolean frontendOk = frontend == null || !Boolean.FALSE.equals(frontend.get("passed"));
            if (frontend != null) {
                steps.add("前端 E2E：" + frontend.get("summary"));
                output.put("frontendE2e", frontend);
            }
            output.put("steps", steps);
            output.put("serviceStarted", false);
            output.put("passed", frontendOk);
            if (!frontendOk) {
                output.put("reason", "前端 E2E 存在失败用例");
            }
            ctx.publish("e2e", output);
            return frontendOk ? StageOutcome.done(output) : StageOutcome.retry(output, "前端 E2E 存在失败用例");
        }
        output.put("serviceStarted", true);

        // 2–5. 启动 → 健康检查 → api 用例 → 前端 E2E，全程保持服务运行，最后停掉
        String sessionId = "wb-e2e-" + ctx.run().getId();
        AtomicReference<TargetProcessInfo> infoRef = new AtomicReference<>();
        AtomicReference<String> statusRef = new AtomicReference<>("LAUNCHING");
        List<Map<String, Object>> apiResults = null;
        boolean frontendOk = true;
        try {
            String startFailure = startService(worktree, sessionId, infoRef, statusRef, ctx);
            if (startFailure != null) {
                steps.add("启动：失败");
                return retryAfter(ctx, output, steps, startFailure);
            }
            int port = infoRef.get().getTargetPort();
            steps.add("启动：端口 " + port);
            ctx.log("服务已启动，端口 " + port);

            String health = healthCheck(port);
            if (health == null) {
                steps.add("健康检查：" + HTTP_READY_WAIT_SECONDS + " 秒内服务没有响应 HTTP");
                return retryAfter(ctx, output, steps, "服务启动后 " + HTTP_READY_WAIT_SECONDS
                        + " 秒内没有响应 HTTP 请求（端口在监听，但服务没有就绪）\n" + serviceTail(sessionId));
            }
            steps.add("健康检查：" + health);
            ctx.log(steps.get(steps.size() - 1));

            apiResults = runApiCases(apiCasesAll, port, worktree, ctx);
            long apiPassed = apiResults.stream().filter(r -> Boolean.TRUE.equals(r.get("passed"))).count();
            steps.add("API 用例：" + apiResults.size() + " 条，通过 " + apiPassed);
            output.put("apiResults", apiResults);

            Map<String, Object> frontend = runFrontendE2e(worktree, e2eCases, ctx);
            if (frontend == null) {
                // 没跑就是没跑：Spec 定义了前端用例而项目没有 Playwright 套件时，不能算通过
                frontendOk = e2eCases.isEmpty();
                if (!frontendOk) {
                    steps.add("前端 E2E：项目未配置 @playwright/test，Spec 的 e2e 用例无法执行");
                    ctx.log(steps.get(steps.size() - 1));
                }
            } else {
                frontendOk = !Boolean.FALSE.equals(frontend.get("passed"));
                steps.add("前端 E2E：" + frontend.get("summary"));
                output.put("frontendE2e", frontend);
            }
        } finally {
            processManager.shutdown(sessionId);
            steps.add("停止服务");
        }

        // 6. 修复前基线对照（Spec 预采结果 + 合入分析失败入口按需懒核验）
        E2eBaselineComparison.Report comparison = evaluateWithBaseline(ctx, apiCases, apiCasesAll, apiResults);
        output.put("comparison", comparison.rows());
        output.put("comparisonSummary", comparison.summary());
        steps.add("基线对照：" + comparison.summaryLine());
        ctx.log("基线对照：" + comparison.summaryLine());

        boolean apiOk = comparison.allNonBlockingPassed();
        boolean allPassed = apiOk && frontendOk;
        String failure = describeComparisonFailures(comparison, frontendOk);

        output.put("steps", steps);
        output.put("passed", allPassed);
        if (!allPassed) {
            output.put("reason", failure);
        }
        ctx.publish("e2e", output);
        if (allPassed) {
            ctx.log("全链路 E2E 通过");
            return StageOutcome.done(output);
        }
        ctx.log("E2E 未通过：" + failure);
        return StageOutcome.retry(output, failure);
    }

    private StageHandler.StageOutcome retryAfter(StageContext ctx, Map<String, Object> output,
                                                 List<String> steps, String reason) {
        output.put("steps", steps);
        output.put("passed", false);
        output.put("reason", reason);
        ctx.publish("e2e", output);
        ctx.log("E2E 未通过：" + reason);
        return StageOutcome.retry(output, reason);
    }

    // ──────────────────────────── 合入分析测试点 ────────────────────────────

    record MergePoints(List<Map<String, Object>> cases, Map<String, Object> info) {}

    /**
     * 对修复分支的工作区改动跑合入分析（diff → 影响面 → 测试范围），产出可执行的 api 测试点。
     * 基线分支没记录（旧运行 / 重启恢复）跳过；管道失败或超时交给模型兜底（{@link #modelFallback}），
     * 绝不拖垮运行。成功与失败的结果都归档成索引文件（{@link MergeAnalysisIndex}），供 {@code ma_*} MCP 工具按需取数。
     */
    MergePoints mergeAnalysisTestPoints(StageContext ctx, Path worktree) {
        String baseBranch = ctx.run().getBaseBranch();
        if (baseBranch == null || baseBranch.isBlank()) {
            ctx.log("运行没有记录基线分支（旧运行或重启恢复），合入分析跳过，按 Spec 用例执行");
            return new MergePoints(List.of(), Map.of());
        }
        long runId = ctx.run().getId();
        Map<String, Object> index = new LinkedHashMap<>();
        index.put("runId", runId);
        index.put("worktree", worktree.toString());
        index.put("baseBranch", baseBranch);
        index.put("generatedAt", java.time.Instant.now().toString());
        try {
            MergePoints points = runPipeline(ctx, worktree, baseBranch);
            index.put("status", "OK");
            index.putAll(points.info());
            MergeAnalysisIndex.write(worktree, runId, index, objectMapper);
            return points;
        } catch (Exception e) {
            String rootCause = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("[WorkbenchFix] runId={} 合入分析失败，交给模型兜底: {}", runId, rootCause);
            index.put("status", "FAILED");
            index.put("rootCause", rootCause);
            List<String> changedFiles = DevelopStage.changesIn(worktree);
            index.put("files", changedFiles.stream().map(f -> Map.of("filePath", f)).toList());
            MergePoints fallback = modelFallback(ctx, worktree, baseBranch, rootCause, changedFiles);
            index.put("fallback", fallback.info().get("fallback"));
            index.put("fallbackError", fallback.info().get("fallbackError"));
            index.put("pointCount", fallback.info().get("pointCount"));
            MergeAnalysisIndex.write(worktree, runId, index, objectMapper);
            return fallback;
        }
    }

    /** 管道本体跑在守护线程上，超时预算内没出结果就按失败处理（合入分析不阻塞修复流）。 */
    private MergePoints runPipeline(StageContext ctx, Path worktree, String baseBranch) throws Exception {
        CompletableFuture<MergePoints> future = CompletableFuture.supplyAsync(() -> {
            DiffResult diff = diffExtract.extractWorktreeDiff(worktree.toString(), baseBranch);
            ImpactResult impact = impactAnalysis.analyze(ctx.item().getProjectPath(), diff);
            TestScopeResult scope = testScope.generateTestScope(impact, diff, ctx::log);
            return toMergePoints(diff, impact, scope, baseBranch);
        }, maExecutor);
        try {
            return future.get(maTimeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IllegalStateException("合入分析超时（超过 " + maTimeoutSeconds + " 秒）", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(cause.getMessage(), cause);
        }
    }

    private static final String MA_FALLBACK_SYSTEM = """
            你是影响分析专家。修复流里的合入分析管道失败了（根因见用户消息），由你接手完成影响分析：
            - 用工具查图谱（kg_entry_points / kg_root_entries / kg_callees_tree / kg_method_by_class / kg_affecting 等）
              确定修复改动会影响哪些 HTTP 入口；合入分析归档（ma_diff_files / ma_impact_entries / ma_test_scope）
              里有能用的部分就按需取用，不用全量读
            - 每个受影响的本服务 HTTP 入口产出一条测试点；跨服务入口只写进 skippedNotes
            - 测试点要求：name 用「类名.方法名」，target 形如 "VERB /路径模板"（路径模板用代码里的原始写法），
              verify 一律 "2xx/4xx"
            最后一条消息只输出一个 JSON 对象（不要代码围栏、不要其它文字）：
            {"points": [{"name": "...", "target": "GET /xxx", "verify": "2xx/4xx"}], "skippedNotes": ["..."]}
            """;

    /** 合入分析失败后的模型兜底：pi 带只读工具自己完成影响分析；兜底也失败就回落 Spec-only。 */
    MergePoints modelFallback(StageContext ctx, Path worktree, String baseBranch, String rootCause,
                              List<String> changedFiles) {
        Map<String, Object> specOnly = new LinkedHashMap<>();
        specOnly.put("failed", true);
        specOnly.put("rootCause", rootCause);
        specOnly.put("fallback", "spec-only");
        try {
            String sessionId = "wb-ma-" + ctx.run().getId() + "-" + UUID.randomUUID().toString().substring(0, 8);
            ctx.log("合入分析失败（" + rootCause + "），交给模型完成影响分析");
            PiFlowClient.PiResult result = piClient.run(FlowToolManifest.WORKBENCH_MA, sessionId, worktree, null,
                    MA_FALLBACK_SYSTEM, fallbackPrompt(rootCause, baseBranch, changedFiles), event -> { }, ctx::cancelled);
            if (result == null || "cancelled".equals(result.stopReason()) || "aborted".equals(result.stopReason())) {
                specOnly.put("fallbackError", "兜底会话被取消");
                return new MergePoints(List.of(), specOnly);
            }
            if (result.timedOut()) {
                specOnly.put("fallbackError", "兜底会话超时");
                return new MergePoints(List.of(), specOnly);
            }
            List<Map<String, Object>> points = parseFallbackPoints(result.finalText());
            if (points.isEmpty()) {
                specOnly.put("fallbackError", "兜底会话没有产出可执行的测试点");
                return new MergePoints(List.of(), specOnly);
            }
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("failed", true);
            info.put("rootCause", rootCause);
            info.put("fallback", "model");
            info.put("pointCount", points.size());
            info.put("affectedEntryCount", points.size());
            info.put("skippedCount", 0);
            info.put("entries", List.of());
            info.put("groups", List.of());
            ctx.log("模型兜底完成影响分析，产出 " + points.size() + " 条测试点");
            return new MergePoints(points, info);
        } catch (Exception e) {
            String fallbackError = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            specOnly.put("fallbackError", fallbackError);
            ctx.log("模型兜底失败，按 Spec 用例执行：" + fallbackError);
            return new MergePoints(List.of(), specOnly);
        }
    }

    static String fallbackPrompt(String rootCause, String baseBranch, List<String> changedFiles) {
        StringBuilder sb = new StringBuilder();
        sb.append("合入分析管道失败，根因：").append(rootCause).append('\n');
        sb.append("基线分支：").append(baseBranch).append('\n');
        if (changedFiles.isEmpty()) {
            sb.append("变更文件清单也没拿到（git 不可用），请从图谱与归档里自行判断影响范围。\n");
        } else {
            sb.append("变更文件（git status 兜底清单）：\n");
            for (String file : changedFiles) {
                sb.append("- ").append(file).append('\n');
            }
        }
        sb.append("\n按系统提示词完成影响分析并输出测试点 JSON。");
        return sb.toString();
    }

    /** 兜底会话输出 → 可执行的 api 测试点：容错清洗 + 落点校验，坏条目直接丢弃。 */
    List<Map<String, Object>> parseFallbackPoints(String text) {
        try {
            String cleaned = UnifiedTextService.cleanJsonResponse(text);
            Map<String, Object> parsed = objectMapper.readValue(cleaned, new TypeReference<Map<String, Object>>() { });
            Object raw = parsed.get("points");
            List<Map<String, Object>> out = new ArrayList<>();
            if (raw instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?> rawPoint)) {
                        continue;
                    }
                    Map<String, Object> point = (Map<String, Object>) rawPoint;
                    String target = String.valueOf(point.getOrDefault("target", "")).trim();
                    if (SpecStage.parseRequest(target) == null) {
                        continue;
                    }
                    Map<String, Object> testCase = new LinkedHashMap<>();
                    testCase.put("name", "合入分析(模型) · " + String.valueOf(point.getOrDefault("name", "未命名")).trim());
                    testCase.put("target", target);
                    testCase.put("verify", "2xx/4xx");
                    out.add(testCase);
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("[WorkbenchFix] 兜底测试点解析失败: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 测试点以影响面的入口事实为准（不依赖模型回写的 urlPattern）：本服务 HTTP 入口按「动词 + 路径」去重
     * 成一条 api 用例；跨服务与非 HTTP（MQ/Feign）入口只记录不执行——被测的只有本服务。
     */
    static MergePoints toMergePoints(DiffResult diff, ImpactResult impact, TestScopeResult scope,
                                     String baseBranch) {
        List<Map<String, Object>> cases = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        List<ImpactResult.AffectedEntryPoint> entries = impact.getAffectedEntryPoints() == null
                ? List.of() : impact.getAffectedEntryPoints();
        int affected = 0;
        for (ImpactResult.AffectedEntryPoint ep : entries) {
            if (ep.getNodeId() == null) {
                continue;
            }
            affected++;
            String label = simpleName(ep.getClassName()) + "." + nz(ep.getMethodName(), "?");
            boolean http = "HTTP".equalsIgnoreCase(ep.getEntryType()) || "FASTAPI_ROUTE".equalsIgnoreCase(ep.getEntryType());
            if (!http) {
                skipped.add(Map.of("name", label, "reason", "非 HTTP 入口（" + nz(ep.getEntryType(), "?") + "），不在 E2E 阶段执行"));
                continue;
            }
            if (Boolean.TRUE.equals(ep.getCrossService())) {
                skipped.add(Map.of("name", label, "reason", "跨服务入口，被测服务不覆盖"));
                continue;
            }
            String path = ep.getUrlPattern();
            if (path == null || path.isBlank()) {
                skipped.add(Map.of("name", label, "reason", "入口没有 URL 模式"));
                continue;
            }
            String method = ep.getHttpMethod() == null || ep.getHttpMethod().isBlank()
                    ? "GET" : ep.getHttpMethod().toUpperCase(java.util.Locale.ROOT);
            String key = method + " " + path;
            if (!seen.add(key)) {
                continue;
            }
            Map<String, Object> testCase = new LinkedHashMap<>();
            testCase.put("name", "合入分析 · " + label);
            testCase.put("target", method + " " + path);
            // 冒烟口径：2xx 或 4xx 都算通过（4xx 证明路由与处理器工作正常，5xx 才是缺陷）
            testCase.put("verify", "2xx/4xx");
            cases.add(testCase);
        }
        // 索引明细（归档与 ma_* MCP 工具按需取数用）：测试组带全量用例、入口与文件清单
        List<Map<String, Object>> groups = new ArrayList<>();
        if (scope.getGroups() != null) {
            for (TestScopeResult.TestCaseGroup group : scope.getGroups()) {
                List<Map<String, Object>> testCases = new ArrayList<>();
                if (group.getTestCases() != null) {
                    for (TestScopeResult.TestCase testCase : group.getTestCases()) {
                        Map<String, Object> tc = new LinkedHashMap<>();
                        tc.put("description", testCase.getDescription());
                        tc.put("riskLevel", testCase.getRiskLevel());
                        tc.put("reason", testCase.getReason());
                        testCases.add(tc);
                    }
                }
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("name", nz(group.getEntryPointName(), "?"));
                g.put("riskLevel", nz(group.getRiskLevel(), "MEDIUM"));
                g.put("urlPattern", nz(group.getUrlPattern(), ""));
                g.put("serviceName", nz(group.getServiceName(), ""));
                g.put("coveredEntryIds", group.getCoveredEntryIds() == null ? List.of() : group.getCoveredEntryIds());
                g.put("testCaseCount", testCases.size());
                g.put("testCases", testCases);
                groups.add(g);
            }
        }
        List<Map<String, Object>> entryMaps = new ArrayList<>();
        for (ImpactResult.AffectedEntryPoint ep : entries) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("nodeId", ep.getNodeId());
            m.put("entryType", ep.getEntryType());
            m.put("httpMethod", ep.getHttpMethod());
            m.put("urlPattern", ep.getUrlPattern());
            m.put("className", ep.getClassName());
            m.put("methodName", ep.getMethodName());
            m.put("serviceName", ep.getServiceName());
            m.put("crossService", ep.getCrossService());
            entryMaps.add(m);
        }
        List<Map<String, Object>> fileMaps = new ArrayList<>();
        if (diff.getFiles() != null) {
            for (DiffResult.FileDiff file : diff.getFiles()) {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("filePath", file.getFilePath());
                f.put("changeType", file.getChangeType());
                f.put("additions", file.getAdditions());
                f.put("deletions", file.getDeletions());
                fileMaps.add(f);
            }
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("baseBranch", baseBranch);
        info.put("sourceBranch", nz(diff.getSourceBranch(), "?"));
        info.put("diffFiles", diff.getTotalFiles());
        info.put("affectedEntryCount", affected);
        info.put("pointCount", cases.size());
        info.put("skippedCount", skipped.size());
        info.put("riskLevel", nz(impact.getRiskLevel(), "-"));
        info.put("skipped", skipped);
        info.put("entries", entryMaps);
        info.put("files", fileMaps);
        info.put("groups", groups);
        return new MergePoints(cases, info);
    }

    /** Spec 用例 ∪ 合入分析测试点：同「动词 + 路径」的 Spec 用例优先（它带了模型定的通过标准），并打上 source 标签。 */
    static List<Map<String, Object>> unionApiCases(List<Map<String, Object>> apiCases,
                                                   List<Map<String, Object>> mergeCases) {
        Set<String> specKeys = new LinkedHashSet<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> testCase : apiCases) {
            Map<String, Object> copy = new LinkedHashMap<>(testCase);
            copy.putIfAbsent("source", "spec");
            out.add(copy);
            String[] request = SpecStage.parseRequest(String.valueOf(testCase.getOrDefault("target", "")));
            if (request != null) {
                specKeys.add(request[0] + " " + request[1]);
            }
        }
        if (mergeCases == null || mergeCases.isEmpty()) {
            return out;
        }
        for (Map<String, Object> mergeCase : mergeCases) {
            String[] request = SpecStage.parseRequest(String.valueOf(mergeCase.getOrDefault("target", "")));
            if (request != null && specKeys.contains(request[0] + " " + request[1])) {
                continue;
            }
            Map<String, Object> copy = new LinkedHashMap<>(mergeCase);
            copy.put("source", "merge-analysis");
            out.add(copy);
        }
        return out;
    }

    // ──────────────────────────── 修复前基线采集与对照 ────────────────────────────

    record BaselineProbe(boolean ok, String status, List<Map<String, Object>> apiResults, String note) {}

    /**
     * 在 DevelopStage 刚建完干净 worktree（纯 baseBranch 代码、尚未改任何文件）时调用一次，
     * 采集 Spec 里 api 用例的修复前基线并持久化到 {@code baseline} CHECKPOINT，供后续所有重试轮次复用。
     * 绝不抛出异常阻断开发阶段：即使基线自身构建/启动失败也仅记录原因。
     */
    public Map<String, Object> captureSpecBaseline(Path cleanWorktree, StageContext ctx) {
        if (!baselineEnabled || !this.serviceE2e) {
            return Map.of();
        }
        if (!CommandRunner.hasSpringBootApplication(cleanWorktree)) {
            return Map.of();
        }
        List<Map<String, Object>> specApiCases = unionApiCases(
                TestsStage.testCases(ctx.artifact("spec"), "api"), List.of());
        Map<String, Object> baseline = new LinkedHashMap<>();
        baseline.put("baseBranch", nz(ctx.run().getBaseBranch(), ""));
        baseline.put("baseCommit", gitRevParseHead(cleanWorktree));
        if (specApiCases.isEmpty()) {
            baseline.put("status", "SKIPPED");
            baseline.put("note", "Spec 未定义 api 用例，跳过修复前 Spec 基线采集");
            baseline.put("apiResults", List.of());
            ctx.publish("baseline", baseline);
            return baseline;
        }
        ctx.log("开始采集修复前基线（Spec API 用例 " + specApiCases.size() + " 条，分支 " + baseline.get("baseBranch") + "）");
        BaselineProbe probe = executeCasesOnDirectory(cleanWorktree, "wb-e2e-base-" + ctx.run().getId(), specApiCases, ctx, "基线");
        baseline.put("status", probe.status());
        baseline.put("apiResults", probe.apiResults());
        if (probe.note() != null && !probe.note().isBlank()) {
            baseline.put("note", probe.note());
        }
        ctx.publish("baseline", baseline);
        ctx.log("修复前基线采集结束：" + probe.status()
                + (probe.ok() ? "（" + probe.apiResults().size() + " 条）" : " — " + nz(probe.note(), "")));
        return baseline;
    }

    /**
     * 对照修复后结果与修复前基线；若合入分析新发现的非 Spec 入口出现失败且尚未有基线记录，
     * 按需基于 baseBranch 临时只读 worktree 懒核验一次，区分「既有故障」与「本次引入回归」。
     */
    E2eBaselineComparison.Report evaluateWithBaseline(StageContext ctx,
                                                      List<Map<String, Object>> specApiCases,
                                                      List<Map<String, Object>> apiCasesAll,
                                                      List<Map<String, Object>> afterResults) {
        Map<String, Object> baselineArtifact = new LinkedHashMap<>(ctx.artifact("baseline"));
        Map<String, Map<String, Object>> baselineByKey = E2eBaselineComparison.indexBaselineResults(baselineArtifact);
        Set<String> specKeys = E2eBaselineComparison.caseKeysOf(specApiCases);
        String baselineStatus = baselineArtifact.isEmpty() ? "NONE" : String.valueOf(baselineArtifact.getOrDefault("status", "NONE"));
        String baselineNote = baselineArtifact.get("note") == null ? null : String.valueOf(baselineArtifact.get("note"));

        // 找出修复后失败、且尚无基线记录的非 Spec（合入分析）用例，按需做一次懒基线核验
        Map<String, Map<String, Object>> caseByKey = new LinkedHashMap<>();
        for (Map<String, Object> tc : apiCasesAll) {
            caseByKey.put(E2eBaselineComparison.caseKey(tc), tc);
        }
        List<Map<String, Object>> missingFailedMergeCases = new ArrayList<>();
        for (Map<String, Object> r : afterResults) {
            if (Boolean.TRUE.equals(r.get("passed"))) {
                continue;
            }
            String key = E2eBaselineComparison.caseKey(r);
            if (specKeys.contains(key) || "spec".equals(r.get("source")) || baselineByKey.containsKey(key)) {
                continue;
            }
            Map<String, Object> tc = caseByKey.get(key);
            if (tc != null) {
                missingFailedMergeCases.add(tc);
            }
        }

        if (!missingFailedMergeCases.isEmpty() && baselineEnabled) {
            String baseRef = nz(baselineArtifact.get("baseCommit") == null ? null : String.valueOf(baselineArtifact.get("baseCommit")),
                    ctx.run().getBaseBranch());
            String projectPath = ctx.item() == null ? null : ctx.item().getProjectPath();
            if (baseRef != null && !baseRef.isBlank() && projectPath != null && !projectPath.isBlank()) {
                ctx.log("合入分析有 " + missingFailedMergeCases.size() + " 条入口失败且无基线记录，按需在基线 "
                        + baseRef + " 上核验是否为既有故障");
                BaselineProbe lazy = probeLazyBaseline(Path.of(projectPath), baseRef, missingFailedMergeCases, ctx);
                if (lazy.ok()) {
                    for (Map<String, Object> br : lazy.apiResults()) {
                        String k = E2eBaselineComparison.caseKey(br);
                        if (!k.isEmpty()) {
                            baselineByKey.put(k, br);
                        }
                    }
                    baselineArtifact.put("status", "CAPTURED");
                    baselineArtifact.put("baseBranch", nz(ctx.run().getBaseBranch(), ""));
                    baselineArtifact.put("baseCommit", baseRef);
                    baselineArtifact.put("apiResults", new ArrayList<>(baselineByKey.values()));
                    ctx.publish("baseline", baselineArtifact);
                    baselineStatus = "CAPTURED";
                } else if (lazy.note() != null && !lazy.note().isBlank()) {
                    baselineNote = baselineNote == null ? lazy.note() : baselineNote + "；" + lazy.note();
                }
            }
        }

        return E2eBaselineComparison.compare(afterResults, baselineByKey, specKeys, baselineStatus, baselineNote);
    }

    /** 基于 baseRef 建临时 detached worktree 跑基线核验，结束时无条件清理临时 worktree。 */
    BaselineProbe probeLazyBaseline(Path repoRoot, String baseRef,
                                    List<Map<String, Object>> casesToProbe, StageContext ctx) {
        Path tmpDir = Path.of(System.getProperty("java.io.tmpdir"),
                "wb-baseline-" + ctx.run().getId() + "-" + UUID.randomUUID().toString().substring(0, 8));
        boolean added = false;
        try {
            CommandRunner.Result add = runner.run(repoRoot,
                    List.of("git", "worktree", "add", "--detach", tmpDir.toAbsolutePath().toString(), baseRef),
                    line -> {}, 2, TimeUnit.MINUTES, null, null);
            if (!add.ok()) {
                return new BaselineProbe(false, "WORKTREE_FAILED", List.of(),
                        "创建临时基线 worktree 失败：" + tail(add.output(), 300));
            }
            added = true;
            return executeCasesOnDirectory(tmpDir, "wb-e2e-lazybase-" + ctx.run().getId(), casesToProbe, ctx, "合入基线");
        } catch (Exception e) {
            return new BaselineProbe(false, "ERROR", List.of(), "基线核验异常：" + e.getMessage());
        } finally {
            if (added) {
                try {
                    runner.run(repoRoot, List.of("git", "worktree", "remove", "--force", tmpDir.toAbsolutePath().toString()),
                            line -> {}, 1, TimeUnit.MINUTES, null, null);
                } catch (Exception ignored) {}
            }
            deleteQuietly(tmpDir);
        }
    }

    /** 在指定目录上执行「构建 → 启服 → 健康检查 → API 用例 → 停服」，供基线采集与懒核验复用。 */
    BaselineProbe executeCasesOnDirectory(Path dir, String sessionId,
                                          List<Map<String, Object>> cases, StageContext ctx, String label) {
        CommandRunner.Result build = build(dir, ctx);
        if (!build.ok()) {
            return new BaselineProbe(false, "BUILD_FAILED", List.of(), label + "构建失败");
        }
        AtomicReference<TargetProcessInfo> infoRef = new AtomicReference<>();
        AtomicReference<String> statusRef = new AtomicReference<>("LAUNCHING");
        try {
            String startFailure = startService(dir, sessionId, infoRef, statusRef, ctx);
            if (startFailure != null) {
                return new BaselineProbe(false, "START_FAILED", List.of(), label + "服务启动失败：" + tail(startFailure, 300));
            }
            int port = infoRef.get().getTargetPort();
            String health = healthCheck(port);
            if (health == null) {
                return new BaselineProbe(false, "HEALTH_FAILED", List.of(), label + "服务健康检查超时");
            }
            List<Map<String, Object>> results = runApiCases(cases, port, dir, ctx);
            return new BaselineProbe(true, "CAPTURED", results, null);
        } finally {
            processManager.shutdown(sessionId);
        }
    }

    private String gitRevParseHead(Path dir) {
        try {
            CommandRunner.Result r = runner.run(dir, List.of("git", "rev-parse", "HEAD"),
                    line -> {}, 30, TimeUnit.SECONDS, null, null);
            return r.ok() ? r.output().trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static String simpleName(String className) {
        if (className == null) {
            return "?";
        }
        int dot = className.lastIndexOf('.');
        return dot >= 0 ? className.substring(dot + 1) : className;
    }

    private static String nz(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    // ──────────────────────────── 各步实现 ────────────────────────────

    private CommandRunner.Result build(Path worktree, StageContext ctx) {
        List<String> command = new ArrayList<>();
        if (CommandRunner.isMavenProject(worktree)) {
            command.addAll(CommandRunner.mavenCommand(worktree));
            command.add("-q");
            command.add("package");
            command.add("-DskipTests");
        } else if (CommandRunner.isNodeProject(worktree)) {
            command.add(CommandRunner.npm());
            command.add("run");
            command.add("build");
        } else {
            // Python 等解释型项目没有构建步骤
            return new CommandRunner.Result(0, "skip: interpreted project", false);
        }
        return runner.run(worktree, command, ctx::log, 30, TimeUnit.MINUTES, null, null);
    }

    /** 启动方案：命令、工作目录、给人看的说明。 */
    record Launch(Path workDir, List<String> command, String how) {}

    private static final String BOOT_APP = "Lorg/springframework/boot/autoconfigure/SpringBootApplication;";
    private static final String WEB_CONTROLLER = "Lorg/springframework/web/bind/annotation/RestController;";
    private static final String WEB_CONTROLLER_ANNOTATED = "Lorg/springframework/web/bind/annotation/Controller;";
    private static final String HARNESS_MAIN = "wb.WbE2eApplication";

    /** 准备并启动服务。返回 null 表示已就绪；否则是失败原因，带上服务输出尾部。 */
    private String startService(Path worktree, String sessionId,
                                AtomicReference<TargetProcessInfo> infoRef,
                                AtomicReference<String> statusRef, StageContext ctx) {
        Launch launch;
        try {
            // 被测服务用独立的 user.home：很多应用把数据库、日志写在 ~/.xxx 下，E2E 不能读写开发者的真实数据
            Path home = isolateHome ? isolatedHome(worktree) : null;
            launch = launchPlanOf(worktree, home, ctx::log, runner);
        } catch (IOException e) {
            ctx.log("准备启动失败：" + e.getMessage());
            return "准备启动失败：" + e.getMessage();
        }
        if (launch == null) {
            ctx.log("项目没有可启动的服务：没有可执行 jar，编译产物里也没有启动入口或 Web 控制器");
            return "项目没有可启动的服务：没有可执行 jar，编译产物里也没有启动入口或 Web 控制器";
        }
        ctx.log("启动方式：" + launch.how());
        ctx.log("启动命令：" + String.join(" ", launch.command()));
        try {
            processManager.launchPlain(sessionId, launch.workDir().toString(), "wb-e2e", 0, launch.command(),
                    info -> {
                        infoRef.set(info);
                        statusRef.set(info.getStatus());
                    }, ctx::log);
        } catch (Exception e) {
            ctx.log("启动失败：" + e.getMessage());
            return "启动命令执行失败：" + e.getMessage();
        }
        // 端口就绪由 TargetProcessManager 轮询；这里等它的 READY 回调
        long deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            if ("READY".equals(statusRef.get())) {
                return null;
            }
            if ("ERROR".equals(statusRef.get()) || "STOPPED".equals(statusRef.get())) {
                ctx.log("启动状态异常：" + statusRef.get());
                return "服务进程在端口就绪前退出（状态 " + statusRef.get() + "）\n" + serviceTail(sessionId);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "等待服务启动时被中断";
            }
        }
        ctx.log("等待服务就绪超时");
        return "等待服务就绪超时（120 秒）\n" + serviceTail(sessionId);
    }

    private String serviceTail(String sessionId) {
        return "服务输出（尾部）：\n" + tail(String.join("\n", processManager.getOutputLines(sessionId, 60)), 3000);
    }

    /**
     * 怎么把待验证的服务拉起来，按项目现状逐级降级：
     * ① 构建出的 Spring Boot 可执行 jar；
     * ② 声明了 spring-boot 插件的项目用 spring-boot:run；
     * ③ Maven 项目的编译产物 + 依赖 classpath——项目自己没有启动入口时，由 E2E 夹具临时提供一个入口类
     *    （放在构建产物目录里，只负责拉起项目的 Web 层，不进入项目代码）；
     * ④ Node 项目的 npm start。都不适用就返回 null。
     */
    static Launch launchPlanOf(Path worktree) throws IOException {
        return launchPlanOf(worktree, null, line -> { }, new CommandRunner());
    }

    static Launch launchPlanOf(Path worktree, java.util.function.Consumer<String> log, CommandRunner runner)
            throws IOException {
        return launchPlanOf(worktree, null, log, runner);
    }

    /**
     * @param isolatedHome 被测服务的 user.home（为 null 表示不隔离）；放在构建产物目录下，不进入版本库
     */
    static Launch launchPlanOf(Path worktree, Path isolatedHome, java.util.function.Consumer<String> log,
                               CommandRunner runner) throws IOException {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        Path jar = findBootJar(worktree);
        if (jar != null) {
            // 工作目录是 worktree 根，jar 路径要写成相对它的路径
            String jarArg = worktree.toAbsolutePath().normalize().relativize(jar.toAbsolutePath()).toString().replace('\\', '/');
            String homeOption = isolatedHome == null ? "" : " \"-Duser.home=" + slash(isolatedHome) + "\"";
            if (windows) {
                // 参数逐个交给 ProcessBuilder（带空格的值由它加引号），不自己拼命令行
                List<String> command = new ArrayList<>(List.of("cmd", "/c", "java"));
                if (isolatedHome != null) {
                    command.add("-Duser.home=" + slash(isolatedHome));
                }
                command.add("-jar");
                command.add(jarArg);
                return new Launch(worktree, command, "Spring Boot 可执行 jar " + jarArg);
            }
            return new Launch(worktree, List.of("sh", "-c", "java" + homeOption + " -jar " + jarArg),
                    "Spring Boot 可执行 jar " + jarArg);
        }
        if (CommandRunner.isMavenProject(worktree)) {
            Path classes = classesDirOf(worktree);
            if (classes != null) {
                Path module = classes.getParent().getParent();
                String main = firstClass(classes, BOOT_APP);
                String pom = readText(module.resolve("pom.xml"));
                if (main != null && pom != null && pom.contains("spring-boot-maven-plugin")) {
                    List<String> maven = new ArrayList<>(CommandRunner.mavenCommand(module));
                    maven.add("spring-boot:run");
                    // Maven 自己要用真实的 ~/.m2，隔离只能加在它 fork 出来的应用 JVM 上；路径带空格时参数穿不过 .cmd，放弃隔离
                    if (isolatedHome != null && isolatedHome.toString().indexOf(' ') < 0) {
                        maven.add("-Dspring-boot.run.jvmArguments=-Duser.home=" + slash(isolatedHome));
                    } else if (isolatedHome != null) {
                        log.accept("worktree 路径带空格，spring-boot:run 方式无法隔离 user.home");
                    }
                    return new Launch(module, windows ? withCmd(maven) : maven, "mvn spring-boot:run，主类 " + main);
                }
                Launch launch = classpathLaunch(module, classes, main, isolatedHome, log, runner);
                if (launch != null) {
                    return launch;
                }
            }
        }
        if (CommandRunner.isNodeProject(worktree)) {
            List<String> start = new ArrayList<>(List.of(CommandRunner.npm(), "start"));
            return new Launch(worktree, windows ? withCmd(start) : start, "npm start");
        }
        return null;
    }

    static Path isolatedHome(Path worktree) throws IOException {
        Path home = worktree.toAbsolutePath().resolve("target/wb-e2e/home");
        Files.createDirectories(home);
        return home;
    }

    private static String slash(Path path) {
        return path.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    private static List<String> withCmd(List<String> command) {
        List<String> out = new ArrayList<>(List.of("cmd", "/c"));
        out.addAll(command);
        return out;
    }

    /** 编译产物目录：优先带启动入口的模块，其次有 Web 控制器的，再次任意一个存在的。 */
    static Path classesDirOf(Path worktree) {
        List<Path> candidates = new ArrayList<>();
        candidates.add(worktree.resolve("target/classes"));
        try (Stream<Path> modules = Files.list(worktree)) {
            modules.filter(Files::isDirectory).map(module -> module.resolve("target/classes")).forEach(candidates::add);
        } catch (IOException ignored) {
            // 列不出子模块：只看根目录
        }
        List<Path> existing = candidates.stream().filter(Files::isDirectory).toList();
        for (String marker : List.of(BOOT_APP, WEB_CONTROLLER)) {
            for (Path classes : existing) {
                if (!annotatedClasses(classes, marker).isEmpty()) {
                    return classes;
                }
            }
        }
        return existing.isEmpty() ? null : existing.get(0);
    }

    /**
     * 用编译产物 + 依赖 classpath 启动。classpath 很长，走 java 的 @argfile；
     * 项目没有主类时先编译一个夹具入口类。没有主类也没有 Web 控制器的项目起不了服务，返回 null。
     */
    private static Launch classpathLaunch(Path module, Path classes, String main, Path isolatedHome,
                                          java.util.function.Consumer<String> log, CommandRunner runner) throws IOException {
        List<String> controllers = annotatedClasses(classes, WEB_CONTROLLER);
        controllers.addAll(annotatedClasses(classes, WEB_CONTROLLER_ANNOTATED));
        if (main == null && controllers.isEmpty()) {
            return null;
        }
        Path harness = classes.getParent().resolve("wb-e2e");
        Files.createDirectories(harness);
        Path cpFile = harness.resolve("classpath.txt");
        List<String> resolve = new ArrayList<>(CommandRunner.mavenCommand(module));
        resolve.add("-q");
        resolve.add("dependency:build-classpath");
        resolve.add("-Dmdep.outputFile=" + cpFile.toAbsolutePath());
        // 只取编译+运行依赖：测试依赖（junit/mockito 等）不该上服务 classpath。
        // 插件 2.8 默认把 test scope 带进来，且只认 includeScope（不带 mdep 前缀）；
        // 新插件认 mdep.includeScope——两个都传，兼容新旧（不认识的那个被忽略）。
        resolve.add("-Dmdep.includeScope=compile");
        resolve.add("-DincludeScope=compile");
        CommandRunner.Result resolved = runner.run(module, resolve, log, 10, TimeUnit.MINUTES, null, null);
        String dependencies = readText(cpFile);
        if (dependencies == null && !resolved.ok()) {
            throw new IOException("解析依赖 classpath 失败：" + tail(resolved.output(), 600));
        }
        String classpath = dependencies == null ? "" : dependencies.trim();

        List<String> entries = new ArrayList<>();
        entries.add(classes.toAbsolutePath().toString());
        String entry = main;
        String how;
        if (main != null) {
            how = "编译产物 + 依赖 classpath，主类 " + main;
        } else {
            // 项目没有启动入口：夹具生成一个只负责拉起 Web 层的入口类，放在构建产物目录里
            Path source = harness.resolve("src/wb/WbE2eApplication.java");
            Path out = harness.resolve("classes");
            Path javacArgs = harness.resolve("javac.args");
            Files.createDirectories(source.getParent());
            Files.createDirectories(out);
            String basePackage = scanPackage(classNames(classes), controllers);
            Files.writeString(source, harnessSource(basePackage), StandardCharsets.UTF_8);
            writeArgFile(javacArgs, List.of("-encoding", "UTF-8",
                    "-cp", quote(entries.get(0) + File.pathSeparator + classpath),
                    "-d", quote(out.toString()), quote(source.toString())));
            CommandRunner.Result compiled = runner.run(module, List.of(jdkTool("javac"), "@" + javacArgs), log,
                    5, TimeUnit.MINUTES, null, null);
            if (!compiled.ok()) {
                throw new IOException("E2E 启动夹具编译失败：" + tail(compiled.output(), 600));
            }
            entries.add(0, out.toAbsolutePath().toString());
            entry = HARNESS_MAIN;
            how = "编译产物 + 依赖 classpath；项目没有启动入口，由 E2E 夹具提供入口（扫描包 " + basePackage + "）";
        }
        Path javaArgs = harness.resolve("java.args");
        writeArgFile(javaArgs, List.of("-cp", quote(String.join(File.pathSeparator, entries)
                + (classpath.isEmpty() ? "" : File.pathSeparator + classpath))));
        // 直接起 java（不经 shell），-D 参数原样传入
        List<String> command = new ArrayList<>(List.of(jdkTool("java"), "@" + javaArgs));
        if (isolatedHome != null) {
            command.add("-Duser.home=" + slash(isolatedHome));
        }
        command.add(entry);
        return new Launch(module, command, how);
    }

    /** 夹具入口：只做自动配置 + 组件扫描，把项目编译产物里的 Web 层原样拉起来。 */
    static String harnessSource(String basePackage) {
        return """
                package wb;

                import org.springframework.boot.SpringApplication;
                import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
                import org.springframework.context.annotation.ComponentScan;
                import org.springframework.context.annotation.Configuration;

                /** 工作台全链路 E2E 的临时启动入口：项目自己没有可启动的入口时用它拉起 Web 层，不进入项目代码。 */
                public class WbE2eApplication {

                    @Configuration
                    @EnableAutoConfiguration
                    @ComponentScan(basePackages = "%s")
                    public static class Boot {
                    }

                    public static void main(String[] args) {
                        SpringApplication.run(Boot.class, args);
                    }
                }
                """.formatted(basePackage);
    }

    /**
     * 夹具要扫描的包：全部类的公共包（通常就是项目的根包，控制器、服务都在它下面）。
     * 公共包退到了根（类分布在互不相干的顶层包里）时，改扫各控制器所在包的上一级。
     */
    static String scanPackage(List<String> classNames, List<String> controllers) {
        String common = classNames.isEmpty() ? "" : classNames.get(0);
        for (String name : classNames) {
            while (!name.startsWith(common + ".") && !common.isEmpty()) {
                common = common.contains(".") ? common.substring(0, common.lastIndexOf('.')) : "";
            }
        }
        if (!common.isEmpty() || controllers.isEmpty()) {
            return common;
        }
        List<String> packages = new ArrayList<>();
        for (String controller : controllers) {
            String parent = controller.contains(".") ? controller.substring(0, controller.lastIndexOf('.')) : "";
            if (!parent.isEmpty() && !packages.contains(parent)) {
                packages.add(parent);
            }
        }
        return String.join(",", packages);
    }

    /** 编译产物里带了指定注解的顶层类（内部类不算）的全限定名。 */
    static List<String> annotatedClasses(Path classesDir, String descriptor) {
        List<String> out = new ArrayList<>();
        for (String name : classNames(classesDir)) {
            if (describes(classesDir.resolve(name.replace('.', '/') + ".class"), descriptor)) {
                out.add(name);
            }
        }
        return out;
    }

    private static String firstClass(Path classesDir, String descriptor) {
        List<String> found = annotatedClasses(classesDir, descriptor);
        return found.isEmpty() ? null : found.get(0);
    }

    private static List<String> classNames(Path classesDir) {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(classesDir)) {
            return out;
        }
        try (Stream<Path> files = Files.walk(classesDir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".class"))
                    .filter(p -> !p.getFileName().toString().contains("$"))
                    .map(p -> classesDir.relativize(p).toString().replace('\\', '/'))
                    .map(p -> p.substring(0, p.length() - ".class".length()).replace('/', '.'))
                    .sorted().forEach(out::add);
        } catch (IOException ignored) {
            // 读不了的产物目录当作没有类
        }
        return out;
    }

    /** 类文件的常量池里是否出现某注解的描述符。 */
    private static boolean describes(Path classFile, String descriptor) {
        try {
            return new String(Files.readAllBytes(classFile), StandardCharsets.ISO_8859_1).contains(descriptor);
        } catch (IOException e) {
            return false;
        }
    }

    /** java / javac 的 @argfile：每行一个参数，带空格的值加引号（引号里反斜杠是转义符，路径统一成正斜杠）。 */
    private static void writeArgFile(Path file, List<String> arguments) throws IOException {
        Files.writeString(file, String.join("\n", arguments) + "\n", StandardCharsets.UTF_8);
    }

    private static String quote(String value) {
        return "\"" + value.replace('\\', '/').replace("\"", "\\\"") + "\"";
    }

    /** 用运行后端的这套 JDK 里的工具，避免依赖 PATH。 */
    private static String jdkTool(String name) {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        Path tool = Path.of(System.getProperty("java.home"), "bin", windows ? name + ".exe" : name);
        return Files.isRegularFile(tool) ? tool.toString() : name;
    }

    private static String readText(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            return null;
        }
    }

    /** 根目录或一层子模块的 target 下，带 BOOT-INF 的那个 jar（即 Spring Boot 可执行包）。 */
    static Path findBootJar(Path worktree) {
        List<Path> targets = new ArrayList<>();
        targets.add(worktree.resolve("target"));
        try (Stream<Path> modules = Files.list(worktree)) {
            modules.filter(Files::isDirectory).map(module -> module.resolve("target")).forEach(targets::add);
        } catch (IOException ignored) {
            // 列不出子模块：只看根目录
        }
        for (Path target : targets) {
            if (!Files.isDirectory(target)) {
                continue;
            }
            try (Stream<Path> jars = Files.list(target)) {
                Path boot = jars.filter(p -> p.toString().endsWith(".jar"))
                        .filter(p -> !p.getFileName().toString().contains("-sources")
                                && !p.getFileName().toString().contains("-javadoc")
                                && !p.getFileName().toString().contains("-tests"))
                        .filter(E2eStage::isBootJar)
                        .findFirst().orElse(null);
                if (boot != null) {
                    return boot;
                }
            } catch (IOException ignored) {
                // 该目录读不了：看下一个
            }
        }
        return null;
    }

    private static boolean isBootJar(Path jar) {
        try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
            return zip.getEntry("BOOT-INF/") != null;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 等到服务真正响应 HTTP。返回对 /actuator/health 的探测结果（状态码只记录不判定，
     * 不是每个项目都暴露 actuator）；超时没有等到任何 HTTP 响应时返回 null。
     */
    private String healthCheck(int port) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        long deadline = System.currentTimeMillis() + HTTP_READY_WAIT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health"))
                                .timeout(Duration.ofSeconds(5)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                return "/actuator/health → " + response.statusCode() + (response.statusCode() == 200 ? "（UP）" : "");
            } catch (ConnectException | HttpTimeoutException notUpYet) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (IOException | IllegalArgumentException e) {
                // 服务有响应但探测请求本身出了问题：HTTP 已经通了
                return "服务已响应 HTTP；/actuator/health 探测异常：" + e.getMessage();
            }
        }
        return null;
    }

    /**
     * 逐条执行 api 用例。落点形如 {@code GET /users/{id}}：路径变量填成 1；
     * 通过标准里写明了状态码就精确比对，否则要求 2xx。路径先和代码里的接口映射核对。
     */
    private List<Map<String, Object>> runApiCases(List<Map<String, Object>> apiCases, int port, Path worktree, StageContext ctx) {
        List<Map<String, Object>> results = new ArrayList<>();
        List<String> mappings = HttpMappingScanner.scan(worktree);
        if (mappings.isEmpty()) {
            ctx.log("代码里没有扫到接口映射，跳过路径核对");
        }
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        for (Map<String, Object> testCase : apiCases) {
            String name = String.valueOf(testCase.getOrDefault("name", "未命名用例"));
            String verify = String.valueOf(testCase.getOrDefault("verify", ""));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("name", name);
            if (testCase.get("source") != null) {
                result.put("source", testCase.get("source"));
            }
            results.add(result);

            String[] request = SpecStage.parseRequest(String.valueOf(testCase.getOrDefault("target", "")));
            if (request == null) {
                result.put("passed", false);
                result.put("error", "用例落点格式不对（应形如 GET /users/{id}）：" + testCase.get("target"));
                ctx.log("API 用例 " + name + " 落点格式不对");
                continue;
            }
            String concretePath = PATH_PARAM.matcher(request[1]).replaceAll("1");
            String query = queryOf(String.valueOf(testCase.getOrDefault("target", "")));
            String url = "http://localhost:" + port + concretePath + query;
            result.put("request", request[0] + " " + concretePath + query);
            if (!mappings.isEmpty() && !HttpMappingScanner.matches(mappings, request[0], request[1])) {
                result.put("passed", false);
                result.put("error", "路径不在代码的接口映射中");
                ctx.log("API 用例 " + name + " 的路径 " + request[0] + " " + request[1] + " 不在代码的接口映射中");
                continue;
            }
            Integer expected = expectedStatus(verify);
            // 「4xx」语义：冒烟测试点（合入分析）不苛求 2xx——4xx 说明路由与处理器都工作正常（如 POST 没带 body 返回 400）
            boolean allow4xx = verify.contains("4xx");
            result.put("expected", expected == null ? (allow4xx ? "2xx/4xx" : "2xx") : String.valueOf(expected));
            try {
                String requestBody = testCase.get("body") == null ? "" : String.valueOf(testCase.get("body")).trim();
                HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20));
                if (!requestBody.isEmpty()) {
                    builder.header("Content-Type", "application/json");
                }
                HttpRequest httpRequest = builder.method(request[0], requestBody.isEmpty()
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(requestBody)).build();
                HttpResponse<String> response = client.send(httpRequest, HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();
                boolean passed = expected == null
                        ? (allow4xx ? status >= 200 && status < 500 : status >= 200 && status < 300)
                        : status == expected;
                result.put("status", status);
                result.put("passed", passed);
                String body = response.body() == null ? "" : response.body();
                result.put("body", body.substring(0, Math.min(200, body.length())));
                ctx.log("API 用例 " + name + "：" + request[0] + " " + concretePath + " → " + status + (passed ? " 通过" : " 未通过"));
            } catch (Exception e) {
                result.put("passed", false);
                result.put("error", e.getMessage());
                ctx.log("API 用例 " + name + " 执行失败：" + e.getMessage());
            }
        }
        return results;
    }

    /** 通过标准里写明的状态码（200–599）；没写就返回 null，按 2xx 判定。 */
    static Integer expectedStatus(String verify) {
        Matcher status = STATUS_IN_TEXT.matcher(verify == null ? "" : verify);
        return status.find() ? Integer.valueOf(status.group(1)) : null;
    }

    /** 用例落点里的查询串（{@code ?name=tom}），路径变量同样填成 1；没有就返回空串。 */
    static String queryOf(String target) {
        int query = target.indexOf('?');
        return query < 0 ? "" : PATH_PARAM.matcher(target.substring(query)).replaceAll("1");
    }

    /** 项目带 @playwright/test 时跑它的套件；没有套件时返回 null（跳过）。 */
    private Map<String, Object> runFrontendE2e(Path worktree, List<Map<String, Object>> e2eCases, StageContext ctx) {
        if (!CommandRunner.hasPlaywright(worktree)) {
            if (e2eCases.isEmpty()) {
                ctx.log("项目未配置 Playwright，前端 E2E 跳过");
            }
            return null;
        }
        ctx.log("运行前端 Playwright 套件");
        List<String> command = new ArrayList<>(List.of(CommandRunner.npx(), "playwright", "test"));
        for (Map<String, Object> testCase : e2eCases) {
            Object target = testCase.get("target");
            if (target instanceof String s && !s.isBlank()) {
                command.add(s);
            }
        }
        CommandRunner.Result result = runner.run(worktree, command, ctx::log, 20, TimeUnit.MINUTES, null, null);
        return Map.of("passed", result.ok(), "summary", result.ok() ? "通过" : "存在失败用例",
                "exitCode", result.exitCode(), "outputTail", tail(result.output(), 4000));
    }

    private static String describeComparisonFailures(E2eBaselineComparison.Report comparison, boolean frontendOk) {
        List<String> parts = new ArrayList<>();
        for (Map<String, Object> row : comparison.blockingRows()) {
            String verdict = String.valueOf(row.getOrDefault("verdict", ""));
            String label = switch (verdict) {
                case E2eBaselineComparison.VERDICT_REGRESSION -> "回归退化";
                case E2eBaselineComparison.VERDICT_STILL_FAILING -> "仍未修复";
                default -> "失败";
            };
            String detail = row.get("afterError") != null
                    ? String.valueOf(row.get("afterError"))
                    : (row.get("beforeStatus") != null
                            ? "基线 " + row.get("beforeStatus") + " → 修复后 " + row.get("afterStatus") + "，期望 " + row.get("expected")
                            : "期望 " + row.get("expected") + "，实际 " + row.get("afterStatus"));
            parts.add(row.get("name") + " [" + label + "]（" + detail + "）");
        }
        if (!frontendOk) {
            parts.add("前端 E2E 存在失败用例");
        }
        return "E2E 未通过：" + String.join("；", parts);
    }

    private static String tail(String text, int max) {
        return text == null ? "" : (text.length() <= max ? text : text.substring(text.length() - max));
    }

    @PreDestroy
    void shutdown() {
        maExecutor.shutdownNow();
    }
}
