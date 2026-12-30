package com.huawei.hisi.knowledgegraph.service;

import com.huawei.hisi.knowledgegraph.aggregation.AggregationPipeline;
import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import com.huawei.hisi.knowledgegraph.util.KnowledgeGraphCommonUtils;
import com.huawei.hisi.repository.GraphPathCatalog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B2 回归：KG 生成队列的启动恢复。
 *
 * <p>历史缺陷：队列是内存 LinkedBlockingQueue + daemon 线程，重启后 SQLite 里
 * 遗留的 PENDING/RUNNING KG 任务无人认领，前端永远轮询不到终态。
 */
@ExtendWith(MockitoExtension.class)
class KgGenerationQueueTest {

    @Mock
    private KnowledgeGraphBuilder knowledgeGraphBuilder;
    @Mock
    private IncrementalKnowledgeGraphBuilder incrementalBuilder;
    @Mock
    private GenerationTaskRepository taskRepository;
    @Mock
    private AggregationPipeline aggregationPipeline;
    @Mock
    private CrossServiceLinkScheduler crossServiceLinkScheduler;
    @Mock
    private FrontendGraphService frontendGraphService;
    @Mock
    private FrontendBackendLinkScheduler frontendBackendLinkScheduler;
    @Mock
    private GraphPathCatalog graphPathCatalog;

    private KgGenerationQueue queue;

    @BeforeEach
    void setUp() {
        queue = new KgGenerationQueue(knowledgeGraphBuilder, incrementalBuilder,
                taskRepository, aggregationPipeline, crossServiceLinkScheduler,
                frontendGraphService, frontendBackendLinkScheduler, graphPathCatalog,
                java.util.concurrent.Executors.newSingleThreadExecutor());
        // P2-5 减压的仓间休息在生产默认 30s；测试里置 0，否则多任务用例会被 30s 睡眠拖断时序
        queue.interItemSleepSeconds = 0;
    }

    @AfterEach
    void tearDown() {
        queue.destroy();
    }

    /** B2：启动时遗留的 PENDING/RUNNING KG 孤儿任务必须标 FAILED。 */
    @Test
    void startupShouldFailOrphanTasks() {
        GenerationTask pending = GenerationTask.builder().id(20L).taskType("KG")
                .projectPath("D:/proj-x").status("PENDING").build();
        GenerationTask running = GenerationTask.builder().id(21L).taskType("KG")
                .projectPath("D:/proj-y").status("RUNNING").build();
        when(taskRepository.findRunningOrPending("KG")).thenReturn(List.of(pending, running));

        queue.init();

        verify(taskRepository).updateFailed(eq(20L), contains("应用重启"));
        verify(taskRepository).updateFailed(eq(21L), contains("应用重启"));
    }

    /** B2：恢复逻辑自身异常不能阻断队列启动。 */
    @Test
    void recoveryFailureShouldNotBlockStartup() {
        when(taskRepository.findRunningOrPending("KG")).thenThrow(new RuntimeException("db down"));

        queue.init();

        // 消费线程仍被创建（destroy 可正常 interrupt 即证明存活）
        queue.destroy();
    }

    /**
     * 取消排队：只对还在队列里的任务生效——消费者被一个长任务占住时,第二个入队的处于 PENDING,
     * cancelQueued 把它移出队列并标 FAILED;不在队列的路径返回 false(控制器转 409)。
     */
    @Test
    void cancelQueuedRemovesPendingItemAndFailsTask(@TempDir Path tempDir) throws Exception {
        // enqueue 会校验目录存在,夹具要真实建出来
        String blocker = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("blocker")).toString());
        String victim = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("victim")).toString());

        // 消费者卡在 blocker 上,victim 入队后只能等待
        CountDownLatch release = new CountDownLatch(1);
        when(taskRepository.insert(any(GenerationTask.class))).thenAnswer(inv -> {
            GenerationTask t = inv.getArgument(0);
            return GenerationTask.builder().id("blocker".equals(t.getProjectPath()) ? 1L : 2L)
                    .taskType("KG").projectPath(t.getProjectPath()).status("PENDING").build();
        });
        when(taskRepository.findLatestByProjectPathAndType(anyString(), eq("KG"))).thenReturn(Optional.empty());
        when(knowledgeGraphBuilder.buildKnowledgeGraph(eq(blocker), any(), anyBoolean(), any()))
                .thenAnswer(inv -> { release.await(10, TimeUnit.SECONDS); return Map.of("methodNodeCount", 1); });
        when(taskRepository.findLatestByProjectPathAndType(blocker, "VECTOR")).thenReturn(Optional.empty());

        queue.init();
        queue.enqueue(blocker, null, false, false, BuildMode.REUSE);
        queue.enqueue(victim, null, false, false, BuildMode.REUSE);

        // 等消费者真正开始处理 blocker(最多 5s)
        verify(knowledgeGraphBuilder, org.mockito.Mockito.timeout(5000).times(1))
                .buildKnowledgeGraph(eq(blocker), any(), anyBoolean(), any());

        assertThat(queue.cancelQueued(victim)).isTrue();
        verify(taskRepository).updateFailed(eq(2L), contains("取消"));
        // 再取消一次:已不在队列
        assertThat(queue.cancelQueued(victim)).isFalse();

        release.countDown();
    }

    /**
     * B5：陈旧 COMPLETED VECTOR 任务（上一轮遗留）不得放行聚合；
     * 只有本次构建触发的 id 更大的新任务出现后才继续。同时验证 B9 真实方法计数。
     */
    @Test
    void waitForVectorShouldIgnoreStaleCompletedTask(@TempDir Path tempDir) {
        String projectPath = KnowledgeGraphCommonUtils.normalizePath(tempDir.toString());
        GenerationTask stale = vectorTask(5L, projectPath, "COMPLETED");
        GenerationTask fresh = vectorTask(6L, projectPath, "COMPLETED");
        // 新任务在 1.5s 后才"插入"（模拟 @Async 线程延迟）
        AtomicBoolean freshVisible = new AtomicBoolean(false);

        when(taskRepository.insert(any(GenerationTask.class))).thenReturn(kgTask(1L, projectPath));
        when(taskRepository.updateStarted(anyLong())).thenReturn(1);
        // enqueue 内部的陈旧 KG 任务覆盖检查
        when(taskRepository.findLatestByProjectPathAndType(projectPath, "KG")).thenReturn(Optional.empty());
        when(knowledgeGraphBuilder.buildKnowledgeGraph(eq(projectPath), any(), anyBoolean(), any()))
                .thenReturn(Map.of("methodNodeCount", 42));
        when(taskRepository.findLatestByProjectPathAndType(projectPath, "VECTOR"))
                .thenAnswer(inv -> Optional.of(freshVisible.get() ? fresh : stale));

        queue.init();
        queue.enqueue(projectPath, null, true, true, BuildMode.REUSE);

        // 陈旧 COMPLETED(id=5) 不应放行聚合（历史缺陷会立即放行）
        verify(aggregationPipeline, after(1500).never())
                .run(anyString(), anyString(), any(), any());

        // 新任务(id=6)出现后聚合才执行
        freshVisible.set(true);
        verify(aggregationPipeline, org.mockito.Mockito.timeout(5000))
                .run(eq(projectPath), eq("FULL"), any(), any());

        // B9：KG 任务计数传真实方法数（历史缺陷恒传 0）
        verify(taskRepository, org.mockito.Mockito.timeout(5000))
                .updateCompleted(eq(1L), eq(100), eq(42), eq(42), eq(0));
    }

    /**
     * T1.5：排队位置把正在执行的那个算在第 1 位——后面入队的任务从 2 起算；
     * 前面的任务跑完后位置前进，跑完即出队。
     */
    @Test
    void queuePositionCountsInFlightTask(@TempDir Path tempDir) throws Exception {
        String blocker = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("blocker")).toString());
        String second = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("second")).toString());
        String third = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("third")).toString());

        java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong();
        when(taskRepository.insert(any(GenerationTask.class))).thenAnswer(inv -> {
            GenerationTask t = inv.getArgument(0);
            return GenerationTask.builder().id(ids.incrementAndGet())
                    .taskType("KG").projectPath(t.getProjectPath()).status("PENDING").build();
        });
        when(taskRepository.findLatestByProjectPathAndType(anyString(), eq("KG"))).thenReturn(Optional.empty());
        when(taskRepository.findLatestByProjectPathAndType(anyString(), eq("VECTOR"))).thenReturn(Optional.empty());
        CountDownLatch release = new CountDownLatch(1);
        when(knowledgeGraphBuilder.buildKnowledgeGraph(eq(blocker), any(), anyBoolean(), any()))
                .thenAnswer(inv -> { release.await(10, TimeUnit.SECONDS); return Map.of("methodNodeCount", 1); });

        queue.init();
        assertThat(queue.enqueue(blocker, null, false, false, BuildMode.REUSE).getQueuePosition()).isEqualTo(1);
        verify(knowledgeGraphBuilder, timeout(5000)).buildKnowledgeGraph(eq(blocker), any(), anyBoolean(), any());

        // blocker 正在执行（占第 1 位）：后两个入队的不能也拿到 1
        assertThat(queue.enqueue(second, null, false, false, BuildMode.REUSE).getQueuePosition()).isEqualTo(2);
        assertThat(queue.enqueue(third, null, false, false, BuildMode.REUSE).getQueuePosition()).isEqualTo(3);
        assertThat(queue.positionOf(1L)).isEqualTo(1);
        assertThat(queue.positionOf(2L)).isEqualTo(2);
        assertThat(queue.positionOf(3L)).isEqualTo(3);
        assertThat(queue.positionOf(99L)).isNull();

        release.countDown();
        verify(taskRepository, timeout(5000)).updateCompleted(eq(3L), eq(100), eq(0), eq(0), eq(0));
        long deadline = System.currentTimeMillis() + 5000;
        while (queue.positionOf(3L) != null && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertThat(queue.positionOf(1L)).isNull();
        assertThat(queue.positionOf(2L)).isNull();
        assertThat(queue.positionOf(3L)).isNull();
    }

    /**
     * v6.0 2.1：每处理完一个建图任务（成功或失败）都让路径翻译层的已收录路径目录失效——
     * 否则建图后的查询会在 TTL 内继续按旧目录判「未收录」。
     */
    @Test
    void evictsPathCatalogAfterEachProcessedTask(@TempDir Path tempDir) throws Exception {
        String ok = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("ok")).toString());
        String boom = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("boom")).toString());
        java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong();
        when(taskRepository.insert(any(GenerationTask.class))).thenAnswer(inv -> {
            GenerationTask t = inv.getArgument(0);
            return GenerationTask.builder().id(ids.incrementAndGet())
                    .taskType("KG").projectPath(t.getProjectPath()).status("PENDING").build();
        });
        when(taskRepository.findLatestByProjectPathAndType(anyString(), eq("KG"))).thenReturn(Optional.empty());
        when(taskRepository.findLatestByProjectPathAndType(anyString(), eq("VECTOR"))).thenReturn(Optional.empty());
        when(knowledgeGraphBuilder.buildKnowledgeGraph(eq(ok), any(), anyBoolean(), any()))
                .thenReturn(Map.of("methodNodeCount", 1));
        when(knowledgeGraphBuilder.buildKnowledgeGraph(eq(boom), any(), anyBoolean(), any()))
                .thenThrow(new RuntimeException("build failed"));

        queue.init();
        queue.enqueue(ok, null, false, false, BuildMode.REUSE);
        queue.enqueue(boom, null, false, false, BuildMode.REUSE);

        verify(graphPathCatalog, timeout(5000).times(2)).evictAll();
        // buildKnowledgeGraph 返回 methodNodeCount=1：完成的任务按真实计数回写
        verify(taskRepository, timeout(5000)).updateCompleted(eq(1L), eq(100), eq(1), eq(1), eq(0));
        verify(taskRepository, timeout(5000)).updateFailed(eq(2L), contains("build failed"));
    }

    /**
     * 2026-12-29 远端复核问题 1（P0）：enqueueIncremental 必须走增量入口（incrementalBuilder）
     * 并最终把任务标 COMPLETED——上一版调度器误用 enqueueBatch(INCREMENTAL) 走全量入口被拒绝，
     * 53 仓全 FAILED。此测试锁住队列的增量处理链。
     */
    @Test
    void enqueueIncrementalProcessesThroughIncrementalBuilderToCompletion(@TempDir Path tempDir) throws Exception {
        String proj = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("proj")).toString());
        java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong();
        when(taskRepository.insert(any(GenerationTask.class))).thenAnswer(inv -> {
            GenerationTask t = inv.getArgument(0);
            return GenerationTask.builder().id(ids.incrementAndGet())
                    .taskType("KG").projectPath(t.getProjectPath()).status("PENDING").build();
        });
        when(taskRepository.findLatestByProjectPathAndType(anyString(), eq("KG"))).thenReturn(Optional.empty());
        when(taskRepository.findLatestByProjectPathAndType(anyString(), eq("VECTOR"))).thenReturn(Optional.empty());
        when(incrementalBuilder.incrementalRefresh(eq(proj), eq(true), eq(false))).thenReturn(
                new IncrementalKnowledgeGraphBuilder.RefreshResult(proj, "c0", "c1", 0, 0, 0, 0, 0, 0,
                        true, java.util.List.of(), java.util.List.of()));

        queue.init();
        queue.enqueueIncremental(proj);

        // 走了增量入口，而不是全量入口
        verify(incrementalBuilder, timeout(5000)).incrementalRefresh(eq(proj), eq(true), eq(false));
        verify(knowledgeGraphBuilder, never()).buildKnowledgeGraph(anyString(), any(), anyBoolean(), any());
        // 任务最终 COMPLETED（无变更 → 零差异完成）
        // 增量分支 builtProgress/builtTotal 保持 0：updateCompleted(id, 0, 0, 0, 0)
        verify(taskRepository, timeout(5000)).updateCompleted(eq(1L), eq(0), eq(0), eq(0), eq(0));
    }

    /**
     * 最终轮 #17（2026-12-20）：图谱主体建完不能就标 COMPLETED——向量 / 架构现状聚合还在跑，
     * 这期间做的诊断读到的现状不完整。主体建完先落计数、状态保持 RUNNING 并写明阶段，聚合跑完才标完成。
     */
    @Test
    void taskStaysRunningWithItsStepUntilAggregationFinishes(@TempDir Path tempDir) throws Exception {
        String projectPath = KnowledgeGraphCommonUtils.normalizePath(tempDir.toString());
        when(taskRepository.insert(any(GenerationTask.class))).thenReturn(kgTask(1L, projectPath));
        when(taskRepository.findLatestByProjectPathAndType(projectPath, "KG")).thenReturn(Optional.empty());
        when(knowledgeGraphBuilder.buildKnowledgeGraph(eq(projectPath), any(), anyBoolean(), any()))
                .thenReturn(Map.of("methodNodeCount", 42));
        CountDownLatch aggregating = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            aggregating.countDown();
            release.await(10, TimeUnit.SECONDS);
            return null;
        }).when(aggregationPipeline).run(eq(projectPath), eq("FULL"), any(), any());

        queue.init();
        queue.enqueue(projectPath, null, false, true, BuildMode.REUSE);

        // 聚合卡住期间：计数已经落库、阶段说明写到聚合，但任务没有标完成
        assertThat(aggregating.await(5, TimeUnit.SECONDS)).isTrue();
        verify(taskRepository).updateBuilt(eq(1L), eq(100), eq(42), eq(42), eq(KgGenerationQueue.STEP_RELINK));
        verify(taskRepository).updateCurrentStep(eq(1L), eq(KgGenerationQueue.STEP_AGGREGATE));
        verify(taskRepository, after(1500).never()).updateCompleted(anyLong(), anyInt(), anyInt(), anyInt(), anyInt());

        release.countDown();
        verify(taskRepository, timeout(5000)).updateCompleted(eq(1L), eq(100), eq(42), eq(42), eq(0));
    }

    private GenerationTask kgTask(Long id, String projectPath) {
        return GenerationTask.builder().id(id).taskType("KG")
                .projectPath(projectPath).status("PENDING").build();
    }

    private GenerationTask vectorTask(Long id, String projectPath, String status) {
        return GenerationTask.builder().id(id).taskType("VECTOR")
                .projectPath(projectPath).status(status).build();
    }

    /**
     * 2026-12-30 治理：/tasks/generate?buildMode=incremental（enqueue 传 BuildMode.INCREMENTAL）必须
     * 走增量入口——此前 enqueue/enqueueBatch 把 incremental 写死 false，全量入口又显式拒绝 INCREMENTAL，
     * 任务必然 FAILED。这里锁住 buildMode=INCREMENTAL 的路由。
     */
    @Test
    void enqueueWithIncrementalBuildModeRoutesToIncrementalBuilder(@TempDir Path tempDir) throws Exception {
        String proj = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("proj")).toString());
        java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong();
        when(taskRepository.insert(any(GenerationTask.class))).thenAnswer(inv -> {
            GenerationTask t = inv.getArgument(0);
            return GenerationTask.builder().id(ids.incrementAndGet())
                    .taskType("KG").projectPath(t.getProjectPath()).status("PENDING").build();
        });
        when(taskRepository.findLatestByProjectPathAndType(anyString(), eq("KG"))).thenReturn(Optional.empty());
        when(taskRepository.findLatestByProjectPathAndType(anyString(), eq("VECTOR"))).thenReturn(Optional.empty());
        when(incrementalBuilder.incrementalRefresh(eq(proj), eq(true), eq(false))).thenReturn(
                new IncrementalKnowledgeGraphBuilder.RefreshResult(proj, "c0", "c1", 0, 0, 0, 0, 0, 0,
                        true, java.util.List.of(), java.util.List.of()));

        queue.init();
        queue.enqueue(proj, null, true, true, BuildMode.INCREMENTAL);

        verify(incrementalBuilder, timeout(5000)).incrementalRefresh(eq(proj), eq(true), eq(false));
        verify(knowledgeGraphBuilder, never()).buildKnowledgeGraph(anyString(), any(), anyBoolean(), any());
    }

    /**
     * 2026-12-30 治理：队列深度上限——反复触发不再无限堆积（达到 hisi.kg.queue.max-size 拒绝入队）。
     */
    @Test
    void queueDepthLimitRejectsOverflow(@TempDir Path tempDir) throws Exception {
        String a = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("a")).toString());
        String b = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("b")).toString());
        java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong();
        when(taskRepository.insert(any(GenerationTask.class))).thenAnswer(inv -> {
            GenerationTask t = inv.getArgument(0);
            return GenerationTask.builder().id(ids.incrementAndGet())
                    .taskType("KG").projectPath(t.getProjectPath()).status("PENDING").build();
        });
        when(taskRepository.findLatestByProjectPathAndType(anyString(), eq("KG"))).thenReturn(Optional.empty());

        queue.maxQueueSize = 1;
        // 不调 queue.init()：消费线程不启动，队列保持堆积
        queue.enqueue(a, null, false, false, BuildMode.REUSE);
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> queue.enqueue(b, null, false, false, BuildMode.REUSE));
        assertTrue(ex.getMessage().contains("KG 队列已满"), "应提示队列已满: " + ex.getMessage());
    }

    /**
     * REL-2（2026-12-30）：建图过程抛出 Error（OOM/StackOverflow）时消费循环不能死——
     * 任务标 FAILED 后必须继续消费下一个任务。
     */
    @Test
    void errorInProcessItemIsMarkedFailedAndConsumerKeepsGoing(@TempDir Path tempDir) throws Exception {
        String boom = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("boom")).toString());
        String ok = KnowledgeGraphCommonUtils.normalizePath(java.nio.file.Files.createDirectories(tempDir.resolve("ok")).toString());
        java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong();
        when(taskRepository.insert(any(GenerationTask.class))).thenAnswer(inv -> {
            GenerationTask t = inv.getArgument(0);
            return GenerationTask.builder().id(ids.incrementAndGet())
                    .taskType("KG").projectPath(t.getProjectPath()).status("PENDING").build();
        });
        when(taskRepository.findLatestByProjectPathAndType(anyString(), eq("KG"))).thenReturn(Optional.empty());
        when(taskRepository.findLatestByProjectPathAndType(anyString(), eq("VECTOR"))).thenReturn(Optional.empty());
        when(knowledgeGraphBuilder.buildKnowledgeGraph(eq(boom), any(), anyBoolean(), any()))
                .thenThrow(new OutOfMemoryError("simulated-oom"));
        when(knowledgeGraphBuilder.buildKnowledgeGraph(eq(ok), any(), anyBoolean(), any()))
                .thenReturn(Map.of("methodNodeCount", 1));

        queue.init();
        queue.enqueue(boom, null, false, false, BuildMode.REUSE);
        queue.enqueue(ok, null, false, false, BuildMode.REUSE);

        verify(taskRepository, timeout(5000)).updateFailed(eq(1L), contains("simulated-oom"));
        verify(taskRepository, timeout(5000)).updateCompleted(eq(2L), eq(100), eq(1), eq(1), eq(0));
    }
}


