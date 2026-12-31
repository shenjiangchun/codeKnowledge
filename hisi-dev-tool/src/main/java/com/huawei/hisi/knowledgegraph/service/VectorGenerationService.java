package com.huawei.hisi.knowledgegraph.service;

import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.knowledgegraph.model.VectorGenerationTask;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import com.huawei.hisi.neo4j.model.EntryPointNode;
import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.neo4j.model.SqlNode;
import com.huawei.hisi.neo4j.repository.Neo4jEntryPointNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jSqlNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jClassNodeRepository;
import com.huawei.hisi.neo4j.service.EmbeddingService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 向量生成协调服务
 *
 * <p>使用固定线程池并发处理方法/SQL 节点的向量生成。
 * <b>限流由下游令牌桶承担</b>：{@code UnifiedEmbeddingService} / {@code UnifiedTextService}
 * 内部每次调用先 {@code rateLimiter.acquire()} 拿令牌，拿不到就阻塞等待。
 *
 * <p>线程数 = min(embedding.burst, text-model.burst)（默认 6），确保令牌桶被充分利用。
 * 线程拿到令牌才发请求，令牌桶控制实际 QPS，线程池只提供并发度。
 *
 * <p>为防止大量方法一次性塞入线程池队列导致 OOM，采用分批提交策略：
 * 每批提交 batchSize 个任务，等全部完成后再提交下一批。
 */
@Service
@Slf4j
@DependsOn("SQLiteSchemaInitializer")
public class VectorGenerationService {

    private static final String TASK_TYPE = "VECTOR";
    /** 上一个进程里没跑完的任务在启动时改成失败时写的原因。 */
    static final String INTERRUPTED_MESSAGE = "应用重启，任务中断；已生成的描述和向量都留在图里，重新发起会从断点续传";
    private static final int MAX_METHOD_BODY_LENGTH = 2000;
    private static final String LOG_DIR = "logs/local-model";
    private static final String LOG_FILE = "vector-generation.log";

    private final Neo4jMethodNodeRepository neo4jMethodNodeRepository;
    private final Neo4jSqlNodeRepository neo4jSqlNodeRepository;
    private final Neo4jEntryPointNodeRepository neo4jEntryPointNodeRepository;
    private final GenerationTaskRepository taskRepository;
    private final LLMDescriptionService llmDescriptionService;
    private final EmbeddingService embeddingService;
    private final EntryPointDescriptionService entryPointDescriptionService;
    private final ClassDescriptionService classDescriptionService;
    private final Neo4jClassNodeRepository classNodeRepository;

    /**
     * 工作线程数。默认 6 = min(embedding.burst=10, text-model.burst=6)，
     * 令牌桶控制实际 QPS，线程只需多到能消费完令牌即可。
     */
    @Value("${vector.generation.concurrency:6}")
    private int concurrency;

    /**
     * 每批提交的任务数。默认与线程数相同，避免一次性把大量任务塞入队列。
     * 一批完成后再提交下一批，内存中最多持有 batchSize 个并发任务。
     */
    @Value("${vector.generation.batch-size:0}")
    private int batchSizeConfig;

    @Value("${embedding.batch-size:20}")
    private int embeddingBatchSize;

    @Value("${vector.generation.progress-update-interval:10}")
    private int progressUpdateInterval;

    /** 分页扫描页大小（2026-12-30 内存治理：方法节点分页加载，不再整仓装进内存）。 */
    @Value("${vector.generation.scan-page-size:200}")
    private int scanPageSize = 200;

    /** 2026-12-29 统一线程池管理：Spring 托管的批量池（AsyncConfig#vectorGenExecutor），容器统一关闭。 */
    private final org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor executorService;

    @Lazy
    @Autowired
    private VectorGenerationService self;

    @Autowired
    public VectorGenerationService(Neo4jMethodNodeRepository neo4jMethodNodeRepository,
                                    Neo4jSqlNodeRepository neo4jSqlNodeRepository,
                                    Neo4jEntryPointNodeRepository neo4jEntryPointNodeRepository,
                                    GenerationTaskRepository taskRepository,
                                    LLMDescriptionService llmDescriptionService,
                                    EmbeddingService embeddingService,
                                    EntryPointDescriptionService entryPointDescriptionService,
                                    ClassDescriptionService classDescriptionService,
                                    Neo4jClassNodeRepository classNodeRepository,
                                    @org.springframework.beans.factory.annotation.Qualifier("vectorGenExecutor")
                                    org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor executorService) {
        this.executorService = executorService;
        this.neo4jMethodNodeRepository = neo4jMethodNodeRepository;
        this.neo4jSqlNodeRepository = neo4jSqlNodeRepository;
        this.neo4jEntryPointNodeRepository = neo4jEntryPointNodeRepository;
        this.taskRepository = taskRepository;
        this.llmDescriptionService = llmDescriptionService;
        this.embeddingService = embeddingService;
        this.entryPointDescriptionService = entryPointDescriptionService;
        this.classDescriptionService = classDescriptionService;
        this.classNodeRepository = classNodeRepository;
    }

    @PostConstruct
    public void init() {
        // 2026-12-29 统一线程池管理：线程池由 Spring 托管（vectorGenExecutor），这里不再自建；
        // 并发度/批控语义不变（池大小 = vector.generation.concurrency）。
        fileLog("========== VectorGenerationService 初始化完成: concurrency={}, batchSize={}, 限流=令牌桶（托管线程池） ==========",
                concurrency, getBatchSize());
        recoverInterruptedTasks();
    }

    /**
     * 启动恢复：向量任务由本进程的线程池在跑，重启后遗留的 RUNNING 任务已经没有人跑了。
     * 状态页只看每个项目最新的一条，新任务一发起就顶掉；但顶栏「运行中」托盘是按状态取的，
     * 不处理就会一直挂着上一个进程里没跑完的那条（2026-12-20 真机：托盘里挂着两天前启动的
     * 「向量生成·运行中」，进度停在 900，中间后端重启过多次）。标 FAILED 并写明已完成的部分还在。
     * 不自动重跑：和图谱队列一样，任务参数没有持久化；重新发起本身会从断点续传。
     */
    private void recoverInterruptedTasks() {
        try {
            List<GenerationTask> orphans = taskRepository.findRunningOrPending(TASK_TYPE);
            for (GenerationTask orphan : orphans) {
                taskRepository.updateFailed(orphan.getId(), INTERRUPTED_MESSAGE);
                fileLog("[向量生成] 启动恢复：上一个进程里未完成的任务标 FAILED: id={}, projectPath={}",
                        orphan.getId(), orphan.getProjectPath());
            }
        } catch (Exception e) {
            log.error("[向量生成] 启动恢复失败", e);
        }
    }

    private int getBatchSize() {
        // batchSizeConfig (vector.generation.batch-size) overrides if non-zero
        if (batchSizeConfig > 0) return batchSizeConfig;
        return embeddingBatchSize;
    }

    @PreDestroy
    public void destroy() {
        // 2026-12-29 统一线程池管理：池由 Spring 托管（vectorGenExecutor），容器统一关闭，这里不再动它。
        // 保留方法只为兼容旧调用方（如需等待在途任务，可在容器关闭钩子里处理）。
    }

    private void fileLog(String message) {
        try {
            Path logDir = Paths.get(LOG_DIR);
            if (!Files.exists(logDir)) {
                Files.createDirectories(logDir);
            }
            Path logFile = logDir.resolve(LOG_FILE);
            String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS"));
            String logLine = "[" + timestamp + "] " + message + "\n";
            Files.write(logFile, logLine.getBytes(), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception e) {
            // ignore
        }
        log.info(message);
    }

    private void fileLog(String format, Object... args) {
        String message = formatLogMessage(format, args);
        fileLog(message);
    }

    /**
     * 将 slf4j 风格 {@code {}} 占位符替换为参数值（与 slf4j 一致）。
     *
     * <p>历史 bug：这里曾用 {@link String#format}，但调用方传的是 {@code {}} 而非 {@code %s}，
     * 导致 {@code {}} 被当字面量、参数被静默丢弃（日志出现 "id={}, total={}"）。
     * 因此统一为 {@code {}} 替换；多余的参数按 slf4j 语义追加在末尾。
     */
    static String formatLogMessage(String format, Object... args) {
        if (format == null) {
            return "null";
        }
        if (args == null || args.length == 0) {
            return format;
        }
        StringBuilder sb = new StringBuilder();
        int argIdx = 0;
        int i = 0;
        while (i < format.length()) {
            if (format.charAt(i) == '{' && i + 1 < format.length() && format.charAt(i + 1) == '}') {
                if (argIdx < args.length) {
                    sb.append(args[argIdx++]);
                } else {
                    sb.append("{}");
                }
                i += 2;
            } else {
                sb.append(format.charAt(i));
                i++;
            }
        }
        // 多余参数按 slf4j 语义追加
        while (argIdx < args.length) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(args[argIdx++]);
        }
        return sb.toString();
    }

    /**
     * 启动向量生成（异步）
     *
     * <p>提交所有方法到线程池并发处理。限流由下游令牌桶承担：
     * 每个线程在调用 generateEmbedding()/generateText() 时内部先 acquire 令牌，
     * 拿不到就阻塞，不会出现争抢超限。
     */
    @Async("analysisTaskExecutor")
    public void startVectorGeneration(String projectPath) {
        // 图谱验证模式：跳过 LLM 描述生成和向量生成，节省 token
        if ("true".equalsIgnoreCase(System.getProperty("kg.vector.skip"))) {
            log.info("[向量生成] 跳过（kg.vector.skip=true）: projectPath={}", projectPath);
            return;
        }
        fileLog("========== [向量生成-双向量] 异步任务开始执行 ========== projectPath=" + projectPath);
        long startTime = System.currentTimeMillis();

        GenerationTask task = GenerationTask.builder()
            .taskType(TASK_TYPE)
            .projectPath(projectPath)
            .status("RUNNING")
            .startedAt(Instant.now().getEpochSecond())
            .successCount(0)
            .failCount(0)
            .build();
        task = taskRepository.insert(task);
        // 2026-12-31 内网缺陷 D4：本任务自己的 id 捕获到局部变量，后续进度/完成只更新这一行。
        // 以前用 findLatestByProjectPathAndType 拿「最新任务」：同项目两个任务并行时，两边都把计数写进后创建的那一行
        //（success_count 累加到 2×total、先创建的任务永远 0 进度），任务结束判定被污染。
        final Long myTaskId = task.getId();
        fileLog("[向量生成] 任务已创建, taskId=" + myTaskId);

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failCount = new AtomicInteger(0);
        // 2026-12-31 内网缺陷 D8：按时间节流上报进度（批次大小动态变化，% N 取模几乎命不中）；
        // 必须是方法局部变量——本方法被 @Async 并发调用，字段会串任务。
        final long progressReportIntervalMs = 3000L;
        long lastProgressReportMs = 0L;

        try {
            // 1. 统计待处理方法数（2026-12-30 内存治理：不再把全仓方法（含 methodBody）一次装进内存——
            //    改为分页扫描，待处理数用 COUNT 查询得到；此前 findByProjectPathWithoutRelationships 一次性
            //    返回全仓方法，大仓这一下就是几百 MB 常驻）
            fileLog("[向量生成] 统计待处理方法数（分页扫描）...");
            long queryStartTime = System.currentTimeMillis();
            long pendingCount = neo4jMethodNodeRepository.countPendingVectors(projectPath);
            fileLog("[向量生成] 统计完成, 耗时: " + (System.currentTimeMillis() - queryStartTime)
                    + "ms, 待处理（缺描述或缺向量）数量: " + pendingCount);

            int totalMethods = (int) pendingCount;
            task.setTotalCount(totalMethods);
            task.setProgress(0);
            fileLog("[向量生成] Saving initial task state - id={}, totalCount={}", task.getId(), totalMethods);
            taskRepository.save(task);
            fileLog("[向量生成] Initial task state saved");

            int pageSize = Math.max(1, scanPageSize);

            // 2. 描述阶段（分页扫描：每页过滤「缺描述」的，按 batchSize 分批描述落库）
            fileLog("[向量生成] 描述阶段：分页扫描待描述方法（pageSize={}）...", pageSize);
            int descProcessed = 0;
            {
                String glossary = llmDescriptionService.buildGlossarySegmentFor(projectPath);
                int batchSz = getBatchSize();
                for (int skip = 0; ; ) {
                    List<MethodNode> page = neo4jMethodNodeRepository.findByProjectPathWithoutRelationshipsPage(
                            projectPath, skip, pageSize);
                    if (page.isEmpty()) break;
                    skip += page.size();
                    List<MethodNode> needDescPage = page.stream()
                            .filter(m -> m.getDescription() == null || m.getDescription().isBlank())
                            .collect(Collectors.toList());
                    for (int offset = 0; offset < needDescPage.size(); offset += batchSz) {
                        int end = Math.min(offset + batchSz, needDescPage.size());
                        List<MethodNode> batch = needDescPage.subList(offset, end);
                        try {
                            List<String> descriptions =
                                    llmDescriptionService.generateDescriptionsBatch(batch, glossary);
                            if (descriptions.size() != batch.size()) {
                                throw new RuntimeException("批量描述数量不匹配: expected=" + batch.size()
                                        + ", actual=" + descriptions.size());
                            }
                            for (int i = 0; i < batch.size(); i++) {
                                try {
                                    neo4jMethodNodeRepository.updateDescription(
                                            batch.get(i).getNodeId(), descriptions.get(i));
                                    successCount.incrementAndGet();
                                } catch (Exception e) {
                                    failCount.incrementAndGet();
                                    fileLog("[ERROR] 描述落库失败: nodeId=" + batch.get(i).getNodeId()
                                            + ", error=" + e.getMessage());
                                }
                            }
                        } catch (Exception e) {
                            fileLog("[ERROR] 批量描述失败: offset=" + offset + ", size=" + batch.size()
                                    + ", error=" + e.getMessage());
                            // 降级：逐条处理（描述+向量一体，兼容旧路径）
                            for (MethodNode m : batch) {
                                try {
                                    processMethod(m, successCount, failCount);
                                } catch (Exception ex) {
                                    failCount.incrementAndGet();
                                }
                            }
                        }
                        descProcessed += batch.size();
                        long now = System.currentTimeMillis();
                        if (now - lastProgressReportMs >= progressReportIntervalMs) {
                            lastProgressReportMs = now;
                            updateProgress(myTaskId, Math.min(descProcessed, totalMethods),
                                    totalMethods, successCount, failCount);
                        }
                        fileLog("[向量生成] 描述批次完成: {}/{}, 批次大小={}",
                                descProcessed, totalMethods, batch.size());
                    }
                    if (page.size() < pageSize) break;
                }
                fileLog("[向量生成] 方法描述阶段完成: {} 个", descProcessed);
                if (descProcessed > 0) {
                    updateProgress(myTaskId, Math.min(descProcessed, totalMethods),
                            totalMethods, successCount, failCount);
                }
            }

            // 3. 向量阶段（分页扫描：每页过滤「缺向量」的，批量 embedding + 120s 超时保护）
            fileLog("[向量生成] 向量阶段：分页扫描待向量方法（pageSize={}）...", pageSize);
            int embProcessed = 0;
            {
                int embBatch = Math.max(1, embeddingBatchSize);
                for (int skip = 0; ; ) {
                    List<MethodNode> page = neo4jMethodNodeRepository.findByProjectPathWithoutRelationshipsPage(
                            projectPath, skip, pageSize);
                    if (page.isEmpty()) break;
                    skip += page.size();
                    List<MethodNode> needEmbPage = page.stream()
                            .filter(m -> m.getDescriptionEmbedding() == null || m.getCodeEmbedding() == null)
                            .collect(Collectors.toList());
                    for (int offset = 0; offset < needEmbPage.size(); offset += embBatch) {
                        int end = Math.min(offset + embBatch, needEmbPage.size());
                        List<MethodNode> batch = needEmbPage.subList(offset, end);
                        try {
                            List<String> descTexts = batch.stream()
                                    .map(this::descriptionText)
                                    .toList();
                            List<String> codeTexts = batch.stream()
                                    .map(this::buildCodeText)
                                    .toList();

                            CompletableFuture<List<float[]>> descEmbFuture = CompletableFuture.supplyAsync(
                                    () -> embeddingService.batchGenerateEmbeddings(descTexts), executorService);
                            CompletableFuture<List<float[]>> codeEmbFuture = CompletableFuture.supplyAsync(
                                    () -> embeddingService.batchGenerateEmbeddings(codeTexts), executorService);

                            List<float[]> descEmbs = descEmbFuture.get(120, TimeUnit.SECONDS);
                            List<float[]> codeEmbs = codeEmbFuture.get(120, TimeUnit.SECONDS);

                            for (int i = 0; i < batch.size(); i++) {
                                try {
                                    neo4jMethodNodeRepository.updateEmbeddings(
                                            batch.get(i).getNodeId(),
                                            toDoubleList(descEmbs.get(i)),
                                            toDoubleList(codeEmbs.get(i)));
                                    successCount.incrementAndGet();
                                } catch (Exception e) {
                                    failCount.incrementAndGet();
                                    fileLog("[ERROR] 向量落库失败: nodeId=" + batch.get(i).getNodeId()
                                            + ", error=" + e.getMessage());
                                }
                            }
                        } catch (Exception e) {
                            fileLog("[ERROR] 批量向量失败: offset=" + offset + ", size=" + batch.size()
                                    + ", error=" + e.getMessage());
                            // 降级：逐条向量
                            for (MethodNode m : batch) {
                                try {
                                    processEmbeddingsOnly(m, successCount, failCount);
                                } catch (Exception ex) {
                                    failCount.incrementAndGet();
                                }
                            }
                        }
                        embProcessed += batch.size();
                        long now = System.currentTimeMillis();
                        if (now - lastProgressReportMs >= progressReportIntervalMs) {
                            lastProgressReportMs = now;
                            updateProgress(myTaskId, Math.min(descProcessed + embProcessed, totalMethods),
                                    totalMethods, successCount, failCount);
                        }
                        fileLog("[向量生成] 向量批次完成: {}/{}, 批次大小={}",
                                embProcessed, totalMethods, batch.size());
                    }
                    if (page.size() < pageSize) break;
                }
                fileLog("[向量生成] 方法向量阶段完成: {} 个", embProcessed);
                if (embProcessed > 0) {
                    updateProgress(myTaskId, Math.min(descProcessed + embProcessed, totalMethods),
                            totalMethods, successCount, failCount);
                }
            }

            // 5. 生成 SQL 向量
            fileLog("[向量生成] 开始处理 SQL 向量...");
            processSqlNodes(projectPath, task);

            // 6. 生成入口点描述和向量
            fileLog("[入口描述] 开始处理入口点描述...");
            processEntryPointDescriptions(projectPath);

            // 7. 生成类描述和向量（此时方法描述已生成完毕）
            fileLog("[类描述] 开始处理类描述...");
            processClassDescriptions(projectPath);

            // 8. 完成
            long totalTime = System.currentTimeMillis() - startTime;
            fileLog("[向量生成] Calling updateCompleted - id={}, totalMethods={}, success={}, fail={}",
                    myTaskId, totalMethods, successCount.get(), failCount.get());
            try {
                int rows = taskRepository.updateCompleted(myTaskId, totalMethods, totalMethods, successCount.get(), failCount.get());
                fileLog("[向量生成] updateCompleted executed, rows updated={}", rows);
            } catch (Exception e) {
                log.error("[向量生成] Failed to update completed state", e);
            }

            fileLog("=".repeat(80));
            fileLog("[性能报告] 向量生成完成: projectPath=" + projectPath);
            fileLog("[性能报告] 方法向量: 成功=" + successCount.get() + ", 失败=" + failCount.get());
            fileLog("[性能报告] 总耗时: " + totalTime + "ms");
            fileLog("=".repeat(80));

        } catch (Exception e) {
            fileLog("[FATAL] 任务执行异常: " + e.getMessage());
            log.error("任务执行异常", e);
            fileLog("[FATAL] Calling updateFailed for task id={}", task.getId());
            try {
                int rows = taskRepository.updateFailed(task.getId(), e.getMessage());
                fileLog("[FATAL] updateFailed executed, rows updated={}", rows);
            } catch (Exception ex) {
                log.error("[FATAL] Failed to update failed state", ex);
            }
        } finally {
            fileLog("[向量生成] Task completed");
        }
    }

    /**
     * 更新进度（只更新本任务这一行：taskId 由 startVectorGeneration 创建时捕获，不再按路径查「最新任务」）。
     */
    private void updateProgress(Long taskId, int processed, int total,
                                AtomicInteger successCount, AtomicInteger failCount) {
        fileLog("[向量生成] updateProgress: id={}, processed={}/{}, success={}, fail={}",
                taskId, processed, total, successCount.get(), failCount.get());
        try {
            taskRepository.updateProgress(taskId, processed, successCount.get(), failCount.get());
        } catch (Exception e) {
            log.error("[向量生成] Failed to update progress", e);
        }
        fileLog("[进度] " + processed + "/" + total +
                " (成功=" + successCount.get() + ", 失败=" + failCount.get() + ")");
    }

    /**
     * 处理单个方法：生成双向量（descriptionEmbedding + codeEmbedding）
     */
    private void processMethod(MethodNode method,
                               AtomicInteger successCount,
                               AtomicInteger failCount) {
        try {
            fileLog("[双向量生成] 处理方法: " + method.getClassName() + "." + method.getMethodName());

            // 1. LLM 描述生成（失败时降级为方法签名）
            String description;
            try {
                description = llmDescriptionService.generateDescriptionWithBody(method);
                if (description == null || description.trim().isEmpty()) {
                    description = method.getClassName() + "." + method.getMethodName() + " - " + method.getSignature();
                    fileLog("[双向量生成] LLM返回空描述，使用方法签名: " + description);
                }
            } catch (Exception e) {
                description = method.getClassName() + "." + method.getMethodName() + " - " + method.getSignature();
                fileLog("[双向量生成] LLM描述生成失败，降级为方法签名: " + description + ", error=" + e.getMessage());
            }

            // 2. descriptionEmbedding
            float[] descriptionEmbedding = embeddingService.generateEmbedding(description);

            // 3. codeEmbedding
            String codeText = buildCodeText(method);
            float[] codeEmbedding = embeddingService.generateEmbedding(codeText);

            // 4. 更新 Neo4j
            neo4jMethodNodeRepository.updateDescriptionAndCodeEmbedding(
                    method.getNodeId(), description,
                    toDoubleList(descriptionEmbedding), toDoubleList(codeEmbedding));

            successCount.incrementAndGet();

        } catch (Exception e) {
            fileLog("[ERROR] 处理方法失败: nodeId=" + method.getNodeId() +
                    ", className=" + method.getClassName() +
                    ", methodName=" + method.getMethodName() +
                    ", error=" + e.getMessage());
            failCount.incrementAndGet();
        }
    }

    /**
     * 向量阶段降级：逐条生成双向量并落库（不重新生成描述）。
     */
    private void processEmbeddingsOnly(MethodNode method,
                                       AtomicInteger successCount,
                                       AtomicInteger failCount) {
        try {
            float[] descriptionEmbedding = embeddingService.generateEmbedding(descriptionText(method));
            float[] codeEmbedding = embeddingService.generateEmbedding(buildCodeText(method));
            neo4jMethodNodeRepository.updateEmbeddings(
                    method.getNodeId(),
                    toDoubleList(descriptionEmbedding),
                    toDoubleList(codeEmbedding));
            successCount.incrementAndGet();
        } catch (Exception e) {
            fileLog("[ERROR] 单条向量失败: nodeId=" + method.getNodeId()
                    + ", className=" + method.getClassName()
                    + ", methodName=" + method.getMethodName()
                    + ", error=" + e.getMessage());
            failCount.incrementAndGet();
        }
    }

    /** 描述向量文本：有描述用描述，无描述降级为签名（与旧路径一致）。 */
    private String descriptionText(MethodNode method) {
        if (method.getDescription() != null && !method.getDescription().isBlank()) {
            return method.getDescription();
        }
        return method.getClassName() + "." + method.getMethodName() + " - " + method.getSignature();
    }

    private String buildCodeText(MethodNode method) {
        StringBuilder sb = new StringBuilder();
        sb.append(method.getClassName()).append(".").append(method.getMethodName());
        sb.append("(").append(method.getSignature() != null ? method.getSignature() : "").append(")");
        sb.append("\n");

        String methodBody = method.getMethodBody();
        if (methodBody != null && !methodBody.isEmpty()) {
            if (methodBody.length() > MAX_METHOD_BODY_LENGTH) {
                sb.append(methodBody, 0, MAX_METHOD_BODY_LENGTH);
            } else {
                sb.append(methodBody);
            }
        }
        return sb.toString();
    }

    /**
     * 处理 SQL 节点的向量生成（分批并发提交到线程池，限流由下游令牌桶承担）
     */
    private void processSqlNodes(String projectPath, GenerationTask task) {
        fileLog("[SQL向量生成] 开始处理 SQL 节点...");

        List<SqlNode> allSqlNodes = neo4jSqlNodeRepository.findByProjectPath(projectPath);
        fileLog("[SQL向量生成] 查询到 SQL 节点数: " + allSqlNodes.size());

        if (allSqlNodes.isEmpty()) {
            fileLog("[SQL向量生成] 没有 SQL 节点需要处理");
            return;
        }

        List<SqlNode> sqlNodes = allSqlNodes.stream()
                .filter(s -> s.getSqlEmbedding() == null)
                .collect(Collectors.toList());
        int skippedCount = allSqlNodes.size() - sqlNodes.size();
        fileLog("[SQL向量生成] 断点续传: 总SQL数=" + allSqlNodes.size() +
                ", 跳过已处理=" + skippedCount + ", 待处理=" + sqlNodes.size());

        if (sqlNodes.isEmpty()) {
            fileLog("[SQL向量生成] 所有 SQL 节点已处理，跳过");
            return;
        }

        AtomicInteger sqlSuccess = new AtomicInteger(0);
        AtomicInteger sqlFail = new AtomicInteger(0);
        int batchSz = Math.min(getBatchSize(), sqlNodes.size());
        int totalSql = sqlNodes.size();

        for (int offset = 0; offset < totalSql; offset += batchSz) {
            int end = Math.min(offset + batchSz, totalSql);
            List<SqlNode> batch = sqlNodes.subList(offset, end);

            // 批量 embedding（自然受益于 generateEmbeddings）
            List<String> sqlTexts = batch.stream()
                    .map(SqlNode::getSqlStatement)
                    .toList();
            try {
                List<float[]> embeddings = embeddingService.batchGenerateEmbeddings(sqlTexts);
                for (int i = 0; i < batch.size(); i++) {
                    neo4jSqlNodeRepository.updateSqlEmbedding(batch.get(i).getNodeId(), embeddings.get(i));
                    sqlSuccess.incrementAndGet();
                }
            } catch (Exception e) {
                fileLog("[ERROR] SQL 批量 embedding 失败: " + e.getMessage() + ", 降级逐条");
                for (SqlNode sqlNode : batch) {
                    try {
                        processSqlNode(sqlNode);
                        sqlSuccess.incrementAndGet();
                    } catch (Exception ex) {
                        sqlFail.incrementAndGet();
                    }
                }
            }

            fileLog("[SQL向量生成] 批次完成: {}/{}, 批次大小={}", end, totalSql, batch.size());
        }

        fileLog("[SQL向量生成] 完成: 成功=" + sqlSuccess.get() + ", 失败=" + sqlFail.get());
    }

    private void processSqlNode(SqlNode sqlNode) {
        fileLog("[SQL向量生成] 处理 SQL: " + sqlNode.getSqlId());

        String sqlStatement = sqlNode.getSqlStatement();
        if (sqlStatement == null || sqlStatement.trim().isEmpty()) {
            fileLog("[SQL向量生成] SQL 语句为空，跳过: " + sqlNode.getSqlId());
            return;
        }

        float[] sqlEmbedding = embeddingService.generateEmbedding(sqlStatement);
        neo4jSqlNodeRepository.updateSqlEmbedding(sqlNode.getNodeId(), sqlEmbedding);
    }

    /**
     * 处理入口点描述和向量生成（P1.2：合并单调用 + 批量向量）。
     * 阶段1：并发调用 generateCombined（每入口 1 次 LLM）；阶段2：brief/detailed 各一次批量 embedding；
     * 阶段3：逐入口写库。向量失败逐入口降级为旧路径（合并结果 + 单条向量）。
     */
    private void processEntryPointDescriptions(String projectPath) {
        List<EntryPointNode> entryPoints = neo4jEntryPointNodeRepository.findByProjectPath(projectPath);
        fileLog("[入口描述] 查询到入口点数: {}", entryPoints.size());

        if (entryPoints.isEmpty()) {
            fileLog("[入口描述] 没有入口点需要处理");
            return;
        }

        // 过滤已处理的入口点（已有 briefDescription）
        List<EntryPointNode> toProcess = entryPoints.stream()
                .filter(e -> e.getBriefDescription() == null || e.getBriefDescription().isEmpty())
                .collect(Collectors.toList());

        int skippedCount = entryPoints.size() - toProcess.size();
        fileLog("[入口描述] 断点续传: 总入口数={}, 跳过已处理={}, 待处理={}",
                entryPoints.size(), skippedCount, toProcess.size());

        if (toProcess.isEmpty()) {
            fileLog("[入口描述] 所有入口点已处理，跳过");
            return;
        }

        // 术语表批外查询一次（旧逻辑每入口查库）
        String glossary = entryPointDescriptionService.buildGlossarySegment(projectPath);

        AtomicInteger entrySuccess = new AtomicInteger(0);
        AtomicInteger entryFail = new AtomicInteger(0);
        int batchSz = getBatchSize();
        int totalEntry = toProcess.size();

        for (int offset = 0; offset < totalEntry; offset += batchSz) {
            int end = Math.min(offset + batchSz, totalEntry);
            List<EntryPointNode> batch = toProcess.subList(offset, end);

            // 阶段1：合并单调用（并发）——2026-12-31 内网缺陷 D5：按线程池大小分窗口提交，
            // 不再一次性把整批（默认最多 20 个）future 全塞进只有 concurrency 线程的池里（队列溢出会抛 RejectedExecutionException）
            int window = Math.max(1, concurrency);
            List<EntryPointDescriptionService.CombinedEntry> descs = new ArrayList<>(batch.size());
            for (int w = 0; w < batch.size(); w += window) {
                int wEnd = Math.min(w + window, batch.size());
                List<CompletableFuture<EntryPointDescriptionService.CombinedEntry>> futures =
                        new ArrayList<>(wEnd - w);
                for (int i = w; i < wEnd; i++) {
                    EntryPointNode entry = batch.get(i);
                    futures.add(CompletableFuture.supplyAsync(
                            () -> entryPointDescriptionService.generateCombined(entry, projectPath, glossary),
                            executorService));
                }
                for (CompletableFuture<EntryPointDescriptionService.CombinedEntry> f : futures) {
                    try {
                        descs.add(f.get(300, TimeUnit.SECONDS));
                    } catch (Exception e) {
                        descs.add(null);
                        fileLog("[ERROR] 入口合并生成失败(超时/异常): {}", e.getMessage());
                    }
                }
            }

            // 阶段2：批量向量（brief 与 detailed 各一批）
            List<String> briefs = new ArrayList<>();
            List<String> detaileds = new ArrayList<>();
            for (EntryPointDescriptionService.CombinedEntry d : descs) {
                if (d != null) {
                    briefs.add(d.brief());
                    detaileds.add(d.detailed());
                }
            }
            List<float[]> briefEmbs = List.of();
            List<float[]> detailedEmbs = List.of();
            boolean embOk = false;
            try {
                briefEmbs = embeddingService.batchGenerateEmbeddings(briefs);
                detailedEmbs = embeddingService.batchGenerateEmbeddings(detaileds);
                embOk = briefEmbs.size() == briefs.size() && detailedEmbs.size() == detaileds.size();
            } catch (Exception e) {
                fileLog("[ERROR] 入口批量向量失败: {}, 降级逐条", e.getMessage());
            }

            // 阶段3：写库
            int embIdx = 0;
            for (int i = 0; i < batch.size(); i++) {
                EntryPointNode entry = batch.get(i);
                EntryPointDescriptionService.CombinedEntry d = descs.get(i);
                if (d == null) {
                    entryFail.incrementAndGet();
                    continue;
                }
                try {
                    if (embOk) {
                        neo4jEntryPointNodeRepository.updateDescriptionAndEmbedding(
                                entry.getEntryId(), d.brief(), d.detailed(),
                                toDoubleList(briefEmbs.get(embIdx)),
                                toDoubleList(detailedEmbs.get(embIdx)));
                        embIdx++;
                    } else {
                        float[] bEmb = embeddingService.generateEmbedding(d.brief());
                        float[] dEmb = embeddingService.generateEmbedding(d.detailed());
                        neo4jEntryPointNodeRepository.updateDescriptionAndEmbedding(
                                entry.getEntryId(), d.brief(), d.detailed(),
                                toDoubleList(bEmb), toDoubleList(dEmb));
                    }
                    entrySuccess.incrementAndGet();
                    fileLog("[入口描述] 生成成功: {}", entry.getEntryKey());
                } catch (Exception e) {
                    entryFail.incrementAndGet();
                    fileLog("[ERROR] 入口描述生成失败: entryId={}, error={}",
                            entry.getEntryId(), e.getMessage());
                }
            }
            fileLog("[入口描述] 批次完成: {}/{}, 批次大小={}", end, totalEntry, batch.size());
        }

        fileLog("[入口描述] 完成: 成功={}, 失败={}", entrySuccess.get(), entryFail.get());
    }

    /** 生成类描述（聚合方法描述/签名）并对类描述向量化（批量），写入 ClassNode.descriptionEmbedding */
    private void processClassDescriptions(String projectPath) {
        try {
            int generated = classDescriptionService.generateClassDescriptions(projectPath);
            fileLog("[类描述] 生成类描述数: {}", generated);

            // 对已生成描述的 ClassNode 做向量化（批量 embedding，替代逐条串行）
            var classes = classNodeRepository.findByProjectPath(projectPath);
            List<com.huawei.hisi.neo4j.model.ClassNode> pending = classes.stream()
                    .filter(c -> c.getDescription() != null && !c.getDescription().isBlank())
                    .filter(c -> c.getDescriptionEmbedding() == null)  // 断点续传
                    .toList();
            int vectorized = 0;
            int embBatch = Math.max(1, embeddingBatchSize);
            for (int offset = 0; offset < pending.size(); offset += embBatch) {
                int end = Math.min(offset + embBatch, pending.size());
                var batch = pending.subList(offset, end);
                List<String> texts = batch.stream()
                        .map(com.huawei.hisi.neo4j.model.ClassNode::getDescription)
                        .toList();
                try {
                    List<float[]> embeddings = embeddingService.batchGenerateEmbeddings(texts);
                    for (int i = 0; i < batch.size(); i++) {
                        com.huawei.hisi.neo4j.model.ClassNode cls = batch.get(i);
                        cls.setDescriptionEmbedding(embeddings.get(i));
                        classNodeRepository.save(cls);
                        vectorized++;
                    }
                } catch (Exception e) {
                    fileLog("[ERROR] 类批量向量化失败: {}, 降级逐条", e.getMessage());
                    for (com.huawei.hisi.neo4j.model.ClassNode cls : batch) {
                        try {
                            float[] embedding = embeddingService.generateEmbedding(cls.getDescription());
                            cls.setDescriptionEmbedding(embedding);
                            classNodeRepository.save(cls);
                            vectorized++;
                        } catch (Exception ex) {
                            fileLog("[ERROR] 类向量化失败: classId={}, error={}", cls.getClassId(), ex.getMessage());
                        }
                    }
                }
            }
            fileLog("[类描述] 类向量化完成: {}", vectorized);
        } catch (Exception e) {
            fileLog("[ERROR] 类描述处理失败: {}", e.getMessage());
            log.warn("[ClassDescription] 类描述处理异常: {}", e.getMessage());
        }
    }

    public VectorGenerationTask getTaskStatus(String projectPath) {
        return taskRepository.findLatestByProjectPathAndType(projectPath, TASK_TYPE)
            .map(task -> {
                // 检查任务是否已卡住（RUNNING状态超过1天）
                if ("RUNNING".equals(task.getStatus()) && task.getStartedAt() != null) {
                    long now = Instant.now().getEpochSecond();
                    long hours = (now - task.getStartedAt()) / 3600;
                    if (hours >= 24) {
                        // 认为任务已失败
                        taskRepository.updateFailed(task.getId(), "任务超时（超过1天）");
                        task.setStatus("FAILED");
                        task.setErrorMessage("任务超时（超过1天）");
                        log.warn("任务超时自动标记为FAILED: taskId={}, projectPath={}", task.getId(), projectPath);
                    }
                }
                return toVectorGenerationTask(task);
            })
            .orElse(null);
    }

    @Async("analysisTaskExecutor")
    public void regenerateAll(String projectPath) {
        fileLog("========== [全量重新生成] 开始: projectPath=" + projectPath + " ==========");

        fileLog("[全量重新生成] 步骤1: 清除现有方法描述和向量...");
        long clearedMethodCount = neo4jMethodNodeRepository.clearDescriptionsAndEmbeddings(projectPath);
        fileLog("[全量重新生成] 已清除 " + clearedMethodCount + " 个方法的描述和向量");

        fileLog("[全量重新生成] 步骤2: 清除现有 SQL 向量...");
        long clearedSqlCount = neo4jSqlNodeRepository.clearSqlEmbeddings(projectPath);
        fileLog("[全量重新生成] 已清除 " + clearedSqlCount + " 个 SQL 的向量");

        fileLog("[全量重新生成] 步骤3: 清除现有 EntryPoint 描述和向量...");
        long clearedEpCount = neo4jEntryPointNodeRepository.clearDescriptionsAndEmbeddings(projectPath);
        fileLog("[全量重新生成] 已清除 " + clearedEpCount + " 个 EntryPoint 的描述和向量");

        fileLog("[全量重新生成] 步骤4: 开始重新生成...");
        self.startVectorGeneration(projectPath);
    }

    private static List<Double> toDoubleList(float[] arr) {
        if (arr == null) {
            return java.util.Collections.emptyList();
        }
        List<Double> list = new ArrayList<>(arr.length);
        for (float v : arr) {
            list.add((double) v);
        }
        return list;
    }

    private VectorGenerationTask toVectorGenerationTask(GenerationTask gt) {
        return VectorGenerationTask.builder()
            .id(gt.getId())
            .projectPath(gt.getProjectPath())
            .status(gt.getStatus())
            .totalMethods(gt.getTotalCount())
            .processedMethods(gt.getProgress())
            .successCount(gt.getSuccessCount())
            .failCount(gt.getFailCount())
            .errorMessage(gt.getErrorMessage())
            .startTime(gt.getStartedAt() != null ?
                LocalDateTime.ofInstant(Instant.ofEpochSecond(gt.getStartedAt()), ZoneId.systemDefault()) : null)
            .endTime(gt.getFinishedAt() != null ?
                LocalDateTime.ofInstant(Instant.ofEpochSecond(gt.getFinishedAt()), ZoneId.systemDefault()) : null)
            .costTimeMs(gt.getStartedAt() != null && gt.getFinishedAt() != null ?
                (gt.getFinishedAt() - gt.getStartedAt()) * 1000 : null)
            .createdAt(gt.getCreatedAt() != null ?
                LocalDateTime.ofInstant(Instant.ofEpochSecond(gt.getCreatedAt()), ZoneId.systemDefault()) : null)
            .build();
    }
}
