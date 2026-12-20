package com.huawei.hisi.workbench.service;

import com.huawei.hisi.fixengine.executor.GitExecutor;
import com.huawei.hisi.fixengine.service.WorktreeService;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.repository.WorkbenchFixRunRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 修复流工作区回收（2026-12-20 拍板）在真实 git 仓库上的行为：终态满保留期才回收、分支与提交都在、
 * 在途的和没到期的不动、不是修复流目录的不碰。
 */
class FixWorktreeJanitorTest {

    private static final long HOUR = 3600L;

    @TempDir
    Path temp;

    private Path repo;
    private Path base;
    private String defaultBranch;
    private WorkbenchFixRunRepository runs;
    private final GitExecutor gitExecutor = new GitExecutor();
    private final Instant now = Instant.parse("2026-12-20T10:00:00Z");

    @BeforeEach
    void setUp() throws Exception {
        repo = temp.resolve("repo");
        base = temp.resolve("worktrees");
        Files.createDirectories(repo);
        git(repo, "init", "-q");
        git(repo, "config", "user.email", "tester@example.com");
        git(repo, "config", "user.name", "tester");
        Files.writeString(repo.resolve("Main.java"), "old\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "init");
        defaultBranch = git(repo, "rev-parse", "--abbrev-ref", "HEAD").trim();
        runs = mock(WorkbenchFixRunRepository.class);
    }

    private FixWorktreeJanitor janitor() {
        return new FixWorktreeJanitor(runs, gitExecutor, base.toString(), 24, Clock.fixed(now, ZoneOffset.UTC));
    }

    /** 走生产的创建路径（WorktreeService）：分支 fix/wb-r&lt;id&gt;-xxxx，目录在 &lt;base&gt;/fix/ 下。 */
    private String worktree(long runId) {
        WorktreeService worktreeService = new WorktreeService(gitExecutor, base.toString().replace('\\', '/'));
        return worktreeService.createWorktree("fix/wb-r" + runId + "-abcd", repo.toString(), defaultBranch);
    }

    private WorkbenchFixRun run(long id, String status, String worktree, long ageSeconds) {
        return WorkbenchFixRun.builder().id(id).itemKey("k" + id).projectPath(repo.toString()).status(status)
                .worktreePath(worktree).branchName("fix/wb-r" + id + "-abcd")
                .updatedAt(now.getEpochSecond() - ageSeconds).build();
    }

    @Test
    void aTerminalRunOlderThanTheRetentionLosesItsWorktreeButKeepsItsBranchAndCommits() throws Exception {
        String worktree = worktree(1);
        // 修复流在 worktree 里提交过改动
        Files.writeString(Path.of(worktree, "Fix.java"), "fix\n");
        git(Path.of(worktree), "add", "-A");
        git(Path.of(worktree), "commit", "-q", "-m", "修复提交");
        when(runs.listAll()).thenReturn(List.of(run(1, WorkbenchFixRun.STATUS_DONE, worktree, 25 * HOUR)));

        FixWorktreeJanitor.SweepResult result = janitor().sweep();

        assertEquals(1, result.recycled());
        assertEquals(0, result.failed());
        assertFalse(Files.exists(Path.of(worktree)), "到期的终态工作区应被回收");
        // 分支保留：提交都在上面，主仓库里也没有悬空的 worktree 登记
        assertTrue(git(repo, "branch", "--list", "fix/wb-r1-abcd").contains("fix/wb-r1-abcd"));
        assertEquals("修复提交", git(repo, "log", "-1", "--format=%s", "fix/wb-r1-abcd").trim());
        assertFalse(git(repo, "worktree", "list").contains("wb-r1-abcd"));
    }

    @Test
    void inFlightInterruptedAndNotYetExpiredRunsKeepTheirWorktrees() {
        String running = worktree(2);
        String waiting = worktree(3);
        String queued = worktree(4);
        String interrupted = worktree(5);
        String freshFailure = worktree(6);
        when(runs.listAll()).thenReturn(List.of(
                run(2, WorkbenchFixRun.STATUS_RUNNING, running, 48 * HOUR),
                run(3, WorkbenchFixRun.STATUS_WAITING_CONFIRM, waiting, 48 * HOUR),
                run(4, WorkbenchFixRun.STATUS_QUEUED, queued, 48 * HOUR),
                // 重启后等手动继续：继续修复还需要现场
                run(5, WorkbenchFixRun.STATUS_INTERRUPTED, interrupted, 48 * HOUR),
                // 失败可以重试：保留期内保留现场
                run(6, WorkbenchFixRun.STATUS_FAILED, freshFailure, 1 * HOUR)));

        FixWorktreeJanitor.SweepResult result = janitor().sweep();

        assertEquals(0, result.recycled());
        for (String kept : List.of(running, waiting, queued, interrupted, freshFailure)) {
            assertTrue(Files.exists(Path.of(kept)), "不应回收：" + kept);
        }
    }

    @Test
    void failedAbortedAndInvalidRunsAreRecycledOnceExpired() {
        String failed = worktree(7);
        String aborted = worktree(8);
        String invalid = worktree(9);
        when(runs.listAll()).thenReturn(List.of(
                run(7, WorkbenchFixRun.STATUS_FAILED, failed, 24 * HOUR + 60),
                run(8, WorkbenchFixRun.STATUS_ABORTED, aborted, 72 * HOUR),
                run(9, WorkbenchFixRun.STATUS_INVALID, invalid, 72 * HOUR)));

        FixWorktreeJanitor.SweepResult result = janitor().sweep();

        assertEquals(3, result.recycled());
        assertFalse(Files.exists(Path.of(failed)));
        assertFalse(Files.exists(Path.of(aborted)));
        assertFalse(Files.exists(Path.of(invalid)));
    }

    @Test
    void aDirectoryOutsideTheFixWorktreeFolderIsNeverTouched() throws Exception {
        Path elsewhere = temp.resolve("elsewhere").resolve("wb-r9-xxxx");
        Files.createDirectories(elsewhere);
        Files.writeString(elsewhere.resolve("keep.txt"), "不是修复流建的\n");
        when(runs.listAll()).thenReturn(List.of(run(9, WorkbenchFixRun.STATUS_DONE, elsewhere.toString(), 48 * HOUR)));

        FixWorktreeJanitor.SweepResult result = janitor().sweep();

        assertEquals(0, result.recycled());
        assertTrue(Files.exists(elsewhere.resolve("keep.txt")), "运行行上的路径不在修复流目录下：不删");
    }

    @Test
    void rowsWithoutAWorktreeOrWhoseDirectoryIsAlreadyGoneAreSkipped() {
        when(runs.listAll()).thenReturn(List.of(
                run(10, WorkbenchFixRun.STATUS_DONE, null, 48 * HOUR),
                run(11, WorkbenchFixRun.STATUS_DONE, base.resolve("fix").resolve("wb-r11-abcd").toString(), 48 * HOUR)));

        assertEquals(0, janitor().sweep().recycled());
    }

    @Test
    void withoutTheMainRepositoryTheDirectoryIsDeletedDirectly() throws Exception {
        String worktree = worktree(12);
        WorkbenchFixRun run = run(12, WorkbenchFixRun.STATUS_DONE, worktree, 48 * HOUR);
        // 项目目录被移走了：git 那条路走不通，目录照样要回收
        run.setProjectPath(temp.resolve("moved-away").toString());
        when(runs.listAll()).thenReturn(List.of(run));

        assertEquals(1, janitor().sweep().recycled());
        assertFalse(Files.exists(Path.of(worktree)));
    }

    // ──────────────────────────── 工具 ────────────────────────────

    private static String git(Path cwd, String... args) {
        try {
            List<String> command = new ArrayList<>(List.of("git"));
            command.addAll(List.of(args));
            Process process = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(process.waitFor(1, TimeUnit.MINUTES), "git " + String.join(" ", args) + " 及时结束");
            assertEquals(0, process.exitValue(), "git " + String.join(" ", args) + "：" + output);
            return output;
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("git " + String.join(" ", args) + " 执行失败", e);
        }
    }
}
