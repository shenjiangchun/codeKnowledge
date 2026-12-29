package com.huawei.hisi.knowledgegraph.service;

import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import com.huawei.hisi.neo4j.repository.Neo4jClassNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jEntryPointNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jSqlNodeRepository;
import com.huawei.hisi.neo4j.service.EmbeddingService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 向量任务的启动恢复（和图谱队列的恢复对齐）。
 *
 * <p>2026-12-20 真机：顶栏「运行中」托盘里挂着两天前启动的「向量生成·运行中」，进度停在 900，
 * 中间后端重启过多次——任务是进程内的线程池在跑，重启后没人跑了，库里的状态却一直是 RUNNING。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("向量任务的启动恢复")
class VectorGenerationServiceRecoveryTest {

    @Mock
    private Neo4jMethodNodeRepository neo4jMethodNodeRepository;
    @Mock
    private Neo4jSqlNodeRepository neo4jSqlNodeRepository;
    @Mock
    private Neo4jEntryPointNodeRepository neo4jEntryPointNodeRepository;
    @Mock
    private GenerationTaskRepository taskRepository;
    @Mock
    private LLMDescriptionService llmDescriptionService;
    @Mock
    private EmbeddingService embeddingService;
    @Mock
    private EntryPointDescriptionService entryPointDescriptionService;
    @Mock
    private ClassDescriptionService classDescriptionService;
    @Mock
    private Neo4jClassNodeRepository classNodeRepository;

    private VectorGenerationService service;

    @BeforeEach
    void setUp() {
        org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor pool =
                new org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor();
        pool.setCorePoolSize(2);
        pool.setMaxPoolSize(2);
        pool.setQueueCapacity(4);
        pool.initialize();
        service = new VectorGenerationService(neo4jMethodNodeRepository, neo4jSqlNodeRepository,
                neo4jEntryPointNodeRepository, taskRepository, llmDescriptionService, embeddingService,
                entryPointDescriptionService, classDescriptionService, classNodeRepository, pool);
        // 线程数平时由配置注入（默认 6）；并发度只影响日志与批控口径
        ReflectionTestUtils.setField(service, "concurrency", 2);
    }

    @AfterEach
    void tearDown() {
        service.destroy();
    }

    @Test
    @DisplayName("上一个进程里没跑完的向量任务：启动时标失败，写明已生成的部分还在、重新发起会续传")
    void startupFailsTasksLeftRunningByThePreviousProcess() {
        GenerationTask running = GenerationTask.builder().id(170L).taskType("VECTOR")
                .projectPath("C:/proj/big").status("RUNNING").progress(900).build();
        when(taskRepository.findRunningOrPending("VECTOR")).thenReturn(List.of(running));

        service.init();

        verify(taskRepository).updateFailed(170L, VectorGenerationService.INTERRUPTED_MESSAGE);
    }

    @Test
    @DisplayName("没有遗留任务：什么都不动")
    void nothingLeftRunningLeavesTheTableAlone() {
        when(taskRepository.findRunningOrPending("VECTOR")).thenReturn(List.of());

        service.init();

        verify(taskRepository, never()).updateFailed(anyLong(), anyString());
    }

    @Test
    @DisplayName("恢复自己出错不阻塞启动")
    void recoveryFailureDoesNotBlockStartup() {
        when(taskRepository.findRunningOrPending("VECTOR")).thenThrow(new RuntimeException("db down"));

        assertThatCode(() -> service.init()).doesNotThrowAnyException();
    }
}
