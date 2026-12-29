package com.huawei.hisi.knowledgegraph.schedule;

import com.huawei.hisi.neo4j.model.GenerationCheckpointNode;
import com.huawei.hisi.neo4j.repository.Neo4jGenerationCheckpointRepository;
import com.huawei.hisi.knowledgegraph.service.BuildMode;
import com.huawei.hisi.knowledgegraph.service.KgGenerationQueue;
import com.huawei.hisi.project.remote.model.RemoteProject;
import com.huawei.hisi.project.remote.repository.RemoteProjectRepository;
import com.huawei.hisi.project.remote.service.GitPullService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.scheduling.TaskScheduler;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 仓库刷新调度器（2026-12-29 收编）：一轮跑 = 遍历 CLONED 仓 → pull → 逐仓入队。
 * 无检查点跳过、pull 失败隔离、防重入，都在这里锁住。
 */
@DisplayName("仓库刷新调度器")
class RepoRefreshSchedulerTest {

    @Mock
    private RemoteProjectRepository remoteProjectRepository;
    @Mock
    private GitPullService gitPullService;
    @Mock
    private KgGenerationQueue kgGenerationQueue;
    @Mock
    private Neo4jGenerationCheckpointRepository checkpointRepository;
    @Mock
    private TaskScheduler taskScheduler;

    private RepoRefreshScheduler scheduler;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        scheduler = new RepoRefreshScheduler(remoteProjectRepository, gitPullService,
                kgGenerationQueue, checkpointRepository, taskScheduler);
    }

    private static RemoteProject repo(String name, String fullPath) {
        RemoteProject p = new RemoteProject();
        p.setName(name);
        p.setFullPath(fullPath);
        p.setCloneStatus("CLONED");
        return p;
    }

    private static GitPullService.PullOutcome pull(boolean changed) {
        return new GitPullService.PullOutcome("/p", true, "master", "ok", changed, false,
                Map.of("successful", true));
    }

    @Test
    @DisplayName("一轮：有检查点且拉到新提交 → 入队；无检查点跳过；pull 失败隔离计数")
    void runSkipsNoCheckpointAndIsolatesPullFailure() {
        when(remoteProjectRepository.findAll()).thenReturn(List.of(
                repo("a", "/proj/a"), repo("b", "/proj/b"), repo("c", "/proj/c")));
        // a 无检查点（跳过）；b/c 有检查点（b pull 成功带新提交；c pull 失败隔离）
        when(checkpointRepository.findByProjectPath(any())).thenReturn(Optional.empty(),
                Optional.of(mock(GenerationCheckpointNode.class)), Optional.of(mock(GenerationCheckpointNode.class)));
        when(gitPullService.pull("/proj/b")).thenReturn(pull(true));
        when(gitPullService.pull("/proj/c")).thenReturn(GitPullService.PullOutcome.failed("/proj/c", "boom"));

        RepoRefreshScheduler.RunSummary summary = scheduler.runNow();

        assertEquals(3, summary.total());
        assertEquals(1, summary.pulled());
        assertEquals(1, summary.noCheckpoint());
        assertEquals(1, summary.pullFailed());
        assertEquals(0, summary.refreshFailed());
        // 只有 b 入队（单仓批量、增量模式）
        verify(kgGenerationQueue).enqueueBatch(eq(List.of("/proj/b")), anyList(), eq(BuildMode.INCREMENTAL));
        verify(kgGenerationQueue, never()).enqueueBatch(eq(List.of("/proj/a")), anyList(), any());
        verify(kgGenerationQueue, never()).enqueueBatch(eq(List.of("/proj/c")), anyList(), any());
    }

    @Test
    @DisplayName("pull 无新提交也入队（预期零差异），计 noChange")
    void noChangeStillEnqueues() {
        when(remoteProjectRepository.findAll()).thenReturn(List.of(repo("a", "/proj/a")));
        when(checkpointRepository.findByProjectPath(any())).thenReturn(Optional.of(mock(GenerationCheckpointNode.class)));
        when(gitPullService.pull("/proj/a")).thenReturn(pull(false));

        RepoRefreshScheduler.RunSummary summary = scheduler.runNow();

        assertEquals(1, summary.noChange());
        verify(kgGenerationQueue).enqueueBatch(eq(List.of("/proj/a")), anyList(), eq(BuildMode.INCREMENTAL));
    }

    @Test
    @DisplayName("防重入：进行中再触发返回 false")
    void reentrantTriggerRejected() {
        scheduler.triggerAsync(); // running=true
        assertTrue(scheduler.isRunning());
        assertFalse(scheduler.triggerAsync(), "进行中不应再次触发");
    }
}
