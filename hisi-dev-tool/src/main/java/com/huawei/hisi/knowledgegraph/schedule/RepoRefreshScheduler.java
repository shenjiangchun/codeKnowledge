package com.huawei.hisi.knowledgegraph.schedule;

import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import com.huawei.hisi.neo4j.repository.Neo4jGenerationCheckpointRepository;
import com.huawei.hisi.knowledgegraph.service.KgGenerationQueue;
import com.huawei.hisi.knowledgegraph.util.KnowledgeGraphCommonUtils;
import com.huawei.hisi.project.remote.model.RemoteProject;
import com.huawei.hisi.project.remote.repository.RemoteProjectRepository;
import com.huawei.hisi.project.remote.service.GitPullService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 每日全仓拉取 + 图谱增量刷新（2026-12-29 收编远端自研调度器为产品内置通用能力）。
 *
 * <p>配置驱动（application.yml 的 {@code repo-kg-refresh} 块）：远端只需写配置，不再维护本地未入库代码。
 * 调度本身走 Spring 统一调度池（hisiTaskScheduler）；重活全部经 {@link KgGenerationQueue} 逐仓入队——
 * 复用队列的「结构+向量严格串行、检查点校验、失败隔离、仓间喘息（A3 减压）」设计，
 * 不再出现远端事故 R1 那种「自研调度器绕过队列 → 向量跨仓并发堆积 → OOM」。</p>
 *
 * <p>一轮 = 遍历 remote_project 表全部 CLONED 仓库：JGit pull（凭据单一事实源）→ 逐仓 enqueue 增量刷新。
 * {@code AtomicBoolean} 防重入；单仓 pull 失败/无检查点跳过并计数，不中断整轮。</p>
 */
@Slf4j
@Service
public class RepoRefreshScheduler {

    private final RemoteProjectRepository remoteProjectRepository;
    private final GitPullService gitPullService;
    private final KgGenerationQueue kgGenerationQueue;
    private final Neo4jGenerationCheckpointRepository checkpointRepository;
    private final GenerationTaskRepository generationTaskRepository;
    private final TaskScheduler taskScheduler;

    @Value("${repo-kg-refresh.enabled:true}")
    private boolean enabled;

    /**
     * 向量失败退避（2026-12-30 治理）：某仓最近一次 VECTOR 任务 FAILED 且在退避窗口内（分钟）时，
     * 本轮只做结构增量、跳过向量（不再每轮把失败仓重试拖满整轮）。0 = 关闭退避（总是重试）。
     * 默认 720 分钟（12h）：同一天内重复触发不重试，次日轮次仍会重试。
     */
    @Value("${repo-kg-refresh.vector-failure-backoff-minutes:720}")
    private int vectorFailureBackoffMinutes = 720;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile RunSummary lastRun;

    public RepoRefreshScheduler(RemoteProjectRepository remoteProjectRepository,
                                GitPullService gitPullService,
                                KgGenerationQueue kgGenerationQueue,
                                Neo4jGenerationCheckpointRepository checkpointRepository,
                                GenerationTaskRepository generationTaskRepository,
                                TaskScheduler taskScheduler) {
        this.remoteProjectRepository = remoteProjectRepository;
        this.gitPullService = gitPullService;
        this.kgGenerationQueue = kgGenerationQueue;
        this.checkpointRepository = checkpointRepository;
        this.generationTaskRepository = generationTaskRepository;
        this.taskScheduler = taskScheduler;
    }

    /** 一轮结果汇总（/status 展示 + 日志）。 */
    public record RepoOutcome(String path, String status, String detail) {}

    public record RunSummary(Instant startedAt, Instant finishedAt, int total, int pulled,
                             int noChange, int noCheckpoint, int pullFailed, int refreshFailed,
                             List<RepoOutcome> outcomes) {}

    /** 每日 02:30（错开 0 点的跨服务重连任务）。cron 可在配置里改。 */
    @Scheduled(cron = "${repo-kg-refresh.cron:0 30 2 * * ?}")
    public void scheduledRun() {
        if (!enabled) {
            log.info("[RepoRefresh] 已关闭（repo-kg-refresh.enabled=false），跳过本轮");
            return;
        }
        if (!running.compareAndSet(false, true)) {
            log.warn("[RepoRefresh] 上一轮还在跑，跳过本轮（防重入）");
            return;
        }
        try {
            runNow();
        } finally {
            running.set(false);
        }
    }

    /** 手动触发：经统一调度池异步执行（不占 HTTP 线程）。已在跑则拒绝。 */
    public boolean triggerAsync() {
        if (!running.compareAndSet(false, true)) {
            return false;
        }
        taskScheduler.schedule(() -> {
            try {
                runNow();
            } finally {
                running.set(false);
            }
        }, new Date(System.currentTimeMillis() + 500));
        return true;
    }

    public boolean isRunning() {
        return running.get();
    }

    public RunSummary lastRun() {
        return lastRun;
    }

    /** 跑一整轮（可被测试直接驱动）。 */
    RunSummary runNow() {
        Instant startedAt = Instant.now();
        List<RepoOutcome> outcomes = new ArrayList<>();
        int pulled = 0, noChange = 0, noCheckpoint = 0, pullFailed = 0, refreshFailed = 0;

        List<RemoteProject> cloned = remoteProjectRepository.findAll().stream()
                .filter(p -> "CLONED".equals(p.getCloneStatus()))
                .toList();
        log.info("[RepoRefresh] 一轮开始：CLONED 仓库 {} 个", cloned.size());

        for (RemoteProject project : cloned) {
            String path = resolvePath(project);
            if (path == null || path.isBlank()) {
                outcomes.add(new RepoOutcome(String.valueOf(project.getName()), "skipped", "没有本地路径"));
                continue;
            }
            String normalized = KnowledgeGraphCommonUtils.normalizePath(path);
            if (checkpointRepository.findByProjectPath(normalized).isEmpty()) {
                noCheckpoint++;
                outcomes.add(new RepoOutcome(path, "noCheckpoint", "从未全量建图，跳过（先手动 FULL 建图一次）"));
                log.info("[RepoRefresh] 无检查点跳过: {}", path);
                continue;
            }

            GitPullService.PullOutcome pull = gitPullService.pull(path);
            if (pull.exception() || !pull.successful()) {
                pullFailed++;
                outcomes.add(new RepoOutcome(path, "pullFailed", pull.message()));
                log.warn("[RepoRefresh] pull 失败: {} - {}", path, pull.message());
                continue;
            }
            pulled++;
            try {
                // 向量失败退避：最近一次 VECTOR 任务 FAILED 且还在窗口内 → 本轮只做结构增量、跳过向量
                boolean generateVector = !vectorInFailureBackoff(normalized);
                // 必须走增量专用入口：enqueueBatch 内部把 incremental 写死 false（全量入口），
                // 全量入口又显式拒绝 INCREMENTAL——上一版这里调 enqueueBatch(INCREMENTAL) 导致
                // 53 仓任务全部 FAILED（2026-12-29 远端复核问题 1，P0）。
                kgGenerationQueue.enqueueIncremental(path, generateVector, true);
                String vectorNote = generateVector ? "" : "（向量上次失败，退避中仅结构刷新）";
                if (pull.changed()) {
                    outcomes.add(new RepoOutcome(path, "refreshed", "拉取到新提交，已入队增量刷新" + vectorNote));
                } else {
                    noChange++;
                    outcomes.add(new RepoOutcome(path, "noChange", "远端无新提交，已入队增量刷新（预期零差异）" + vectorNote));
                }
            } catch (Exception e) {
                refreshFailed++;
                outcomes.add(new RepoOutcome(path, "refreshFailed", e.getMessage()));
                log.warn("[RepoRefresh] 入队失败: {} - {}", path, e.getMessage());
            }
        }

        RunSummary summary = new RunSummary(startedAt, Instant.now(), cloned.size(), pulled,
                noChange, noCheckpoint, pullFailed, refreshFailed, outcomes);
        lastRun = summary;
        log.info("[RepoRefresh] 一轮完成: total={} pulled={} noChange={} noCheckpoint={} pullFailed={} refreshFailed={}",
                summary.total(), summary.pulled(), summary.noChange(), summary.noCheckpoint(),
                summary.pullFailed(), summary.refreshFailed());
        return summary;
    }

    private static String resolvePath(RemoteProject project) {
        String full = project.getFullPath();
        return (full == null || full.isBlank()) ? project.getLocalPath() : full;
    }

    /** 该仓最近一次 VECTOR 任务是否 FAILED 且仍在退避窗口内（窗口内跳过向量刷新）。 */
    private boolean vectorInFailureBackoff(String normalizedPath) {
        if (vectorFailureBackoffMinutes <= 0) {
            return false;
        }
        try {
            var latest = generationTaskRepository.findLatestByProjectPathAndType(normalizedPath, "VECTOR");
            if (latest.isEmpty()) {
                return false;
            }
            GenerationTask t = latest.get();
            if (!"FAILED".equals(t.getStatus()) || t.getFinishedAt() == null) {
                return false;
            }
            long ageSeconds = Instant.now().getEpochSecond() - t.getFinishedAt();
            return ageSeconds >= 0 && ageSeconds < vectorFailureBackoffMinutes * 60L;
        } catch (Exception e) {
            log.debug("[RepoRefresh] 查询最近向量任务失败（按不跳过处理）: {}", e.getMessage());
            return false;
        }
    }
}
