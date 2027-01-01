package com.huawei.hisi.workbench.service.stage;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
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
import com.huawei.hisi.v8.V8Identity;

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
    /** 修复把修复前能启动的项目改成了没有启动类：失败结束，不回开发（见 {@link #execute} 开头的基线护栏）。 */
    static final String LOST_STARTUP_CLASS = "修复分支失去了修复前已有的启动类（@SpringBootApplication）：修复删掉或改坏了项目的启动入口，"
            + "服务起不来，Spec 里的接口用例也无从执行。这类改动不采纳；确实要移除启动入口的，请人工处理";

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

        Map<String, Object> output = new LinkedHashMap<>();
        List<String> steps = new ArrayList<>();

        // 2026-12-17 用户拍板：启动方式不再由「有没有 @SpringBootApplication」硬规则决定（见下方智能体启动）；
        // 但「项目有没有可启动的服务」仍影响 Spec/E2E 两阶段对 api 用例的要求口径——没有启动类的项目与关闭
        // start-service 等同，只验证构建，不要求 Spec 写 api/e2e 用例（与 SpecStage 同一判定，两边不矛盾）
        boolean projectStartable = CommandRunner.hasSpringBootApplication(worktree);
        if (!projectStartable) {
            // 基线护栏：修复前的项目能启动、修复后找不到启动类——修复把项目的启动入口删了（或改坏了）。
            // 这时不能降级成「只验构建」：降级等于放宽验收，2026-12-19 真机一条修复流删掉 Spring Boot 启动类后
            // 只验了构建就判了完成，Spec 里的 api 用例一条没执行。与 Spec 阶段同一个基线口径（待办的项目目录）
            String baseline = ctx.item().getProjectPath();
            if (baseline != null && !baseline.isBlank() && CommandRunner.hasSpringBootApplication(V8Identity.javaPath(baseline))) {
                steps.add("启动类：修复分支里找不到 @SpringBootApplication，修复前（" + baseline + "）有");
                output.put("steps", steps);
                output.put("passed", false);
                output.put("serviceStarted", false);
                output.put("reason", LOST_STARTUP_CLASS);
                ctx.publish("e2e", output);
                ctx.log(LOST_STARTUP_CLASS);
                return StageOutcome.failed(LOST_STARTUP_CLASS);
            }
            serviceE2e = false;
            ctx.log("项目没有 @SpringBootApplication 启动类，E2E 阶段只验证构建，不启动服务");
        }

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
        if (serviceE2e && mergeAnalysis) {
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
        // 服务不启动时接口用例一条都不会执行：步骤里如实写明，不能只列个条数让人以为跑了
        steps.add("用例：api " + apiCasesAll.size() + " 条，e2e " + e2eCases.size() + " 条"
                + (serviceE2e ? "" : "（服务未启动，api 用例未执行）"));

        // 双空才失败：Spec 与合入分析都没有可执行的测试点（关闭服务启动时 Spec 本来就不要求用例，见 SpecStage）
        if (serviceE2e && apiCasesAll.isEmpty() && e2eCases.isEmpty()) {
            output.put("steps", steps);
            output.put("passed", false);
            output.put("reason", "Spec 未定义 api/e2e 用例，合入分析也没有算出可执行的测试点");
            ctx.publish("e2e", output);
            ctx.log("Spec 未定义 api/e2e 用例且合入分析没有可执行测试点，全链路 E2E 无从执行");
            return StageOutcome.failed("Spec 未定义 api/e2e 用例且合入分析没有可执行测试点，全链路 E2E 无从执行");
        }

        if (!serviceE2e) {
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
        boolean allPassed = false;
        String failure = "服务启动失败";
        boolean agentLaunched = false;
        int agentPort = 0;
        List<Map<String, Object>> apiResults = List.of();
        boolean apiOk = false;
        boolean frontendOk = false;
        try {
            // 启动方式不再依赖「有没有 @SpringBootApplication」硬规则（多模块/非 Spring 项目会误判，2026-12-17 实测）：
            // 先让智能体按 skill 提示词自己决定启动方式并报告端口，失败再回落确定性启动，再失败才如实说明起不来
            AgentLaunch agent = agentLaunch(worktree, sessionId, ctx);
            String startFailure;
            int port;
            if (agent != null) {
                agentLaunched = true;
                agentPort = agent.port();
                port = agentPort;
                steps.add("启动（智能体）：" + agent.how());
                ctx.log("智能体已启动服务，端口 " + port + "（" + agent.how() + "）");
            } else {
                startFailure = startService(worktree, sessionId, infoRef, statusRef, ctx);
                if (startFailure != null) {
                    steps.add("启动：失败");
                    return retryAfter(ctx, output, steps, startFailure);
                }
                port = infoRef.get().getTargetPort();
                steps.add("启动：端口 " + port);
                ctx.log("服务已启动，端口 " + port);
            }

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
            apiOk = apiPassed == apiResults.size();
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

            allPassed = apiOk && frontendOk;
            failure = describeFailures(apiResults, frontendOk);
        } finally {
            processManager.shutdown(sessionId);
            if (agentLaunched && agentPort > 0) {
                killByPort(agentPort);
            }
            steps.add("停止服务");
        }

        // 基线对照：没通过的接口用例在修复前的服务上同样不成立的，是用例自身的问题，不算这次修复的账
        if (!apiOk) {
            int excused = judgeAgainstBaseline(ctx, worktree, apiCasesAll, apiResults, steps);
            output.put("apiResults", apiResults);
            if (excused > 0) {
                apiOk = apiResults.stream().allMatch(r -> !Boolean.FALSE.equals(r.get("passed"))
                        || Boolean.TRUE.equals(r.get("baselineFailed")));
                allPassed = apiOk && frontendOk;
                failure = describeFailures(counted(apiResults), frontendOk);
            }
        }

        // 常规启动检查：这一步的服务是智能体自己启动的，它可以在启动时绕开项目本身的问题
        // （2026-12-20 真机：交付改了 pom 让项目按常规方式起不来，智能体启动时手工换了 classpath 里的 slf4j）。
        // 其余都通过了才查——没通过的本来就要回开发；确定性启动回落的那条路本身就是常规启动，不用再查。
        if (allPassed && agentLaunched) {
            String plainStartFailure = plainStartGuard(ctx, worktree, steps);
            if (plainStartFailure != null) {
                allPassed = false;
                failure = plainStartFailure;
                output.put("serviceOutputTail", plainStartFailure);
            }
        }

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
        ctx.log(failure);
        return StageOutcome.retry(output, failure);
    }

    // ──────────────────────────── 基线对照 ────────────────────────────

    /**
     * 基线对照：修复分支上没通过的接口用例，拿修复前（基线分支）的服务再跑一遍。
     * 在基线上同样不成立的，是用例自身的问题（前置数据没准备、期望码与接口契约不符），不算这次修复的账。
     * 2026-12-19 真机：Spec 写的用例假设「会议室 1 已存在」、期望 200（接口契约是 201），修复流被打回开发，
     * 智能体为了过用例往服务里加了「启动时预置一间默认会议室」——任务范围外的行为被一条坏用例改掉了。
     * 基线检不出、建不出、起不来时不下结论，未通过的用例照旧计入。返回被判「用例自身问题」的条数。
     */
    private int judgeAgainstBaseline(StageContext ctx, Path worktree, List<Map<String, Object>> apiCases,
                                     List<Map<String, Object>> apiResults, List<String> steps) {
        String baseline = ctx.item().getProjectPath();
        String baseBranch = ctx.run().getBaseBranch();
        if (isBlank(baseline) || isBlank(baseBranch) || !Files.isDirectory(V8Identity.javaPath(baseline))) {
            return 0;
        }
        List<Integer> failing = new ArrayList<>();
        for (int i = 0; i < apiResults.size(); i++) {
            if (Boolean.FALSE.equals(apiResults.get(i).get("passed"))) {
                failing.add(i);
            }
        }
        if (failing.isEmpty()) {
            return 0;
        }
        Path baselineDir = Path.of(baseline);
        Path baselineWt = null;
        String sessionId = "wb-e2e-" + ctx.run().getId() + "-baseline";
        AtomicReference<TargetProcessInfo> infoRef = new AtomicReference<>();
        AtomicReference<String> statusRef = new AtomicReference<>("LAUNCHING");
        try {
            baselineWt = checkoutBaseline(baselineDir, worktree, baseBranch, ctx);
            if (baselineWt == null) {
                steps.add("基线对照：没有做成（基线 " + baseBranch + " 检出失败），未通过用例照旧计入");
                return 0;
            }
            if (!build(baselineWt, ctx).ok()) {
                steps.add("基线对照：没有做成（基线构建失败），未通过用例照旧计入");
                return 0;
            }
            String startFailure = startService(baselineWt, sessionId, infoRef, statusRef, ctx);
            if (startFailure != null || infoRef.get() == null || healthCheck(infoRef.get().getTargetPort()) == null) {
                steps.add("基线对照：没有做成（基线服务没有起来），未通过用例照旧计入");
                return 0;
            }
            List<Map<String, Object>> failingCases = new ArrayList<>();
            for (int i : failing) {
                failingCases.add(apiCases.get(i));
            }
            List<Map<String, Object>> baselineResults =
                    runApiCases(failingCases, infoRef.get().getTargetPort(), baselineWt, ctx);
            int excused = markBaselineFailed(apiResults, failing, baselineResults);
            steps.add(excused == 0
                    ? "基线对照：未通过用例在修复前（" + baseBranch + "）都能通过，是这次修复引入的问题"
                    : "基线对照：" + excused + " 条未通过用例在修复前（" + baseBranch + "）同样不成立——用例自身的问题"
                            + "（前置数据没准备 / 期望码与接口契约不符），不计入本次修复的判定：" + baselineFailedNames(apiResults));
            return excused;
        } catch (Exception e) {
            ctx.log("基线对照没有做成：" + e.getMessage());
            steps.add("基线对照：没有做成（" + e.getMessage() + "），未通过用例照旧计入");
            return 0;
        } finally {
            processManager.shutdown(sessionId);
            dropWorktree(baselineDir, baselineWt, ctx);
        }
    }

    /** 把基线分支检出到工作区旁的临时目录（不进主仓库目录），给基线对照和常规启动检查用；检不出返回 null。 */
    private Path checkoutBaseline(Path baselineDir, Path worktree, String baseBranch, StageContext ctx) throws IOException {
        Path baselineWt = Files.createTempDirectory(worktree.getParent(), "wb-baseline-");
        CommandRunner.Result checkedOut = runner.run(baselineDir,
                List.of("git", "worktree", "add", "--detach", slash(baselineWt), baseBranch),
                ctx::log, 5, TimeUnit.MINUTES, null, null);
        return checkedOut.ok() ? baselineWt : null;
    }

    private void dropWorktree(Path baselineDir, Path baselineWt, StageContext ctx) {
        if (baselineWt == null) {
            return;
        }
        runner.run(baselineDir, List.of("git", "worktree", "remove", "--force", slash(baselineWt)),
                ctx::log, 2, TimeUnit.MINUTES, null, null);
        runner.run(baselineDir, List.of("git", "worktree", "prune"),
                ctx::log, 2, TimeUnit.MINUTES, null, null);
    }

    // ──────────────────────────── 常规启动检查 ────────────────────────────

    /**
     * 交付的代码必须还能按常规方式启动：不用智能体的启动方式，直接用「编译产物 + 依赖」起一次。
     * 2026-12-20 真机（run #5）：交付改了 pom.xml，slf4j-api 解析成 1.7.36、和 logback 1.4.11 对不上，常规方式起不来；
     * E2E 没拦住——这一步的服务是智能体自己启动的，它启动时手工换了 classpath 里的 slf4j。
     * 只在基线能按常规方式启动时才下结论：基线自己都起不来（要特殊环境）的项目，修复后起不来不一定是修复的账；
     * 基线没检查成（检出失败、构建失败）同样不下结论。
     *
     * @return null 表示通过或不下结论；否则是失败原因，回到开发时拿到的就是它
     */
    String plainStartGuard(StageContext ctx, Path worktree, List<String> steps) {
        StringBuilder fixOutput = new StringBuilder();
        String fixFailure = plainStart(worktree, "wb-e2e-" + ctx.run().getId() + "-fixplain", ctx, fixOutput);
        if (fixFailure == null) {
            steps.add("常规启动检查：通过（不靠智能体的启动方式，编译产物 + 依赖直接能起）");
            ctx.log(steps.get(steps.size() - 1));
            return null;
        }
        String baseBranch = ctx.run().getBaseBranch();
        String baseline = ctx.item().getProjectPath();
        Path baselineDir = isBlank(baseline) ? null : V8Identity.javaPath(baseline);
        if (baselineDir == null || isBlank(baseBranch) || !Files.isDirectory(baselineDir)) {
            steps.add("常规启动检查：修复后按常规方式起不来（" + firstLine(fixFailure) + "），但没有基线可比，不下结论");
            ctx.log(steps.get(steps.size() - 1));
            return null;
        }
        ctx.log("交付的代码按常规方式起不来（" + firstLine(fixFailure) + "），对照基线 " + baseBranch + " 能不能起");
        Path baselineWt = null;
        try {
            baselineWt = checkoutBaseline(baselineDir, worktree, baseBranch, ctx);
            if (baselineWt == null) {
                steps.add("常规启动检查：没有做成（基线 " + baseBranch + " 检出失败），不下结论");
                return null;
            }
            if (!build(baselineWt, ctx).ok()) {
                steps.add("常规启动检查：没有做成（基线构建失败），不下结论");
                return null;
            }
            String baselineFailure = plainStart(baselineWt, "wb-e2e-" + ctx.run().getId() + "-baselineplain", ctx,
                    new StringBuilder());
            String verdict = plainStartVerdict(fixFailure, baselineFailure, baseBranch, fixOutput.toString());
            steps.add(verdict != null
                    ? "常规启动检查：没有通过——基线 " + baseBranch + " 能按常规方式启动，交付后起不来"
                    : "常规启动检查：修复后按常规方式起不来，基线自己也起不来（" + firstLine(baselineFailure) + "），不下结论");
            ctx.log(steps.get(steps.size() - 1));
            return verdict;
        } catch (Exception e) {
            ctx.log("常规启动检查没有做成：" + e.getMessage());
            steps.add("常规启动检查：没有做成（" + e.getMessage() + "），不下结论");
            return null;
        } finally {
            processManager.shutdown("wb-e2e-" + ctx.run().getId() + "-baselineplain");
            dropWorktree(baselineDir, baselineWt, ctx);
        }
    }

    /**
     * 常规启动检查的结论：修复后起不来、而基线能起，才算这次修复的账，原因里带上修复后启动时的输出
     * （模型回到开发时要据此判断是构建配置、依赖版本还是启动类被改坏了）。修复后能起、基线也起不来，都返回 null。
     */
    static String plainStartVerdict(String fixFailure, String baselineFailure, String baseBranch, String fixOutput) {
        if (fixFailure == null || baselineFailure != null) {
            return null;
        }
        String output = fixOutput == null ? "" : fixOutput.strip();
        return "交付的代码按常规方式起不来：不用智能体的启动方式，直接用「编译产物 + 依赖」启动时失败，而基线 "
                + baseBranch + " 用同样的方式能起。多半是这次改动动了构建配置、依赖版本或启动类，请改回常规方式能起。"
                + "修复后启动时的输出：\n" + (output.isBlank() ? fixFailure : head(output, 3000));
    }

    private static String firstLine(String text) {
        if (text == null) {
            return "";
        }
        int lineBreak = text.indexOf('\n');
        return (lineBreak < 0 ? text : text.substring(0, lineBreak)).strip();
    }

    /**
     * 按常规方式启动一次（和基线对照走的是同一条路），起没起成都随即停掉。
     *
     * @return null 表示起来了；否则是失败原因（带服务输出尾部）
     */
    String plainStart(Path dir, String sessionId, StageContext ctx, StringBuilder output) {
        AtomicReference<TargetProcessInfo> infoRef = new AtomicReference<>();
        AtomicReference<String> statusRef = new AtomicReference<>("LAUNCHING");
        try {
            return startService(dir, sessionId, infoRef, statusRef, ctx);
        } finally {
            output.append(String.join("\n", processManager.getOutputLines(sessionId, 400)));
            processManager.shutdown(sessionId);
        }
    }

    /**
     * 两边都真的发了请求、失败后的状态码一样，才算「用例自身的问题」。修复新增的接口在基线上没有路由
     * （基线结果是「路径不在接口映射中」，没有状态码），修复引入的新失败（基线 200、修复后 500）都不算。
     * 两边都没走到主请求、在同一个前置步骤上以同样的原因失败（数据造不出来、capture 取不到 id），
     * 同样是用例自身的问题：2026-12-20 真机，Spec 给「先查一下列表」写了 capture，空库上两边都记不下值，
     * 却被报成「修复前都能通过，是这次修复引入的问题」，智能体被冤枉着打回了开发。
     * 只认前置步骤的失败（两边都带 setupFailed）：「路径不在接口映射中」不算——修复本该新增的接口没加上时，两边都是这个结果。
     */
    static int markBaselineFailed(List<Map<String, Object>> apiResults, List<Integer> failing,
                                  List<Map<String, Object>> baselineResults) {
        int excused = 0;
        for (int k = 0; k < failing.size() && k < baselineResults.size(); k++) {
            Map<String, Object> fix = apiResults.get(failing.get(k));
            Map<String, Object> base = baselineResults.get(k);
            Object baseStatus = base.get("status");
            if (baseStatus != null && Boolean.FALSE.equals(base.get("passed")) && baseStatus.equals(fix.get("status"))) {
                fix.put("baselineFailed", true);
                fix.put("baselineStatus", baseStatus);
                excused++;
            } else if (Boolean.TRUE.equals(fix.get("setupFailed")) && Boolean.TRUE.equals(base.get("setupFailed"))
                    && baseStatus == null && fix.get("status") == null
                    && base.get("error") != null && base.get("error").equals(fix.get("error"))) {
                fix.put("baselineFailed", true);
                fix.put("baselineError", base.get("error"));
                excused++;
            }
        }
        return excused;
    }

    /** 计入判定的用例结果（被基线对照判为用例自身问题的除外）。 */
    static List<Map<String, Object>> counted(List<Map<String, Object>> apiResults) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> result : apiResults) {
            if (!Boolean.TRUE.equals(result.get("baselineFailed"))) {
                out.add(result);
            }
        }
        return out;
    }

    static String baselineFailedNames(List<Map<String, Object>> apiResults) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> result : apiResults) {
            if (Boolean.TRUE.equals(result.get("baselineFailed"))) {
                names.add(result.get("name") + (result.get("status") == null
                        ? "（两边都没有走到主请求：" + result.get("baselineError") + "）"
                        : "（两边都是 " + result.get("status") + "）"));
            }
        }
        return String.join("、", names);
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

    /** Spec 用例 ∪ 合入分析测试点：同「动词 + 路径」的 Spec 用例优先（它带了模型定的通过标准）。 */
    static List<Map<String, Object>> unionApiCases(List<Map<String, Object>> apiCases,
                                                   List<Map<String, Object>> mergeCases) {
        if (mergeCases.isEmpty()) {
            return apiCases;
        }
        Set<String> specKeys = new LinkedHashSet<>();
        for (Map<String, Object> testCase : apiCases) {
            String[] request = SpecStage.parseRequest(String.valueOf(testCase.getOrDefault("target", "")));
            if (request != null) {
                specKeys.add(request[0] + " " + request[1]);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(apiCases);
        for (Map<String, Object> mergeCase : mergeCases) {
            String[] request = SpecStage.parseRequest(String.valueOf(mergeCase.getOrDefault("target", "")));
            if (request != null && specKeys.contains(request[0] + " " + request[1])) {
                continue;
            }
            out.add(mergeCase);
        }
        return out;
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
    // ──────────────────────────── 智能体启动服务 ────────────────────────────

    /** 智能体启动服务的结果：端口 + 一句话说明。 */
    record AgentLaunch(int port, String how) {}

    /** 让智能体确定启动方式并启动被测服务；任何一步失败返回 null，由确定性启动回落。 */
    private AgentLaunch agentLaunch(Path worktree, String sessionId, StageContext ctx) {
        if (piClient == null) {
            return null;
        }
        ctx.log("让智能体确定启动方式并启动被测服务");
        try {
            PiFlowClient.PiResult result = piClient.run(FlowToolManifest.WORKBENCH_DEV,
                    sessionId + "-start", worktree, null, START_SERVICE_SYSTEM_PROMPT,
                    "请启动这个项目（working directory 就是项目根）。把启动命令后台运行、把日志重定向到文件，"
                            + "等端口就绪后，只输出一个 JSON 对象（不要代码围栏、不要其它文字）："
                            + "{\"port\": <端口号>, \"how\": \"<一句话说明启动方式>\", \"logFile\": \"<日志文件路径>\"}",
                    e -> { }, ctx::cancelled);
            if (result == null || result.timedOut() || isBlank(result.finalText())) {
                ctx.log("智能体没有给出启动方案，回落确定性启动");
                return null;
            }
            JsonNode node = objectMapper.readTree(stripFences(result.finalText()));
            int port = node.path("port").asInt(0);
            if (port < 1 || port > 65535) {
                ctx.log("智能体给出的端口无效，回落确定性启动");
                return null;
            }
            String how = node.path("how").asText("智能体启动");
            ctx.log("智能体启动方式：" + how + "，端口 " + port);
            return new AgentLaunch(port, how);
        } catch (Exception e) {
            ctx.log("智能体启动服务失败（" + e.getMessage() + "），回落确定性启动");
            return null;
        }
    }

    /** 停掉智能体拉起的服务：按端口杀（Windows netstat+taskkill / 其它 fuser）。 */
    private void killByPort(int port) {
        try {
            boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
            if (windows) {
                CommandRunner.Result find = runner.run(Path.of(System.getProperty("user.home")),
                        List.of("netstat", "-ano"), null, 30, TimeUnit.SECONDS, null, null);
                for (String line : find.output().split("\\R")) {
                    if (line.contains(":" + port + " ") && line.contains("LISTENING")) {
                        String[] parts = line.trim().split("\\s+");
                        String pid = parts[parts.length - 1];
                        runner.run(Path.of(System.getProperty("user.home")),
                                List.of("taskkill", "/F", "/PID", pid), null, 30, TimeUnit.SECONDS, null, null);
                        ctxLog("已停止智能体拉起的服务（端口 " + port + "）");
                        return;
                    }
                }
            } else {
                CommandRunner.Result killed = runner.run(Path.of("/tmp"),
                        List.of("fuser", "-k", port + "/tcp"), null, 30, TimeUnit.SECONDS, null, null);
                if (killed.ok()) {
                    ctxLog("已停止智能体拉起的服务（端口 " + port + "）");
                }
            }
        } catch (Exception e) {
            log.warn("[E2eStage] 按端口停止服务失败 port={}: {}", port, e.getMessage());
        }
    }

    private void ctxLog(String message) {
        log.info("[E2eStage] {}", message);
    }

    /** 去掉模型输出里可能带上的 Markdown 代码围栏，再交给 JSON 解析。 */
    private static String stripFences(String text) {
        String trimmed = text.strip();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline >= 0) {
                trimmed = trimmed.substring(firstNewline + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3);
            }
        }
        return trimmed.strip();
    }

    private static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }

    /** 智能体启动服务的 skill 提示词：启动方式项目自定，平台只要求端口就绪 + 单 JSON 回执。 */
    static final String START_SERVICE_SYSTEM_PROMPT = """
            你是负责把被测服务拉起来的启动专家。工作目录就是项目根。
            要求：
            - 先搞清楚项目的启动方式：读 pom.xml（注意多模块布局——启动模块可能在某一个子模块里）、
              build.gradle、package.json、manage.py、README 里的启动说明；不要假设一定有 @SpringBootApplication。
            - 选一条能后台运行的启动命令（例如 mvn spring-boot:run -pl <模块>、java -jar <jar>、
              npm run dev、python manage.py runserver），把输出重定向到日志文件 .hisi-devtool/e2e-start.log
              （项目根下的 .hisi-devtool 是平台自己的目录，交付时不会进分支；日志不要写在别的位置）。
            - 启动后轮询端口（netstat / 日志里的端口行 / 健康端点），确认服务真的在监听。
            - 不要执行 git 写操作；不要改任何源码文件；不要安装依赖，除非启动必需。
            - 最后一条消息只输出一个 JSON 对象（不要代码围栏、不要其它文字）：
              {"port": <监听端口>, "how": "<一句话说明启动方式>", "logFile": "<日志文件路径>"}
            如果实在起不来（缺依赖、缺外部服务等），输出 {"port": 0, "how": "<起不来的原因>"}。
            """;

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

    /** 测试/服务 JVM 用的独立 user.home（构建产物目录下，不进版本库）。团队链路的回归也用它。 */
    public static Path isolatedHome(Path worktree) throws IOException {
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
     * 逐条执行 api 用例。落点形如 {@code GET /users/{id}}：路径变量填成 1；用例带 setup（先建后用）时，
     * 先按顺序执行前置步骤，capture 记下的值填进后面的同名占位符。通过标准里写明了状态码就精确比对，否则要求 2xx。
     * 路径先和代码里的接口映射核对。
     */
    private List<Map<String, Object>> runApiCases(List<Map<String, Object>> apiCases, int port, Path worktree, StageContext ctx) {
        List<String> mappings = HttpMappingScanner.scan(worktree);
        if (mappings.isEmpty()) {
            ctx.log("代码里没有扫到接口映射，跳过路径核对");
        }
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> testCase : apiCases) {
            results.add(runCase(client, port, testCase, mappings, ctx::log));
        }
        return results;
    }

    /**
     * 执行一条 api 用例（含前置步骤），返回结果行；任何一步不成立都落成 passed=false 加一句能看懂的原因。
     * 抽成静态方法是为了能用一个本地 HTTP 服务把「先建后用」整条链测掉。
     */
    static Map<String, Object> runCase(HttpClient client, int port, Map<String, Object> testCase, List<String> mappings) {
        return runCase(client, port, testCase, mappings, message -> { });
    }

    static Map<String, Object> runCase(HttpClient client, int port, Map<String, Object> testCase, List<String> mappings,
                                       java.util.function.Consumer<String> log) {
        String name = String.valueOf(testCase.getOrDefault("name", "未命名用例"));
        String verify = String.valueOf(testCase.getOrDefault("verify", ""));
        String target = String.valueOf(testCase.getOrDefault("target", ""));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", name);

        String[] request = SpecStage.parseRequest(target);
        if (request == null) {
            result.put("passed", false);
            result.put("error", "用例落点格式不对（应形如 GET /users/{id}）：" + testCase.get("target"));
            log.accept("API 用例 " + name + " 落点格式不对");
            return result;
        }
        result.put("request", request[0] + " " + PATH_PARAM.matcher(request[1]).replaceAll("1") + queryOf(target));
        if (!mappings.isEmpty() && !HttpMappingScanner.matches(mappings, request[0], request[1])) {
            result.put("passed", false);
            result.put("error", "路径不在代码的接口映射中");
            log.accept("API 用例 " + name + " 的路径 " + request[0] + " " + request[1] + " 不在代码的接口映射中");
            return result;
        }

        // 前置步骤（先建后用，2026-12-20 拍板 D）：用例依赖的数据由用例自己造，不假设库里已有
        Map<String, String> captured = new LinkedHashMap<>();
        String setupFailure = runSetup(testCase.get("setup"), client, port, mappings, captured, result);
        if (setupFailure != null) {
            result.put("passed", false);
            // 没走到主请求（没有 status）；基线对照据此识别「两边都栽在前置步骤上」
            result.put("setupFailed", true);
            result.put("error", setupFailure);
            log.accept("API 用例 " + name + "：" + setupFailure);
            return result;
        }

        String concretePath = fillPathVars(request[1], captured);
        String query = fillPathVars(rawQueryOf(target), captured);
        String url = "http://localhost:" + port + concretePath + query;
        result.put("request", request[0] + " " + concretePath + query);
        Integer expected = expectedStatus(verify);
        // 「4xx」语义：冒烟测试点（合入分析）不苛求 2xx——4xx 说明路由与处理器都工作正常（如 POST 没带 body 返回 400）
        boolean allow4xx = verify.contains("4xx");
        result.put("expected", expected == null ? (allow4xx ? "2xx/4xx" : "2xx") : String.valueOf(expected));
        try {
            String requestBody = testCase.get("body") == null
                    ? "" : fillPlaceholders(String.valueOf(testCase.get("body")).trim(), captured);
            HttpResponse<String> response = send(client, url, request[0], requestBody);
            int status = response.statusCode();
            boolean passed = expected == null
                    ? (allow4xx ? status >= 200 && status < 500 : status >= 200 && status < 300)
                    : status == expected;
            result.put("status", status);
            result.put("passed", passed);
            String body = response.body() == null ? "" : response.body();
            result.put("body", body.substring(0, Math.min(200, body.length())));
            log.accept("API 用例 " + name + "：" + request[0] + " " + concretePath + query + " → " + status
                    + (passed ? " 通过" : " 未通过"));
        } catch (Exception e) {
            result.put("passed", false);
            result.put("error", e.getMessage());
            log.accept("API 用例 " + name + " 执行失败：" + e.getMessage());
        }
        return result;
    }

    private static HttpResponse<String> send(HttpClient client, String url, String method, String requestBody)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20));
        if (!requestBody.isEmpty()) {
            builder.header("Content-Type", "application/json");
        }
        return client.send(builder.method(method, requestBody.isEmpty()
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(requestBody)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /**
     * 前置步骤：按顺序发请求，{@code capture} 把响应里的 id 记下来给后面的同名占位符用。
     * 返回 null 表示全部通过；否则返回原因——用例依赖的数据没造出来，后面的请求没有意义。
     */
    private static String runSetup(Object setup, HttpClient client, int port, List<String> mappings,
                                   Map<String, String> captured, Map<String, Object> result) {
        if (setup == null) {
            return null;
        }
        if (!(setup instanceof List<?> steps)) {
            return "setup 必须是步骤数组";
        }
        List<Map<String, Object>> done = new ArrayList<>();
        result.put("setup", done);
        for (Object step : steps) {
            if (!(step instanceof Map<?, ?> raw)) {
                return "setup 的每一步都必须是对象（target / body / capture）";
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> setupStep = (Map<String, Object>) raw;
            String[] request = SpecStage.parseRequest(String.valueOf(setupStep.getOrDefault("target", "")));
            if (request == null) {
                return "setup 步骤的落点格式不对（应形如 POST /api/rooms）：" + setupStep.get("target");
            }
            if (!mappings.isEmpty() && !HttpMappingScanner.matches(mappings, request[0], request[1])) {
                return "setup 步骤的路径不在代码的接口映射中：" + request[0] + " " + request[1];
            }
            String path = fillPathVars(request[1], captured);
            String body = setupStep.get("body") == null
                    ? "" : fillPlaceholders(String.valueOf(setupStep.get("body")).trim(), captured);
            Map<String, Object> stepResult = new LinkedHashMap<>();
            stepResult.put("request", request[0] + " " + path);
            done.add(stepResult);
            int status;
            String responseBody;
            try {
                HttpResponse<String> response = send(client, "http://localhost:" + port + path, request[0], body);
                status = response.statusCode();
                responseBody = response.body() == null ? "" : response.body();
            } catch (Exception e) {
                stepResult.put("error", e.getMessage());
                return "前置步骤执行失败：" + request[0] + " " + path + "：" + e.getMessage();
            }
            stepResult.put("status", status);
            // 请求体和响应都记下来、写进原因：模型回到开发时要据此判断是改实现还是用例的数据不对
            // （2026-12-20 真机：只写「POST /users → 400」，模型不知道当时发的是什么、被什么校验拒了，
            // 跑出工作区去解包平台的 jar 反查 E2E 阶段是怎么发请求的，近半小时没收敛）
            stepResult.put("requestBody", head(body, 200));
            if (status < 200 || status >= 300) {
                stepResult.put("responseBody", head(responseBody, 200));
                return "前置步骤未通过：" + request[0] + " " + path + "，请求体 " + shown(body) + " → " + status
                        + "，响应 " + shown(responseBody) + "（用例依赖的数据没有造出来）";
            }
            Object capture = setupStep.get("capture");
            if (capture != null && !isBlank(capture.toString())) {
                String variable = capture.toString().trim();
                String value = idOf(responseBody);
                if (value == null) {
                    stepResult.put("error", "响应里没有可记下的 id");
                    return "前置步骤 " + request[0] + " " + path + " 的响应里没有 id，capture「" + variable + "」记不下值";
                }
                captured.put(variable, value);
                stepResult.put("capture", variable + "=" + value);
            }
        }
        return null;
    }

    private static final ObjectMapper SETUP_JSON = new ObjectMapper();

    /** 前置步骤响应里的 id：顶层的 {@code id}，或包了一层的 {@code data.id}。取不到返回 null。 */
    static String idOf(String json) {
        if (isBlank(json)) {
            return null;
        }
        try {
            JsonNode root = SETUP_JSON.readTree(json);
            JsonNode id = root.isObject() && root.hasNonNull("id") ? root.get("id") : null;
            if (id == null && root.isObject() && root.path("data").isObject() && root.path("data").hasNonNull("id")) {
                id = root.path("data").get("id");
            }
            if (id == null || (!id.isNumber() && !id.isTextual())) {
                return null;
            }
            return id.asText();
        } catch (Exception e) {
            return null;
        }
    }

    /** 同名占位符 {@code {name}}：有前置步骤捕获到的值就填它，没有的不动。只认标识符形式的占位符，JSON 里的花括号不受影响。 */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]*)}");

    static String fillPlaceholders(String text, Map<String, String> captured) {
        if (captured.isEmpty() || text == null || text.indexOf('{') < 0) {
            return text;
        }
        Matcher placeholder = PLACEHOLDER.matcher(text);
        StringBuilder out = new StringBuilder();
        while (placeholder.find()) {
            String value = captured.get(placeholder.group(1));
            placeholder.appendReplacement(out, Matcher.quoteReplacement(value == null ? placeholder.group() : value));
        }
        placeholder.appendTail(out);
        return out.toString();
    }

    /** 路径里的变量：有同名捕获值的用它，其余照旧填 1。 */
    static String fillPathVars(String path, Map<String, String> captured) {
        return PATH_PARAM.matcher(fillPlaceholders(path, captured)).replaceAll("1");
    }

    /** 用例落点里的查询串（原样，含 {@code ?}）；没有就返回空串。填值由 {@link #fillPathVars} 统一做。 */
    static String rawQueryOf(String target) {
        int query = target.indexOf('?');
        return query < 0 ? "" : target.substring(query);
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

    private static String describeFailures(List<Map<String, Object>> apiResults, boolean frontendOk) {
        List<String> parts = new ArrayList<>();
        for (Map<String, Object> result : apiResults) {
            if (Boolean.FALSE.equals(result.get("passed"))) {
                parts.add(result.get("name") + "（" + result.getOrDefault("error", "期望 " + result.get("expected")
                        + "，实际 " + result.get("status")) + "）");
            }
        }
        if (!frontendOk) {
            parts.add("前端 E2E 存在失败用例");
        }
        return "E2E 未通过：" + String.join("；", parts);
    }

    private static String tail(String text, int max) {
        return text == null ? "" : (text.length() <= max ? text : text.substring(text.length() - max));
    }

    /** 一段请求 / 响应体的开头：太长的截断并标出省略。 */
    private static String head(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    /** 写进原因里的请求 / 响应体：空的写「（空）」，其余取开头 200 个字符。 */
    private static String shown(String text) {
        return text == null || text.isBlank() ? "（空）" : head(text.trim(), 200);
    }

    @PreDestroy
    void shutdown() {
        maExecutor.shutdownNow();
    }
}
