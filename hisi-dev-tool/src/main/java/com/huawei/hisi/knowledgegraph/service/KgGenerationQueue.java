package com.huawei.hisi.knowledgegraph.service;

import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import com.huawei.hisi.knowledgegraph.util.KnowledgeGraphCommonUtils;
import com.huawei.hisi.model.KnowledgeGraphTask;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.DependsOn;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import com.huawei.hisi.v8.V8Identity;

import java.io.File;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 知识图谱生成队列服务。
 *
 * <p>保证多项目严格顺序执行：每个项目完整走完「图谱生成 → 描述生成 → 向量生成」后，
 * 才开始下一个项目。前端触发后立即返回 PENDING 状态，可轮询任务状态。
 *
 * <p>内部使用单消费线程 + LinkedBlockingQueue 实现：
 * - 入队：创建 SQLite PENDING 任务，加入队列，立即返回
 * - 消费：循环 take()，执行 KG 构建（内含自动触发向量生成），轮询等待向量任务完成，再取下一个
 */
@Service
// 启动恢复（@PostConstruct）要查 generation_task 表：全新库上得等建表 initializer 先跑完，否则首启报「no such table」
@DependsOn("SQLiteSchemaInitializer")
@Slf4j
public class KgGenerationQueue {

    private static final String KG_TASK_TYPE = "KG";
    private static final String VECTOR_TASK_TYPE = "VECTOR";
    /** 向量任务轮询间隔（毫秒） */
    private static final long VECTOR_POLL_INTERVAL_MS = 3000;
    /** 向量任务最大等待时间（秒）——防止无限等待 */
    private static final long VECTOR_MAX_WAIT_SECONDS = 3600;

    /**
     * 图谱主体建完之后任务还在跑的阶段说明（写进 generation_task.current_step，任务状态保持 RUNNING）。
     * 2026-12-20 最终轮 #17：以前主体一建完就标 COMPLETED，之后向量 / 架构现状聚合还要跑几分钟，
     * 这期间做的诊断读到的现状并不完整。
     */
    static final String STEP_RELINK = "跨服务调用重连";
    static final String STEP_VECTOR = "生成语义向量";
    static final String STEP_AGGREGATE = "聚合架构现状";

    private final KnowledgeGraphBuilder knowledgeGraphBuilder;
    private final IncrementalKnowledgeGraphBuilder incrementalBuilder;
    private final GenerationTaskRepository taskRepository;
    private final com.huawei.hisi.knowledgegraph.aggregation.AggregationPipeline aggregationPipeline;
    private final CrossServiceLinkScheduler crossServiceLinkScheduler;
    private final FrontendGraphService frontendGraphService;
    private final FrontendBackendLinkScheduler frontendBackendLinkScheduler;
    private final com.huawei.hisi.repository.GraphPathCatalog graphPathCatalog;

    // ── P2-5 减压（2026-12-23 远端 Poller 僵尸事故整改）：批量消化时给 GC 喘息 ──
    /** 批量消化时仓间喘息秒数（队列里还有下一个才睡；单仓刷新不受影响）。同包测试会置 0 避免拖慢。 */
    @org.springframework.beans.factory.annotation.Value("${hisi.kg.queue.inter-item-sleep-seconds:30}")
    int interItemSleepSeconds = 30;
    /** 批量入队按上次建图耗时升序（小仓先、大仓后）；上次耗时未知的排最前。 */
    @org.springframework.beans.factory.annotation.Value("${hisi.kg.queue.sort-small-first:true}")
    private boolean sortSmallFirst = true;
    /** 单批大仓上限：上次建图耗时超过阈值分钟数的大仓，一批最多入队这么多，其余跳过留待下轮。0 = 不限制。 */
    @org.springframework.beans.factory.annotation.Value("${hisi.kg.queue.max-heavy-per-batch:0}")
    private int maxHeavyPerBatch = 0;
    /** 「大仓」判定：上次 KG 建图耗时超过这个分钟数。 */
    @org.springframework.beans.factory.annotation.Value("${hisi.kg.queue.heavy-duration-minutes:30}")
    private int heavyDurationMinutes = 30;
    /** 队列深度上限（2026-12-30 治理）：排队数达到上限后拒绝新入队，防止反复触发把队列堆到几小时。 */
    @org.springframework.beans.factory.annotation.Value("${hisi.kg.queue.max-size:200}")
    int maxQueueSize = 200;
    /** 2026-12-30 REL-7：generation_task 历史任务保留天数（<=0 关闭）；启动时清理更早的 COMPLETED/FAILED 行。 */
    @org.springframework.beans.factory.annotation.Value("${hisi.kg.task-retention-days:30}")
    int taskRetentionDays = 30;

    private final LinkedBlockingQueue<QueueItem> queue = new LinkedBlockingQueue<>();
    /** 2026-12-29 统一线程池管理：消费者线程由 Spring 托管池（AsyncConfig#kgQueueExecutor）承载。 */
    private final java.util.concurrent.Executor consumerExecutor;
    private volatile boolean running = true;
    /** 当前正在执行的项目（消费线程写入，读取线程读取） */
    private final AtomicReference<String> currentProcessing = new AtomicReference<>(null);
    /** 当前正在执行的任务 id（与 currentProcessing 同步置位/清空）：排队位置按任务 id 计算 */
    private final AtomicReference<Long> currentTaskId = new AtomicReference<>(null);

    public KgGenerationQueue(KnowledgeGraphBuilder knowledgeGraphBuilder,
                             IncrementalKnowledgeGraphBuilder incrementalBuilder,
                             GenerationTaskRepository taskRepository,
                             com.huawei.hisi.knowledgegraph.aggregation.AggregationPipeline aggregationPipeline,
                             CrossServiceLinkScheduler crossServiceLinkScheduler,
                             FrontendGraphService frontendGraphService,
                             FrontendBackendLinkScheduler frontendBackendLinkScheduler,
                             com.huawei.hisi.repository.GraphPathCatalog graphPathCatalog,
                             @org.springframework.beans.factory.annotation.Qualifier("kgQueueExecutor")
                             java.util.concurrent.Executor consumerExecutor) {
        this.knowledgeGraphBuilder = knowledgeGraphBuilder;
        this.incrementalBuilder = incrementalBuilder;
        this.taskRepository = taskRepository;
        this.aggregationPipeline = aggregationPipeline;
        this.crossServiceLinkScheduler = crossServiceLinkScheduler;
        this.frontendGraphService = frontendGraphService;
        this.frontendBackendLinkScheduler = frontendBackendLinkScheduler;
        this.graphPathCatalog = graphPathCatalog;
        this.consumerExecutor = consumerExecutor;
    }

    // ==================== 内部队列项 ====================

    record QueueItem(String projectPath, List<String> excludePaths, Long taskId,
                     boolean incremental, boolean generateVector, boolean generateArchitecture,
                     BuildMode buildMode, List<String> linkScope) {}

    // ==================== 生命周期 ====================

    @PostConstruct
    public void init() {
        recoverOrphanTasks();
        purgeOldTasks();
        // 2026-12-29 统一线程池管理：消费者不再自建线程，交给 Spring 托管池（kgQueueExecutor，core=1）
        // 2026-12-30 REL-2：外包一层守护——即使 Error（OOM/StackOverflow）逃出消费循环，也会重新拉起消费者，
        // 避免队列永久停在 PENDING 无人消费。
        consumerExecutor.execute(this::consumeLoopGuarded);
        log.info("[KG Queue] Consumer started on managed executor");
    }

    /** REL-7：清理超过保留期的已结束任务（COMPLETED/FAILED），防止 generation_task 只增不减。 */
    private void purgeOldTasks() {
        if (taskRetentionDays <= 0) {
            return;
        }
        try {
            long cutoff = System.currentTimeMillis() / 1000L - taskRetentionDays * 86400L;
            int deleted = taskRepository.deleteFinishedBefore(cutoff);
            if (deleted > 0) {
                log.info("[KG Queue] 保留期清理：删除 {} 天前的已结束任务 {} 条", taskRetentionDays, deleted);
            }
        } catch (Exception e) {
            log.warn("[KG Queue] 保留期清理失败（忽略，不影响启动）: {}", e.getMessage());
        }
    }

    /** 消费循环守护：循环异常退出（含 Error）时重新提交；正常退出（running=false）不再重启。 */
    private void consumeLoopGuarded() {
        try {
            consumeLoop();
        } catch (Throwable t) {
            log.error("[KG Queue] 消费循环异常退出（running={}），5 秒后重新拉起", running, t);
            if (running) {
                sleepQuietly(5000);
                if (running) {
                    try {
                        consumerExecutor.execute(this::consumeLoopGuarded);
                    } catch (Throwable again) {
                        log.error("[KG Queue] 消费循环重新拉起失败", again);
                    }
                }
            }
        }
    }

    /**
     * 启动恢复：队列是内存态，重启后遗留的 PENDING/RUNNING KG 任务无人认领（消费线程已丢）。
     * 不处理会导致前端永远轮询不到终态。标 FAILED 让用户可重新触发。
     * 不自动重跑：excludePaths/buildMode 等任务参数未持久化，无法安全重放。
     * VECTOR 孤儿任务不在这里处理：由 VectorGenerationService 启动时自己收（托盘按状态取，不收会一直挂着）。
     */
    private void recoverOrphanTasks() {
        try {
            List<GenerationTask> orphans = taskRepository.findRunningOrPending(KG_TASK_TYPE);
            for (GenerationTask orphan : orphans) {
                taskRepository.updateFailed(orphan.getId(), "应用重启，任务中断，请重新触发");
                log.warn("[KG Queue] 启动恢复：孤儿任务标 FAILED: id={}, projectPath={}, status={}",
                        orphan.getId(), orphan.getProjectPath(), orphan.getStatus());
            }
            if (!orphans.isEmpty()) {
                log.warn("[KG Queue] 启动恢复完成：共 {} 个孤儿任务", orphans.size());
            }
        } catch (Exception e) {
            log.error("[KG Queue] 启动恢复失败", e);
        }
    }

    @PreDestroy
    public void destroy() {
        running = false;
        // 2026-12-29 统一线程池管理：托管池走 shutdownNow 打断阻塞中的 take()；测试注入的裸 ExecutorService 同理
        if (consumerExecutor instanceof ThreadPoolTaskExecutor managed) {
            managed.getThreadPoolExecutor().shutdownNow();
        } else if (consumerExecutor instanceof java.util.concurrent.ExecutorService es) {
            es.shutdownNow();
        }
        log.info("[KG Queue] Consumer stopped");
    }

    // ==================== 入队 ====================

    /**
     * 单项目入队。
     *
     * @return 创建的 KG 任务（PENDING 状态）
     */
    public KnowledgeGraphTask enqueue(String rawProjectPath, List<String> excludePaths) {
        return enqueue(rawProjectPath, excludePaths, true, true);
    }

    /**
     * 单项目入队，可指定是否生成语义向量、是否运行架构现状聚合。
     */
    public KnowledgeGraphTask enqueue(String rawProjectPath, List<String> excludePaths,
                                      boolean generateVector, boolean generateArchitecture) {
        return enqueue(rawProjectPath, excludePaths, generateVector, generateArchitecture, BuildMode.REUSE);
    }

    /**
     * 单项目入队，可指定构建模式（REUSE / WIPE）。
     */
    public KnowledgeGraphTask enqueue(String rawProjectPath, List<String> excludePaths,
                                      boolean generateVector, boolean generateArchitecture,
                                      BuildMode buildMode) {
        return enqueueInternal(rawProjectPath, excludePaths, generateVector, generateArchitecture, buildMode, false, null);
    }

    /** 同 enqueue，但携带聚合项目范围（批量建图时传入，完成钩子用它做范围内重连）。 */
    private KnowledgeGraphTask enqueueInternal(String rawProjectPath, List<String> excludePaths,
                                               boolean generateVector, boolean generateArchitecture,
                                               BuildMode buildMode, boolean incremental, List<String> linkScope) {
        String projectPath = KnowledgeGraphCommonUtils.normalizePath(rawProjectPath);

        // 前置校验
        validateProjectPath(projectPath);

        // 2026-12-30 治理：buildMode=INCREMENTAL 必须走增量入口（此前 enqueue/enqueueBatch 把 incremental
        // 写死 false → 全量入口显式拒绝 INCREMENTAL → 任务全 FAILED：/tasks/generate?buildMode=incremental 也中招）
        boolean incrementalMode = incremental || buildMode == BuildMode.INCREMENTAL;

        // 队列深度上限：反复触发（手动 + 定时）不再无限堆积
        if (queue.size() >= maxQueueSize) {
            throw new IllegalStateException("KG 队列已满（" + maxQueueSize + " 个任务在排队），请稍后再试");
        }

        // 检查是否已在队列中或正在执行
        if (projectPath.equals(currentProcessing.get())) {
            throw new IllegalStateException("该项目正在生成中: " + projectPath);
        }
        if (isInQueue(projectPath)) {
            throw new IllegalStateException("该项目已在队列中等待: " + projectPath);
        }

        // 覆盖同项目已有的 PENDING/RUNNING 任务
        taskRepository.findLatestByProjectPathAndType(projectPath, KG_TASK_TYPE).ifPresent(existing -> {
            String status = existing.getStatus();
            if ("PENDING".equals(status) || "RUNNING".equals(status)) {
                log.warn("[KG Queue] Overriding stale task: id={}, status={}", existing.getId(), status);
                taskRepository.updateFailed(existing.getId(), "被新任务覆盖");
            }
        });

        // 创建 PENDING 任务
        GenerationTask genTask = GenerationTask.builder()
                .taskType(KG_TASK_TYPE)
                .projectPath(projectPath)
                .status("PENDING")
                .build();
        genTask = taskRepository.insert(genTask);

        queue.offer(new QueueItem(projectPath, excludePaths, genTask.getId(), incrementalMode, generateVector, generateArchitecture, buildMode, linkScope));
        log.info("[KG Queue] Enqueued: projectPath={}, taskId={}, queueSize={}, incremental={}",
                projectPath, genTask.getId(), queue.size(), incrementalMode);

        KnowledgeGraphTask task = toKnowledgeGraphTask(genTask);
        task.setQueuePosition(positionAfterEnqueue(genTask.getId()));
        return task;
    }

    /**
     * 增量刷新入队。与全量构建共享同一队列，严格串行。
     *
     * @return 创建的 KG 任务（PENDING 状态）
     */
    public KnowledgeGraphTask enqueueIncremental(String rawProjectPath) {
        return enqueueIncremental(rawProjectPath, true, true);
    }

    /**
     * 增量刷新入队 + 可选后处理（2026-12-30：统一触发入口——/incremental、kg_schedule 调度、仓库刷新调度器
     * 全部经此入队，不再有绕过队列的同步直调路径）。
     *
     * @param generateVector      是否在结构增量后刷新语义&向量
     * @param generateArchitecture 是否做架构现状聚合（由队列在向量完成后串行执行）
     */
    public KnowledgeGraphTask enqueueIncremental(String rawProjectPath, boolean generateVector,
                                                 boolean generateArchitecture) {
        return enqueueInternal(rawProjectPath, null, generateVector, generateArchitecture,
                BuildMode.INCREMENTAL, true, null);
    }

    /**
     * 排队位置（与合入分析队列同口径）：1 = 正在执行；N ≥ 2 = 等待队列里前面还有 N-1 个；
     * null = 不在队列（已结束或从未入队）。任务状态接口每次查询实时计算，位置随前端轮询自然前进。
     */
    public Integer positionOf(Long taskId) {
        if (taskId == null) {
            return null;
        }
        Long inFlight = currentTaskId.get();
        if (taskId.equals(inFlight)) {
            return 1;
        }
        int index = 0;
        for (QueueItem item : queue) {
            index++;
            if (taskId.equals(item.taskId())) {
                return index + (inFlight != null ? 1 : 0);
            }
        }
        return null;
    }

    /** 刚入队的任务位置：此刻已不在等待队列 = 已被消费线程取走（即将执行），前面不可能有别人。 */
    private int positionAfterEnqueue(Long taskId) {
        Integer position = positionOf(taskId);
        return position != null ? position : 1;
    }

    /**
     * 批量入队。每个项目独立校验，失败的项目跳过（不阻塞其他项目）。
     *
     * @return 成功入队的任务列表
     */
    public List<KnowledgeGraphTask> enqueueBatch(List<String> rawProjectPaths) {
        return enqueueBatch(rawProjectPaths, null);
    }

    public List<KnowledgeGraphTask> enqueueBatch(List<String> rawProjectPaths, List<String> excludePaths) {
        return enqueueBatch(rawProjectPaths, excludePaths, BuildMode.REUSE);
    }

    public List<KnowledgeGraphTask> enqueueBatch(List<String> rawProjectPaths, List<String> excludePaths,
                                                 BuildMode buildMode) {
        return enqueueBatch(rawProjectPaths, excludePaths, true, true, buildMode);
    }

    /**
     * 批量入队，可指定是否生成语义向量、是否运行架构现状聚合。
     * 批次的全部项目作为「聚合项目范围」（linkScope）写进每个队列项：
     * 每个项目建图完成后，跨服务/前后端重连都只在该范围内匹配（范围外目标落 UNRESOLVED）。
     */
    public List<KnowledgeGraphTask> enqueueBatch(List<String> rawProjectPaths, List<String> excludePaths,
                                                 boolean generateVector, boolean generateArchitecture,
                                                 BuildMode buildMode) {
        List<KnowledgeGraphTask> tasks = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> linkScope = rawProjectPaths.stream()
                .map(KnowledgeGraphCommonUtils::normalizePath)
                .distinct()
                .toList();

        // P2-5 减压：小仓先（按上次建图耗时升序）、单批大仓上限——欠账期一晚上拉满大仓会把堆打爆
        List<String> orderedPaths = orderForBatch(rawProjectPaths, skipped);

        for (String rawPath : orderedPaths) {
            try {
                tasks.add(enqueueInternal(rawPath, excludePaths, generateVector, generateArchitecture, buildMode, false, linkScope));
            } catch (Exception e) {
                log.warn("[KG Queue] Skip enqueue: projectPath={}, reason={}", rawPath, e.getMessage());
                skipped.add(rawPath + ": " + e.getMessage());
            }
        }

        if (!skipped.isEmpty()) {
            log.warn("[KG Queue] Batch enqueue skipped: {}", skipped);
        }
        return tasks;
    }

    /**
     * 批量入队前的排序与上限：
     * <ol>
     *   <li>上次 KG 建图耗时未知的排最前（小仓首次建图一般也快），已知的按耗时升序——小仓先消化；</li>
     *   <li>上次耗时超过 {@code heavy-duration-minutes} 的算大仓，一批最多入队 {@code max-heavy-per-batch} 个
     *       （0 = 不限制），超出的跳过并记日志——欠账期把它们留给下一轮，避免一晚上连续重建大仓。</li>
     * </ol>
     */
    private List<String> orderForBatch(List<String> rawProjectPaths, List<String> skipped) {
        if (rawProjectPaths.size() <= 1 && maxHeavyPerBatch <= 0) {
            return new ArrayList<>(rawProjectPaths);
        }
        Map<String, Long> durationByPath = new HashMap<>();
        try {
            List<GenerationTask> latest = taskRepository.findLatestByProjectPaths(rawProjectPaths, KG_TASK_TYPE);
            for (GenerationTask t : latest) {
                Long duration = t.getFinishedAt() != null && t.getStartedAt() != null
                        ? Math.max(0, t.getFinishedAt() - t.getStartedAt())
                        : null;
                durationByPath.put(t.getProjectPath(), duration);
            }
        } catch (Exception e) {
            log.warn("[KG Queue] 上次建图耗时查询失败（按原顺序入队）: {}", e.getMessage());
        }

        List<String> normalized = rawProjectPaths.stream()
                .map(KnowledgeGraphCommonUtils::normalizePath)
                .distinct()
                .toList();

        List<String> ordered = new ArrayList<>(normalized);
        if (sortSmallFirst) {
            ordered.sort(Comparator.comparingLong(p -> durationByPath.getOrDefault(p, Long.MIN_VALUE)));
        }

        if (maxHeavyPerBatch > 0) {
            long heavySeconds = Math.max(1, heavyDurationMinutes) * 60L;
            int heavyAdmitted = 0;
            List<String> admitted = new ArrayList<>();
            for (String path : ordered) {
                Long duration = durationByPath.get(path);
                boolean heavy = duration != null && duration >= heavySeconds;
                if (heavy && heavyAdmitted >= maxHeavyPerBatch) {
                    skipped.add(path + ": 大仓超过单批上限（上次建图 " + (duration / 60) + " 分钟），留待下一轮");
                    continue;
                }
                if (heavy) {
                    heavyAdmitted++;
                }
                admitted.add(path);
            }
            return admitted;
        }
        return ordered;
    }

    // ==================== 状态查询 ====================

    /**
     * 获取队列状态：当前执行中项目 + 排队中项目列表 + 队列长度。
     */
    public Map<String, Object> getQueueStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("currentProject", currentProcessing.get());
        status.put("queueSize", queue.size());

        List<Map<String, String>> waitingList = new ArrayList<>();
        for (QueueItem item : queue) {
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("projectPath", item.projectPath());
            entry.put("taskId", String.valueOf(item.taskId()));
            waitingList.add(entry);
        }
        status.put("queue", waitingList);
        return status;
    }

    public int getQueueSize() {
        return queue.size();
    }

    public Optional<String> getCurrentProcessing() {
        return Optional.ofNullable(currentProcessing.get());
    }

    // ==================== 消费循环 ====================

    private void consumeLoop() {
        while (running) {
            try {
                QueueItem item = queue.take();
                currentProcessing.set(item.projectPath());
                currentTaskId.set(item.taskId());
                log.info("[KG Queue] Start processing: projectPath={}, queueRemaining={}",
                        item.projectPath(), queue.size());

                try {
                    processItem(item);
                } catch (Throwable t) {
                    // REL-2：之前只 catch Exception——OOM/StackOverflow 等 Error 逃出后消费循环线程消失，
                    // 队列永久停摆且无告警。这里兜住所有 Throwable：标 FAILED（截断消息）后继续消费下一个。
                    log.error("[KG Queue] Failed: projectPath={}, error={}",
                            item.projectPath(), t.getMessage(), t);
                    try {
                        taskRepository.updateFailed(item.taskId(), truncateForTaskError(t));
                    } catch (Throwable ignored) {
                        log.error("[KG Queue] 标记任务失败时再次异常（继续消费）: taskId={}", item.taskId(), ignored);
                    }
                } finally {
                    // 图谱可能已变（成败都算）：路径翻译层的已收录路径目录下次访问重新加载
                    graphPathCatalog.evictAll();
                }

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.info("[KG Queue] Consumer interrupted, exiting");
                break;
            } finally {
                currentProcessing.set(null);
                currentTaskId.set(null);
            }
            // P2-5 减压（2026-12-23 远端 OOM 事故）：批量消化时仓间喘息——只有队列里还有下一个才睡，
            // 单仓刷新不受影响。给 Full GC 留时间，避免连续大仓把堆打爆后连 Poller 一起带走。
            if (interItemSleepSeconds > 0 && !queue.isEmpty()) {
                log.info("[KG Queue] 批量消化仓间休息 {}s（剩余 {} 个）", interItemSleepSeconds, queue.size());
                sleepQuietly(TimeUnit.SECONDS.toMillis(interItemSleepSeconds));
            }
        }
    }

    /**
     * 处理单个项目：前端项目（有 package.json 且不是 Java 项目）走前端图构建；
     * 其余按 incremental 标记分发到全量或增量构建。
     */
    private void processItem(QueueItem item) {
        long startTime = System.currentTimeMillis();
        taskRepository.updateStarted(item.taskId());

        if (isFrontendProject(item.projectPath())) {
            processFrontendItem(item, startTime);
            return;
        }

        // 记录构建前的最新 VECTOR 任务 id：waitForVectorCompletion 只认 id 更大的新任务，
        // 避免把上一轮的陈旧 COMPLETED 任务误当成本次结果（新任务在 @Async 线程插入，可能延迟）
        long maxVectorTaskIdBefore = 0L;
        IncrementalKnowledgeGraphBuilder.RefreshResult refreshResult = null;
        // 主体建完时的计数：任务保持 RUNNING，等后续阶段都跑完再拿它标完成
        int builtProgress = 0;
        int builtTotal = 0;

        if (item.incremental()) {
            // 增量刷新（内部会异步触发向量生成；聚合移到 waitForVectorCompletion 之后统一执行）
            maxVectorTaskIdBefore = taskRepository
                    .findLatestByProjectPathAndType(item.projectPath(), VECTOR_TASK_TYPE)
                    .map(GenerationTask::getId)
                    .orElse(0L);
            // 2026-12-30：增量分支不再在 incrementalRefresh 内跑 FULL 聚合（那是「向量完成后由队列统一执行」的
            // 增量聚合的重复：FULL 全图重归域 + 向量未完成就聚合，顺序也不对）。只传 generateVector，
            // 聚合由本方法下面的 INCREMENTAL 聚合段在 waitForVectorCompletion 之后串行执行。
            refreshResult = incrementalBuilder.incrementalRefresh(item.projectPath(),
                    item.generateVector(), false);
            if (refreshResult.success()) {
                // R6（2026-12-29 远端事故）：区分「无变更文件」与「有变更但实际零差异」——
                // 后者真实跑过一遍 rebuild，调度器不能拿「秒级 no changes」蒙混
                String diffNote = refreshResult.noChanges()
                        ? "（无变更文件）"
                        : refreshResult.actualZeroDiff() ? "（变更 " + refreshResult.changedFiles()
                                + " 个文件但重建/删除节点为 0——实际零差异）" : "";
                log.info("[KG Queue] Incremental refresh done: projectPath={}, changedFiles={}, rebuiltNodes={}, deletedNodes={}{}",
                        item.projectPath(), refreshResult.changedFiles(), refreshResult.rebuiltNodes(),
                        refreshResult.deletedNodes(), diffNote);
                taskRepository.updateBuilt(item.taskId(), builtProgress, builtTotal, 0, STEP_RELINK);
            } else {
                taskRepository.updateFailed(item.taskId(), "Incremental refresh returned failure");
                return;
            }
        } else {
            // 全量构建（内部自动触发异步向量生成；架构现状聚合在 waitForVectorCompletion 之后串行执行）
            maxVectorTaskIdBefore = taskRepository
                    .findLatestByProjectPathAndType(item.projectPath(), VECTOR_TASK_TYPE)
                    .map(GenerationTask::getId)
                    .orElse(0L);
            Map<String, Object> buildResult = knowledgeGraphBuilder.buildKnowledgeGraph(
                    item.projectPath(), item.excludePaths(), item.generateVector(), item.buildMode());
            // B9：传真实方法数，修复 totalCount=0 恒 COMPLETED 且前端 methodNodeCount 恒 0
            builtTotal = buildResult != null && buildResult.get("methodNodeCount") != null
                    ? ((Number) buildResult.get("methodNodeCount")).intValue() : 0;
            builtProgress = 100;
            taskRepository.updateBuilt(item.taskId(), builtProgress, builtTotal, builtTotal, STEP_RELINK);
        }

        long kgTime = System.currentTimeMillis() - startTime;
        log.info("[KG Queue] {} completed: projectPath={}, costMs={}",
                item.incremental() ? "Incremental" : "KG", item.projectPath(), kgTime);

        // 跨服务弱依赖边：这个项目的出站调用/入口变了，立刻重算它发出去的跨服务边（不等 0 点）
        // 批量建图时带聚合项目范围：调用方与提供方都限定在批次范围内
        try {
            crossServiceLinkScheduler.relinkFor(item.projectPath(), item.linkScope());
        } catch (Exception e) {
            log.warn("[KG Queue] 跨服务局部重连异常（不阻断，0 点任务会补）: {}", e.getMessage());
        }
        // 前端 → 后端跨层边：后端入口变了，全部前端的边都要重算（不等 0 点）；带范围时两端都限在范围内
        try {
            frontendBackendLinkScheduler.relinkFor(item.projectPath(), item.linkScope());
        } catch (Exception e) {
            log.warn("[KG Queue] 前后端跨层重连异常（不阻断，0 点任务会补）: {}", e.getMessage());
        }

        // 等待向量生成完成（仅当需要生成向量时才等待，否则直接跳过，避免白等 ~29s）。
        // 增量刷新无变更（noop）时不触发向量任务，等待只会空耗 30s 的出现探测，一并跳过
        boolean incrementalHasChanges = item.incremental()
                && (refreshResult != null && !refreshResult.rebuiltNodeIds().isEmpty());
        if (item.generateVector() && (!item.incremental() || incrementalHasChanges)) {
            taskRepository.updateCurrentStep(item.taskId(), STEP_VECTOR);
            waitForVectorCompletion(item.projectPath(), maxVectorTaskIdBefore);
        }
        // 架构现状聚合：在向量生成（方法描述）完成之后串行执行，保证类描述能用方法描述聚合。
        // 增量构建走 INCREMENTAL（rebuiltNodeIds/changedFiles 由增量构建器返回），全量走 FULL
        if (item.generateArchitecture()) {
            if (item.incremental()) {
                if (!incrementalHasChanges) {
                    log.info("[KG Queue] 增量无变更，跳过架构现状增量聚合: projectPath={}", item.projectPath());
                } else {
                    log.info("[KG Queue] 向量生成完成，开始架构现状增量聚合: projectPath={}", item.projectPath());
                    taskRepository.updateCurrentStep(item.taskId(), STEP_AGGREGATE);
                    try {
                        aggregationPipeline.run(item.projectPath(), "INCREMENTAL",
                                new java.util.HashSet<>(refreshResult.rebuiltNodeIds()),
                                refreshResult.changedFilePaths());
                        log.info("[KG Queue] 架构现状增量聚合完成: projectPath={}", item.projectPath());
                    } catch (Exception e) {
                        log.warn("[KG Queue] 架构现状增量聚合异常（不阻断）: projectPath={}, error={}",
                            item.projectPath(), e.getMessage());
                    }
                }
            } else {
                log.info("[KG Queue] 向量生成完成，开始架构现状聚合: projectPath={}", item.projectPath());
                taskRepository.updateCurrentStep(item.taskId(), STEP_AGGREGATE);
                try {
                    aggregationPipeline.run(item.projectPath(), "FULL", null, null);
                    log.info("[KG Queue] 架构现状聚合完成: projectPath={}", item.projectPath());
                } catch (Exception e) {
                    log.warn("[KG Queue] 架构现状聚合异常（不阻断）: projectPath={}, error={}",
                            item.projectPath(), e.getMessage());
                }
            }
        }

        // 图谱主体、向量、架构现状都落定了才算完成：此前一直 RUNNING，看到 COMPLETED 的诊断读到的才是完整现状
        taskRepository.updateCompleted(item.taskId(), builtProgress, builtTotal, builtTotal, 0);

        long totalTime = System.currentTimeMillis() - startTime;
        log.info("[KG Queue] Full pipeline completed: projectPath={}, totalCostMs={}",
                item.projectPath(), totalTime);
    }

    /** 前端项目：实体化前端图（向量化异步）→ 跨层局部重连。 */
    private void processFrontendItem(QueueItem item, long startTime) {
        Map<String, Object> result = frontendGraphService.build(item.projectPath(), item.generateVector());
        int apiClients = result.get("apiClients") instanceof Number n ? n.intValue() : 0;
        taskRepository.updateCompleted(item.taskId(), 100, apiClients, apiClients, 0);
        log.info("[KG Queue] Frontend completed: projectPath={}, costMs={}",
                item.projectPath(), System.currentTimeMillis() - startTime);

        try {
            frontendBackendLinkScheduler.relinkFor(item.projectPath(), item.linkScope());
        } catch (Exception e) {
            log.warn("[KG Queue] 前端跨层重连异常（不阻断，0 点任务会补）: {}", e.getMessage());
        }
        log.info("[KG Queue] Full pipeline completed: projectPath={}, totalCostMs={}",
                item.projectPath(), System.currentTimeMillis() - startTime);
    }

    /** 有 package.json 且不是 Java 项目 → 前端项目。 */
    private boolean isFrontendProject(String projectPath) {
        File dir = V8Identity.file(projectPath);
        boolean hasPackageJson = new File(dir, "package.json").isFile();
        boolean isJava = new File(dir, "src/main/java").isDirectory()
                || new File(dir, "pom.xml").isFile() || new File(dir, "build.gradle").isFile();
        return hasPackageJson && !isJava;
    }

    /**
     * 轮询等待向量任务完成（COMPLETED 或 FAILED）。
     *
     * <p>只认 {@code id > maxVectorTaskIdBefore} 的任务为本次构建触发的任务：新 VECTOR 任务在
     * @Async 线程内插入（有延迟），若按"最新一条"判断，上一轮的陈旧 COMPLETED 任务会被误当成
     * 结果立即返回，导致聚合在方法描述生成前就执行。
     */
    private void waitForVectorCompletion(String projectPath, long maxVectorTaskIdBefore) {
        log.info("[KG Queue] Waiting for vector generation: projectPath={}, maxVectorTaskIdBefore={}",
                projectPath, maxVectorTaskIdBefore);
        long waitStart = System.currentTimeMillis();

        // 等待本次向量任务出现（KG 完成后异步触发，可能有延迟；kg.vector.skip=true 或无方法节点时不会出现）
        int maxAppearAttempts = 30;
        for (int i = 0; i < maxAppearAttempts; i++) {
            if (findCurrentVectorTask(projectPath, maxVectorTaskIdBefore).isPresent()) {
                break;
            }
            sleepQuietly(1000);
        }

        // 轮询等待完成
        while (true) {
            Optional<GenerationTask> vectorTask = findCurrentVectorTask(projectPath, maxVectorTaskIdBefore);

            if (vectorTask.isEmpty()) {
                // 没有向量任务——可能项目没有方法节点，直接返回
                log.info("[KG Queue] No new vector task found, skipping wait: projectPath={}", projectPath);
                return;
            }

            String status = vectorTask.get().getStatus();
            if ("COMPLETED".equals(status)) {
                long waitMs = System.currentTimeMillis() - waitStart;
                log.info("[KG Queue] Vector generation completed: projectPath={}, waitMs={}",
                        projectPath, waitMs);
                return;
            }
            if ("FAILED".equals(status)) {
                log.warn("[KG Queue] Vector generation failed: projectPath={}, error={}",
                        projectPath, vectorTask.get().getErrorMessage());
                return;
            }

            // 超时检查
            long elapsed = (System.currentTimeMillis() - waitStart) / 1000;
            if (elapsed > VECTOR_MAX_WAIT_SECONDS) {
                log.warn("[KG Queue] Vector generation timeout ({}s): projectPath={}",
                        VECTOR_MAX_WAIT_SECONDS, projectPath);
                return;
            }

            sleepQuietly(VECTOR_POLL_INTERVAL_MS);
        }
    }

    // ==================== 辅助方法 ====================

    /** 查询本次构建触发的 VECTOR 任务（id 大于基线的最新一条）。 */
    private Optional<GenerationTask> findCurrentVectorTask(String projectPath, long maxVectorTaskIdBefore) {
        return taskRepository.findLatestByProjectPathAndType(projectPath, VECTOR_TASK_TYPE)
                .filter(task -> task.getId() != null && task.getId() > maxVectorTaskIdBefore);
    }

    private boolean isInQueue(String projectPath) {
        for (QueueItem item : queue) {
            if (item.projectPath().equals(projectPath)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 取消还在队列里等待的任务：从队列移除并把 generation_task 标 FAILED（可重新触发）。
     * 正在构建中的不取消（见控制器说明）。返回是否真的取消了。
     */
    public boolean cancelQueued(String rawProjectPath) {
        String projectPath = KnowledgeGraphCommonUtils.normalizePath(rawProjectPath);
        QueueItem found = null;
        for (QueueItem item : queue) {
            if (item.projectPath().equals(projectPath)) {
                found = item;
                break;
            }
        }
        if (found == null || !queue.remove(found)) {
            return false;
        }
        taskRepository.updateFailed(found.taskId(), "用户取消排队");
        log.info("[KG Queue] Cancelled queued task: projectPath={}, taskId={}", projectPath, found.taskId());
        return true;
    }

    private void validateProjectPath(String projectPath) {
        File dir = V8Identity.file(projectPath);
        if (!dir.exists() || !dir.isDirectory()) {
            throw new IllegalArgumentException("项目路径不存在: " + projectPath);
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 任务失败消息截断到 500 字：Error 的 message 可能为 null/超长，避免写库异常或把日志写爆。 */
    static String truncateForTaskError(Throwable t) {
        String msg = t == null ? null : t.getMessage();
        if (msg == null || msg.isBlank()) {
            msg = t == null ? "未知错误" : t.getClass().getSimpleName();
        }
        return msg.length() > 500 ? msg.substring(0, 500) : msg;
    }

    private KnowledgeGraphTask toKnowledgeGraphTask(GenerationTask gt) {
        KnowledgeGraphTask task = new KnowledgeGraphTask();
        task.setId(gt.getId());
        task.setProjectPath(gt.getProjectPath());
        task.setProjectName(gt.getProjectPath() != null ? new File(gt.getProjectPath()).getName() : null);
        task.setStatus(gt.getStatus());
        task.setErrorMessage(gt.getErrorMessage());
        task.setCurrentStep(gt.getCurrentStep());
        task.setMethodNodeCount(gt.getTotalCount());
        task.setRecordsProcessed(gt.getProgress());
        if (gt.getStartedAt() != null) {
            task.setStartTime(LocalDateTime.ofInstant(
                    Instant.ofEpochSecond(gt.getStartedAt()), ZoneId.systemDefault()));
        }
        if (gt.getFinishedAt() != null) {
            task.setEndTime(LocalDateTime.ofInstant(
                    Instant.ofEpochSecond(gt.getFinishedAt()), ZoneId.systemDefault()));
        }
        if (gt.getStartedAt() != null && gt.getFinishedAt() != null) {
            task.setCostTimeMs((gt.getFinishedAt() - gt.getStartedAt()) * 1000);
        }
        if (gt.getCreatedAt() != null) {
            task.setCreatedAt(LocalDateTime.ofInstant(
                    Instant.ofEpochSecond(gt.getCreatedAt()), ZoneId.systemDefault()));
        }
        return task;
    }
}
