package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.workbench.service.exec.CommandRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工作区 diff 在 linked worktree 上的回归。
 *
 * <p>JGit 4.5 不认 gitfile / commondir：修复流 E2E 的合入分析在真实 worktree 上
 * 抛过 {@code repository not found}（真机 runId=43 复现）。此用例用 git CLI 造一个
 * 真实 linked worktree，验证未提交改动与未跟踪文件都能算进 diff。
 */
class DiffExtractWorktreeTest {

    @TempDir
    Path repo;

    private final DiffExtractService service = new DiffExtractService();

    @BeforeEach
    void setUp() throws Exception {
        git(repo, "init", "-q");
        Files.createDirectories(repo.resolve("src/main/java/demo"));
        Files.writeString(repo.resolve("src/main/java/demo/A.java"), "class A {}\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "init");
        git(repo, "branch", "-M", "master");
    }

    @Test
    @DisplayName("linked worktree 上未提交改动 + 未跟踪文件都能算进 diff")
    void extractsUncommittedAndUntrackedChangesFromALinkedWorktree() throws Exception {
        Path worktree = repo.getParent().resolve("wt-" + repo.getFileName() + "-fix");
        git(repo, "worktree", "add", "-b", "fix/wb-r1-abc", worktree.toString(), "master");

        // 模拟 pi 的未提交改动 + 未跟踪新文件
        Files.writeString(worktree.resolve("src/main/java/demo/A.java"), "class A { int fixed; }\n");
        Files.createDirectories(worktree.resolve("src/test/java/demo"));
        Files.writeString(worktree.resolve("src/test/java/demo/ATest.java"), "class ATest {}\n");

        DiffResult diff = service.extractWorktreeDiff(worktree.toString(), "master");

        assertThat(diff.getTotalFiles()).isEqualTo(2);
        assertThat(diff.getFiles()).extracting(DiffResult.FileDiff::getFilePath)
                .containsExactlyInAnyOrder("src/main/java/demo/A.java", "src/test/java/demo/ATest.java");
        assertThat(diff.getSourceBranch()).isEqualTo("fix/wb-r1-abc");
        assertThat(diff.getTargetBranch()).isEqualTo("master");
    }

    @Test
    @DisplayName("工作区干净的 worktree：diff 为空且不报错")
    void returnsEmptyDiffForACleanWorktree() throws Exception {
        Path worktree = repo.getParent().resolve("wt-" + repo.getFileName() + "-clean");
        git(repo, "worktree", "add", "-b", "fix/wb-r2-def", worktree.toString(), "master");

        DiffResult diff = service.extractWorktreeDiff(worktree.toString(), "master");

        assertThat(diff.getTotalFiles()).isZero();
        assertThat(diff.getSourceBranch()).isEqualTo("fix/wb-r2-def");
    }

    private static void git(Path dir, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@example.com"));
        command.addAll(List.of(args));
        CommandRunner.Result result = new CommandRunner().run(dir, command, null, 2, TimeUnit.MINUTES, null, null);
        assertThat(result.exitCode()).as("git " + String.join(" ", args) + " 失败: " + result.output()).isZero();
    }
}
