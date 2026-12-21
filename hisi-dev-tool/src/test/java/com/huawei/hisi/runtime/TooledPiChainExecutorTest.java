package com.huawei.hisi.runtime;

import com.huawei.hisi.workbench.service.exec.CommandRunner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 带工具的执行器里确定性的那部分（不在单测里跑 pi / Maven）：worktree 与修复分支、提交、
 * 给编码 agent 的任务说明、进度与测试文件的识别。真模型下的开发与回归见真机回归记录。
 */
@DisplayName("TooledPiChainExecutor")
class TooledPiChainExecutorTest {

    @TempDir
    Path temp;

    private TooledPiChainExecutor executor() {
        return new TooledPiChainExecutor(new PiChainExecutor(null), null, temp.resolve("worktrees"), true, false);
    }

    private ChainExecutor.ChainContext ctx(String codeRoot, Map<String, Object> state) {
        return new ChainExecutor.ChainContext(12L, "周报被覆盖", "现象：--out 指向原件时被覆盖",
                List.of("zhaolei：确认 A"), codeRoot, state);
    }

    /** 一个带一次提交的 git 仓库（JS 项目，零依赖，带 test 脚本）。 */
    private Path repo() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("repo"));
        git(repo, "init", "-q");
        Files.writeString(repo.resolve("package.json"), "{\"scripts\": {\"test\": \"node qa/run.js\"}}");
        Files.writeString(repo.resolve("README.md"), "# 周报助手\n");
        Files.createDirectories(repo.resolve("src"));
        Files.writeString(repo.resolve("src/merge.js"), "module.exports = {};\n");
        git(repo, "add", "-A");
        git(repo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "init");
        return repo;
    }

    private static String git(Path dir, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        CommandRunner.Result result = new CommandRunner().run(dir, command, null, 2, TimeUnit.MINUTES, null, null);
        assertThat(result.ok()).as("git %s: %s", String.join(" ", args), result.output()).isTrue();
        return result.output().trim();
    }

    @Test
    @DisplayName("测试文件认得出来：JUnit / Kotlin / pytest；测试类名取简单名")
    void recognisesTestFiles() {
        assertThat(TooledPiChainExecutor.isTestFile("src/test/java/com/a/FooTest.java")).isTrue();
        assertThat(TooledPiChainExecutor.isTestFile("hisi-dev-tool/src/test/kotlin/com/a/FooTest.kt")).isTrue();
        assertThat(TooledPiChainExecutor.isTestFile("tests/test_merge.py")).isTrue();
        assertThat(TooledPiChainExecutor.isTestFile("tests/merge_test.py")).isTrue();
        assertThat(TooledPiChainExecutor.isTestFile("src/main/java/com/a/Foo.java")).isFalse();
        assertThat(TooledPiChainExecutor.isTestFile("docs/FooTest.md")).isFalse();

        assertThat(TooledPiChainExecutor.testClassName("src/test/java/com/a/FooTest.java")).isEqualTo("FooTest");
        assertThat(TooledPiChainExecutor.testClassName("api/src/test/java/com/a/b/BarTest.java")).isEqualTo("BarTest");
        assertThat(TooledPiChainExecutor.testClassName("src/main/java/com/a/Foo.java")).isNull();
    }

    @Test
    @DisplayName("任务说明带全：issue、评论、方案、规格、任务清单、上一轮没通过的原因、编译或测试命令")
    void devPromptCarriesEverythingTheAgentNeeds() throws Exception {
        Path repo = repo();
        Map<String, Object> state = new HashMap<>();
        state.put("issueRef", "#12");
        state.put("plan", "方案：给 --out 加防备");
        state.put("spec", "规格：--out 指向周报原件时拒绝");
        state.put("tasks", "任务：1) 改 src/merge.js 2) 补测试");
        state.put("feedback", "回归未通过：qa/run.js 第 3 条失败");
        state.put("branch", "fix/issue-12");
        state.put("baseBranch", "master");
        Path worktree = Files.createDirectories(temp.resolve("worktrees/fix-issue-12"));
        Files.writeString(worktree.resolve("package.json"), "{\"scripts\": {\"test\": \"node qa/run.js\"}}");

        String prompt = TooledPiChainExecutor.devPrompt(ctx(repo.toString(), state), worktree);

        for (String expected : List.of("#12：周报被覆盖", "现象：--out 指向原件时被覆盖", "zhaolei：确认 A",
                "方案：给 --out 加防备", "规格：--out 指向周报原件时拒绝", "任务：1) 改 src/merge.js 2) 补测试",
                "回归未通过：qa/run.js 第 3 条失败", "修复分支 fix/issue-12", "基于 master", "test（package.json 里的 test 脚本）")) {
            assertThat(prompt).as("缺：%s", expected).contains(expected);
        }
        assertThat(prompt).doesNotContain("null");
    }

    @Test
    @DisplayName("仓库根没有 pom、带 pom 的子模块有好几个：任务说明把模块列出来，并说明在哪个模块上编译、跑测试")
    void devPromptExplainsMultiModuleLayoutWithoutARootPom() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("multi"));
        Files.createDirectories(repo.resolve("api"));
        Files.writeString(repo.resolve("api/pom.xml"), "<project/>");
        Files.createDirectories(repo.resolve("web"));
        Files.writeString(repo.resolve("web/pom.xml"), "<project/>");

        String prompt = TooledPiChainExecutor.devPrompt(ctx(repo.toString(), new HashMap<>()), repo);

        assertThat(prompt).contains("带 pom.xml 的模块有：api、web")
                .contains("mvn -f <模块目录>/pom.xml -q test-compile")
                .contains("交付后平台按同一个模块复核编译和回归");
    }

    @Test
    @DisplayName("pi 的工具调用变成一句进度")
    void toolEventsBecomeProgressNotes() {
        List<String> notes = new ArrayList<>();
        Map<String, Object> state = new HashMap<>();
        ChainExecutor.ChainContext ctx = new ChainExecutor.ChainContext(1L, "t", "", List.of(), null, state, notes::add, () -> false);

        TooledPiChainExecutor.reportTool(Map.of("type", "message_start"), ctx);
        TooledPiChainExecutor.reportTool(Map.of("type", "tool_execution_start", "toolName", "read",
                "args", Map.of("path", "src/merge.js")), ctx);
        TooledPiChainExecutor.reportTool(Map.of("type", "tool_execution_start", "toolName", "bash",
                "args", Map.of("command", "npm test\n--silent")), ctx);

        assertThat(notes).containsExactly("智能体 read src/merge.js", "智能体 bash npm test --silent");
    }

    @Test
    @DisplayName("package.json 的 test 脚本；没有就返回 null")
    void readsTheTestScript() throws Exception {
        assertThat(TooledPiChainExecutor.testScriptOf(repo())).isEqualTo("node qa/run.js");
        Path plain = Files.createDirectories(temp.resolve("plain"));
        Files.writeString(plain.resolve("package.json"), "{\"name\": \"x\"}");
        assertThat(TooledPiChainExecutor.testScriptOf(plain)).isNull();
    }

    @Test
    @DisplayName("零依赖项目不用装依赖；声明了任一类依赖才算有")
    void knowsWhetherANodeProjectDeclaresDependencies() throws Exception {
        Path repo = repo();
        assertThat(TooledPiChainExecutor.declaresNodeDependencies(repo)).isFalse();

        Path withDev = Files.createDirectories(temp.resolve("with-dev"));
        Files.writeString(withDev.resolve("package.json"),
                "{\"devDependencies\": {\"vitest\": \"^2.0.0\"}}");
        assertThat(TooledPiChainExecutor.declaresNodeDependencies(withDev)).isTrue();

        Path unreadable = Files.createDirectories(temp.resolve("unreadable"));
        assertThat(TooledPiChainExecutor.declaresNodeDependencies(unreadable)).as("读不了 package.json 按有依赖处理").isTrue();
    }

    @Test
    @DisplayName("node --test 结尾的统计读得出用例数；别的测试框架的输出不硬解")
    void readsNodeTestCounts() {
        String spec = "✔ 单元：normalizeWeek (0.466ms)\nℹ tests 21\nℹ suites 0\nℹ pass 21\nℹ fail 0\nℹ duration_ms 452.5\n";
        assertThat(TooledPiChainExecutor.passCounts(spec)).isEqualTo("，用例 21 条，通过 21 条，失败 0 条");
        String tap = "# tests 3\n# pass 2\n# fail 1\n";
        assertThat(TooledPiChainExecutor.passCounts(tap)).isEqualTo("，用例 3 条，通过 2 条，失败 1 条");
        assertThat(TooledPiChainExecutor.passCounts(" Test Files  2 passed (2)\n      Tests  10 passed (10)\n")).isEmpty();
        assertThat(TooledPiChainExecutor.passCounts(null)).isEmpty();
    }

    @Test
    @DisplayName("回归一步里平台自己带出来的改动（装依赖写出的锁文件、跑测试改动的文件）不进交付；智能体的改动原样保留")
    void platformNoiseIsDroppedBeforeDelivery() throws Exception {
        Path repo = repo();
        TooledPiChainExecutor executor = executor();
        Map<String, Object> state = new HashMap<>();
        state.put("issueRef", "#12");
        List<String> notes = new ArrayList<>();
        ChainExecutor.ChainContext ctx = new ChainExecutor.ChainContext(12L, "周报被覆盖", "", List.of(),
                repo.toString(), state, notes::add, () -> false);
        Path worktree = executor.worktree(ctx);

        // 智能体的改动：改了一个已有文件，还在一个新目录里加了一个测试
        Files.writeString(worktree.resolve("src/merge.js"), "module.exports = { guarded: true };\n");
        Files.createDirectories(worktree.resolve("tests/added"));
        Files.writeString(worktree.resolve("tests/added/merge.test.js"), "assert(true);\n");
        List<String> agentChanges = com.huawei.hisi.workbench.service.stage.DevelopStage.changesIn(worktree);
        assertThat(agentChanges).containsExactlyInAnyOrder("src/merge.js", "tests/added/merge.test.js");
        // 还原成的是 git 检出的样子（这台机器开了 autocrlf 时是 CRLF），所以和改动前读到的内容比，不和写进仓库的原文比
        String readmeBefore = Files.readString(worktree.resolve("README.md"));
        // 平台带出来的：新写出的锁文件、被改动了的已跟踪文件、测试生成的文件
        // （其中一份和智能体的新测试在同一个新目录里——不能因为清它把智能体的文件也清了）
        Files.writeString(worktree.resolve("package-lock.json"), "{\"lockfileVersion\": 3}");
        Files.writeString(worktree.resolve("README.md"), "# 被平台改了\n");
        Files.createDirectories(worktree.resolve("coverage"));
        Files.writeString(worktree.resolve("coverage/lcov.info"), "TN:");
        Files.createDirectories(worktree.resolve("tests/added/__snapshots__"));
        Files.writeString(worktree.resolve("tests/added/__snapshots__/merge.test.js.snap"), "x");

        ReflectionTestUtils.invokeMethod(executor, "dropPlatformNoise", ctx, worktree, agentChanges);

        assertThat(worktree.resolve("package-lock.json")).as("平台写出的锁文件已删除").doesNotExist();
        assertThat(worktree.resolve("coverage")).as("测试生成的目录已删除").doesNotExist();
        assertThat(worktree.resolve("tests/added/__snapshots__")).as("快照已删除").doesNotExist();
        assertThat(worktree.resolve("tests/added/merge.test.js")).as("同一个新目录里智能体的文件还在").exists();
        assertThat(Files.readString(worktree.resolve("README.md"))).isEqualTo(readmeBefore);
        assertThat(Files.readString(worktree.resolve("src/merge.js"))).isEqualTo("module.exports = { guarded: true };\n");
        assertThat(notes).anyMatch(n -> n.contains("已还原：package-lock.json"))
                .anyMatch(n -> n.contains("已还原：README.md"))
                .anyMatch(n -> n.contains("已还原：coverage/lcov.info"))
                .noneMatch(n -> n.contains("已还原：src/merge.js"))
                .noneMatch(n -> n.contains("已还原：tests/added/merge.test.js"));

        ChainExecutor.Delivery delivery = executor.deliver(ctx);
        assertThat(delivery).isNotNull();
        assertThat(delivery.changedFiles()).containsExactlyInAnyOrder("src/merge.js", "tests/added/merge.test.js");
    }

    @Test
    @DisplayName("提交说明只带回归结论的第一行，不带测试输出")
    void commitMessageKeepsOnlyTheRegressionHeadline() throws Exception {
        Path repo = repo();
        TooledPiChainExecutor executor = executor();
        Map<String, Object> state = new HashMap<>();
        state.put("issueRef", "#12");
        state.put("testSummary", "运行 2 个测试类（FooTest、BarTest），用例 21 条，失败 0，错误 0\n…（截断）\nℹ fail 0");
        ChainExecutor.ChainContext ctx = ctx(repo.toString(), state);
        Path worktree = executor.worktree(ctx);
        Files.writeString(worktree.resolve("src/merge.js"), "module.exports = { guarded: true };\n");
        state.put("repo", repo.toString());

        assertThat(executor.deliver(ctx)).isNotNull();

        String message = git(repo, "log", "-1", "--format=%B", "fix/issue-12");
        assertThat(message).contains("fix(#12): 周报被覆盖").contains("用例 21 条，失败 0，错误 0").doesNotContain("ℹ fail 0");
    }

    @Test
    @DisplayName("没登记代码目录、或代码目录不是 git 仓库：开发直接说做不了（BLOCKED），不占着重试机会")
    void developmentIsBlockedWithoutAUsableCodeDirectory() {
        TooledPiChainExecutor executor = executor();

        String none = executor.produce("dev", ctx(null, new HashMap<>()));
        assertThat(none).startsWith("BLOCKED: ").contains("代码目录");

        String notGit = executor.produce("dev", ctx(temp.toString(), new HashMap<>()));
        assertThat(notGit).startsWith("BLOCKED: ").contains("git");

        String gone = executor.produce("dev", ctx(temp.resolve("nope").toString(), new HashMap<>()));
        assertThat(gone).startsWith("BLOCKED: ").contains("代码目录");
    }

    @Test
    @DisplayName("从代码目录建修复分支的 worktree；交付时只提交 git 看到的改动，作者是 HiSi Bot，交付后回收 worktree；同一 issue 再建带后缀")
    void worktreeAndDelivery() throws Exception {
        Path repo = repo();
        TooledPiChainExecutor executor = executor();
        Map<String, Object> state = new HashMap<>();
        state.put("issueRef", "#12");
        ChainExecutor.ChainContext ctx = ctx(repo.toString(), state);

        Path worktree = executor.worktree(ctx);

        String baseBefore = git(repo, "rev-parse", "HEAD");
        String branch = git(repo, "rev-parse", "--abbrev-ref", "HEAD");
        assertThat(state).containsEntry("branch", "fix/issue-12").containsEntry("baseBranch", branch)
                .containsEntry("repo", repo.toString());
        assertThat(state.get("worktree")).isEqualTo(worktree.toString());
        assertThat(worktree.resolve("src/merge.js")).exists();
        assertThat(executor.worktree(ctx)).isEqualTo(worktree).as("现场里有就复用");

        // 没有改动：不交付，原因写进现场，worktree 不动（后面还要用）
        assertThat(executor.deliver(ctx)).isNull();
        assertThat(String.valueOf(state.get("deliverProblem"))).contains("没有任何改动");
        assertThat(worktree).isDirectory();

        Files.writeString(worktree.resolve("src/merge.js"), "module.exports = { guarded: true };\n");
        Files.createDirectories(worktree.resolve("qa"));
        Files.writeString(worktree.resolve("qa/merge.test.js"), "assert(true);\n");
        Files.createDirectories(worktree.resolve("node_modules/left-pad"));
        Files.writeString(worktree.resolve("node_modules/left-pad/index.js"), "x");
        state.put("testSummary", "运行 npm test，用例 5 条，失败 0");

        // 早于回收功能的现场没记仓库路径：照常交付，但不动 worktree，交付物里给出目录
        state.remove("repo");
        ChainExecutor.Delivery legacy = executor.deliver(ctx);
        assertThat(legacy).isNotNull();
        assertThat(legacy.worktree()).isEqualTo(worktree.toString());
        assertThat(worktree).as("旧现场没记仓库路径：不回收").isDirectory();

        state.put("repo", repo.toString());
        Files.writeString(worktree.resolve("docs"), "说明");
        ChainExecutor.Delivery delivery = executor.deliver(ctx);

        assertThat(delivery).isNotNull();
        assertThat(delivery.branch()).isEqualTo("fix/issue-12");
        assertThat(delivery.changedFiles()).containsExactly("docs");
        assertThat(delivery.testSummary()).isEqualTo("运行 npm test，用例 5 条，失败 0");
        assertThat(delivery.pushed()).isFalse();
        assertThat(delivery.pushNote()).contains("未推送").contains(repo.toString()).contains("fix/issue-12").contains("已回收");
        assertThat(delivery.worktree()).isEmpty();
        assertThat(worktree).as("交付后回收 worktree").doesNotExist();
        assertThat(state).doesNotContainKey("worktree").containsEntry("worktreeRecycled", true);
        assertThat(git(repo, "worktree", "list")).doesNotContain(worktree.toString());

        // 提交留在修复分支上，原分支不动
        assertThat(git(repo, "log", "-1", "fix/issue-12", "--format=%an <%ae>")).isEqualTo("HiSi Bot <hisi-bot@hisi.local>");
        assertThat(git(repo, "log", "-1", "fix/issue-12", "--format=%s")).isEqualTo("fix(#12): 周报被覆盖");
        String committed = git(repo, "show", "--name-only", "--format=", "fix/issue-12~1");
        assertThat(committed).as("依赖目录不进提交").contains("src/merge.js").contains("qa/merge.test.js").doesNotContain("node_modules");
        assertThat(git(repo, "rev-list", "--count", branch + "..fix/issue-12")).isEqualTo("2");
        assertThat(git(repo, "rev-parse", branch)).isEqualTo(baseBefore).as("原分支不动");

        // 同一个 issue 再派一次：分支名已被占用，带种子另起一个
        Map<String, Object> again = new HashMap<>();
        again.put("issueRef", "#12");
        Path second = executor.worktree(ctx(repo.toString(), again));
        assertThat(String.valueOf(again.get("branch"))).startsWith("fix/issue-12-").isNotEqualTo("fix/issue-12");
        assertThat(second).isNotEqualTo(worktree);
    }

    @Test
    @DisplayName("现场里的 worktree 目录没了就重建；恢复出来的现场（JSON 往返后）照样能用")
    void rebuildsAWorktreeThatWasRemoved() throws Exception {
        Path repo = repo();
        TooledPiChainExecutor executor = executor();
        Map<String, Object> state = new HashMap<>();
        state.put("issueRef", "#12");
        state.put("worktree", temp.resolve("worktrees/vanished").toString());
        state.put("branch", "fix/issue-12-abcdef12");
        state.put("worktreeSeed", "abcdef12");

        Path worktree = executor.worktree(ctx(repo.toString(), state));

        assertThat(worktree).isNotEqualTo(temp.resolve("worktrees/vanished"));
        assertThat(worktree.resolve("src/merge.js")).exists();
        assertThat(state).containsEntry("branch", "fix/issue-12");
    }

    @Test
    @DisplayName("执行器如实说明自己的能力")
    void declaresItsCapability() {
        TooledPiChainExecutor executor = executor();
        assertThat(executor.canModifyCode()).isTrue();
        assertThat(executor.simulated()).isFalse();
        assertThat(executor.capability()).contains("worktree").contains("代码目录");
        assertThat(new PiChainExecutor(null).capability()).contains("只能生成文字");
        assertThat(new EchoChainExecutor().capability()).contains("演示");
    }

    @Test
    @DisplayName("构建产物与依赖目录不算改动：target/、node_modules/、.venv/、__pycache__/、.gradle（含子模块下、任意深度的依赖目录）")
    void buildOutputIsNotAChange() {
        for (String path : List.of("target/classes/A.class", "hisi-dev-tool/target/classes/A.class",
                "node_modules/x/index.js", "api/node_modules/x/index.js", ".venv/lib/x.py", "app/__pycache__/x.pyc",
                "services/api/node_modules/x/index.js", "webapp/.gradle/fileHashes.bin")) {
            assertThat(com.huawei.hisi.workbench.service.stage.DevelopStage.isBuildOutput(path)).as(path).isTrue();
        }
        for (String path : List.of("src/main/java/A.java", "hisi-dev-tool/src/main/java/A.java", "qa/merge.test.js",
                "docs/target-notes.md", "api/src/main/resources/target/x.txt", "targets/x.txt",
                // 只看路径时没法确认是不是模块根目录下的产物目录：build / out 不按名字算（带工作目录的调用才认）
                "webapp/build/libs/app.jar", "console/out/production/x.class")) {
            assertThat(com.huawei.hisi.workbench.service.stage.DevelopStage.isBuildOutput(path)).as(path).isFalse();
        }
    }

    @Test
    @DisplayName("代码目录不可用时 throw 的是 IllegalStateException（链引擎按 BLOCKED 处理），不是别的异常")
    void unusableCodeDirectoryThrowsTheExpectedType() {
        TooledPiChainExecutor executor = executor();
        assertThatThrownBy(() -> executor.worktree(ctx(temp.toString(), new HashMap<>())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("git");
    }

    @Test
    @DisplayName("回归带上的既有测试：被改动的类叫 Foo，就跑仓库里原来就有的 FooTest、FooControllerTest…；不相关的、本轮交付的、target 里的不算")
    void regressionAlsoRunsExistingTestsOfChangedClasses() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("existing"));
        String main = "hisi-dev-tool/src/main/java/com/demo/";
        String test = "hisi-dev-tool/src/test/java/com/demo/";
        for (String file : new String[]{
                main + "UserController.java", main + "InvitationService.java", main + "Outer$Inner.java", main + "Ab.java",
                test + "UserControllerTest.java", test + "UserControllerResetPasswordTest.java", test + "InvitationServiceTest.java",
                test + "OuterServiceTest.java", test + "InvitationServiceIT.java", test + "PeopleControllerTest.java",
                test + "UserControllerHelper.java", test + "AbcTest.java",
                "api/src/test/java/com/api/UserControllerApiTest.java",
                "hisi-dev-tool/target/generated-test-sources/test/com/demo/UserControllerGeneratedTest.java",
                "node_modules/pkg/test/UserControllerNodeTest.java"}) {
            Files.createDirectories(repo.resolve(file).getParent());
            Files.writeString(repo.resolve(file), "x");
        }
        List<String> changed = List.of(main + "UserController.java", main + "InvitationService.java",
                main + "Outer$Inner.java", main + "Ab.java", test + "UserControllerResetPasswordTest.java");
        List<String> delivered = List.of(test + "UserControllerResetPasswordTest.java");

        List<String> related = TooledPiChainExecutor.relatedExistingTests(repo, repo, changed, delivered);

        assertThat(related).containsExactly(
                "api/src/test/java/com/api/UserControllerApiTest.java",
                test + "InvitationServiceIT.java",
                test + "InvitationServiceTest.java",
                test + "OuterServiceTest.java",
                test + "UserControllerTest.java");

        // 这次 mvn 只在 hisi-dev-tool/ 这个模块里跑：别的模块里的测试跑不到，不列
        assertThat(TooledPiChainExecutor.relatedExistingTests(repo, repo.resolve("hisi-dev-tool"), changed, delivered))
                .containsExactly(
                        test + "InvitationServiceIT.java",
                        test + "InvitationServiceTest.java",
                        test + "OuterServiceTest.java",
                        test + "UserControllerTest.java");
    }

    @Test
    @DisplayName("回归带上的既有测试：没有生产代码改动、目录读不了、改动里没有测试以外的东西时都是空")
    void relatedExistingTestsAreEmptyWhenNothingMatches() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("nothing"));
        String test = "src/test/java/com/demo/";
        Files.createDirectories(repo.resolve(test));
        Files.writeString(repo.resolve(test + "FooTest.java"), "x");

        // 只改了测试、没改生产代码
        assertThat(TooledPiChainExecutor.relatedExistingTests(repo, repo, List.of(test + "FooTest.java"), List.of())).isEmpty();
        // 改的生产代码没有对应的测试类
        assertThat(TooledPiChainExecutor.relatedExistingTests(repo, repo, List.of("src/main/java/com/demo/Bar.java"), List.of())).isEmpty();
        // 类名太短（不到 3 个字符）不拿来对应，免得一个 Ab 带出 AbcTest 这类不相干的
        assertThat(TooledPiChainExecutor.relatedExistingTests(repo, repo, List.of("src/main/java/com/demo/Ab.java"), List.of())).isEmpty();
        // 仓库目录不存在
        assertThat(TooledPiChainExecutor.relatedExistingTests(temp.resolve("no-such-dir"), temp.resolve("no-such-dir"),
                List.of("src/main/java/com/demo/Foo.java"), List.of())).isEmpty();
    }

    @Test
    @DisplayName("回归带上的既有测试最多 40 个，多了按路径取前 40 个")
    void relatedExistingTestsAreCapped() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("capped"));
        for (int i = 0; i < 50; i++) {
            Path file = repo.resolve("src/test/java/com/demo/FooCase" + String.format("%02d", i) + "Test.java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, "x");
        }

        List<String> related = TooledPiChainExecutor.relatedExistingTests(repo, repo,
                List.of("src/main/java/com/demo/Foo.java"), List.of());

        assertThat(related).hasSize(TooledPiChainExecutor.MAX_RELATED_TESTS).startsWith("src/test/java/com/demo/FooCase00Test.java");
    }

    @Test
    @DisplayName("回归说明里把交付的测试和带上的既有测试分开写")
    void regressionSummarySeparatesDeliveredAndRelatedTests() {
        assertThat(TooledPiChainExecutor.describeTestClasses(List.of("FooTest"), List.of()))
                .isEqualTo("1 个测试类（FooTest）");
        assertThat(TooledPiChainExecutor.describeTestClasses(List.of("UserControllerResetPasswordTest"),
                List.of("InvitationServiceTest", "UserControllerTest")))
                .isEqualTo("3 个测试类（本轮新增或修改 1 个：UserControllerResetPasswordTest；"
                        + "被改动代码对应的既有测试 2 个：InvitationServiceTest、UserControllerTest）");
    }
}
