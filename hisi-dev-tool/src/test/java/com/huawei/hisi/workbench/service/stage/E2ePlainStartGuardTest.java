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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

/**
 * 常规启动检查：E2E 阶段的服务是智能体自己启动的，它可以在启动时绕开项目本身的问题。
 * 2026-12-20 真机（run #5）：交付改了 pom.xml，slf4j-api 解析成 1.7.36，项目按常规方式起不来，E2E 照样判了通过。
 * 启动这一步在这里用替身（不在单测里真起服务），只验证「结论怎么下」；基线的检出与清掉用真实 git 仓库。
 */
@DisplayName("常规启动检查：交付的代码必须还能按常规方式启动")
class E2ePlainStartGuardTest {

    private static final String FIX_OUTPUT = "Exception in thread \"main\" java.lang.IllegalArgumentException: "
            + "LoggerFactory is not a Logback LoggerContext but Logback is on the classpath.";

    @TempDir
    Path repo;

    private final List<String> launched = new ArrayList<>();
    private final List<Path> launchedDirs = new ArrayList<>();
    private final InMemoryAgentEvents events = new InMemoryAgentEvents();

    private Path baselineDir;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(gitAvailable(), "这台机器的 PATH 里没有 git");
        git("init", "-q", "-b", "main");
        git("config", "user.email", "tester@example.com");
        git("config", "user.name", "tester");
        write("App.java", "class App {}\n");
        git("add", "-A");
        git("commit", "-q", "-m", "init");
    }

    @Test
    @DisplayName("修复后按常规方式能起：通过，不去动基线")
    void aFixThatStartsPlainlyPassesWithoutTouchingTheBaseline() {
        E2eStage stage = stageWith(null, null);
        List<String> steps = new ArrayList<>();

        assertThat(stage.plainStartGuard(ctx("main"), repo, steps)).isNull();

        assertThat(launched).containsExactly("fix");
        assertThat(steps).hasSize(1);
        assertThat(steps.get(0)).contains("常规启动检查：通过");
    }

    @Test
    @DisplayName("修复后起不来、基线能起：判不通过，原因带上修复后启动时的输出，回到开发时拿到的就是它")
    void aFixThatNoLongerStartsPlainlyWhileTheBaselineDoesFailsTheDelivery() throws Exception {
        E2eStage stage = stageWith("服务进程在端口就绪前退出（状态 STOPPED）\n服务输出（尾部）：\n" + FIX_OUTPUT, null);
        List<String> steps = new ArrayList<>();

        String verdict = stage.plainStartGuard(ctx("main"), repo, steps);

        assertThat(verdict).contains("按常规方式起不来").contains("main").contains(FIX_OUTPUT);
        assertThat(launched).containsExactly("fix", "baseline");
        assertThat(steps).hasSize(1);
        assertThat(steps.get(0)).contains("常规启动检查：没有通过").contains("main");
        // 基线的临时检出已经清掉，仓库里也没有留下它的工作区记录
        assertThat(Files.exists(baselineDir)).isFalse();
        assertThat(git("worktree", "list", "--porcelain")).doesNotContain("wb-baseline-");
    }

    @Test
    @DisplayName("修复后起不来、基线自己也起不来：不下结论（要特殊环境的项目不算修复的账）")
    void noConclusionWhenTheBaselineDoesNotStartPlainlyEither() {
        E2eStage stage = stageWith("等待服务就绪超时（120 秒）", "等待服务就绪超时（120 秒）");
        List<String> steps = new ArrayList<>();

        assertThat(stage.plainStartGuard(ctx("main"), repo, steps)).isNull();

        assertThat(launched).containsExactly("fix", "baseline");
        assertThat(steps.get(0)).contains("基线自己也起不来").contains("不下结论");
    }

    @Test
    @DisplayName("修复后起不来、但没有基线可比（没记基线分支）：不下结论")
    void noConclusionWithoutABaselineBranch() {
        E2eStage stage = stageWith("起不来", null);
        List<String> steps = new ArrayList<>();

        assertThat(stage.plainStartGuard(ctx(""), repo, steps)).isNull();

        assertThat(launched).containsExactly("fix");
        assertThat(steps.get(0)).contains("没有基线可比").contains("不下结论");
    }

    @Test
    @DisplayName("结论的规则：修复后起不来且基线能起才算；输出为空时用失败原因本身")
    void verdictRule() {
        assertThat(E2eStage.plainStartVerdict(null, null, "main", "")).isNull();
        assertThat(E2eStage.plainStartVerdict("fix failed", "baseline failed", "main", "out")).isNull();
        assertThat(E2eStage.plainStartVerdict("fix failed", null, "release/1.0", "  "))
                .contains("release/1.0").contains("fix failed");
        String longOutput = "x".repeat(5000);
        assertThat(E2eStage.plainStartVerdict("fix failed", null, "main", longOutput)).doesNotContain("x".repeat(3100));
    }

    /** 启动用替身：修复后的工作区就是仓库目录本身，基线的临时目录名以 wb-baseline- 开头。 */
    private E2eStage stageWith(String fixResult, String baselineResult) {
        return new E2eStage(mock(TargetProcessManager.class), mock(DiffExtractService.class),
                mock(ImpactAnalysisService.class), mock(TestScopeService.class), mock(PiFlowClient.class),
                new ObjectMapper()) {
            @Override
            String plainStart(Path dir, String sessionId, StageContext ctx, StringBuilder output) {
                boolean baseline = dir.getFileName().toString().startsWith("wb-baseline-");
                if (baseline) { baselineDir = dir; }
                launched.add(baseline ? "baseline" : "fix");
                output.append(baseline ? "baseline output" : FIX_OUTPUT);
                return baseline ? baselineResult : fixResult;
            }
        };
    }

    private StageContext ctx(String baseBranch) {
        WorkbenchFixRun run = WorkbenchFixRun.builder().id(5L).itemKey("k1").sessionId(77L)
                .worktreePath(repo.toString()).baseBranch(baseBranch).branchName("fix/wb-r5-test")
                .currentStage("e2e").build();
        WorkbenchItem item = WorkbenchItem.builder().itemKey("k1").title("修复空指针")
                .projectPath(repo.toString()).build();
        return new StageContext(run, item, new WorkbenchEventSink(events, new ObjectMapper()), new HashMap<>(), null);
    }

    private void write(String relative, String content) throws IOException {
        Path file = repo.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private String git(String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(repo.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(1, TimeUnit.MINUTES)).as("git " + String.join(" ", args) + " 及时结束").isTrue();
        assertThat(process.exitValue()).as("git " + String.join(" ", args) + "：" + output).isZero();
        return output;
    }

    private static boolean gitAvailable() {
        try {
            Process process = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
