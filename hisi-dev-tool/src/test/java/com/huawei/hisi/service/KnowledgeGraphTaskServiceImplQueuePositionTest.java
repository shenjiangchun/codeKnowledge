package com.huawei.hisi.service;

import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import com.huawei.hisi.knowledgegraph.service.KgGenerationQueue;
import com.huawei.hisi.model.KnowledgeGraphTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** T1.5：任务状态查询带上实时排队位置（前端轮询任务状态即可看到"排队中第 N 位"）。 */
@DisplayName("知识图谱任务：排队位置透出")
class KnowledgeGraphTaskServiceImplQueuePositionTest {

    private GenerationTaskRepository taskRepository;
    private KgGenerationQueue kgGenerationQueue;
    private KnowledgeGraphTaskServiceImpl service;

    @BeforeEach
    void setUp() {
        taskRepository = mock(GenerationTaskRepository.class);
        kgGenerationQueue = mock(KgGenerationQueue.class);
        service = new KnowledgeGraphTaskServiceImpl();
        ReflectionTestUtils.setField(service, "taskRepository", taskRepository);
        ReflectionTestUtils.setField(service, "kgGenerationQueue", kgGenerationQueue);
    }

    @Test
    @DisplayName("排队中的任务：状态查询带当前位置")
    void queuedTaskCarriesPosition() {
        when(taskRepository.findLatestByProjectPathAndType("D:/p", "KG"))
                .thenReturn(Optional.of(GenerationTask.builder().id(7L).taskType("KG")
                        .projectPath("D:/p").status("PENDING").build()));
        when(kgGenerationQueue.positionOf(7L)).thenReturn(2);

        KnowledgeGraphTask task = service.getLatestTask("D:/p");

        assertEquals("PENDING", task.getStatus());
        assertEquals(2, task.getQueuePosition());
    }

    @Test
    @DisplayName("不在队列的任务（已结束）：位置为 null")
    void finishedTaskHasNoPosition() {
        when(taskRepository.findLatestByProjectPathAndType("D:/p", "KG"))
                .thenReturn(Optional.of(GenerationTask.builder().id(8L).taskType("KG")
                        .projectPath("D:/p").status("COMPLETED").build()));
        when(kgGenerationQueue.positionOf(8L)).thenReturn(null);

        KnowledgeGraphTask task = service.getLatestTask("D:/p");

        assertEquals("COMPLETED", task.getStatus());
        assertNull(task.getQueuePosition());
    }
}
