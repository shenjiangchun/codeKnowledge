package com.huawei.hisi.workbench.service.stage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.fixengine.executor.GitExecutor;
import com.huawei.hisi.fixengine.service.WorktreeService;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import com.huawei.hisi.workbench.service.InMemoryAgentEvents;
import com.huawei.hisi.workbench.service.StageContext;
import com.huawei.hisi.workbench.service.WorkbenchEventSink;
import com.huawei.hisi.workbench.service.stage.StageHandler.StageOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 交付只提交「算改动」的那份清单（{@link DevelopStage#changesIn}，和取证 / 测试 / E2E 阶段同一份规则）。
 * 2026-12-20 真机：被分析项目没有 .gitignore，交付时的 git add -A 把平台自己编译、起被测服务留下的 target/
 * 一并收进了交付分支——28 个文件，含 19.6 MB 的 jar。真实 git 仓库。
 */
@DisplayName("交付阶段：只提交算改动的那份清单")
class ShipStageTest {

    @TempDir
    Path repo;

    private final GitExecutor gitExecutor = new GitExecutor();
    private final ShipStage stage = new ShipStage(new WorktreeService(gitExecutor, "unused-worktree-base"),
            gitExecutor, false);
    private final InMemoryAgentEvents events = new InMemoryAgentEvents();

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(gitAvailable(), "这台机器的 PATH 里没有 git");
        git("init", "-q");
        git("config", "user.email", "tester@example.com");
        git("config", "user.name", "tester");
        write("pom.xml", "<project/>\n");
        write("src/main/java/demo/A.java", "class A {}\n");
        write("src/main/java/demo/B.java", "class B {}\n");
        git("add", "-A");
        git("commit", "-q", "-m", "init");
    }

    @Test
    @DisplayName("构建产物和平台自己的文件不进交付；源码的改动、新增、删除都进")
    void buildOutputAndPlatformOwnFilesStayOutOfTheDelivery() throws Exception {
        write("src/main/java/demo/A.java", "class A { int x; }\n");
        Files.delete(repo.resolve("src/main/java/demo/B.java"));
        write("src/test/java/demo/ATest.java", "class ATest {}\n");
        // 平台在工作区里编译、起被测服务留下的，和团队链路的回归会装的依赖
        write("target/classes/demo/A.class", "class\n");
        write("target/devTools-7.0.0.jar", "jar\n");
        // 子模块的产物：子模块有自己的 pom 才算模块（见 DevelopStage.isBuildOutput）
        write("module-b/pom.xml", "<project/>\n");
        write("module-b/target/module-b-1.0.jar", "jar\n");
        write("webapp/build.gradle", "plugins { id 'java' }\n");
        write("webapp/build/libs/webapp.jar", "jar\n");
        write("webapp/.gradle/8.10/fileHashes.bin", "bin\n");
        write("node_modules/.package-lock.json", "{}\n");
        write(".venv/lib/python3.12/site-packages/x.py", "\n");
        // 平台自己落的文件
        write(".hisi-devtool/merge-analysis/7.json", "{}\n");
        write("e2e-start.log", "started\n");

        StageOutcome outcome = stage.execute(ctx());

        assertThat(outcome.kind()).isEqualTo(StageOutcome.DONE);
        assertThat(String.valueOf(outcome.output().get("commit"))).hasSize(40);
        assertThat(committed()).containsExactlyInAnyOrder(
                "src/main/java/demo/A.java", "src/main/java/demo/B.java", "src/test/java/demo/ATest.java",
                "module-b/pom.xml", "webapp/build.gradle");
        @SuppressWarnings("unchecked")
        List<String> files = (List<String>) outcome.output().get("files");
        assertThat(files).containsExactlyInAnyOrderElementsOf(committed());
        // 构建描述符本身不是产物：模块的 pom、Gradle 的构建脚本进交付
        assertThat(committed()).contains("module-b/pom.xml", "webapp/build.gradle");
        // 没提交的原样留在工作区
        assertThat(git("status", "--porcelain", "--untracked-files=all").split("\\R"))
                .containsExactlyInAnyOrder(
                        "?? .hisi-devtool/merge-analysis/7.json",
                        "?? .venv/lib/python3.12/site-packages/x.py",
                        "?? e2e-start.log",
                        "?? module-b/target/module-b-1.0.jar",
                        "?? node_modules/.package-lock.json",
                        "?? target/classes/demo/A.class",
                        "?? target/devTools-7.0.0.jar",
                        "?? webapp/.gradle/8.10/fileHashes.bin",
                        "?? webapp/build/libs/webapp.jar");
    }

    @Test
    @DisplayName("只有构建产物和平台自己的文件：交一个空提交，不往里收任何东西")
    void nothingToDeliverMakesAnEmptyCommit() throws Exception {
        write("target/classes/demo/A.class", "class\n");
        write(".hisi-devtool/merge-analysis/7.json", "{}\n");

        StageOutcome outcome = stage.execute(ctx());

        assertThat(outcome.kind()).isEqualTo(StageOutcome.DONE);
        assertThat(committed()).isEmpty();
        assertThat(outcome.output().get("files")).isEqualTo(List.of());
        assertThat(git("rev-list", "--count", "HEAD").trim()).isEqualTo("2");
    }

    private StageContext ctx() {
        WorkbenchFixRun run = WorkbenchFixRun.builder().id(9L).itemKey("k1").sessionId(77L)
                .worktreePath(repo.toString()).branchName("fix/wb-r9-test").chosenOption("A").currentStage("ship").build();
        WorkbenchItem item = WorkbenchItem.builder().itemKey("k1").title("修复空指针").build();
        return new StageContext(run, item, new WorkbenchEventSink(events, new ObjectMapper()), new java.util.HashMap<>(), null);
    }

    /** HEAD 这一次提交带上的文件。 */
    private List<String> committed() throws Exception {
        String out = git("--no-pager", "show", "--pretty=format:", "--name-only", "HEAD");
        List<String> files = new ArrayList<>();
        for (String line : out.split("\\R")) {
            if (!line.isBlank()) {
                files.add(line.trim());
            }
        }
        return files;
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
