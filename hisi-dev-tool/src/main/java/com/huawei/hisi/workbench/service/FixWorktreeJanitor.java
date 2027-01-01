package com.huawei.hisi.workbench.service;

import com.huawei.hisi.fixengine.executor.GitExecutor;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.repository.WorkbenchFixRunRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.huawei.hisi.v8.V8Identity;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.util.Set;

/**
 * 工作台修复流的工作区回收（2026-12-20 拍板）。
 *
 * <p>修复流在 {@code <hisi.fix.worktree-base-dir>/fix/wb-r*} 下给每次运行建一个 worktree，交付后一直留着
 * （2026-12-20 真机：8 个共 1.6G，而 C 盘只剩 3.8G）。这里把到了终态（完成 / 失败 / 中止 / 不成立）满
 * {@code workbench.fix.worktree.retention-hours}（默认 24）小时的运行的工作区删掉——分支保留，提交都在分支上。
 * 每小时扫一次；启动时也扫一次，把停机期间到期的和上次没删成（目录被占用）的收掉。</p>
 *
 * <p>只按运行行上记的路径回收，且只认基础目录下 {@code wb-r} 开头的目录。在途的（RUNNING / WAITING_CONFIRM /
 * QUEUED）和等手动继续的（INTERRUPTED）不动——继续修复还需要现场。</p>
 *
 * <p>不按「目录在、运行行不在」判定残留：单测的应用上下文用的是另一套 SQLite 库却共用同一个用户目录，
 * 「库里没有这一行」不等于没人用。那种目录留给人工处理。</p>
 */
@Slf4j
@Component
public class FixWorktreeJanitor {

    /** 到了这些状态的运行，工作区到期可回收。INTERRUPTED 可以手动继续，不在其中。 */
    static final Set<String> RECYCLABLE = Set.of(WorkbenchFixRun.STATUS_DONE, WorkbenchFixRun.STATUS_FAILED,
            WorkbenchFixRun.STATUS_ABORTED, WorkbenchFixRun.STATUS_INVALID);
    /** 修复流 worktree 的目录名前缀（分支 fix/wb-r&lt;运行 id&gt;-… 的最后一段）。 */
    static final String WORKTREE_PREFIX = "wb-r";

    private final WorkbenchFixRunRepository runRepository;
    private final GitExecutor gitExecutor;
    private final Path worktreeBaseDir;
    private final long retentionHours;
    private final Clock clock;

    @Autowired
    public FixWorktreeJanitor(WorkbenchFixRunRepository runRepository, GitExecutor gitExecutor,
                              @Value("${hisi.fix.worktree-base-dir:${user.home}/.hisi-devtool/worktrees}") String worktreeBaseDir,
                              @Value("${workbench.fix.worktree.retention-hours:24}") long retentionHours) {
        this(runRepository, gitExecutor, worktreeBaseDir, retentionHours, Clock.systemUTC());
    }

    FixWorktreeJanitor(WorkbenchFixRunRepository runRepository, GitExecutor gitExecutor, String worktreeBaseDir,
                       long retentionHours, Clock clock) {
        this.runRepository = runRepository;
        this.gitExecutor = gitExecutor;
        this.worktreeBaseDir = Path.of(worktreeBaseDir).toAbsolutePath().normalize();
        this.retentionHours = retentionHours;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${workbench.fix.worktree.sweep-interval-ms:3600000}", initialDelayString = "600000")
    public void scheduledSweep() {
        sweep();
    }

    /** 启动时扫一次。 */
    @EventListener(ApplicationReadyEvent.class)
    public void sweepOnStartup() {
        SweepResult result = sweep();
        if (result.recycled() > 0 || result.failed() > 0) {
            log.info("[WorktreeJanitor] 启动回收：成功 {} 个，未删成 {} 个", result.recycled(), result.failed());
        }
    }

    /** 一次扫描的结果：recycled = 删掉的目录数，failed = 到期但没删成的（被占用，下次再试）。 */
    public record SweepResult(int recycled, int failed) {}

    public synchronized SweepResult sweep() {
        long cutoff = clock.instant().getEpochSecond() - retentionHours * 3600;
        int recycled = 0;
        int failed = 0;
        try {
            for (WorkbenchFixRun run : runRepository.listAll()) {
                if (!RECYCLABLE.contains(run.getStatus()) || run.getWorktreePath() == null) {
                    continue;
                }
                Path dir = Path.of(run.getWorktreePath()).toAbsolutePath().normalize();
                if (!isFixWorktree(dir)) {
                    log.warn("[WorktreeJanitor] runId={} 的工作区不在修复流目录下，不回收：{}", run.getId(), dir);
                    continue;
                }
                if (!Files.exists(dir)) {
                    continue;
                }
                // updatedAt 是终态落库的时间（每次 save 都刷新），到期才回收
                if (run.getUpdatedAt() == null || run.getUpdatedAt() > cutoff) {
                    continue;
                }
                if (recycle(run, dir)) {
                    recycled++;
                    log.info("[WorktreeJanitor] 已回收工作区 runId={} status={} branch={} dir={}（分支保留）",
                            run.getId(), run.getStatus(), run.getBranchName(), dir);
                } else {
                    failed++;
                    log.warn("[WorktreeJanitor] 工作区到期但没删成（被占用？下次再试）runId={} dir={}", run.getId(), dir);
                }
            }
        } catch (Exception e) {
            // 回收失败只记录：不能因为清理影响服务
            log.error("[WorktreeJanitor] 扫描失败", e);
        }
        return new SweepResult(recycled, failed);
    }

    /** 只认基础目录下、名字以 wb-r 开头的目录：别的路径即使写在运行行上也不删。 */
    private boolean isFixWorktree(Path dir) {
        Path parent = dir.getParent();
        return parent != null && parent.getFileName() != null
                && dir.getFileName().toString().startsWith(WORKTREE_PREFIX)
                && worktreeBaseDir.equals(parent.getParent());
    }

    /** 先让 git 删（顺带清掉主仓库里的登记）；git 删不掉或主仓库已不在，再直接删目录。 */
    private boolean recycle(WorkbenchFixRun run, Path dir) {
        String repo = run.getProjectPath();
        java.nio.file.Path repoDir = repo == null || repo.isBlank() ? null : V8Identity.javaPath(repo);
        boolean mainRepoExists = repoDir != null && Files.exists(repoDir.resolve(".git"));
        if (mainRepoExists && gitExecutor.removeWorktree(V8Identity.fsPath(repo), dir.toString())) {
            return true;
        }
        return deleteRecursively(dir);
    }

    static boolean deleteRecursively(Path dir) {
        boolean[] clean = {true};
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    Files.deleteIfExists(d);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    clean[0] = false;
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("[WorktreeJanitor] 删除目录失败 {}: {}", dir, e.getMessage());
            return false;
        }
        return clean[0] && !Files.exists(dir);
    }
}
